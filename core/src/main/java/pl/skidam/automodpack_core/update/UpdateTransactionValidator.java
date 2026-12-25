package pl.skidam.automodpack_core.update;

import java.util.EnumMap;
import pl.skidam.automodpack_core.update.UpdatePlan.Content;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdateTransaction.Purpose;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ValidatedSources;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The persisted-file gate of one update transaction: the document parses, every required CAS object is present, the mutable inputs hold, and every path stays confined. */
final class UpdateTransactionValidator {
	private final ClientStorage storage;
	private final Map<Root, FileTrees.Confinement> confinements = new EnumMap<>(Root.class);
	UpdateTransactionValidator(ClientStorage storage) {
		this.storage = Objects.requireNonNull(storage, "storage");
	}

	void validate(UpdateTransaction transaction, ValidatedSources sources) throws IOException {
		confinements.clear();
		try {
			if (transaction.schemaVersion != UpdateTransaction.CURRENT_SCHEMA_VERSION) {
				throw new IOException("Unsupported transaction schema");
			}
			UUID.fromString(transaction.transactionId);
			switch (Objects.requireNonNull(transaction.purpose, "transaction purpose")) {
				case TIMELINE_RESTORE -> {
					if (transaction.restoreSeq == null || transaction.restoreSeq < 1) {
						throw new IOException("Timeline restore transaction is incomplete");
					}
					ClientStateJournal.open(storage).tree(HashUtils.normalizeSha1(transaction.restoreTreeSha1));
				}
				case REPAIR -> requireSamePinnedIdentity(transaction);
				default -> {
					if (!Objects.equals(
							transaction.overlayDigest, storage.overlayDigest(transaction.plan().modpackId()))) {
						throw new IOException("Client editable overlay changed after planning");
					}
				}
			}
			validateFiles(transaction, sources);
		} catch (RuntimeException e) {
			throw new IOException("Invalid update transaction", e);
		}
	}

	/** The gate of a transaction that is already journaled: its inputs may move now, but every file it still owes must be possible to write. */
	void validateOwed(UpdateTransaction transaction, ValidatedSources sources) throws IOException {
		confinements.clear();
		try {
			validateFiles(transaction, sources);
		} catch (RuntimeException e) {
			throw new IOException("Invalid update transaction", e);
		}
	}

	/** Whether a setting the plan read changed since; a preference saved while the update runs is not drift. */
	boolean configurationChanged(UpdateTransaction transaction) {
		return transaction.purpose != Purpose.TIMELINE_RESTORE && transaction.purpose != Purpose.REPAIR
				&& !PlanInputs.of(storage.clientConfig().current()).equals(transaction.planInputs);
	}

	/**
	 * A repair is only ever allowed to touch files of the generation it was planned against and under the selection the
	 * player had; a changed pointer or selection is a stale repair, never a repair that switches the pack.
	 */
	private void requireSamePinnedIdentity(UpdateTransaction transaction) throws IOException {
		if (transaction.plan().packTarget() == null) {
			throw new IOException("Repair transaction is missing its pinned generation");
		}
		ActivePointerView active = storage.activePointer();
		if (active == null || !transaction.plan().modpackId().equals(active.modpackId())
				|| !transaction.plan().packTarget().contentToken().equals(active.contentToken())) {
			throw new IOException("Repair target is no longer the active installed generation");
		}
		SelectedModpackTarget activeTarget;
		try {
			activeTarget = new ClientGenerationStore(storage).readActiveTarget(transaction.platform()).orElse(null);
		} catch (RuntimeException e) {
			throw new IOException("Active client target is unavailable", e);
		}
		if (activeTarget == null) throw new IOException("Active client target is unavailable");
		if (!activeTarget.packTarget().equals(transaction.plan().packTarget())) {
			throw new IOException("Repair generation changed after planning");
		}
		if (!activeTarget.selection().intent().equals(transaction.targetIntent())) {
			throw new IOException("Repair selection changed after planning");
		}
	}

