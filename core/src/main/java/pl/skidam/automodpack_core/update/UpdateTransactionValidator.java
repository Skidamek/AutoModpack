package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ValidatedSources;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/** The persisted-file gate of one update transaction: the document parses, every required CAS object is present, the mutable inputs hold, and every path stays confined. */
final class UpdateTransactionValidator {
	private final ClientStorage storage;
	// One commit asks for the same target document again at every gate; rebuilding it rehashes the tree and recomputes the ledger digest.
	private UpdateTransaction memoTransaction;
	private PackDocument memoDocument;
	private SelectedModpackTarget memoResolved;
	private final Map<Path, FileTrees.Confinement> pathPass = new HashMap<>();
	UpdateTransactionValidator(ClientStorage storage) {
		this.storage = Objects.requireNonNull(storage, "storage");
	}

	void validate(UpdateTransaction transaction, MutableInputDrift drift, FileCache fileCache, ValidatedSources sources) throws IOException {
		pathPass.clear();
		try {
			if (transaction == null) throw new IOException("Transaction is missing");
			if (transaction.schemaVersion != UpdateTransaction.CURRENT_SCHEMA_VERSION) throw new IOException("Unsupported transaction schema");
			try {
				UUID.fromString(transaction.transactionId);
			} catch (RuntimeException e) {
				throw new IOException("Invalid transaction UUID", e);
			}
			if (transaction.purpose == null) throw new IOException("Transaction purpose is missing");
			if (transaction.plan() == null) throw new IOException("Transaction plan is missing");
			if (transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE) {
				if (!HashUtils.isSha1(transaction.restoreTreeSha1) || transaction.restoreSeq == null || transaction.restoreSeq < 1)
					throw new IOException("Timeline restore transaction is incomplete");
				ClientStateJournal.open(storage).tree(HashUtils.normalizeSha1(transaction.restoreTreeSha1));
			} else {
				ModpackId.requireValid(transaction.plan().modpackId());
				if (transaction.plan().plannedClientConfig() == null) throw new IOException("Planned client config is missing");
				if (drift.overlay()) throw new IOException("Client editable overlay changed after planning");
				if (transaction.purpose == UpdateTransaction.Purpose.REPAIR) requireSamePinnedIdentity(transaction);
			}
			validateFinalState(transaction.plan().files(), transaction.plan().modpackId());
			validateOperations(transaction, fileCache, sources);
			requireDeleteBaselines(transaction);
		} catch (IOException e) {
			throw e;
		} catch (RuntimeException e) {
			throw new IOException("Invalid update transaction", e);
		}
	}

	record MutableInputDrift(boolean configuration, boolean selection, boolean overlay) {
		boolean any() {
			return configuration || selection || overlay;
		}
	}
	MutableInputDrift mutableInputDrift(UpdateTransaction transaction, UpdateJournal.Cursor cursor, FileCache fileCache) throws IOException {
		if (transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE || transaction.purpose == UpdateTransaction.Purpose.REPAIR)
			return new MutableInputDrift(false, false, false);
		return new MutableInputDrift(configurationChanged(transaction), selectionChanged(transaction), overlayChanged(transaction, cursor));
	}

	/**
	 * A repair is only ever allowed to touch files of the generation it was planned against and under the selection the
	 * player had; a changed pointer or selection is a stale repair, never a repair that switches the pack.
	 */
	private void requireSamePinnedIdentity(UpdateTransaction transaction) throws IOException {
		if (transaction.plan().packTarget() == null) throw new IOException("Repair transaction is missing its pinned generation");
		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		if (active == null || !transaction.plan().modpackId().equals(active.modpackId) || !transaction.plan().packTarget().contentToken().equals(active.contentToken))
			throw new IOException("Repair target is no longer the active installed generation");
		SelectedModpackTarget activeTarget;
		try {
			activeTarget = new ClientGenerationStore(storage).readActiveTarget(transaction.platform()).orElse(null);
		} catch (RuntimeException e) {
			throw new IOException("Active client target is unavailable", e);
		}
		if (activeTarget == null) throw new IOException("Active client target is unavailable");
		if (!activeTarget.packTarget().equals(transaction.plan().packTarget())) throw new IOException("Repair generation changed after planning");
		if (!activeTarget.selection().intent().equals(transaction.targetIntent())) throw new IOException("Repair selection changed after planning");
	}

	/**
	 * The overlay digest holds only until the transaction's own overlay steps may have run; after its first write the
	 * operations' classification and final-state check own the overlay, so a digest compare would call its own progress drift.
	 */
	private boolean overlayChanged(UpdateTransaction transaction, UpdateJournal.Cursor cursor) throws IOException {
		if (cursor.started()) return false;
		return !Objects.equals(transaction.overlayDigest, storage.overlayDigest(transaction.plan().modpackId()));
	}

