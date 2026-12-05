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

/** The persisted-file gate of one update transaction: the document parses, every required CAS object is present, the mutable inputs hold, and every path stays confined. */
final class UpdateTransactionValidator {
	private final ClientStorage storage;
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
			}
			Map<InstanceTree.Key, ProjectedFile> finalState = validateFinalState(transaction.plan().projectedFinalState(), transaction.plan().modpackId());
			validateOperations(transaction, finalState, fileCache, sources);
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
		if (transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE) return new MutableInputDrift(false, false, false);
		return new MutableInputDrift(configurationChanged(transaction), selectionChanged(transaction), overlayChanged(transaction, cursor, fileCache));
	}

	private boolean overlayChanged(UpdateTransaction transaction, UpdateJournal.Cursor cursor, FileCache fileCache) throws IOException {
		if (cursor.started()) return false;
		return !Objects.equals(transaction.overlayDigest, storage.overlayDigest(transaction.plan().modpackId(), fileCache));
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

	private void validateOperations(UpdateTransaction transaction, Map<InstanceTree.Key, ProjectedFile> finalState, FileCache fileCache, ValidatedSources sources) throws IOException {
		Set<InstanceTree.Key> operationKeys = new HashSet<>();
		Set<Path> operationTargets = new HashSet<>();
		Operation previous = null;
		for (Operation operation : transaction.plan().operations()) {
			if (operation == null || operation.root() == null || operation.operation() == null || operation.relativePath() == null)
				throw new IOException("Incomplete transaction operation");
			if (previous != null && Operation.ORDER.compare(previous, operation) >= 0) throw new IOException("Transaction operations are not uniquely ordered");
			previous = operation;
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

	private static FileTrees.RootTrust rootTrust(Root root) {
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