	PackDocument targetDocument(UpdateTransaction transaction) throws IOException {
		try {
			return new ClientGenerationStore(storage).document(transaction);
		} catch (RuntimeException e) {
			throw new IOException("Pending transaction target generation is invalid", e);
		}
	}

	SelectedModpackTarget resolvedTarget(UpdateTransaction transaction, PackDocument record) throws IOException {
		try {
			SelectionIntent expected = transaction.expectedPriorIntent();
			return transaction.purpose != Purpose.MODPACK_UPDATE && expected == null
					? SelectedModpackTarget.prepareDefault(record, transaction.platform())
					: SelectedModpackTarget
							.prepare(record, expected, transaction.targetIntent(), transaction.platform());
		} catch (RuntimeException e) {
			throw new IOException("Client generation selection is invalid", e);
		}
	}

	/** Every row names one confined file of its own, and every row still owed has the bytes it needs. */
	private void validateFiles(UpdateTransaction transaction, ValidatedSources sources) throws IOException {
		Set<Path> physicalTargets = new HashSet<>();
		FileKey previous = null;
		for (FileEdit row : transaction.plan().files()) {
			if (row.root() == null) throw new IOException("Incomplete transaction operation");
			if (row.root() == Root.OVERLAY) throw new IOException("A plan carries an overlay row");
			FileKey key = new FileKey(row.root(), normalizeOperationPath(row.relativePath()));
			if (!physicalTargets.add(confine(key))) {
				throw new IOException("Projected entries alias the same physical target");
			}
			if (previous != null && FileKey.ORDER.compare(previous, key) >= 0) {
				throw new IOException("Projected final state is not uniquely ordered");
			}
			previous = key;
			if (row.after() != null) requireContent(row.after(), "projected");
			if (row.before() != null && !HashUtils.isSha1(row.before().sha1())) {
				throw new IOException("Invalid expected SHA-1");
			}
			if (!row.hasWork() || row.landed()) continue;
			if (row.after() != null) {
				if (!sources
						.matches(storage.objectFile(row.expectedHash()), row.expectedSize(), row.expectedHash())) {
					throw new IOException("Required CAS object is missing or corrupt: " + row.expectedHash());
				}
			} else if (row.root() != Root.PROJECTION && (!row.beforeKnown() || row.before() == null)) {
				// Every physical delete names its bytes, so a replay can tell already deleted from never there.
				throw new IOException("Delete operation has no baseline: " + row.root() + " " + row.relativePath());
			}
		}
	}

	private static void requireContent(Content content, String description) throws IOException {
		if (!HashUtils.isSha1(content.sha1())) throw new IOException("Invalid " + description + " SHA-1");
		if (content.size() < 0) throw new IOException("Invalid " + description + " file size");
	}

	private Path confine(FileKey file) throws IOException {
		Path resolved = confinements.computeIfAbsent(file.root(), storage::confinement)
				.resolve(file.relativePath(), "Transaction target");
		if (file.root() == Root.GAME_DIR && resolved.startsWith(storage.automodpackDirectory())) {
			throw new IOException("GAME_DIR operation uses a narrower root");
		}
		if (!resolved.startsWith(storage.gameDirectory())) {
			throw new IOException("Transaction target escaped the game directory");
		}
		return resolved;
	}

	static String normalizeOperationPath(String relativePath) throws IOException {
		if (relativePath == null || relativePath.startsWith("/") || relativePath.startsWith("\\")
				|| startsWithWindowsDrive(relativePath)) {
			throw new IOException("Operation path must be relative");
		}
		try {
			String normalized = LogicalPath.normalize(relativePath);
			if (!normalized.equals(relativePath.replace('\\', '/'))) {
				throw new IOException("Path is not normalized: " + relativePath);
			}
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
		return ((drive >= 'a' && drive <= 'z') || (drive >= 'A' && drive <= 'Z')) && colon == ':'
				&& (separator == '/' || separator == '\\');
	}
}