	private boolean configurationChanged(UpdateTransaction transaction) throws IOException {
		if (transaction.expectedClientConfig == null) return true;
		ClientConfigJsons.ClientConfigFieldsV3 current = TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class).orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
		if (current.equals(transaction.expectedClientConfig)) return false;
		return transaction.plan().plannedClientConfig() == null || !current.equals(transaction.plan().plannedClientConfig());
	}

	private boolean selectionChanged(UpdateTransaction transaction) throws IOException {
		SelectionIntent current = storage.selections().get(transaction.plan().modpackId()).orElse(null);
		SelectionIntent expected = transaction.expectedPriorIntent();
		boolean alreadyCommitted = transaction.purpose == UpdateTransaction.Purpose.MODPACK_UPDATE
				? Objects.equals(current, transaction.targetIntent())
				: transaction.purpose == UpdateTransaction.Purpose.MODPACK_REMOVAL ? current == null : Objects.equals(current, expected);
		return !Objects.equals(current, expected) && !alreadyCommitted;
	}

	PackDocument targetDocument(UpdateTransaction transaction) throws IOException {
		if (transaction != memoTransaction) {
			memoTransaction = transaction;
			memoDocument = null;
			memoResolved = null;
		}
		if (memoDocument != null) return memoDocument;
		try {
			memoDocument = new ClientGenerationStore(storage).document(transaction);
			return memoDocument;
		} catch (RuntimeException e) {
			throw new IOException("Pending transaction target generation is invalid", e);
		}
	}

	SelectedModpackTarget resolvedTarget(UpdateTransaction transaction, PackDocument record) throws IOException {
		if (transaction == memoTransaction && memoResolved != null && memoResolved.document() == record) return memoResolved;
		try {
			SelectionIntent expected = transaction.expectedPriorIntent();
			SelectedModpackTarget target = transaction.purpose != UpdateTransaction.Purpose.MODPACK_UPDATE && expected == null
					? SelectedModpackTarget.prepareDefault(record, transaction.platform())
					: SelectedModpackTarget.prepare(record, expected, transaction.targetIntent(), transaction.platform());
			if (transaction == memoTransaction && record == memoDocument) memoResolved = target;
			return target;
		} catch (RuntimeException e) {
			throw new IOException("Client generation selection is invalid", e);
		}
	}

	private void validateOperations(UpdateTransaction transaction, FileCache fileCache, ValidatedSources sources) throws IOException {
		for (FileEdit operation : transaction.plan().files()) {
			if (operation == null || operation.root() == null || operation.relativePath() == null) throw new IOException("Incomplete transaction operation");
			if (!operation.hasWork() || operation.landed()) continue;
			if (operation.after() == null) validateDelete(operation);
			else validateInstall(operation, fileCache, sources);
		}
	}

	private void validateInstall(FileEdit operation, FileCache fileCache, ValidatedSources sources) throws IOException {
		validateHash(operation.expectedHash(), "install SHA-1");
		if (operation.expectedExistingHash() != null) validateHash(operation.expectedExistingHash(), "install expected SHA-1");
		if (operation.expectedSize() < 0) throw new IOException("Invalid install size");
		Path source = storage.objectFile(operation.expectedHash()).normalize();
		boolean valid = sources != null
				? sources.matches(source, operation.expectedSize(), operation.expectedHash())
				: FileIntegrity.matchesNamed(source, operation.expectedSize(), operation.expectedHash(), fileCache);
		if (!source.startsWith(storage.objectsDirectory()) || !valid)
			throw new IOException("Required CAS object is missing or corrupt: " + operation.expectedHash());
	}

	/** Every physical delete names its bytes, so a replay can tell already deleted from never there; destination-wins completes one that finds nothing. */
	private static void requireDeleteBaselines(UpdateTransaction transaction) throws IOException {
		for (FileEdit operation : transaction.plan().files())
			if (operation.hasWork() && !operation.landed() && operation.after() == null && operation.root() != Root.PROJECTION
					&& (!operation.beforeKnown() || operation.expectedExistingHash() == null))
				throw new IOException("Delete operation has no baseline: " + operation.root() + " " + operation.relativePath());
	}

	private static void validateDelete(FileEdit operation) throws IOException {
		if (operation.expectedHash() != null || operation.expectedSize() != -1) throw new IOException("Invalid delete operation metadata");
		if (operation.expectedExistingHash() != null) validateHash(operation.expectedExistingHash(), "deletion expected SHA-1");
	}

	private static String overlayPackId(Root root, String explicitPackId, String planModpackId) {
		if (root != Root.OVERLAY) return "";
		return explicitPackId != null && !explicitPackId.isEmpty() ? explicitPackId : planModpackId;
	}

	private void validateFinalState(List<FileEdit> entries, String modpackId) throws IOException {
		Set<Path> physicalTargets = new HashSet<>();
		InstanceTree.Key previous = null;
		for (FileEdit entry : entries) {
			if (entry == null || entry.root() == null) throw new IOException("Incomplete projected final-state entry");
			String relative = normalizeOperationPath(entry.relativePath());
			String overlayPack = overlayPackId(entry.root(), entry.overlayPackId(), modpackId);
			Path physicalTarget = validateRootAndPath(entry.root(), relative, overlayPack);
			if (!physicalTargets.add(physicalTarget)) throw new IOException("Projected entries alias the same physical target");
			InstanceTree.Key key = new InstanceTree.Key(entry.root(), overlayPack, relative);
			if (previous != null && InstanceTree.Key.ORDER.compare(previous, key) >= 0) throw new IOException("Projected final state is not uniquely ordered");
			previous = key;
			if (entry.after() != null) {
				validateHash(entry.expectedHash(), "projected SHA-1");
				if (entry.expectedSize() < 0) throw new IOException("Invalid projected file size");
			} else if (entry.expectedHash() != null || entry.expectedSize() != -1) throw new IOException("Projected absence has file metadata");
		}
	}

	/** The game directory is the player's own and may be relocated; app-owned roots must never redirect. */
	static FileTrees.RootTrust rootTrust(Root root) {
		return root == Root.GAME_DIR ? FileTrees.RootTrust.PLAYER_CONFIGURED : FileTrees.RootTrust.MANAGED;
	}

	Path validateRootAndPath(Root root, String relativePath, String currentModpackId) throws IOException {
		Path rootDirectory = storage.root(root, currentModpackId).toAbsolutePath().normalize();
		FileTrees.Confinement confinement = pathPass.computeIfAbsent(rootDirectory,
				directory -> FileTrees.Confinement.under(directory, rootTrust(root), root == Root.GAME_DIR ? storage.playerRedirects() : Set.of()));
		Path resolved = confinement.resolve(relativePath, "Transaction target");
		if (root == Root.GAME_DIR && resolved.startsWith(storage.automodpackDirectory())) throw new IOException("GAME_DIR operation uses a narrower root");
		if (!resolved.startsWith(storage.gameDirectory())) throw new IOException("Transaction target escaped the game directory");
		return resolved;
	}

	static String normalizeOperationPath(String relativePath) throws IOException {
		if (relativePath == null || relativePath.startsWith("/") || relativePath.startsWith("\\") || startsWithWindowsDrive(relativePath))
			throw new IOException("Operation path must be relative");
		if (isCanonicalOperationPath(relativePath)) return relativePath;
		try {
			String normalized = LogicalPath.normalize(relativePath);
			if (!normalized.equals(relativePath.replace('\\', '/'))) throw new IOException("Path is not normalized: " + relativePath);
			return normalized;
		} catch (IllegalArgumentException e) {
			throw new IOException("Unsafe operation path", e);
		}
	}

	private static boolean startsWithWindowsDrive(String path) {
		if (path.length() < 3) return false;
		char drive = path.charAt(0);
		char colon = path.charAt(1);
		char separator = path.charAt(2);
		return ((drive >= 'a' && drive <= 'z') || (drive >= 'A' && drive <= 'Z')) && colon == ':' && (separator == '/' || separator == '\\');
	}

	/** A path LogicalPath.normalize would return unchanged: relative, forward slashes, no dot segment, ASCII only, so no platform-specific path syntax can make Path.normalize disagree. */
	private static boolean isCanonicalOperationPath(String path) {
		int segmentStart = 0;
		for (int i = 0; i <= path.length(); i++) {
			char c = i == path.length() ? '/' : path.charAt(i);
			if (c != '/') {
				if (!isNameChar(c)) return false;
				continue;
			}
			int length = i - segmentStart;
			if (length == 0 || isDotSegment(path, segmentStart, length)) return false;
			segmentStart = i + 1;
		}
		return true;
	}

	private static boolean isNameChar(char c) {
		return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
	}

	private static boolean isDotSegment(String path, int start, int length) {
		if (length == 1) return path.charAt(start) == '.';
		return length == 2 && path.charAt(start) == '.' && path.charAt(start + 1) == '.';
	}

	static void validateHash(String hash, String description) throws IOException {
		if (!HashUtils.isSha1(hash)) throw new IOException("Invalid " + description);
	}
}
