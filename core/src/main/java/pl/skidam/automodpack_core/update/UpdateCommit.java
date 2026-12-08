package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ForceProfile;
import pl.skidam.automodpack_core.fs.ValidatedSources;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.fs.WindowsLockProbe;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.update.UpdateTransactionValidator.MutableInputDrift;
import pl.skidam.automodpack_core.utils.BoundedFanOut;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * The one durable client commit module: applies a reviewed plan or replays the persisted journal. Every apply persists its
 * transaction and ownership receipt before the first mutation and gets one rebuild per drift trigger. A held path stays
 * owed while the rest runs; the journal keeps exactly the owed operations, so a started publication proves every live
 * operation landed. From the first live write on nothing replans or rolls back: a drifted path is written over whatever it
 * holds, and the state-history snapshot taken at the start of the run keeps those bytes.
 *
 * <p>
 * This class also owns the physical writes, deletes, links and projection staging the journal authorizes. Each live
 * operation is baseline, destination, or drift: still the planned before-state, already this apply's after-state, or
 * neither. A sharing violation while observing or writing the live path is a lock, not drift. {@link UpdatePlan#files()}
 * names CAS retention and history; it is not an apply-time gate.
 */
public final class UpdateCommit {
	private static final Logger LOGGER = LogManager.getLogger(UpdateCommit.class);
	/** The operation name of a refusal caused by another pending transaction; such a refusal is returned to the caller and never rebuilt in place. */
	public static final String PENDING_TRANSACTION = "pending-transaction";
	// Receipt, 482 ATM10 jars (1.4 GB) through the deferred publish path: Windows 11 NTFS 1 worker 6.6-11.9 s, 2 workers 5.1-7.1 s,
	// 4 workers 6.7-8.1 s; Linux btrfs NVMe (reflinks) 1 worker 220-246 ms, 2 workers 158-165 ms, 4 workers 81-86 ms. Windows
	// copies real bytes and gets slower past two; the reflink gain past two is under 100 ms.
	private static final int MAX_LIVE_INSTALL_WORKERS = 2;
	private final ClientStorage storage;
	private final UpdateJournal journal;
	private final UpdateTransactionValidator validator;
	private final Probe probe;
	private final ForceProfile.Check forceProfile;
	private FileCache fileCache;
	private ValidatedSources validatedSources;
	/** The live state captured before the first write; null when resuming after LIVE_APPLIED. */
	private Map<FileEdit, InFlight> preChecked;
	private ExecutionProofs proofs;
	/** The loader-scanned paths this run changed, in order: a boot that does not relaunch after them names them. */
	private final List<String> scannedChanges = new ArrayList<>();
	/** The scanned change of a projection a directory-scanning loader took before preload. */
	static final String PROJECTION_SCANNED_CHANGE = "changed the modpack projection";
	public List<String> scannedChanges() {
		return List.copyOf(scannedChanges);
	}
	/** A transaction to apply now; {@code unpublishedTarget} is set only for an update whose target is not yet stored. */
	public record Built(UpdateTransaction transaction, SelectedModpackTarget unpublishedTarget) {
		public Built {
			Objects.requireNonNull(transaction, "transaction");
			if (unpublishedTarget != null && transaction.purpose != UpdateTransaction.Purpose.MODPACK_UPDATE) {
				throw new IllegalArgumentException("Only a modpack update transaction carries an unpublished target");
			}
		}

		public static Built of(UpdateTransaction transaction) {
			return new Built(transaction, null);
		}
	}
	@FunctionalInterface
	public interface TransactionSource {
		Built build() throws IOException;
	}
	public record Cause(UpdateTransaction transaction, Path blockedPath, String message) {}
	@FunctionalInterface
	public interface Replan {
		Built rebuild(Cause cause) throws IOException;
	}
	public record Fresh(TransactionSource source, String supersedes, Replan rebuild) {
		public Fresh(TransactionSource source, Replan rebuild) {
			this(source, null, rebuild);
		}
	}
	public record Recover(Replan rebuild) {}
	public record Idle() implements Outcome {
		public UpdateTransaction.Status status() {
			return UpdateTransaction.Status.SUCCESS;
		}
	}
	public record Applied(UpdateTransaction transaction, List<String> scannedChanges) implements Outcome {
		public UpdateTransaction.Status status() {
			return UpdateTransaction.Status.SUCCESS;
		}

		public boolean scannedFilesChanged() {
			return !scannedChanges.isEmpty();
		}
	}
	public record Deferred(
			UpdateTransaction transaction,
			String operation,
			Path blockedPath,
			String message,
			String held) implements Outcome, Blocked {
		public UpdateTransaction.Status status() {
			return UpdateTransaction.Status.DEFERRED_LOCKED;
		}
	}
	public record ReplanRequired(UpdateTransaction transaction, String operation, Path blockedPath, String message)
			implements Outcome, Blocked {
		public UpdateTransaction.Status status() {
			return UpdateTransaction.Status.REPLAN_REQUIRED;
		}

		@Override
		public String held() {
			return null;
		}
	}
	public sealed interface Blocked permits Deferred, ReplanRequired {
		UpdateTransaction transaction();

		String operation();

		Path blockedPath();

		String message();

		/** The lock probe's holder receipt, or null when this outcome captured none. */
		String held();
	}
	public sealed interface Outcome permits Applied, Deferred, ReplanRequired, Idle {
		UpdateTransaction.Status status();

		default boolean settled() {
			return this instanceof Applied || this instanceof Idle;
		}

		/** The applied outcome, or the exception a caller without an outcome switch reports. A fresh commit is never idle. */
		default Applied requireApplied() throws IOException {
			if (this instanceof Applied applied) return applied;
			if (this instanceof ReplanRequired replan) {
				throw new UpdateReplanRequiredException(replan.blockedPath(), replan.message());
			}
			if (this instanceof Deferred deferred) {
				throw new UpdateDeferredException(
						deferred.transaction().transactionId, deferred.blockedPath(), deferred.message());
			}
			throw new IllegalStateException("A fresh commit cannot be idle");
		}
	}
	enum Step {
		JOURNALED, LIVE_APPLIED, PROJECTION_STAGED, FINALIZED, COMMITTED
	}
	/** Test seam: a crash between durable steps, and a held file in front of every live write. */
	interface Probe {
		Probe NONE = new Probe() {
			@Override
			public boolean parallelSafe() {
				return true;
			}
		};
		default void reached(Step step) throws IOException {}

		default void beforeWrite(Path target) throws IOException {}

		default void afterRemoval(Path target) throws IOException {}

		/** A test seam before the live directory is renamed; a sharing violation here leaves the staged tree for the next boot. */
		default void beforeFlip(Path activeDirectory) throws IOException {}

		/** Whether these hooks are safe in the projection install pool; a hook that records an order keeps the sequential path. */
		default boolean parallelSafe() {
			return false;
		}
	}

	private enum InFlight {
		BASELINE, DESTINATION, DRIFT
	}
	/** One operation a sharing violation left owed; the journal keeps it for the next attempt. */
	record Lock(FileEdit operation, Path path, IOException cause) {}
	private record LiveInstallTask(FileEdit operation, Path target) {}
	private record LiveInstallOutcome(
			FileEdit operation,
			Path target,
			boolean touched,
			String scannedChange,
			Lock lock,
			IOException failure) {}

	/** Whether an update transaction journal exists; the one existence check every non-commit guard asks. */
	public static boolean transactionPending(ClientStorage storage) {
		return Files.exists(storage.transactionFile(), LinkOption.NOFOLLOW_LINKS);
	}

	/** Refuses an operation that must not run beside a pending update transaction. */
	public static void requireNoTransactionPending(ClientStorage storage, String refusal) throws IOException {
		if (transactionPending(storage)) throw new IOException(refusal);
	}

	public UpdateCommit(ClientStorage storage) {
		this(storage, Probe.NONE, ForceProfile.MEASURED);
	}

	public UpdateCommit(ClientStorage storage, ForceProfile.Check forceProfile) {
		this(storage, Probe.NONE, forceProfile);
	}

	UpdateCommit(ClientStorage storage, Probe probe) {
		this(storage, probe, ForceProfile.MEASURED);
	}

	UpdateCommit(ClientStorage storage, Probe probe, ForceProfile.Check forceProfile) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.journal = new UpdateJournal(storage);
		this.validator = new UpdateTransactionValidator(storage);
		this.probe = Objects.requireNonNull(probe, "probe");
		this.forceProfile = Objects.requireNonNull(forceProfile, "forceProfile");
	}

	public Outcome run(Fresh fresh) throws IOException {
		Outcome outcome = apply(fresh.source().build(), fresh.supersedes());
		if (!(outcome instanceof ReplanRequired replan) || fresh.rebuild() == null
				|| PENDING_TRANSACTION.equals(replan.operation())) {
			return outcome;
		}
		LOGGER.warn("The update apply needs a replan: {}; rebuilding the plan from mutable inputs", replan.message());
		// The first attempt's reason is the receipt for why a replan is happening at all; never let the retry swallow it.
		return rebuildOrRefuse(fresh.rebuild(), new Cause(replan.transaction(), replan.blockedPath(), replan.message()))
				.outcome();
	}

	public Outcome run(Recover recover) throws IOException {
		UpdateJournal.Cursor pending = journal.read();
		if (pending == null) return new Idle();
		return withFileCache(() -> recoverPending(pending, recover.rebuild()));
	}

	private Outcome recoverPending(UpdateJournal.Cursor pending, Replan rebuild) throws IOException {
		if (pending.started() || rebuild == null
				|| !validator.mutableInputDrift(pending.transaction(), pending, fileCache).any()) {
			return executeRecovered(pending);
		}
		LOGGER.warn("The pending update's inputs moved after planning; rebuilding the plan from mutable inputs");
		Rebuilt first = rebuildOrRefuse(
				rebuild, new Cause(pending.transaction(), null, "Pending update input changed after planning"));
		if (first.refused() || !(first.outcome() instanceof ReplanRequired replan)) return first.outcome();
		LOGGER.warn(
				"The rebuilt recovery needs a replan of its own: {}; rebuilding the plan from mutable inputs",
				replan.message());
		return rebuildOrRefuse(rebuild, new Cause(replan.transaction(), replan.blockedPath(), replan.message()))
				.outcome();
	}

	private record Rebuilt(Outcome outcome, boolean refused) {}

	private Rebuilt rebuildOrRefuse(Replan rebuild, Cause cause) throws IOException {
		try {
			return new Rebuilt(apply(rebuild.rebuild(cause), cause.transaction().transactionId), false);
		} catch (UpdateReplanRequiredException refused) {
			return new Rebuilt(
					new ReplanRequired(cause.transaction(), null, refused.changedPath(), refused.getMessage()), true);
		}
	}

	private Outcome apply(Built built, String supersedes) throws IOException {
		UpdateTransaction transaction = built.transaction();
		return ClientStorageMutation.run(storage, () -> withFileCache(() -> {
			ReplanRequired refused = replacePending(transaction, supersedes);
			if (refused != null) return refused;
			UpdateJournal.Cursor fresh = new UpdateJournal.Cursor(transaction, UpdateTransaction.Phase.PLANNED);
			MutableInputDrift drift = validator.mutableInputDrift(transaction, fresh, fileCache);
			validator.validate(transaction, drift, fileCache, validatedSources);
			if (drift.selection()) {
				throw new IOException(
						"Group selection changed after planning for modpack " + transaction.plan().modpackId());
			}
			journal.write(transaction);
			// Receipt before the first mutation: other processes sharing the store see this instance only through
			// its ownership receipt, so the journaled plan's objects must be pinned by name before apply runs.
			ClientObjectStore.publishOwnership(storage);
			probe.reached(Step.JOURNALED);
			return executeTransaction(new PhaseTrack(journal, fresh), built.unpublishedTarget(), drift);
		}));
	}

	private Outcome executeRecovered(UpdateJournal.Cursor pending) throws IOException {
		return ClientStorageMutation.run(storage, () -> {
			UpdateJournal.Cursor current = journal.read();
			if (current == null) return new Idle();
			UpdateTransaction transaction = current.transaction();
			MutableInputDrift drift = validator.mutableInputDrift(transaction, current, fileCache);
			if (!current.started() && drift.any()) {
				return new ReplanRequired(transaction, null, null, "Pending update input changed after planning");
			}
			validator.validate(transaction, drift, fileCache, validatedSources);
			return executeTransaction(new PhaseTrack(journal, current), null, drift);
		});
	}

	/** Under the mutation lock: finishes a committed journal's tail, then refuses unless the pending transaction is the one this plan supersedes. */
	private ReplanRequired replacePending(UpdateTransaction transaction, String supersedes) throws IOException {
		UpdateJournal.Cursor pending = journal.read();
		if (pending != null && pending.phase() == UpdateTransaction.Phase.COMMITTED) {
			// A crash can land after COMMITTED persisted but before this checkpoint. The whole tail still has to run:
			// a removal must forget its retained state and every path must refresh the ownership receipt before the
			// next plan publishes over it.
			finalizeCommittedTail(pending.transaction());
			pending = null;
		}
		if (pending != null && !pending.transaction().transactionId.equals(supersedes)) {
			return new ReplanRequired(
					transaction, PENDING_TRANSACTION, null, "Update transaction " + pending.transaction().transactionId
							+ " is still pending; finish it or restart the game before starting another");
		}
		PublicationSweep.sweepUnpinnedDirectories(storage);
		return null;
	}

	private Outcome executeTransaction(PhaseTrack track, SelectedModpackTarget knownTarget, MutableInputDrift drift)
			throws IOException {
		UpdateTransaction transaction = track.cursor.transaction();
		if (track.cursor.phase() == UpdateTransaction.Phase.COMMITTED) return finalizeCommitted(transaction);
		AtomicReference<FileEdit> current = new AtomicReference<>();
		preChecked = null;
		proofs = new ExecutionProofs(storage.playerRedirects());
		boolean preserveNewerSelection = track.cursor.started() && drift.selection();
		UpdatePlan reviewed = transaction.plan();
		List<Lock> locks;
		try {
			transaction.resultStatus = null;
			transaction.resultOperation = null;
			transaction.resultPath = null;
			transaction.resultMessage = null;
			SelectedModpackTarget resolved;
			if (transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE) {
				resolved = null;
			} else if (knownTarget != null) {
				resolved = knownTarget;
			} else {
				resolved = validator.resolvedTarget(transaction, validator.targetDocument(transaction));
			}
			locks = applyModpackTransaction(transaction, current, track, preserveNewerSelection, resolved, drift);
			if (locks.isEmpty()) {
				transaction.plan = reviewed;
				transaction.planDigest = UpdateTransaction.planDigest(reviewed);
				track.advance(UpdateTransaction.Phase.COMMITTED);
				probe.reached(Step.COMMITTED);
			}
		} catch (IOException e) {
			FileEdit currentOperation = current.get();
			Path blockedPath = resolveBlockedPath(currentOperation, transaction);
			if (e instanceof UpdateReplanRequiredException replan && blockedPath == null) {
				blockedPath = replan.changedPath();
			}
			if (blockedPath == null && e instanceof FileSystemException fileSystem && fileSystem.getFile() != null
					&& !fileSystem.getFile().isBlank()) {
				blockedPath = Path.of(fileSystem.getFile());
			}
			String operationName = currentOperation == null ? null : currentOperation.operation().name();
			if (e instanceof UpdateReplanRequiredException) {
				recordResult(
						transaction, track, UpdateTransaction.Status.REPLAN_REQUIRED, operationName, blockedPath,
						e.getMessage(), e);
				return new ReplanRequired(transaction, operationName, blockedPath, e.getMessage());
			}
			long required = currentOperation == null || currentOperation.operation() == OperationType.DELETE ? 0
					: Math.max(0, currentOperation.expectedSize());
			if (StorageConditions.isLockFailure(e, required)) {
				return defer(
						transaction, track,
						List.of(
								new Lock(
										currentOperation, blockedPath != null ? blockedPath : storage.activeDirectory(),
										e)));
			}
			IOException classified = StorageConditions.classified(e, required);
			if (classified != e) {
				// No wait fixes it, so it is a failure with the reason the player can act on, never a deferral that restarts.
				e = classified;
				LOGGER.error(e.getMessage());
			}
			recordResult(
					transaction, track, UpdateTransaction.Status.FAILED, operationName, blockedPath, e.getMessage(), e);
			throw new UpdateExecutionException(operationName, blockedPath, e);
		}
		if (!locks.isEmpty()) return defer(transaction, track, locks);
		// The tail retires the journal, so it sits outside the catch: a failure here would journal a FAILED receipt for a
		// transaction whose journal is already gone, and the next boot would replay a retired apply.
		return finalizeCommitted(transaction);
	}

	/**
	 * The live path an operation failed on, for the receipt only. A target that can no longer be resolved is reported as
	 * no path: a failure here must never replace the failure being reported.
	 */
	private Path resolveBlockedPath(FileEdit operation, UpdateTransaction transaction) {
		if (operation == null) return null;
		try {
			return FileTrees.resolveConfined(
					storage.root(operation.root(), overlayPackId(operation, transaction)),
					UpdateTransactionValidator.normalizeOperationPath(operation.relativePath()), "Operation target",
					UpdateTransactionValidator.rootTrust(operation.root()),
					operation.root() == Root.GAME_DIR ? storage.playerRedirects() : Set.of());
		} catch (IOException | RuntimeException unresolvable) {
			return null;
		}
	}

	private Deferred defer(UpdateTransaction transaction, PhaseTrack track, List<Lock> locks) throws IOException {
		Lock first = locks.get(0);
		String held = WindowsLockProbe.describeHeld(first.path());
		if (held != null) LOGGER.warn("The update is blocked by paths held open by other processes: {}", held);
		String message = (locks.size() == 1 ? "" : locks.size() + " paths are held open, first ")
				+ first.cause().getMessage() + (held == null ? "" : " (held: " + held + ")");
		String operationName = first.operation() == null ? null : first.operation().operation().name();
		recordResult(
				transaction, track, UpdateTransaction.Status.DEFERRED_LOCKED, operationName, first.path(), message,
				first.cause());
		return new Deferred(transaction, operationName, first.path(), message, held);
	}

	/**
	 * The one durable commit tail. A receipt publish is a full-state sweep, so it runs at commit start and here, never
	 * per file; a failed one only refuses the next collection.
	 */
	private Outcome finalizeCommitted(UpdateTransaction transaction) throws IOException {
		finalizeCommittedTail(transaction);
		return new Applied(transaction, scannedChanges());
	}

	/**
	 * The tail both a live commit and a fresh apply that finds an already committed journal run. A crash past COMMITTED
	 * may have skipped the removal cleanup and the ownership receipt refresh, so neither path may retire the journal
	 * before they run.
	 */
	private void finalizeCommittedTail(UpdateTransaction transaction) throws IOException {
		PublicationSweep.settleLegacyDirectories(storage);
		recordStateHistory(transaction);
		journal.retire();
		if (transaction.purpose == UpdateTransaction.Purpose.MODPACK_REMOVAL) {
			try {
				new PackLifecycle(storage).forgetModpack(transaction.plan().modpackId());
			} catch (IOException e) {
				LOGGER.warn(
						"Modpack removal committed, but retained client state cleanup was deferred and can be retried",
						e);
			}
		}
		try {
			ClientObjectStore.publishOwnership(storage);
		} catch (IOException e) {
			LOGGER.error(
					"Transaction {} committed, but the client object ownership receipt could not be published; content collection stays refused until one publishes",
					transaction.transactionId, e);
		}
	}

	/** The checkpoint lands before the journal retires; a replay of the tail records the same single entry. */
	private void recordStateHistory(UpdateTransaction transaction) throws IOException {
		StateHistory.snapshotApplied(
				storage, transaction.plan(), snapshotKind(transaction), transaction.plan().modpackId(),
				transaction.transactionId);
	}

	private ClientStateJournal.Kind snapshotKind(UpdateTransaction transaction) throws IOException {
		ClientStateJournal.Kind declared = ClientStateJournal.Kind.parseDeclared(transaction.stateKind);
		if (declared != null) return declared;
		if (transaction.purpose != UpdateTransaction.Purpose.MODPACK_UPDATE) {
			return switch (transaction.purpose) {
				case MODPACK_DEACTIVATION -> ClientStateJournal.Kind.DEACTIVATION;
				case MODPACK_REMOVAL -> ClientStateJournal.Kind.REMOVAL;
				case TIMELINE_RESTORE -> ClientStateJournal.Kind.RESTORE;
				case REPAIR -> ClientStateJournal.Kind.REPAIR;
				case MODPACK_UPDATE -> throw new IllegalStateException();
			};
		}
		String modpackId = transaction.plan().modpackId();
		boolean seen = ClientStateJournal.open(storage)
				.entries()
				.stream()
				.anyMatch(
						entry -> entry.modpackId().equals(modpackId) && (entry.kind() == ClientStateJournal.Kind.INSTALL
								|| entry.kind() == ClientStateJournal.Kind.UPDATE));
		return seen ? ClientStateJournal.Kind.UPDATE : ClientStateJournal.Kind.INSTALL;
	}

	private List<Lock> applyModpackTransaction(
			UpdateTransaction transaction,
			AtomicReference<FileEdit> current,
			PhaseTrack track,
			boolean preserveNewerSelection,
			SelectedModpackTarget resolved,
			MutableInputDrift drift) throws IOException {
		if (!track.cursor.started()) {
			if (drift.configuration()) {
				throw new UpdateReplanRequiredException(null, "Client configuration changed after planning the update");
			}
			requireLauncherWritable(transaction, resolved);
			capturePinnedBytes(transaction);
		}
		boolean published = track.cursor.published();
		StateHistory.snapshotIfDirty(
				storage, StateHistory.planPaths(transaction.plan()), ClientStateJournal.Kind.LIVE,
				transaction.plan().modpackId(), transaction.transactionId, transaction.plan());
		if (!track.cursor.started()) track.advance(UpdateTransaction.Phase.PREPARING);
		List<Lock> owed = List.of();
		if (!published) {
			WorkStatus.phase(WorkStatus.Phase.APPLYING);
			owed = applyOperations(transaction, current);
			current.set(null);
		}
		if (!published) {
			probe.reached(Step.LIVE_APPLIED);
			if (!owed.isEmpty()) {
				recordOwedOperations(transaction, owed);
				return owed;
			}
		}
		applyOverlayTombstones(transaction, resolved);
		if (transaction.purpose == UpdateTransaction.Purpose.REPAIR) {
			if (!published) {
				track.advance(UpdateTransaction.Phase.LIVE_APPLIED);
				PublicationSweep.settleLegacyDirectories(storage);
				WorkStatus.phase(WorkStatus.Phase.FINISHING);
			}
			// A targeted repair is idempotent too: a crash after LIVE_APPLIED may have relinked only some paths.
			List<Lock> held = applyRepairProjection(transaction, current);
			if (!held.isEmpty()) {
				recordOwedOperations(transaction, held);
				return held;
			}
			recordOwedOperations(transaction, List.of());
			FileTrees.forceDirectory(storage.clientDirectory());
			probe.reached(Step.FINALIZED);
			return List.of();
		}
		recordOwedOperations(transaction, owed);
		if (!published) track.advance(UpdateTransaction.Phase.LIVE_APPLIED);
		// LIVE_APPLIED is durable only after every live operation landed and before the projection is staged, so a
		// replay never writes a landed file again (an editable one is the player's).
		// A journal of an older version proved its publication only by these directories; LIVE_APPLIED is durable now.
		PublicationSweep.settleLegacyDirectories(storage);
		WorkStatus.phase(WorkStatus.Phase.FINISHING);
		stageProjection(transaction);
		finalizeModpackState(transaction, preserveNewerSelection, resolved);
		probe.reached(Step.FINALIZED);
		return List.of();
	}

	/** Keeps exactly the owed rows as work in the durable plan, so a replay resumes what a held path left behind. */
	private static void recordOwedOperations(UpdateTransaction transaction, List<Lock> owed) {
		List<FileEdit> remaining = owed.stream()
				.map(Lock::operation)
				.filter(Objects::nonNull)
				.collect(Collectors.toCollection(ArrayList::new));
		transaction.plan = transaction.plan().withOperations(remaining);
		transaction.planDigest = UpdateTransaction.planDigest(transaction.plan());
	}

	private void finalizeModpackState(
			UpdateTransaction transaction,
			boolean preserveNewerSelection,
			SelectedModpackTarget resolved) throws IOException {
		storage.clearPendingInstall();
		if (transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE) {
			applyLauncherSwitch(transaction, null);
			InstanceTree target = ClientStateJournal.open(storage)
					.tree(HashUtils.normalizeSha1(transaction.restoreTreeSha1));
			ProjectionOwnership ownership = new ProjectionOwnership(storage);
			if (ownership.reconcileActiveClaim(target)) ownership.reconcile();
			return;
		}
		completeModpackState(transaction, preserveNewerSelection, resolved);
	}

	private void recordResult(
			UpdateTransaction transaction,
			PhaseTrack track,
			UpdateTransaction.Status status,
			String operationName,
			Path blockedPath,
			String message,
			IOException cause) throws IOException {
		transaction.resultStatus = status;
		transaction.resultOperation = operationName;
		transaction.resultPath = blockedPath == null ? null : blockedPath.toString();
		transaction.resultMessage = message;
		try {
			journal.writeResult(transaction, track.cursor.phase());
		} catch (IOException journalFailure) {
			cause.addSuppressed(journalFailure);
			return;
		}
	}

	/** One execution's phase; every advance goes through the journal, so this copy is the record just written. */
	private static final class PhaseTrack {
		private final UpdateJournal journal;
		private UpdateJournal.Cursor cursor;
		private PhaseTrack(UpdateJournal journal, UpdateJournal.Cursor cursor) {
			this.journal = journal;
			this.cursor = cursor;
		}

		private void advance(UpdateTransaction.Phase phase) throws IOException {
			journal.advance(cursor.transaction(), phase);
			cursor = new UpdateJournal.Cursor(cursor.transaction(), phase);
		}
	}

	// ---------------------------------------------------------------------------------------------------------------------
	// Physical apply: the mutations the journal above authorizes.
	// ---------------------------------------------------------------------------------------------------------------------

	/** Records every operation's live state and pins the baseline bytes an overwrite may replace; a drifted path refuses before the first write. */
	private void capturePinnedBytes(UpdateTransaction transaction) throws IOException {
		Map<FileEdit, InFlight> states = new IdentityHashMap<>();
		for (FileEdit operation : transaction.plan().operations()) {
			Path live = operation.root() == Root.OVERLAY ? overlayPath(operation, transaction)
					: resolve(operation, transaction);
			InFlight state = operation.root() == Root.OVERLAY ? overlayInFlight(operation, transaction)
					: inFlight(live, operation);
			if (state == InFlight.DRIFT) {
				throw new UpdateReplanRequiredException(
						live,
						(operation.root() == Root.OVERLAY ? "Client overlay" : "Game-directory")
								+ (operation.expectedExistingHash() == null ? " target appeared after planning: "
										: " target changed after planning: ")
								+ live);
			}
			states.put(operation, state);
			if (state == InFlight.DESTINATION || operation.expectedExistingHash() == null
					|| operation.root() == Root.OVERLAY) {
				continue;
			}
			// An overlay ref already names a CAS object; there is no second copy to pin.
			Path object = storage.objectFile(operation.expectedExistingHash().toLowerCase(Locale.ROOT));
			long size = Files.size(live);
			if (!FileIntegrity.matchesNamed(object, size, operation.expectedExistingHash(), fileCache)) {
				VerifiedFileTransfer.publish(
						VerifiedFileTransfer.Request.of(
								live, object, size, operation.expectedExistingHash(), VerifiedFileTransfer.How.COPY,
								VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
								.cache(fileCache));
			}
		}
		preChecked = states;
	}

	private InFlight inFlight(Path live, FileEdit operation) throws IOException {
		FileCache.StatSnapshot snapshot;
		try {
			snapshot = FileCache.statSnapshot(live);
		} catch (NoSuchFileException e) {
			snapshot = null;
		}
		boolean atDestination = operation.operation() == OperationType.DELETE ? snapshot == null
				: snapshot != null && FileIntegrity
						.observeNamed(live, operation.expectedSize(), operation.expectedHash(), fileCache);
		// The destination wins a tie: an operation whose target already holds its after-state is complete, whatever its
		// baseline was. Its before-bytes are either pinned by the attempt that moved them or are the destination object.
		if (atDestination) return InFlight.DESTINATION;
		if (operation.expectedExistingHash() == null) return snapshot == null ? InFlight.BASELINE : InFlight.DRIFT;
		return snapshot != null && snapshot.isTrackedRegularFile()
				&& FileIntegrity.observe(live, snapshot.size(), operation.expectedExistingHash(), fileCache)
						? InFlight.BASELINE
						: InFlight.DRIFT;
	}

	/** Lands every owed live operation; installs before deletes, a drifted path is written over, and a held path stays owed. */
	private List<Lock> applyOperations(UpdateTransaction transaction, AtomicReference<FileEdit> current)
			throws IOException {
		List<Lock> locks = new ArrayList<>();
		Set<Path> touchedDirectories = new LinkedHashSet<>();
		Map<Path, String> installedCache = new LinkedHashMap<>();
		// One state.json mutation for the whole overlay batch: ref rows are tiny, and a per-file write paid one fsync each.
		Map<String, Map<String, ClientStorageJsons.ClientFileRefFields>> overlayWrites = new TreeMap<>();
		Map<String, Set<String>> overlayRemoves = new TreeMap<>();
		List<FileEdit> overlayOperations = new ArrayList<>();
		List<FileEdit> operations = transaction.plan().operations();
		try {
			int index = 0;
			if (parallelLiveInstalls()) {
				List<LiveInstallTask> batch = new ArrayList<>();
				Set<Path> batchTargets = new LinkedHashSet<>();
				while (index < operations.size()) {
					FileEdit op = operations.get(index);
					if (op.operation() != OperationType.INSTALL_OBJECT || op.root() == Root.OVERLAY) break;
					Path target = resolve(op, transaction);
					if (!batchTargets.add(target)) break;
					InFlight prior = preChecked == null ? null : preChecked.get(op);
					if (prior != InFlight.DESTINATION
							&& (prior != null || inFlight(target, op) != InFlight.DESTINATION)) {
						batch.add(new LiveInstallTask(op, target));
					}
					index++;
				}
				int done = index - batch.size();
				if (batch.size() >= 4) {
					applyLiveInstallsParallel(
							batch, current, locks, touchedDirectories, installedCache, done, operations.size());
				} else {
					for (LiveInstallTask task : batch) {
						WorkStatus.progress(++done, operations.size());
						current.set(task.operation());
						IOException failure = mergeInstall(
								installLive(task.operation(), task.target()), locks, touchedDirectories,
								installedCache);
						if (failure != null) throw failure;
					}
				}
			}
			for (; index < operations.size(); index++) {
				FileEdit operation = operations.get(index);
				WorkStatus.progress(index + 1, operations.size());
				current.set(operation);
				if (operation.root() == Root.OVERLAY) {
					try {
						collectOverlayOperation(
								operation, transaction, overlayWrites, overlayRemoves, overlayOperations);
					} catch (IOException e) {
						throw StorageConditions.classified(e, 0);
					}
					continue;
				}
				Path target = resolve(operation, transaction);
				try {
					InFlight prior = preChecked == null ? null : preChecked.get(operation);
					if (prior == InFlight.DESTINATION
							|| (prior == null && inFlight(target, operation) == InFlight.DESTINATION)) {
						continue;
					}
					if (operation.operation() == OperationType.DELETE) {
						probe.beforeWrite(target);
						Files.delete(target);
						if (target.getParent() != null) touchedDirectories.add(target.getParent());
						FileTrees.pruneEmptyAncestors(
								target, storage.root(operation.root(), overlayPackId(operation, transaction)));
						proofs.removed(operation.root(), overlayPackId(operation, transaction), target);
						probe.afterRemoval(target);
						String path = UpdateTransactionValidator.normalizeOperationPath(operation.relativePath());
						if (operation.root() == Root.GAME_DIR && ModpackPathPolicy.isModPath(path)) {
							scannedChanges.add("deleted " + path);
						}
					} else {
						IOException failure = mergeInstall(
								installLive(operation, target), locks, touchedDirectories, installedCache);
						if (failure != null) throw failure;
					}
				} catch (IOException e) {
					long required = operation.operation() == OperationType.DELETE ? 0
							: Math.max(0, operation.expectedSize());
					if (!StorageConditions.isLockFailure(e, required)) throw StorageConditions.classified(e, required);
					locks.add(new Lock(operation, target, e));
				}
			}
			applyOverlayBatch(transaction, overlayWrites, overlayRemoves, overlayOperations, locks, current);
		} finally {
			flushFileCache(installedCache);
			for (Path directory : touchedDirectories) {
				if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) FileTrees.forceDirectory(directory);
			}
		}
		return locks;
	}

	/** Records one overlay row's whole intended change; the batch write happens once after every live operation landed. */
	private void collectOverlayOperation(
			FileEdit operation,
			UpdateTransaction transaction,
			Map<String, Map<String, ClientStorageJsons.ClientFileRefFields>> writes,
			Map<String, Set<String>> removes,
			List<FileEdit> collected) throws IOException {
		String pack = overlayPackId(operation, transaction);
		String path = UpdateTransactionValidator.normalizeOperationPath(operation.relativePath());
		Path virtual = overlayPath(operation, transaction);
		if (overlayInFlight(operation, transaction) == InFlight.DESTINATION) return;
		probe.beforeWrite(virtual);
		if (operation.operation() == OperationType.DELETE) {
			removes.computeIfAbsent(pack, ignored -> new TreeSet<>()).add(path);
		} else {
			Path object = storage.objectFile(operation.expectedHash());
			if (!FileIntegrity.matchesNamed(object, operation.expectedSize(), operation.expectedHash(), fileCache)) {
				throw new IOException("Required CAS object is missing or corrupt: " + operation.expectedHash());
			}
			ClientStorageJsons.ClientFileRefFields ref = new ClientStorageJsons.ClientFileRefFields();
			ref.sha1 = operation.expectedHash();
			ref.size = operation.expectedSize();
			writes.computeIfAbsent(pack, ignored -> new TreeMap<>()).put(path, ref);
		}
		collected.add(operation);
	}

	/** Applies the overlay refs of the whole plan in one state write per pack; a held state file leaves every row owed. */
	private void applyOverlayBatch(
			UpdateTransaction transaction,
			Map<String, Map<String, ClientStorageJsons.ClientFileRefFields>> writes,
			Map<String, Set<String>> removes,
			List<FileEdit> operations,
			List<Lock> locks,
			AtomicReference<FileEdit> current) throws IOException {
		if (operations.isEmpty()) return;
		current.set(operations.get(0));
		try {
			Set<String> packs = new TreeSet<>(writes.keySet());
			packs.addAll(removes.keySet());
			for (String pack : packs) {
				storage.applyOverlayChanges(
						pack, writes.getOrDefault(pack, Map.of()), removes.getOrDefault(pack, Set.of()));
			}
		} catch (IOException e) {
			IOException classified = StorageConditions.classified(e, 0);
			if (!StorageConditions.isLockFailure(classified, 0)) throw classified;
			for (FileEdit operation : operations) {
				locks.add(new Lock(operation, overlayPath(operation, transaction), classified));
			}
			return;
		}
		for (FileEdit operation : operations) {
			if (operation.operation() == OperationType.DELETE) probe.afterRemoval(overlayPath(operation, transaction));
		}
	}

	/** Repair relinks only the projection paths the findings named, instead of converging onto a whole generation. */
	private List<Lock> applyRepairProjection(UpdateTransaction transaction, AtomicReference<FileEdit> current)
			throws IOException {
		List<Lock> locks = new ArrayList<>();
		// The same projection root the offline analysis inspected: a pending staged flip is the tree being repaired.
		Path projectionRoot = StagedProjection.pendingComplete(storage) != null ? storage.activeNextDirectory()
				: storage.activeDirectory();
		for (FileEdit operation : transaction.plan().files()) {
			if (operation.root() != Root.PROJECTION || !operation.hasWork() || operation.landed()) continue;
			current.set(operation);
			Path target = proofs.under(Root.PROJECTION, projectionRoot)
					.resolve(
							UpdateTransactionValidator.normalizeOperationPath(operation.relativePath()),
							"Operation target");
			try {
				if (inFlight(target, operation) == InFlight.DESTINATION) continue;
				Path object = storage.objectFile(operation.expectedHash());
				if (!FileIntegrity
						.matchesNamed(object, operation.expectedSize(), operation.expectedHash(), fileCache)) {
					throw new IOException("Required CAS object is missing or corrupt: " + operation.expectedHash());
				}
				probe.beforeWrite(target);
				boolean written = VerifiedFileTransfer
						.publish(
								VerifiedFileTransfer.Request
										.of(
												object, target, operation.expectedSize(), operation.expectedHash(),
												VerifiedFileTransfer.How.LINK, VerifiedFileTransfer.Collision.REPLACE,
												VerifiedFileTransfer.Protection.IMMUTABLE)
										.cache(fileCache)
										.sources(validatedSources)
										.objectPath(storage::objectFile))
						.changed();
				if (written) {
					Path parent = target.getParent();
					if (parent != null) FileTrees.forceDirectory(parent);
					String path = UpdateTransactionValidator.normalizeOperationPath(operation.relativePath());
					fileCache.overwriteCache(target, operation.expectedHash());
					if (ModpackPathPolicy.isModPath(path)) scannedChanges.add("wrote " + path);
				}
			} catch (IOException e) {
				long required = Math.max(0, operation.expectedSize());
				if (!StorageConditions.isLockFailure(e, required)) throw StorageConditions.classified(e, required);
				locks.add(new Lock(operation, target, e));
			}
		}
		return locks;
	}

	/** Refuses a planned version switch whose launcher metadata cannot be written before the first live mutation. */
	private void requireLauncherWritable(UpdateTransaction transaction, SelectedModpackTarget resolved)
			throws IOException {
		LauncherVersionSwapper.Switch launcherSwitch = transaction.plan()
				.launcherSwitch(resolved == null ? null : resolved.flatTarget());
		if (launcherSwitch == null) return;
		try {
			LauncherVersionSwapper.requireWritable(launcherSwitch, storage.gameDirectory());
		} catch (IOException e) {
			throw new UpdateReplanRequiredException(
					null, "Launcher metadata for the planned version switch is unusable: " + e.getMessage(), e);
		}
	}

	private void applyLauncherSwitch(UpdateTransaction transaction, SelectedModpackTarget resolved) throws IOException {
		LauncherVersionSwapper.Switch launcherSwitch = transaction.plan()
				.launcherSwitch(resolved == null ? null : resolved.flatTarget());
		if (launcherSwitch != null && LauncherVersionSwapper.apply(launcherSwitch, storage.gameDirectory())) {
			scannedChanges.add("wrote launcher metadata");
		}
	}

	/** Finishes the state writes the commit's FINALIZED phase authorizes: client config rebase, launcher switch, active pointer. */
	private void completeModpackState(
			UpdateTransaction transaction,
			boolean preserveNewerSelection,
			SelectedModpackTarget resolved) throws IOException {
		if (transaction.plan().plannedClientConfig() != null && !preserveNewerSelection) {
			try {
				ClientConfigJsons.ClientConfigFieldsV3 stored = TomlConfigs
						.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
						.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
				TomlConfigs.save(
						storage.clientConfigFile(),
						stored.rebase(transaction.expectedClientConfig, transaction.plan().plannedClientConfig()),
						ClientConfigJsons.ClientConfigFieldsV3.class);
			} catch (IOException e) {
				throw new ConfigTools.ConfigException("Failed to save client configuration", e);
			}
		}
		applyLauncherSwitch(transaction, resolved);
		if (transaction.purpose == UpdateTransaction.Purpose.MODPACK_UPDATE) {
			storage.writeActiveState(
					ActivePointer.committed(
							resolved.document(), resolved.selection().intent(), transaction.plan().generatedCopies()));
		} else {
			storage.clearActiveState();
		}
	}

	private boolean parallelLiveInstalls() {
		if (!probe.parallelSafe() || Runtime.getRuntime().availableProcessors() < 2) return false;
		try {
			return forceProfile.isNotRotational(storage.gameDirectory());
		} catch (RuntimeException e) {
			return false;
		}
	}

	private LiveInstallOutcome installLive(FileEdit operation, Path target) {
		try {
			probe.beforeWrite(target);
			boolean written = VerifiedFileTransfer
					.publish(
							VerifiedFileTransfer.Request
									.of(
											storage.objectFile(operation.expectedHash()), target,
											operation.expectedSize(), operation.expectedHash(),
											VerifiedFileTransfer.How.COPY, VerifiedFileTransfer.Collision.REPLACE,
											VerifiedFileTransfer.Protection.MUTABLE)
									.cache(fileCache)
									.sources(validatedSources)
									.deferred())
					.changed();
			String path = UpdateTransactionValidator.normalizeOperationPath(operation.relativePath());
			String scannedChange = operation.root() == Root.GAME_DIR && ModpackPathPolicy.isModPath(path)
					? "wrote " + path
					: null;
			return new LiveInstallOutcome(operation, target, written, scannedChange, null, null);
		} catch (IOException e) {
			long required = Math.max(0, operation.expectedSize());
			if (!StorageConditions.isLockFailure(e, required)) {
				return new LiveInstallOutcome(
						operation, target, false, null, null, StorageConditions.classified(e, required));
			}
			return new LiveInstallOutcome(operation, target, false, null, new Lock(operation, target, e), null);
		}
	}

	private IOException mergeInstall(
			LiveInstallOutcome outcome,
			List<Lock> locks,
			Set<Path> touchedDirectories,
			Map<Path, String> installedCache) {
		if (outcome.failure() != null) return outcome.failure();
		if (outcome.lock() != null) {
			locks.add(outcome.lock());
			return null;
		}
		if (outcome.touched() && outcome.target().getParent() != null) {
			touchedDirectories.add(outcome.target().getParent());
		}
		installedCache.put(outcome.target(), outcome.operation().expectedHash());
		if (outcome.scannedChange() != null) scannedChanges.add(outcome.scannedChange());
		return null;
	}

	private void applyLiveInstallsParallel(
			List<LiveInstallTask> batch,
			AtomicReference<FileEdit> current,
			List<Lock> locks,
			Set<Path> touchedDirectories,
			Map<Path, String> installedCache,
			int doneBefore,
			int total) throws IOException {
		AtomicBoolean abort = new AtomicBoolean();
		AtomicInteger done = new AtomicInteger(doneBefore);
		List<LiveInstallOutcome> outcomes = BoundedFanOut.map(
				"AutoModpackLiveInstall",
				Math.min(MAX_LIVE_INSTALL_WORKERS, Runtime.getRuntime().availableProcessors()), batch, task -> {
					if (abort.get()) return null;
					LiveInstallOutcome outcome = installLive(task.operation(), task.target());
					if (outcome.lock() == null && outcome.failure() == null) {
						WorkStatus.progress(done.incrementAndGet(), total);
					}
					if (outcome.failure() != null) abort.set(true);
					return outcome;
				});
		LiveInstallOutcome firstFailure = null;
		for (LiveInstallOutcome outcome : outcomes) {
			if (outcome == null) continue;
			IOException failure = mergeInstall(outcome, locks, touchedDirectories, installedCache);
			if (failure != null && firstFailure == null) firstFailure = outcome;
		}
		if (firstFailure != null) {
			current.set(firstFailure.operation());
			throw firstFailure.failure();
		}
	}

	/** Records every installed hash in one batch, falling back to per-file writes so one failure does not lose the rest. */
	private void flushFileCache(Map<Path, String> installedCache) {
		if (installedCache.isEmpty() || fileCache == null) return;
		try {
			fileCache.overwriteCacheBatch(installedCache);
		} catch (IOException batchFailure) {
			int failures = 0;
			for (Map.Entry<Path, String> entry : installedCache.entrySet()) {
				try {
					fileCache.overwriteCache(entry.getKey(), entry.getValue());
				} catch (IOException failure) {
					failures++;
				}
			}
			if (failures > 0) {
				LOGGER.warn(
						"Could not record {} installed file hashes in the file cache; they will be rehashed", failures,
						batchFailure);
			}
		}
	}

	/**
	 * Builds the plan's whole final projection in {@code active.next/} from CAS and swaps it in, so a stacked plan or a
	 * replay from any crash point ends in the same tree and the live directory is never half-written. A live tree a
	 * process still holds leaves the complete stage for the next boot's gate.
	 */
	private void stageProjection(UpdateTransaction transaction) throws IOException {
		List<StagedProjection.Row> target = projectionRows(transaction.plan());
		boolean changed = transaction.plan()
				.files()
				.stream()
				.anyMatch(file -> file.root() == Root.PROJECTION && file.hasWork());
		if (!changed && StagedProjection.matchesActive(storage, target, fileCache)) return;
		StagedProjection.StageResult result = new StagedProjection(storage, fileCache, validatedSources)
				.stage(target, new StagedProjection.Hooks() {
					@Override
					public void beforeWrite(Path target) throws IOException {
						probe.beforeWrite(target);
					}

					@Override
					public void staged(Path nextDirectory) throws IOException {
						probe.reached(Step.PROJECTION_STAGED);
					}

					@Override
					public void beforeFlip(Path activeDirectory) throws IOException {
						probe.beforeFlip(activeDirectory);
					}
				});
		if (!result.flipped()) {
			// The complete stage still holds this apply's tree: a boot that recovers it changes the loader-visible
			// projection even though the live swap is deferred.
			recordProjectionScannedChange(changed);
			return;
		}
		if (target.isEmpty()) StagedProjection.deleteEmptyActive(storage);
		recordProjectionScannedChange(changed);
	}

	private void recordProjectionScannedChange(boolean changed) {
		if (changed && ProjectionAvailability.scanned(storage.gameDirectory())
				&& !scannedChanges.contains(PROJECTION_SCANNED_CHANGE)) {
			scannedChanges.add(PROJECTION_SCANNED_CHANGE);
		}
	}

	/** The projection root's whole final state: every planned destination, sorted into one canonical tree. */
	private static List<StagedProjection.Row> projectionRows(UpdatePlan plan) throws IOException {
		List<StagedProjection.Row> rows = new ArrayList<>();
		for (FileEdit file : plan.files()) {
			if (file.root() == Root.PROJECTION && file.after() != null) {
				rows.add(
						new StagedProjection.Row(
								UpdateTransactionValidator.normalizeOperationPath(file.relativePath()),
								file.after().sha1(), file.after().size()));
			}
		}
		return rows;
	}

	private void applyOverlayTombstones(UpdateTransaction transaction, SelectedModpackTarget resolved)
			throws IOException {
		if (transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE) {
			InstanceTree target = ClientStateJournal.open(storage)
					.tree(HashUtils.normalizeSha1(transaction.restoreTreeSha1));
			Map<String, Set<String>> wanted = new TreeMap<>();
			for (InstanceTree.Tombstone tombstone : target.identity().tombstones()) {
				wanted.put(tombstone.modpackId(), new TreeSet<>(tombstone.deletedPaths()));
			}
			Set<String> packs = new TreeSet<>(new ClientGenerationStore(storage).installedPackIds());
			packs.addAll(wanted.keySet());
			for (String packId : packs) storage.writeOverlayState(packId, wanted.getOrDefault(packId, Set.of()));
			return;
		}
		if (transaction.purpose == UpdateTransaction.Purpose.REPAIR) {
			String modpackId = transaction.plan().modpackId();
			TreeSet<String> cleared = new TreeSet<>();
			for (FileEdit file : transaction.plan().files()) {
				if (file.root() != Root.GAME_DIR || file.after() == null
						|| file.preservation() != UpdatePlan.PreservationProof.PLAYER_CONSENT) {
					continue;
				}
				cleared.add(UpdateTransactionValidator.normalizeOperationPath(file.relativePath()));
			}
			if (cleared.isEmpty()) return;
			TreeSet<String> tombstones = new TreeSet<>(storage.readOverlayState(modpackId).deletedPaths);
			tombstones.removeAll(cleared);
			storage.writeOverlayState(modpackId, tombstones);
			return;
		}
		if (transaction.purpose != UpdateTransaction.Purpose.MODPACK_UPDATE) return;
		String modpackId = transaction.plan().modpackId();
		ModpackJsons.ModpackContentFields target = resolved.flatTarget();
		storage.writeOverlayState(
				modpackId, UpdatePlanner.retainedTombstones(storage.readOverlayState(modpackId).deletedPaths, target));
	}

	static String overlayPackId(FileEdit operation, UpdateTransaction transaction) {
		if (operation.root() != Root.OVERLAY) return transaction.plan().modpackId();
		return !operation.overlayPackId().isEmpty() ? operation.overlayPackId() : transaction.plan().modpackId();
	}

	private InFlight overlayInFlight(FileEdit operation, UpdateTransaction transaction) throws IOException {
		var ref = storage.readOverlayFiles(overlayPackId(operation, transaction))
				.get(UpdateTransactionValidator.normalizeOperationPath(operation.relativePath()));
		if (operation.operation() == OperationType.DELETE) {
			return ref == null ? InFlight.DESTINATION : InFlight.BASELINE;
		}
		if (ref != null && operation.expectedHash().equalsIgnoreCase(ref.sha1)
				&& operation.expectedSize() == ref.size) {
			return InFlight.DESTINATION;
		}
		if (operation.expectedExistingHash() == null) return ref == null ? InFlight.BASELINE : InFlight.DRIFT;
		return ref != null && operation.expectedExistingHash().equalsIgnoreCase(ref.sha1) ? InFlight.BASELINE
				: InFlight.DRIFT;
	}

	private Path overlayPath(FileEdit operation, UpdateTransaction transaction) {
		return storage.rootedPath(Root.OVERLAY, overlayPackId(operation, transaction), operation.relativePath());
	}

	private Path resolve(FileEdit operation, UpdateTransaction transaction) throws IOException {
		Path rootPath = storage.root(operation.root(), overlayPackId(operation, transaction));
		return proofs.under(operation.root(), rootPath)
				.resolve(
						UpdateTransactionValidator.normalizeOperationPath(operation.relativePath()),
						"Operation target");
	}

	private final class ExecutionProofs {
		private final Map<Path, FileTrees.Confinement> byRoot = new HashMap<>();
		private final Set<Path> playerRedirects;
		private ExecutionProofs(Set<Path> playerRedirects) {
			this.playerRedirects = Set.copyOf(playerRedirects);
		}

		private FileTrees.Confinement under(Root root, Path rootPath) {
			return byRoot.computeIfAbsent(
					rootPath.toAbsolutePath().normalize(),
					normalized -> FileTrees.Confinement.under(
							normalized, UpdateTransactionValidator.rootTrust(root),
							root == Root.GAME_DIR ? playerRedirects : Set.of()));
		}

		private void removed(Root root, String packId, Path target) {
			FileTrees.Confinement confinement = byRoot.get(storage.root(root, packId).toAbsolutePath().normalize());
			if (confinement != null) confinement.invalidate(target);
		}
	}

	private <T> T withFileCache(ClientStorageMutation.Operation<T> work) throws IOException {
		if (fileCache != null) return work.run();
		fileCache = storage.identity().files;
		validatedSources = new ValidatedSources(fileCache);
		try {
			return work.run();
		} finally {
			fileCache = null;
			validatedSources = null;
			proofs = null;
			preChecked = null;
		}
	}
}
