package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.UpdatePlan.Operation;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.ProjectedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ValidatedSources;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The persisted-file gate of one update transaction: the document parses, every required CAS object is present, the
 * mutable inputs still match what the plan was made against, and every path stays confined. The planner already proved
 * the plan's own shape and policy, so recovery does not rebuild the manifest and selection a second time.
 */
final class UpdateTransactionValidator {
	private final ClientStorage storage;
	/** One commit asks for the same target document again at every gate; rebuilding it rehashes the tree and recomputes the ledger digest. */
	private UpdateTransaction memoTransaction;
	private PackDocument memoDocument;
	private SelectedModpackTarget memoResolved;
	private final Map<Path, FileTrees.Confinement> pathPass = new HashMap<>();
	private final Path passGameDirectory;
	private final Path passAutomodpackDirectory;

	UpdateTransactionValidator(ClientStorage storage) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.passGameDirectory = storage.gameDirectory();
		this.passAutomodpackDirectory = storage.automodpackDirectory();
	}

	/** Starts a fresh confinement proof; directory facts from an earlier pass may be stale. */
	private void beginPathPass() {
		pathPass.clear();
	}

	/**
	 * The one validation door: the transaction parses, its operations agree with its projected final state, the mutable
	 * inputs a journal that never wrote still owes hold, every required CAS object is present, and the delete baselines
	 * name their bytes. An unstarted cursor verifies the mutable inputs it was planned against; a started one leaves them
	 * to the transaction's own operations.
	 */
	void validate(UpdateTransaction transaction, UpdateJournal.Cursor cursor, FileCache fileCache, ValidatedSources sources) throws IOException {
		beginPathPass();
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
				validateTimelineRestore(transaction, fileCache, sources);
				return;
			}
			ModpackId.requireValid(transaction.plan().modpackId());
			if (transaction.plan().plannedClientConfig() == null) throw new IOException("Planned client config is missing");
			if (mutableInputDrift(transaction, cursor, fileCache).overlay())
				throw new IOException("Client editable overlay changed after planning");
			Map<InstanceTree.Key, ProjectedFile> finalState = validateFinalState(transaction.plan().projectedFinalState(), transaction.plan().modpackId());
			validateOperations(transaction, finalState, fileCache, sources);
			requireDeleteBaselines(transaction);
		} catch (IOException e) {
			throw e;
		} catch (RuntimeException e) {
			throw new IOException("Invalid update transaction", e);
		}
	}

	/** One mutable planning input's drift from the snapshot the transaction was planned against. */
	record MutableInputDrift(boolean configuration, boolean selection, boolean overlay) {
		boolean any() {
			return configuration || selection || overlay;
		}
	}

	MutableInputDrift mutableInputDrift(UpdateTransaction transaction, UpdateJournal.Cursor cursor, FileCache fileCache) throws IOException {
		if (transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE) return new MutableInputDrift(false, false, false);
		return new MutableInputDrift(configurationChanged(transaction), selectionChanged(transaction), overlayChanged(transaction, cursor, fileCache));
	}

	/**
	 * The overlay digest is the planned-against snapshot only until the transaction's own overlay steps may have run:
	 * once its first write may have happened, the overlay operations' baseline-or-destination classification and the
	 * exact final-state check own the overlay, and a digest compare would call this transaction's own progress drift.
	 * A journal deferred or sent back for a replan before that write is still only a plan.
	 */
	private boolean overlayChanged(UpdateTransaction transaction, UpdateJournal.Cursor cursor, FileCache fileCache) throws IOException {
		if (cursor.started()) return false;
		return !Objects.equals(transaction.overlayDigest, storage.overlayDigest(transaction.plan().modpackId(), fileCache));
	}

	private boolean configurationChanged(UpdateTransaction transaction) throws IOException {
		if (transaction.expectedClientConfig == null) return true;
		ClientConfigJsons.ClientConfigFieldsV3 current = currentClientConfig();
		if (current.equals(transaction.expectedClientConfig)) return false;
		return transaction.plan().plannedClientConfig() == null || !current.equals(transaction.plan().plannedClientConfig());
	}

	private ClientConfigJsons.ClientConfigFieldsV3 currentClientConfig() {
		return TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class).orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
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
		} catch (IOException e) {
			throw e;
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

	private void validateTimelineRestore(UpdateTransaction transaction, FileCache fileCache, ValidatedSources sources) throws IOException {
		if (!HashUtils.isSha1(transaction.restoreTreeSha1) || transaction.restoreSeq == null || transaction.restoreSeq < 1) throw new IOException("Timeline restore transaction is incomplete");
		ClientStateJournal.open(storage).tree(HashUtils.normalizeSha1(transaction.restoreTreeSha1));
		Map<InstanceTree.Key, ProjectedFile> finalState = validateFinalState(transaction.plan().projectedFinalState(), transaction.plan().modpackId());
		validateOperations(transaction, finalState, fileCache, sources);
		requireDeleteBaselines(transaction);
	}

	private void validateOperations(UpdateTransaction transaction, Map<InstanceTree.Key, ProjectedFile> finalState, FileCache fileCache, ValidatedSources sources) throws IOException {
		for (Operation operation : transaction.plan().operations())
			if (operation == null || operation.root() == null || operation.operation() == null || operation.relativePath() == null)
				throw new IOException("Incomplete transaction operation");
		List<Operation> sortedOperations = transaction.plan().operations().stream().sorted(Operation.ORDER).toList();
		if (!transaction.plan().operations().equals(sortedOperations)) throw new IOException("Transaction operations are not deterministically ordered");
		Set<InstanceTree.Key> operationKeys = new HashSet<>();
		Set<Path> operationTargets = new HashSet<>();
		for (Operation operation : transaction.plan().operations()) {
			String relative = normalizeOperationPath(operation.relativePath());
			String overlayPackId = overlayPackId(operation.root(), operation.overlayPackId(), transaction.plan().modpackId());
			InstanceTree.Key key = new InstanceTree.Key(operation.root(), overlayPackId, relative);
			if (!operationKeys.add(key)) throw new IOException("Duplicate transaction operation target");
			Path physicalTarget = validateRootAndPath(operation.root(), relative, overlayPackId);
			if (!operationTargets.add(physicalTarget)) throw new IOException("Transaction operations alias the same physical target");
			ProjectedFile projected = finalState.get(key);
			if (projected == null && operation.root() != Root.PROJECTION) throw new IOException("Operation target is missing from projected final state");
			switch (operation.operation()) {
				case INSTALL_OBJECT -> validateInstall(operation, projected, fileCache, sources);
				case DELETE -> validateDelete(operation, projected);
			}
		}
	}

	private static String overlayPackId(Root root, String explicitPackId, String planModpackId) {
		if (root != Root.OVERLAY) return "";
		return explicitPackId != null && !explicitPackId.isEmpty() ? explicitPackId : planModpackId;
	}

	private void validateInstall(Operation operation, ProjectedFile projected, FileCache fileCache, ValidatedSources sources) throws IOException {
		validateHash(operation.expectedObjectHash(), "install SHA-1");
		if (operation.expectedExistingHash() != null) validateHash(operation.expectedExistingHash(), "install expected SHA-1");
		if (operation.expectedSize() < 0 || (projected != null && (!projected.present() || operation.expectedSize() != projected.expectedSize()
				|| !operation.expectedObjectHash().equalsIgnoreCase(projected.expectedHash()))))
			throw new IOException("Install operation does not match projected final state");
		Path source = storage.objectFile(operation.expectedObjectHash()).normalize();
		boolean valid = sources != null
				? sources.matches(source, operation.expectedSize(), operation.expectedObjectHash())
				: FileIntegrity.matchesNamed(source, operation.expectedSize(), operation.expectedObjectHash(), fileCache);
		if (!source.startsWith(storage.objectsDirectory()) || !valid)
			throw new IOException("Required CAS object is missing or corrupt: " + operation.expectedObjectHash());
	}

	/** Every physical delete names the bytes it removes, so a replay can tell "already deleted" from "never there"; the destination-wins rule completes one that finds nothing. */
	private static void requireDeleteBaselines(UpdateTransaction transaction) throws IOException {
		for (Operation operation : transaction.plan().operations())
			if (operation.operation() == OperationType.DELETE && operation.root() != Root.PROJECTION && operation.expectedExistingHash() == null)
				throw new IOException("Delete operation has no baseline: " + operation.root() + " " + operation.relativePath());
	}

	private static void validateDelete(Operation operation, ProjectedFile projected) throws IOException {
		if (operation.expectedObjectHash() != null || operation.expectedSize() != -1 || (projected != null && projected.present()))
			throw new IOException("Invalid delete operation metadata");
		if (operation.expectedExistingHash() != null) validateHash(operation.expectedExistingHash(), "deletion expected SHA-1");
	}

	/** The persisted final state parses, is uniquely ordered, stays confined, and never aliases one physical target. */
	Map<InstanceTree.Key, ProjectedFile> validateFinalState(List<ProjectedFile> entries, String modpackId) throws IOException {
		Map<InstanceTree.Key, ProjectedFile> finalState = new LinkedHashMap<>();
		Set<Path> physicalTargets = new HashSet<>();
		InstanceTree.Key previous = null;
		for (ProjectedFile entry : entries) {
			if (entry == null || entry.root() == null) throw new IOException("Incomplete projected final-state entry");
			String relative = normalizeOperationPath(entry.relativePath());
			String overlayPack = overlayPackId(entry.root(), entry.overlayPackId(), modpackId);
			Path physicalTarget = validateRootAndPath(entry.root(), relative, overlayPack);
			if (!physicalTargets.add(physicalTarget)) throw new IOException("Projected entries alias the same physical target");
			InstanceTree.Key key = new InstanceTree.Key(entry.root(), overlayPack, relative);
			if (previous != null && InstanceTree.Key.ORDER.compare(previous, key) >= 0) throw new IOException("Projected final state is not uniquely ordered");
			previous = key;
			if (entry.present()) {
				validateHash(entry.expectedHash(), "projected SHA-1");
				if (entry.expectedSize() < 0) throw new IOException("Invalid projected file size");
			} else if (entry.expectedHash() != null || entry.expectedSize() != -1) throw new IOException("Projected absence has file metadata");
			finalState.put(key, entry);
		}
		return finalState;
	}

	/** The game directory is the player's own and may be relocated; the app-owned roots must never redirect. */
	private static FileTrees.RootTrust rootTrust(Root root) {
		return root == Root.GAME_DIR ? FileTrees.RootTrust.PLAYER_CONFIGURED : FileTrees.RootTrust.MANAGED;
	}

	Path validateRootAndPath(Root root, String relativePath, String currentModpackId) throws IOException {
		Path rootDirectory = storage.root(root, currentModpackId).toAbsolutePath().normalize();
		FileTrees.Confinement confinement = pathPass.get(rootDirectory);
		if (confinement == null) {
			confinement = FileTrees.Confinement.under(rootDirectory, rootTrust(root), root == Root.GAME_DIR ? storage.playerRedirects() : Set.of());
			pathPass.put(rootDirectory, confinement);
		}
		Path resolved = confinement.resolve(relativePath, "Transaction target");
		if (root == Root.GAME_DIR && resolved.startsWith(passAutomodpackDirectory)) throw new IOException("GAME_DIR operation uses a narrower root");
		if (!resolved.startsWith(passGameDirectory)) throw new IOException("Transaction target escaped the game directory");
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

	/** The old {@code ^[A-Za-z]:[\\/].*} regex, without compiling it on every call. */
	private static boolean startsWithWindowsDrive(String path) {
		if (path.length() < 3) return false;
		char drive = path.charAt(0);
		char colon = path.charAt(1);
		char separator = path.charAt(2);
		return ((drive >= 'a' && drive <= 'z') || (drive >= 'A' && drive <= 'Z')) && colon == ':' && (separator == '/' || separator == '\\');
	}

	/**
	 * A path {@link LogicalPath#normalize} would return unchanged: relative, forward slashes, and no blank,
	 * {@code .} or {@code ..} segment. Restricted to ASCII file-name characters so no platform-specific path
	 * syntax can make {@code Path.normalize} disagree; anything else takes the logical-path fallback.
	 */
	private static boolean isCanonicalOperationPath(String path) {
		if (path.isEmpty()) return false;
		int segmentStart = 0;
		for (int i = 0; i <= path.length(); i++) {
			if (i < path.length()) {
				char c = path.charAt(i);
				if (c == '/') {
					int length = i - segmentStart;
					if (length == 0 || isDotSegment(path, segmentStart, length)) return false;
					segmentStart = i + 1;
					continue;
				}
				boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
				if (!safe) return false;
			} else {
				int length = i - segmentStart;
				return length > 0 && !isDotSegment(path, segmentStart, length);
			}
		}
		return false;
	}

	private static boolean isDotSegment(String path, int start, int length) {
		if (length == 1) return path.charAt(start) == '.';
		return length == 2 && path.charAt(start) == '.' && path.charAt(start + 1) == '.';
	}

	static void validateHash(String hash, String description) throws IOException {
		if (!HashUtils.isSha1(hash)) throw new IOException("Invalid " + description);
	}
}
