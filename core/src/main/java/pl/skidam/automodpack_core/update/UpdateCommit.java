package pl.skidam.automodpack_core.update;

import static pl.skidam.automodpack_core.storage.StoragePaths.CLIENT_TRANSACTION_FILE;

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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ForceProfile;
import pl.skidam.automodpack_core.fs.ValidatedSources;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.fs.WindowsLockProbe;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.loader.LiveReloader;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.update.UpdateTransactionValidator.MutableInputDrift;
import pl.skidam.automodpack_core.utils.BoundedFanOut;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * The one durable client commit module: applies a reviewed plan or finishes the persisted journal. A change is journaled,
 * then counts as done: the active pack, group choices, merged settings and timeline move at once. Landing its files comes
 * after, and a path another process holds stays owed while the rest runs. The next change never has to wait for those:
 * {@link OwedFiles} shows it the instance as if they were written, and its journal takes them over. Before the journal
 * exists nothing is written and any failure leaves the pending journal as it was; from then on nothing replans or rolls
 * back.
 *
 * <p>
 * This class also owns the physical writes, deletes, links and projection convergence the journal authorizes. Each live
 * operation is baseline, destination, or drift: still the planned before-state, already this apply's after-state, or
 * neither. Drift refuses a plan that is not journaled yet; a journaled file is written over whatever it drifted to, and the
 * timeline keeps those bytes. A sharing violation while observing or writing the live path is a lock, not drift.
 */
