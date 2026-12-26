package pl.skidam.automodpack_core.update;

import static pl.skidam.automodpack_core.storage.StoragePaths.CLIENT_TRANSACTION_FILE;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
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
import pl.skidam.automodpack_core.fs.FileCache.StatSnapshot;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ForceProfile;
import pl.skidam.automodpack_core.fs.OsPaths;
import pl.skidam.automodpack_core.fs.ValidatedSources;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.fs.WindowsLockProbe;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.loader.LiveReloader;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.update.UpdateTransaction.Phase;
import pl.skidam.automodpack_core.update.UpdateTransaction.Purpose;
import pl.skidam.automodpack_core.update.UpdateTransaction.Status;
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
	/** Every directory this run already proved free of links, by root. */
	private final Map<Root, FileTrees.Confinement> confinements = new EnumMap<>(Root.class);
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
			if (unpublishedTarget != null && transaction.purpose != Purpose.MODPACK_UPDATE) {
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
	public record Cause(Path blockedPath, String message) {}
	@FunctionalInterface
	public interface Replan {
		Built rebuild(Cause cause) throws IOException;
	}
	/** A new change; {@code rebuild} plans it once more when the instance moved after it was planned. */
	public record Fresh(TransactionSource source, Replan rebuild) {}
	/** Finishes whatever the journal still owes. */
	public record Recover() {}
	public record Idle() implements Outcome {
		public Status status() {
			return Status.SUCCESS;
		}
	}
	public record Applied(UpdateTransaction transaction, List<String> scannedChanges, Set<String> handledPaths)
			implements Outcome {
		public Applied {
			handledPaths = handledPaths == null ? Set.of() : Set.copyOf(handledPaths);
		}

		public Status status() {
			return Status.SUCCESS;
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
		public Status status() {
			return Status.DEFERRED_LOCKED;
		}

		public UpdateDeferredException exception() {
			return new UpdateDeferredException(transaction.transactionId, blockedPath, message);
		}
	}
	/** The instance moved after this change was planned, so nothing was journaled or written. */
	public record ReplanRequired(Path blockedPath, String message) implements Outcome {
		public Status status() {
			return Status.REPLAN_REQUIRED;
		}
	}
	public sealed interface Outcome permits Applied, Deferred, ReplanRequired, Idle {
		Status status();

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
	/** One finished attempt at a live file: written, held by another process, or failed for good. */
	private record LiveWrite(FileEdit operation, Path target, boolean touched, Lock lock, IOException failure) {}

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

	private void recordMutation(FileEdit operation, LiveReloader.ChangeKind kind) {
		if (operation.root() != Root.GAME_DIR) return;
		String path = LogicalPath.normalize(operation.relativePath());
		mutatedGameDir.put(path, kind);
		if (ModpackPathPolicy.isModPath(path)) {
			scannedChanges.add((kind == LiveReloader.ChangeKind.DELETED ? "deleted " : "wrote ") + path);
		}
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
				rebuilt = fresh.rebuild().rebuild(new Cause(replan.blockedPath(), replan.message()));
			} catch (UpdateReplanRequiredException refused) {
				return new ReplanRequired(refused.changedPath(), refused.getMessage());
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
			if (pending != null && pending.started() && !pending.committed()) {
				settleInterrupted(pending);
				return new ReplanRequired(null, "An interrupted change had to be settled first");
			}
			String owed = pending == null || !pending.started() ? null : pending.transaction().transactionId;
			if (!Objects.equals(owed, transaction.supersedes)) {
				return new ReplanRequired(null, "Another change was made after planning");
			}
			storage.settleLegacyDirectories();
			validator.validate(transaction, validatedSources);
			if (validator.configurationChanged(transaction)) {
				return new ReplanRequired(null, "Client configuration changed after planning the update");
			}
			mutatedGameDir.clear();
			handledPaths = Set.of();
			confinements.clear();
			try {
				requireLauncherWritable(transaction);
				requireWritablePaths(transaction);
				capturePinnedBytes(transaction);
				StateRecorder.snapshotIfDirty(
						storage, StateRecorder.planPaths(transaction.plan()), Kind.LIVE, transaction.plan().modpackId(),
						transaction.transactionId, transaction.plan());
				// The files are still the active pack's; once the state is committed the ones that wait no longer are.
				InGameSession.start(storage);
			} catch (UpdateReplanRequiredException moved) {
				return new ReplanRequired(moved.changedPath(), moved.getMessage());
			} catch (IOException e) {
				throw new UpdateExecutionException(null, failedPath(e), StorageConditions.classified(e, 0));
			}
			UpdateJournal.Cursor journaled = write(transaction, Phase.PREPARING);
			// Receipt before the first mutation: other processes sharing the store see this instance only through
			// its ownership receipt, so the journaled plan's objects must be pinned by name before apply runs.
			ClientObjectStore.publishOwnership(storage);
			probe.reached(Step.JOURNALED);
			return execute(journaled, built.unpublishedTarget(), true);
		});
	}

	/**
	 * Commits the state of a change a crash interrupted, so the next one is planned on top of it. A pack version whose
	 * content is gone can never be committed; its files never counted as the instance's, so the next change starts from
	 * what the disk holds.
	 */
	private void settleInterrupted(UpdateJournal.Cursor pending) throws IOException {
		try {
			commitState(pending.transaction(), null);
		} catch (MissingGenerationContentException gone) {
			ClientStorageMutation.run(storage, () -> { journal.setAside(gone); });
			return;
		}
		advance(pending.transaction());
	}

	private UpdateJournal.Cursor write(UpdateTransaction transaction, Phase phase) throws IOException {
		return ClientStorageMutation.run(storage, () -> {
			journal.write(transaction, phase);
			return new UpdateJournal.Cursor(transaction, phase);
		});
	}

	private Phase advance(UpdateTransaction transaction) throws IOException {
		return ClientStorageMutation.run(storage, () -> {
			journal.advance(transaction, Phase.LANDING);
			return Phase.LANDING;
		});
	}

	private void retireJournal() throws IOException {
		ClientStorageMutation.run(storage, () -> { journal.retire(); });
	}

	/** Commits the state unless the journal says it is, then lands the owed files. Runs under the apply lock; each durable write takes the mutation lock only for itself. */
	private Outcome execute(UpdateJournal.Cursor cursor, SelectedModpackTarget knownTarget, boolean fresh)
			throws IOException {
		UpdateTransaction transaction = cursor.transaction();
		Phase phase = cursor.phase();
		AtomicReference<FileEdit> current = new AtomicReference<>();
		if (!fresh) {
			mutatedGameDir.clear();
			handledPaths = Set.of();
			preChecked = null;
			confinements.clear();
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
				validator.validateOwed(transaction, validatedSources);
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
			recordResult(transaction, phase, Status.FAILED, operationName, blockedPath, e.getMessage(), e);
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
			return storage.confinement(operation.root())
					.resolve(
							UpdateTransactionValidator.normalizeOperationPath(operation.relativePath()),
							"Operation target");
		} catch (IOException | RuntimeException unresolvable) {
			return null;
		}
	}

	private static Path failedPath(IOException failure) {
		return failure instanceof FileSystemException named && named.getFile() != null && !named.getFile().isBlank()
				? Path.of(named.getFile())
				: null;
	}

	private Deferred defer(UpdateTransaction transaction, Phase phase, List<Lock> locks) {
		Lock first = locks.get(0);
		String held = WindowsLockProbe.describeHeld(first.path());
		if (held != null) LOGGER.warn("The update is blocked by paths held open by other processes: {}", held);
		String message = (locks.size() == 1 ? "" : locks.size() + " paths are held open, first ")
				+ first.cause().getMessage() + (held == null ? "" : " (held: " + held + ")");
		String operationName = first.operation() == null ? null : first.operation().operation().name();
		recordResult(transaction, phase, Status.DEFERRED_LOCKED, operationName, first.path(), message, first.cause());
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
				SelectionIntent chosen = knownTarget != null ? knownTarget.selection().intent()
						: transaction.chosenIntent();
				storage.stateFiles().mutate(state -> {
					state.selections.put(modpackId, chosen);
					state.pendingInstall = "";
					state.writeActive(
							ActivePointer.committed(
									target.document(), chosen, transaction.plan().generatedCopies(),
									transaction.detachment()));
					state.applyMerges(transaction.mergeReceiptPuts, transaction.mergeReceiptRemovals);
				});
			}
			case MODPACK_REMOVAL, MODPACK_DEACTIVATION -> storage.stateFiles().mutate(state -> {
				state.pendingInstall = "";
				state.clearActive();
				if (transaction.purpose == Purpose.MODPACK_REMOVAL) {
					state.selections.remove(transaction.plan().modpackId());
				}
				state.applyMerges(transaction.mergeReceiptPuts, transaction.mergeReceiptRemovals);
			});
			case TIMELINE_RESTORE -> {
				if (!transaction.keepsActiveClaim()) {
					InstanceTree restored = ClientStateJournal.open(storage)
							.tree(HashUtils.normalizeSha1(transaction.restoreTreeSha1));
					new ProjectionOwnership(storage).reconcileActiveClaim(restored);
				}
				applyMergeReceipts(transaction);
			}
			case REPAIR -> applyMergeReceipts(transaction);
		}
		StateRecorder.snapshotApplied(
				storage, transaction.plan(), snapshotKind(transaction), transaction.plan().modpackId(),
				transaction.transactionId);
		if (transaction.purpose == Purpose.MODPACK_REMOVAL) {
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
		});
	}

	private Kind snapshotKind(UpdateTransaction transaction) throws IOException {
		Kind declared = Kind.parseDeclared(transaction.stateKind);
		if (declared != null) return declared;
		return switch (transaction.purpose) {
			case MODPACK_DEACTIVATION -> Kind.DEACTIVATION;
			case MODPACK_REMOVAL -> Kind.REMOVAL;
			case TIMELINE_RESTORE -> Kind.RESTORE;
			case REPAIR -> Kind.REPAIR;
			case MODPACK_UPDATE -> ClientStateJournal.open(storage)
					.entries()
					.stream()
					.filter(entry -> entry.modpackId().equals(transaction.plan().modpackId()))
					.anyMatch(entry -> entry.kind() == Kind.INSTALL || entry.kind() == Kind.UPDATE) ? Kind.UPDATE
							: Kind.INSTALL;
		};
	}

	/**
	 * An owed file somebody wrote to since it was journaled is about to be written over: an editable one is kept as the
	 * player's edit, and the timeline records what was there and then the state this landing finishes.
	 */
	private void keepDriftedFiles(UpdateTransaction transaction) throws IOException {
		OwedFiles owed = OwedFiles.of(storage, new UpdateJournal.Cursor(transaction, Phase.LANDING));
		if (!gameRunning.getAsBoolean()) InGameSession.captureOwed(storage, owed);
		boolean drifted = false;
		for (FileEdit row : owed.rows()) drifted |= owed.drifted(row);
		if (!drifted) return;
		Set<InstanceTree.Key> paths = StateRecorder.planPaths(transaction.plan());
		String modpackId = transaction.plan().modpackId();
		String id = "before-landing-" + transaction.transactionId;
		StateRecorder.snapshotIfDirty(storage, paths, Kind.LIVE, modpackId, id);
		StateRecorder.snapshotIfDirty(storage, paths, Kind.SYNC_BACK, modpackId, id);
	}

	/** Writes every owed file, then the projection, then the launcher versions; a stage with a held path leaves the later ones owed too. */
	private List<Lock> land(UpdateTransaction transaction, AtomicReference<FileEdit> current) throws IOException {
		storage.settleLegacyDirectories();
		WorkStatus.phase(WorkStatus.Phase.APPLYING);
		StageResult live;
		try {
			live = applyOperations(transaction, current);
		} catch (IOException e) {
			try {
				completeLive(transaction, writtenFiles(transaction, e));
			} catch (IOException unrecorded) {
				e.addSuppressed(unrecorded);
			}
			throw e;
		}
		current.set(null);
		completeLive(transaction, live.completed());
		// A file that landed is the player's again, so a crash from here on must not leave it owed.
		if (!live.completed().isEmpty()) write(transaction, Phase.LANDING);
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
		StageResult projection = convergeProjection(transaction);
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
		else {
			InGameSession.supersede(
					storage, landed, OwedFiles.of(storage, new UpdateJournal.Cursor(transaction, Phase.LANDING)));
		}
	}

	/** The files a landing that failed partway did write; one that cannot be read, like the one it failed on, is none. */
	private List<FileEdit> writtenFiles(UpdateTransaction transaction, IOException failure) {
		List<FileEdit> written = new ArrayList<>();
		for (FileEdit operation : transaction.plan().operations()) {
			try {
				if (inFlight(resolve(operation), operation) == InFlight.DESTINATION) written.add(operation);
			} catch (IOException unreadable) {
				failure.addSuppressed(unreadable);
			}
		}
		return written;
	}

	private void recordResult(
			UpdateTransaction transaction,
			Phase phase,
			Status status,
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
			Path live = resolve(operation);
			InFlight state = inFlight(live, operation);
			if (state == InFlight.DRIFT) {
				throw new UpdateReplanRequiredException(
						live,
						(operation.expectedExistingHash() == null ? "Game-directory target appeared after planning: "
								: "Game-directory target changed after planning: ") + live);
			}
			states.put(operation, state);
			if (state == InFlight.DESTINATION || operation.expectedExistingHash() == null) continue;
			ClientObjectStore.storeCopy(
					storage, live, HashUtils.normalizeSha1(operation.expectedExistingHash()), Files.size(live));
		}
		preChecked = states;
	}

	private InFlight inFlight(Path live, FileEdit operation) throws IOException {
		StatSnapshot snapshot;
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
		Map<FileEdit, Path> targets = new IdentityHashMap<>();
		List<FileEdit> installs = new ArrayList<>();
		List<FileEdit> deletes = new ArrayList<>();
		for (FileEdit operation : operations) {
			if (operation.operation() == OperationType.DELETE) {
				deletes.add(operation);
				continue;
			}
			current.set(operation);
			targets.put(operation, resolve(operation));
			installs.add(operation);
		}
		AtomicInteger done = new AtomicInteger();
		AtomicBoolean failed = new AtomicBoolean();
		// Only a reflink or an SSD gains from two writers, and too few files are over before the second one starts.
		boolean parallel = installs.size() >= 4 && Set.copyOf(targets.values()).size() == installs.size()
				&& parallelLiveInstalls();
		try {
			List<LiveWrite> writes = BoundedFanOut.map(
					"AutoModpackLiveInstall",
					parallel ? Math.min(MAX_LIVE_INSTALL_WORKERS, Runtime.getRuntime().availableProcessors()) : 1,
					installs, operation -> {
						if (failed.get()) return null;
						LiveWrite write = installLive(operation, targets.get(operation));
						if (write.failure() != null) failed.set(true);
						WorkStatus.progress(done.incrementAndGet(), operations.size());
						return write;
					});
			LiveWrite firstFailure = null;
			for (LiveWrite write : writes) {
				if (write == null) continue;
				if (write.lock() != null) locks.add(write.lock());
				if (write.failure() != null && firstFailure == null) firstFailure = write;
				if (!write.touched()) continue;
				touchedDirectories.add(write.target().getParent());
				installedCache.put(write.target(), write.operation().expectedHash());
				recordMutation(write.operation(), LiveReloader.ChangeKind.WRITTEN);
			}
			if (firstFailure != null) {
				current.set(firstFailure.operation());
				throw firstFailure.failure();
			}
			for (FileEdit operation : deletes) {
				WorkStatus.progress(done.incrementAndGet(), operations.size());
				current.set(operation);
				Path target = resolve(operation);
				try {
					if (alreadyLanded(operation, target)) continue;
					probe.beforeWrite(target);
					Files.delete(target);
					recordMutation(operation, LiveReloader.ChangeKind.DELETED);
					touchedDirectories.add(target.getParent());
					FileTrees.pruneEmptyAncestors(target, storage.root(operation.root()));
					confinement(operation.root()).invalidate(target);
					probe.afterRemoval(target);
				} catch (IOException e) {
					if (!StorageConditions.isLockFailure(e, 0)) throw StorageConditions.classified(e, 0);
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

	/** Whether the file is what the plan makes it, by the state captured before the journal or by looking at it now. */
	private boolean alreadyLanded(FileEdit operation, Path target) throws IOException {
		InFlight prior = preChecked == null ? null : preChecked.get(operation);
		return (prior == null ? inFlight(target, operation) : prior) == InFlight.DESTINATION;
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

	/** Refuses a plan with a path too long to write, which no retry could ever land, before the journal owes it. */
	private void requireWritablePaths(UpdateTransaction transaction) throws IOException {
		for (FileEdit operation : transaction.plan().operations()) {
			if (operation.operation() != OperationType.DELETE) OsPaths.requirePublishableFile(resolve(operation));
		}
		List<FileEdit> projection = transaction.plan()
				.files()
				.stream()
				.filter(file -> file.root() == Root.PROJECTION)
				.toList();
		if (projection.stream().noneMatch(FileEdit::hasWork)) return;
		ActiveProjection.requireWritable(
				storage, projection.stream().filter(file -> file.after() != null).map(FileEdit::relativePath).toList());
	}

	private boolean parallelLiveInstalls() {
		if (!probe.parallelSafe() || Runtime.getRuntime().availableProcessors() < 2) return false;
		try {
			return forceProfile.isNotRotational(storage.gameDirectory());
		} catch (RuntimeException e) {
			return false;
		}
	}

	private LiveWrite installLive(FileEdit operation, Path target) {
		try {
			if (alreadyLanded(operation, target)) return new LiveWrite(operation, target, false, null, null);
			probe.beforeWrite(target);
			VerifiedFileTransfer.publish(
					VerifiedFileTransfer.Request
							.of(
									storage.objectFile(operation.expectedHash()), target, operation.expectedSize(),
									operation.expectedHash(), VerifiedFileTransfer.How.COPY,
									VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE)
							.cache(fileCache)
							.sources(validatedSources)
							.deferred());
			return new LiveWrite(operation, target, true, null, null);
		} catch (IOException e) {
			long required = operation.expectedSize();
			return StorageConditions.isLockFailure(e, required)
					? new LiveWrite(operation, target, false, new Lock(operation, target, e), null)
					: new LiveWrite(operation, target, false, null, StorageConditions.classified(e, required));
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
		// A repair names only the pack files it changes, so every other one there stays as it is.
		boolean repair = transaction.purpose == Purpose.REPAIR;
		if (repair && rows.stream().noneMatch(row -> row.hasWork() && !row.landed())) {
			return new StageResult(List.of(), rows);
		}
		if (!repair && ActiveProjection.matchesActive(storage, target, fileCache)) {
			probe.reached(Step.PROJECTION_CONVERGED);
			return new StageResult(List.of(), rows);
		}
		ActiveProjection.Result result = new ActiveProjection(storage, fileCache, validatedSources).converge(
				target, repair ? rows.stream().map(FileEdit::relativePath).toList() : null,
				new ActiveProjection.Hooks() {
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

	/** The files the plan names in the projection root, each in its final state. */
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

	private Path resolve(FileEdit operation) throws IOException {
		return confinement(operation.root()).resolve(
				UpdateTransactionValidator.normalizeOperationPath(operation.relativePath()), "Operation target");
	}

	private FileTrees.Confinement confinement(Root root) {
		return confinements.computeIfAbsent(root, storage::confinement);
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
			confinements.clear();
			preChecked = null;
		}
	}
}