public final class UpdateCommit {
	private static final Logger LOGGER = LogManager.getLogger(UpdateCommit.class);
	// Receipt, 482 ATM10 jars (1.4 GB) through the deferred publish path: Windows 11 NTFS 1 worker 6.6-11.9 s, 2 workers 5.1-7.1 s,
	// 4 workers 6.7-8.1 s; Linux btrfs NVMe (reflinks) 1 worker 220-246 ms, 2 workers 158-165 ms, 4 workers 81-86 ms. Windows
	// copies real bytes and gets slower past two; the reflink gain past two is under 100 ms.
	private static final int MAX_LIVE_INSTALL_WORKERS = 2;
	private final ClientStorage storage;
	private final UpdateJournal journal;
	private final UpdateTransactionValidator validator;
	private final Probe probe;
	private final ForceProfile.Check forceProfile;
	private BooleanSupplier gameRunning = Environment::gameStarted;
	private Runnable beforeProjection = () -> {};
	private final Map<String, LiveReloader.ChangeKind> mutatedGameDir = new LinkedHashMap<>();
	private Set<String> handledPaths = Set.of();
	private FileCache fileCache;
	private ValidatedSources validatedSources;
	/** The live state captured before the journal was written; null when finishing a journal of an earlier run. */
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
	/** A new change; {@code rebuild} plans it once more when the instance moved after it was planned. */
	public record Fresh(TransactionSource source, Replan rebuild) {}
	/** Finishes whatever the journal still owes. */
	public record Recover() {}
	public record Idle() implements Outcome {
		public UpdateTransaction.Status status() {
			return UpdateTransaction.Status.SUCCESS;
		}
	}
	public record Applied(UpdateTransaction transaction, List<String> scannedChanges, Set<String> handledPaths)
			implements Outcome {
		public Applied {
			handledPaths = handledPaths == null ? Set.of() : Set.copyOf(handledPaths);
		}

		public UpdateTransaction.Status status() {
			return UpdateTransaction.Status.SUCCESS;
		}

		public boolean scannedFilesChanged() {
			return !scannedChanges.isEmpty();
		}
	}
	/** The change counts as done, but another process holds files it still has to write; {@code held} is the lock probe's holder receipt, or null. */
	public record Deferred(
			UpdateTransaction transaction,
			String operation,
			Path blockedPath,
			String message,
			String held) implements Outcome {
		public UpdateTransaction.Status status() {
			return UpdateTransaction.Status.DEFERRED_LOCKED;
		}

		public UpdateDeferredException exception() {
			return new UpdateDeferredException(transaction.transactionId, blockedPath, message);
		}
	}
	/** The instance moved after this change was planned, so nothing was journaled or written. */
	public record ReplanRequired(UpdateTransaction transaction, Path blockedPath, String message) implements Outcome {
		public UpdateTransaction.Status status() {
			return UpdateTransaction.Status.REPLAN_REQUIRED;
		}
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
			if (this instanceof Deferred deferred) throw deferred.exception();
			throw new IllegalStateException("A fresh commit cannot be idle");
		}
	}
	/** The durable boundaries of one apply, in order. */
	enum Step {
		JOURNALED, COMMITTED, LIVE_APPLIED, PROJECTION_CONVERGED, FINALIZED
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
	/** What one apply stage finished: the paths it could not mutate, and the rows it completed. */
	private record StageResult(List<Lock> locks, List<FileEdit> completed) {}
	private record LiveInstallTask(FileEdit operation, Path target) {}
	private record LiveInstallOutcome(
			FileEdit operation,
			Path target,
			boolean touched,
			String scannedChange,
			Lock lock,
			IOException failure) {}

	/** Whether an update transaction journal exists; what a loader asks before it trusts the projection. */
	public static boolean transactionPending(ClientStorage storage) {
		return transactionPending(storage.gameDirectory());
	}

	public static boolean transactionPending(Path gameDirectory) {
		return Files.exists(gameDirectory.resolve(CLIENT_TRANSACTION_FILE), LinkOption.NOFOLLOW_LINKS);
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

	/** Overrides whether a game process is running on what it loaded at launch; by default the process phase answers. */
	public UpdateCommit gameRunning(boolean running) {
		this.gameRunning = () -> running;
		return this;
	}

	/** Runs once a fresh commit wrote every file outside the projection and before it touches a projection jar. */
	public UpdateCommit beforeProjection(Runnable hook) {
		this.beforeProjection = Objects.requireNonNull(hook, "hook");
		return this;
	}

	private void recordGameDirMutation(FileEdit operation, LiveReloader.ChangeKind kind) {
		if (operation.root() != Root.GAME_DIR) return;
		mutatedGameDir.put(LogicalPath.normalize(operation.relativePath()), kind);
	}

	private void runLiveReloaders() throws IOException {
		if (mutatedGameDir.isEmpty()) return;
		Map<String, LiveReloader.ChangeKind> changes = Map.copyOf(mutatedGameDir);
		mutatedGameDir.clear();
		LiveReloaders.Result result = LiveReloaders.reload(storage.gameDirectory(), changes);
		if (gameRunning.getAsBoolean()) InGameSession.clearReloaded(storage, result.reloadedPaths());
		handledPaths = result.handledPaths();
	}

	public Outcome run(Fresh fresh) throws IOException {
		return storage.apply(() -> {
			Outcome outcome = apply(fresh.source().build());
			if (!(outcome instanceof ReplanRequired replan) || fresh.rebuild() == null) return outcome;
			// The first attempt's reason is the receipt for why a replan is happening at all; never let the retry swallow it.
			LOGGER.warn(
					"The update apply needs a replan: {}; rebuilding the plan from mutable inputs", replan.message());
			Built rebuilt;
			try {
				rebuilt = fresh.rebuild()
						.rebuild(new Cause(replan.transaction(), replan.blockedPath(), replan.message()));
			} catch (UpdateReplanRequiredException refused) {
				return new ReplanRequired(replan.transaction(), refused.changedPath(), refused.getMessage());
			}
			return apply(rebuilt);
		});
	}

	public Outcome run(Recover recover) throws IOException {
		return storage.apply(() -> {
			UpdateJournal.Cursor pending = journal.read();
			if (pending == null) return new Idle();
			if (!pending.started()) {
				LOGGER.info(
						"Transaction {} of an older version had written nothing; dropping it",
						pending.transaction().transactionId);
				retireJournal();
				return new Idle();
			}
			return withFileCache(() -> execute(pending, null, false));
		});
	}

	private Outcome apply(Built built) throws IOException {
		UpdateTransaction transaction = built.transaction();
		return withFileCache(() -> {
			UpdateJournal.Cursor pending = journal.read();
			if (pending != null && pending.started() && !pending.committed() && commitInterrupted(pending)) {
				return new ReplanRequired(transaction, null, "An interrupted change had to be committed first");
			}
			String owed = pending == null || !pending.started() ? null : pending.transaction().transactionId;
			if (!Objects.equals(owed, transaction.supersedes)) {
				return new ReplanRequired(transaction, null, "Another change was made after planning");
			}
			PublicationSweep.sweepUnpinnedDirectories(storage);
			MutableInputDrift drift = validator.mutableInputDrift(transaction);
			validator.validate(transaction, drift, fileCache, validatedSources);
			if (drift.selection()) {
				throw new IOException(
						"Group selection changed after planning for modpack " + transaction.plan().modpackId());
			}
			if (drift.configuration()) {
				return new ReplanRequired(transaction, null, "Client configuration changed after planning the update");
			}
			mutatedGameDir.clear();
			handledPaths = Set.of();
			proofs = new ExecutionProofs(storage.playerRedirects());
			try {
				requireLauncherWritable(transaction);
				capturePinnedBytes(transaction);
				StateHistory.snapshotIfDirty(
						storage, StateHistory.planPaths(transaction.plan()), ClientStateJournal.Kind.LIVE,
						transaction.plan().modpackId(), transaction.transactionId, transaction.plan());
				// The active pack is still the one the game launched with; once the state is committed it no longer is.
				if (gameRunning.getAsBoolean()) InGameSession.start(storage);
			} catch (UpdateReplanRequiredException moved) {
				return new ReplanRequired(transaction, moved.changedPath(), moved.getMessage());
			} catch (IOException e) {
				throw new UpdateExecutionException(null, failedPath(e), StorageConditions.classified(e, 0));
			}
			UpdateJournal.Cursor journaled = write(transaction, UpdateTransaction.Phase.PREPARING);
			// Receipt before the first mutation: other processes sharing the store see this instance only through
			// its ownership receipt, so the journaled plan's objects must be pinned by name before apply runs.
			ClientObjectStore.publishOwnership(storage);
			probe.reached(Step.JOURNALED);
			return execute(journaled, built.unpublishedTarget(), true);
		});
	}

	/**
	 * Commits the state of a change a crash interrupted, so the next one is planned on top of it. A pack version whose
	 * content is gone can never be committed; then the next change takes its files over and replaces it.
	 */
	private boolean commitInterrupted(UpdateJournal.Cursor pending) throws IOException {
		try {
			commitState(pending.transaction(), null);
		} catch (MissingGenerationContentException gone) {
			LOGGER.error(
					"The interrupted change {} can no longer be finished; replacing it",
					pending.transaction().transactionId, gone);
			return false;
		}
		advance(pending.transaction());
		return true;
	}

	private UpdateJournal.Cursor write(UpdateTransaction transaction, UpdateTransaction.Phase phase)
			throws IOException {
		return ClientStorageMutation.run(storage, () -> {
			journal.write(transaction, phase);
			return new UpdateJournal.Cursor(transaction, phase);
		});
	}

	private UpdateTransaction.Phase advance(UpdateTransaction transaction) throws IOException {
		return ClientStorageMutation.run(storage, () -> {
			journal.advance(transaction, UpdateTransaction.Phase.LANDING);
			return UpdateTransaction.Phase.LANDING;
		});
	}

	private void retireJournal() throws IOException {
		ClientStorageMutation.run(storage, () -> {
			journal.retire();
			return null;
		});
	}

	/** Commits the state unless the journal says it is, then lands the owed files. Runs under the apply lock; each durable write takes the mutation lock only for itself. */
	private Outcome execute(UpdateJournal.Cursor cursor, SelectedModpackTarget knownTarget, boolean fresh)
			throws IOException {
		UpdateTransaction transaction = cursor.transaction();
		UpdateTransaction.Phase phase = cursor.phase();
		AtomicReference<FileEdit> current = new AtomicReference<>();
		if (!fresh) {
			mutatedGameDir.clear();
			handledPaths = Set.of();
			preChecked = null;
			proofs = new ExecutionProofs(storage.playerRedirects());
		}
		List<Lock> locks;
		try {
			transaction.resultStatus = null;
			transaction.resultOperation = null;
			transaction.resultPath = null;
			transaction.resultMessage = null;
			if (!cursor.committed()) {
				commitState(transaction, knownTarget);
				phase = advance(transaction);
				probe.reached(Step.COMMITTED);
			}
			if (!fresh) {
				validator.validateOwed(transaction, fileCache, validatedSources);
				keepDriftedFiles(transaction);
			}
			locks = land(transaction, current);
		} catch (IOException e) {
			FileEdit operation = current.get();
			Path blockedPath = operation == null ? null : livePath(operation);
			if (blockedPath == null) blockedPath = failedPath(e);
			long required = operation == null || operation.after() == null ? 0 : Math.max(0, operation.expectedSize());
			if (StorageConditions.isLockFailure(e, required)) {
				return defer(
						transaction, phase,
						List.of(new Lock(operation, blockedPath != null ? blockedPath : storage.activeDirectory(), e)));
			}
			IOException classified = StorageConditions.classified(e, required);
			if (classified != e) {
				// No wait fixes it, so it is a failure with the reason the player can act on, never a deferral that restarts.
				e = classified;
				LOGGER.error(e.getMessage());
			}
			String operationName = operation == null ? null : operation.operation().name();
			recordResult(
					transaction, phase, UpdateTransaction.Status.FAILED, operationName, blockedPath, e.getMessage(), e);
			throw new UpdateExecutionException(operationName, blockedPath, e);
		}
		if (!locks.isEmpty()) return defer(transaction, phase, locks);
		// The tail retires the journal, so it sits outside the catch: a failure here would journal a FAILED receipt for a
		// transaction whose journal is already gone, and the next boot would replay a retired apply.
		retireJournal();
		try {
			ClientObjectStore.publishOwnership(storage);
		} catch (IOException e) {
			LOGGER.error(
					"Transaction {} is finished, but the client object ownership receipt could not be published; content collection stays refused until one publishes",
					transaction.transactionId, e);
		}
		return new Applied(transaction, scannedChanges(), handledPaths);
	}

	/**
	 * The live path an operation failed on, for the receipt only. A target that can no longer be resolved is reported as
	 * no path: a failure here must never replace the failure being reported.
	 */
	private Path livePath(FileEdit operation) {
		try {
			return FileTrees.resolveConfined(
					storage.root(operation.root()),
					UpdateTransactionValidator.normalizeOperationPath(operation.relativePath()), "Operation target",
					UpdateTransactionValidator.rootTrust(operation.root()),
					operation.root() == Root.GAME_DIR ? storage.playerRedirects() : Set.of());
		} catch (IOException | RuntimeException unresolvable) {
			return null;
		}
	}

	private static Path failedPath(IOException failure) {
		return failure instanceof FileSystemException named && named.getFile() != null && !named.getFile().isBlank()
				? Path.of(named.getFile())
				: null;
	}

	private Deferred defer(UpdateTransaction transaction, UpdateTransaction.Phase phase, List<Lock> locks) {
		Lock first = locks.get(0);
		String held = WindowsLockProbe.describeHeld(first.path());
		if (held != null) LOGGER.warn("The update is blocked by paths held open by other processes: {}", held);
		String message = (locks.size() == 1 ? "" : locks.size() + " paths are held open, first ")
				+ first.cause().getMessage() + (held == null ? "" : " (held: " + held + ")");
		String operationName = first.operation() == null ? null : first.operation().operation().name();
		recordResult(
				transaction, phase, UpdateTransaction.Status.DEFERRED_LOCKED, operationName, first.path(), message,
				first.cause());
		return new Deferred(transaction, operationName, first.path(), message, held);
	}

	/**
	 * Makes the change count as done: the active pack, its groups, the merge receipts and the timeline entry, which records
	 * the instance as it will be. A crash in between runs all of it again, so every step gives the same state twice.
	 */
	private void commitState(UpdateTransaction transaction, SelectedModpackTarget knownTarget) throws IOException {
		switch (transaction.purpose) {
			case MODPACK_UPDATE -> {
				SelectedModpackTarget target = knownTarget != null ? knownTarget
						: validator.resolvedTarget(transaction, validator.targetDocument(transaction));
				new ClientGenerationCatalog(storage).record(target.document());
				String modpackId = target.document().manifest().modpackId();
				storage.stateFiles().mutate(state -> {
					SelectionIntent applied = state.selections.get(modpackId);
					if (applied == null) applied = target.selection().intent();
					state.pendingInstall = "";
					state.writeActive(
							ActivePointer.committed(target.document(), applied, transaction.plan().generatedCopies()));
					state.applyMerges(transaction.mergeReceiptPuts, transaction.mergeReceiptRemovals);
					return null;
				});
			}
			case MODPACK_REMOVAL, MODPACK_DEACTIVATION -> storage.stateFiles().mutate(state -> {
				state.pendingInstall = "";
				state.clearActive();
				state.applyMerges(transaction.mergeReceiptPuts, transaction.mergeReceiptRemovals);
				return null;
			});
			case TIMELINE_RESTORE -> {
				InstanceTree restored = ClientStateJournal.open(storage)
						.tree(HashUtils.normalizeSha1(transaction.restoreTreeSha1));
				new ProjectionOwnership(storage).reconcileActiveClaim(restored);
				applyMergeReceipts(transaction);
			}
			case REPAIR -> applyMergeReceipts(transaction);
		}
		StateHistory.snapshotApplied(
				storage, transaction.plan(), snapshotKind(transaction), transaction.plan().modpackId(),
				transaction.transactionId);
		if (transaction.purpose == UpdateTransaction.Purpose.MODPACK_REMOVAL) {
			try {
				new PackLifecycle(storage).forgetModpack(transaction.plan().modpackId());
			} catch (IOException e) {
				LOGGER.warn(
						"Modpack removal committed, but retained client state cleanup was deferred and can be retried",
						e);
			}
		}
	}

	private void applyMergeReceipts(UpdateTransaction transaction) throws IOException {
		if (transaction.mergeReceiptPuts == null && transaction.mergeReceiptRemovals == null) return;
		storage.stateFiles().mutate(state -> {
			state.applyMerges(transaction.mergeReceiptPuts, transaction.mergeReceiptRemovals);
			return null;
		});
	}

	private ClientStateJournal.Kind snapshotKind(UpdateTransaction transaction) throws IOException {
		ClientStateJournal.Kind declared = ClientStateJournal.Kind.parseDeclared(transaction.stateKind);
		if (declared != null) return declared;
		return switch (transaction.purpose) {
			case MODPACK_DEACTIVATION -> ClientStateJournal.Kind.DEACTIVATION;
			case MODPACK_REMOVAL -> ClientStateJournal.Kind.REMOVAL;
			case TIMELINE_RESTORE -> ClientStateJournal.Kind.RESTORE;
			case REPAIR -> ClientStateJournal.Kind.REPAIR;
			case MODPACK_UPDATE -> {
				String modpackId = transaction.plan().modpackId();
				boolean seen = ClientStateJournal.open(storage)
						.entries()
						.stream()
						.anyMatch(
								entry -> entry.modpackId().equals(modpackId)
										&& (entry.kind() == ClientStateJournal.Kind.INSTALL
												|| entry.kind() == ClientStateJournal.Kind.UPDATE));
				yield seen ? ClientStateJournal.Kind.UPDATE : ClientStateJournal.Kind.INSTALL;
			}
		};
	}

	/**
	 * An owed file somebody wrote to since it was journaled is about to be written over: an editable one is kept as the
	 * player's edit, and the timeline records what was there and then the state this landing finishes.
	 */
	private void keepDriftedFiles(UpdateTransaction transaction) throws IOException {
		OwedFiles owed = OwedFiles.of(storage, new UpdateJournal.Cursor(transaction, UpdateTransaction.Phase.LANDING));
		if (!gameRunning.getAsBoolean()) InGameSession.captureOwed(storage, owed);
		boolean drifted = false;
		for (FileEdit row : owed.rows()) drifted |= owed.drifted(row);
		if (!drifted) return;
		Set<InstanceTree.Key> paths = StateHistory.planPaths(transaction.plan());
		String modpackId = transaction.plan().modpackId();
		String id = "before-landing-" + transaction.transactionId;
		StateHistory.snapshotIfDirty(storage, paths, ClientStateJournal.Kind.LIVE, modpackId, id);
		StateHistory.snapshotIfDirty(storage, paths, ClientStateJournal.Kind.SYNC_BACK, modpackId, id);
	}

	/** Writes every owed file, then the projection, then the launcher versions; a stage with a held path leaves the later ones owed too. */
	private List<Lock> land(UpdateTransaction transaction, AtomicReference<FileEdit> current) throws IOException {
		PublicationSweep.settleLegacyDirectories(storage);
		WorkStatus.phase(WorkStatus.Phase.APPLYING);
		StageResult live;
		try {
			live = applyOperations(transaction, current);
		} catch (IOException e) {
			try {
				completeLive(transaction, writtenFiles(transaction));
			} catch (IOException unrecorded) {
				e.addSuppressed(unrecorded);
			}
			throw e;
		}
		current.set(null);
		completeLive(transaction, live.completed());
		// A file that landed is the player's again, so a crash from here on must not leave it owed.
		if (!live.completed().isEmpty()) write(transaction, UpdateTransaction.Phase.LANDING);
		probe.reached(Step.LIVE_APPLIED);
		if (!live.locks().isEmpty()) {
			runLiveReloaders();
			return live.locks();
		}
		WorkStatus.phase(WorkStatus.Phase.FINISHING);
		Runnable hook = beforeProjection;
		beforeProjection = () -> {};
		hook.run();
		runLiveReloaders();
		StageResult projection = transaction.purpose == UpdateTransaction.Purpose.REPAIR
				? applyRepairProjection(transaction, current)
				: convergeProjection(transaction);
		transaction.complete(projection.completed());
		if (!projection.locks().isEmpty()) return projection.locks();
		FileTrees.forceDirectory(storage.clientDirectory());
		new ProjectionOwnership(storage).reconcile();
		LauncherVersionSwapper.Switch launcherSwitch = transaction.plan().launcherSwitch();
		if (launcherSwitch != null && LauncherVersionSwapper.apply(launcherSwitch, storage.gameDirectory())) {
			scannedChanges.add("wrote launcher metadata");
		}
		probe.reached(Step.FINALIZED);
		return List.of();
	}

	private void completeLive(UpdateTransaction transaction, List<FileEdit> landed) throws IOException {
		transaction.complete(landed);
		if (gameRunning.getAsBoolean()) InGameSession.recordWrites(storage, transaction, landed);
		else InGameSession.supersede(storage, landed);
	}

	/** The files a landing that failed partway did write. */
	private List<FileEdit> writtenFiles(UpdateTransaction transaction) throws IOException {
		List<FileEdit> written = new ArrayList<>();
		for (FileEdit operation : transaction.plan().operations()) {
			if (inFlight(resolve(operation, transaction), operation) == InFlight.DESTINATION) written.add(operation);
		}
		return written;
	}

	private void recordResult(
			UpdateTransaction transaction,
			UpdateTransaction.Phase phase,
			UpdateTransaction.Status status,
			String operationName,
			Path blockedPath,
			String message,
			IOException cause) {
		transaction.resultStatus = status;
		transaction.resultOperation = operationName;
		transaction.resultPath = blockedPath == null ? null : blockedPath.toString();
		transaction.resultMessage = message;
		try {
			write(transaction, phase);
		} catch (IOException journalFailure) {
			cause.addSuppressed(journalFailure);
		}
	}

	// ---------------------------------------------------------------------------------------------------------------------
	// Physical apply: the mutations the journal above authorizes.
	// ---------------------------------------------------------------------------------------------------------------------

	/** Records every operation's live state and pins the baseline bytes an overwrite may replace; a drifted path refuses before the first write. */
	private void capturePinnedBytes(UpdateTransaction transaction) throws IOException {
		Map<FileEdit, InFlight> states = new IdentityHashMap<>();
		for (FileEdit operation : transaction.plan().operations()) {
			Path live = resolve(operation, transaction);
			InFlight state = inFlight(live, operation);
			if (state == InFlight.DRIFT) {
				throw new UpdateReplanRequiredException(
						live,
						(operation.expectedExistingHash() == null ? "Game-directory target appeared after planning: "
								: "Game-directory target changed after planning: ") + live);
			}
			states.put(operation, state);
			if (state == InFlight.DESTINATION || operation.expectedExistingHash() == null) continue;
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
	private StageResult applyOperations(UpdateTransaction transaction, AtomicReference<FileEdit> current)
			throws IOException {
		List<Lock> locks = new ArrayList<>();
		Set<Path> touchedDirectories = new LinkedHashSet<>();
		Map<Path, String> installedCache = new LinkedHashMap<>();
		List<FileEdit> operations = transaction.plan().operations();
		try {
			int index = 0;
			if (parallelLiveInstalls()) {
				List<LiveInstallTask> batch = new ArrayList<>();
				Set<Path> batchTargets = new LinkedHashSet<>();
				while (index < operations.size()) {
					FileEdit op = operations.get(index);
					if (op.operation() != OperationType.INSTALL_OBJECT) break;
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
						recordGameDirMutation(operation, LiveReloader.ChangeKind.DELETED);
						if (target.getParent() != null) touchedDirectories.add(target.getParent());
						FileTrees.pruneEmptyAncestors(target, storage.root(operation.root()));
						proofs.removed(operation.root(), target);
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
		} finally {
			flushFileCache(installedCache);
			for (Path directory : touchedDirectories) {
				if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) FileTrees.forceDirectory(directory);
			}
		}
		return new StageResult(List.copyOf(locks), completedRows(operations, locks));
	}

	/** Repair relinks only the projection paths the findings named, instead of converging onto a whole generation. */
	private StageResult applyRepairProjection(UpdateTransaction transaction, AtomicReference<FileEdit> current)
			throws IOException {
		Path projectionRoot = storage.activeDirectory();
		List<FileEdit> operations = transaction.plan()
				.files()
				.stream()
				.filter(operation -> operation.root() == Root.PROJECTION && operation.hasWork() && !operation.landed())
				.toList();
		List<ActiveProjection.TargetedEdit> edits = new ArrayList<>(operations.size());
		Map<Path, FileEdit> operationsByTarget = new LinkedHashMap<>(operations.size());
		for (FileEdit operation : operations) {
			current.set(operation);
			String path = UpdateTransactionValidator.normalizeOperationPath(operation.relativePath());
			Path target = proofs.under(Root.PROJECTION, projectionRoot).resolve(path, "Operation target");
			if (inFlight(target, operation) == InFlight.DESTINATION) continue;
			ActiveProjection.Row row = operation.operation() == OperationType.DELETE ? null
					: new ActiveProjection.Row(path, operation.expectedHash(), operation.expectedSize());
			edits.add(new ActiveProjection.TargetedEdit(path, target, row));
			operationsByTarget.put(target, operation);
		}
		ActiveProjection.Result result = new ActiveProjection(storage, fileCache, validatedSources)
				.applyTargeted(edits, new ActiveProjection.TargetedHooks() {
					@Override
					public void beforeEdit(ActiveProjection.TargetedEdit edit) {
						current.set(operationsByTarget.get(edit.destination()));
					}

					@Override
					public void beforeWrite(Path target) throws IOException {
						probe.beforeWrite(target);
					}

					@Override
					public void afterRemoval(ActiveProjection.TargetedEdit edit) throws IOException {
						proofs.removed(Root.PROJECTION, edit.destination());
						probe.afterRemoval(edit.destination());
						if (ModpackPathPolicy.isModPath(edit.path())) scannedChanges.add("deleted " + edit.path());
					}

					@Override
					public void afterInstall(ActiveProjection.TargetedEdit edit) {
						if (ModpackPathPolicy.isModPath(edit.path())) scannedChanges.add("wrote " + edit.path());
					}
				});
		List<Lock> locks = new ArrayList<>(result.held().size());
		for (ActiveProjection.Held held : result.held()) {
			locks.add(new Lock(operationsByTarget.get(held.path()), held.path(), held.cause()));
		}
		return new StageResult(List.copyOf(locks), completedRows(operations, locks));
	}

	/** The rows a stage attempted and did not report locked; a stage keeps every row it never reached out of this list. */
	private static List<FileEdit> completedRows(List<FileEdit> operations, List<Lock> locks) {
		Set<FileKey> owed = locks.stream()
				.map(Lock::operation)
				.filter(Objects::nonNull)
				.map(FileEdit::key)
				.collect(Collectors.toSet());
		return operations.stream().filter(operation -> !owed.contains(operation.key())).toList();
	}

	/** Refuses a planned version switch whose launcher metadata cannot be written before the first live mutation. */
	private void requireLauncherWritable(UpdateTransaction transaction) throws IOException {
		LauncherVersionSwapper.Switch launcherSwitch = transaction.plan().launcherSwitch();
		if (launcherSwitch == null) return;
		try {
			LauncherVersionSwapper.requireWritable(launcherSwitch, storage.gameDirectory());
		} catch (IOException e) {
			throw new UpdateReplanRequiredException(
					null, "Launcher metadata for the planned version switch is unusable: " + e.getMessage(), e);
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
		if (outcome.touched()) {
			if (outcome.target().getParent() != null) touchedDirectories.add(outcome.target().getParent());
			recordGameDirMutation(outcome.operation(), LiveReloader.ChangeKind.WRITTEN);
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
	 * Converges the plan's whole final projection into {@code active/} in place, so a stacked plan or a replay from any
	 * crash point ends in the same tree and only the rows that differ are touched. A path another process still holds stays
	 * owed, and the next attempt finishes it.
	 */
	private StageResult convergeProjection(UpdateTransaction transaction) throws IOException {
		List<ActiveProjection.Row> target = projectionRows(transaction.plan());
		List<FileEdit> rows = transaction.plan()
				.files()
				.stream()
				.filter(file -> file.root() == Root.PROJECTION)
				.toList();
		if (ActiveProjection.matchesActive(storage, target, fileCache)) {
			probe.reached(Step.PROJECTION_CONVERGED);
			return new StageResult(List.of(), rows);
		}
		ActiveProjection.Result result = new ActiveProjection(storage, fileCache, validatedSources)
				.converge(target, new ActiveProjection.Hooks() {
					@Override
					public void beforeWrite(Path target) throws IOException {
						probe.beforeWrite(target);
					}

					@Override
					public boolean parallelSafe() {
						return probe.parallelSafe();
					}
				});
		probe.reached(Step.PROJECTION_CONVERGED);
		recordProjectionScannedChange(result.changed());
		Map<Path, FileEdit> byTarget = new HashMap<>();
		for (FileEdit row : rows) byTarget.put(storage.activePath(row.relativePath()), row);
		List<Lock> locks = new ArrayList<>(result.held().size());
		for (ActiveProjection.Held held : result.held()) {
			locks.add(new Lock(byTarget.get(held.path()), held.path(), held.cause()));
		}
		return new StageResult(locks, completedRows(rows, locks));
	}

	private void recordProjectionScannedChange(boolean changed) {
		if (changed && ProjectionAvailability.scanned(storage.gameDirectory())
				&& !scannedChanges.contains(PROJECTION_SCANNED_CHANGE)) {
			scannedChanges.add(PROJECTION_SCANNED_CHANGE);
		}
	}

	/** The projection root's whole final state: every planned destination, sorted into one canonical tree. */
	private static List<ActiveProjection.Row> projectionRows(UpdatePlan plan) throws IOException {
		List<ActiveProjection.Row> rows = new ArrayList<>();
		for (FileEdit file : plan.files()) {
			if (file.root() == Root.PROJECTION && file.after() != null) {
				rows.add(
						new ActiveProjection.Row(
								UpdateTransactionValidator.normalizeOperationPath(file.relativePath()),
								file.after().sha1(), file.after().size()));
			}
		}
		return rows;
	}

	private Path resolve(FileEdit operation, UpdateTransaction transaction) throws IOException {
		Path rootPath = storage.root(operation.root());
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

		private void removed(Root root, Path target) {
			FileTrees.Confinement confinement = byRoot.get(storage.root(root).toAbsolutePath().normalize());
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
