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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.update.UpdateTransactionValidator.MutableInputDrift;
import pl.skidam.automodpack_core.utils.BoundedFanOut;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.ForceProfile;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ValidatedSources;
import pl.skidam.automodpack_core.utils.VerifiedFileTransfer;
import pl.skidam.automodpack_core.utils.WindowsLockProbe;
import pl.skidam.automodpack_core.utils.WorkStatus;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The one durable client commit module: applies a reviewed plan or replays the persisted journal. Every apply persists
 * its transaction and ownership receipt before the first mutation and gets one rebuild per drift trigger. A held path
 * stays owed while the rest runs; the journal keeps exactly the owed operations, so a started publication proves every
 * live operation landed. From the first live write on nothing replans or rolls back: a drifted path is written over
 * whatever it holds, and the state-history snapshot taken at the start of the run keeps those bytes.
 *
 * <p>
 * Each live operation is baseline, destination, or drift: still the planned before-state, already this apply's
 * after-state, or neither. A sharing violation while observing or writing the live path is a lock, not drift.
 * {@link UpdatePlan#files()} names CAS retention and history; it is not an apply-time gate.
 */
public final class UpdateCommit {
	private static final Logger LOGGER = LogManager.getLogger(UpdateCommit.class);
	// Receipt, 482 ATM10 jars (1.4 GB) through copyAtomicBatched: Windows 11 NTFS 1 worker 6.6-11.9 s, 2 workers 5.1-7.1 s,
	// 4 workers 6.7-8.1 s; Linux btrfs NVMe (reflinks) 1 worker 220-246 ms, 2 workers 158-165 ms, 4 workers 81-86 ms. Windows
	// copies real bytes and gets slower past two; the reflink gain past two is under 100 ms.
	private static final int MAX_LIVE_INSTALL_WORKERS = 2;
	private final ClientStorage storage;
	private final UpdateJournal journal;
	private final UpdateTransactionValidator validator;
	private final Probe probe;
	private FileCache fileCache;
	private ValidatedSources validatedSources;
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
			if (unpublishedTarget != null && transaction.purpose != UpdateTransaction.Purpose.MODPACK_UPDATE)
				throw new IllegalArgumentException("Only a modpack update transaction carries an unpublished target");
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

	public record Fresh(TransactionSource source, Replan rebuild) {}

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

	public record Deferred(UpdateTransaction transaction, String operation, Path blockedPath, String message, String held) implements Outcome, Blocked {
		public UpdateTransaction.Status status() {
			return UpdateTransaction.Status.DEFERRED_LOCKED;
		}
	}

	public record ReplanRequired(UpdateTransaction transaction, String operation, Path blockedPath, String message) implements Outcome, Blocked {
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
	}
	enum Step {
		JOURNALED, LIVE_APPLIED, PROJECTION_MARKED, PROJECTION_CONVERGED, FINALIZED, COMMITTED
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

	private record Lock(FileEdit operation, Path path, IOException cause) {}
	public UpdateCommit(ClientStorage storage) {
		this(storage, Probe.NONE);
	}

	UpdateCommit(ClientStorage storage, Probe probe) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.journal = new UpdateJournal(storage);
		this.validator = new UpdateTransactionValidator(storage);
		this.probe = Objects.requireNonNull(probe, "probe");
	}

	public UpdatePlan commit(TransactionSource source, Replan rebuild) throws IOException {
		Outcome outcome = run(new Fresh(source, rebuild));
		if (outcome instanceof Applied applied) return applied.transaction().plan();
		if (outcome instanceof ReplanRequired replan) throw new UpdateReplanRequiredException(replan.blockedPath(), replan.message());
		if (outcome instanceof Deferred deferred) throw new UpdateDeferredException(deferred.transaction().transactionId, deferred.blockedPath(), deferred.message());
		throw new IllegalStateException("A fresh commit cannot be idle");
	}

	public Outcome run(Fresh fresh) throws IOException {
		Outcome outcome = apply(fresh.source().build());
		if (!(outcome instanceof ReplanRequired replan) || fresh.rebuild() == null) return outcome;
		LOGGER.warn("The update apply needs a replan: {}; rebuilding the plan from mutable inputs", replan.message());
		// The first attempt's reason is the receipt for why a replan is happening at all; never let the retry swallow it.
		return rebuildOrRefuse(fresh.rebuild(), new Cause(replan.transaction(), replan.blockedPath(), replan.message())).outcome();
	}

	public Outcome run(Recover recover) throws IOException {
		UpdateJournal.Cursor pending = journal.read();
		if (pending == null) return new Idle();
		return withFileCache(() -> recoverPending(pending, recover.rebuild()));
	}

	private Outcome recoverPending(UpdateJournal.Cursor pending, Replan rebuild) throws IOException {
		if (pending.started() || rebuild == null || !validator.mutableInputDrift(pending.transaction(), pending, fileCache).any()) return executeRecovered(pending);
		LOGGER.warn("The pending update's inputs moved after planning; rebuilding the plan from mutable inputs");
		Rebuilt first = rebuildOrRefuse(rebuild, new Cause(pending.transaction(), null, "Pending update input changed after planning"));
		if (first.refused() || !(first.outcome() instanceof ReplanRequired replan)) return first.outcome();
		LOGGER.warn("The rebuilt recovery needs a replan of its own: {}; rebuilding the plan from mutable inputs", replan.message());
		return rebuildOrRefuse(rebuild, new Cause(replan.transaction(), replan.blockedPath(), replan.message())).outcome();
	}

	private record Rebuilt(Outcome outcome, boolean refused) {}

	private Rebuilt rebuildOrRefuse(Replan rebuild, Cause cause) throws IOException {
		try {
			return new Rebuilt(apply(rebuild.rebuild(cause)), false);
		} catch (UpdateReplanRequiredException refused) {
			return new Rebuilt(new ReplanRequired(cause.transaction(), null, refused.changedPath(), refused.getMessage()), true);
		}
	}

	private Outcome apply(Built built) throws IOException {
		UpdateTransaction transaction = built.transaction();
		return ClientStorageMutation.run(storage, () -> withFileCache(() -> {
			UpdateJournal.Cursor fresh = new UpdateJournal.Cursor(transaction, UpdateTransaction.Phase.PLANNED);
			MutableInputDrift drift = validator.mutableInputDrift(transaction, fresh, fileCache);
			validator.validate(transaction, drift, fileCache, validatedSources);
			if (drift.selection()) throw new IOException("Group selection changed after planning for modpack " + transaction.plan().modpackId());
			replacePending();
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
			if (!current.started() && drift.any()) return new ReplanRequired(transaction, null, null, "Pending update input changed after planning");
			validator.validate(transaction, drift, fileCache, validatedSources);
			return executeTransaction(new PhaseTrack(journal, current), null, drift);
		});
	}

	private void replacePending() throws IOException {
		if (Files.exists(storage.repairJournalFile(), LinkOption.NOFOLLOW_LINKS)) throw new IOException("An offline repair must finish before an update can start");
		UpdateJournal.Cursor pending = journal.read();
		if (pending != null && pending.phase() == UpdateTransaction.Phase.COMMITTED) {
			// A crash can land after COMMITTED persisted but before this checkpoint; replaying the tail here records the
			// entry before the record that produced it retires.
			recordStateHistory(pending.transaction());
			journal.retire();
		}
		PublicationSweep.sweepUnpinnedDirectories(storage);
	}

	private Outcome executeTransaction(PhaseTrack track, SelectedModpackTarget knownTarget, MutableInputDrift drift) throws IOException {
		UpdateTransaction transaction = track.cursor.transaction();
		if (transaction.purpose == UpdateTransaction.Purpose.MODPACK_UPDATE) {
			// The copies' ownership record is rewritten before every apply run, recovery replays included, so a crash
			// mid-apply never leaves installed copies unowned; a doc of a run that never applied is inert until it does.
			try {
				GeneratedCopyState.fromCopies(transaction.plan().modpackId(), transaction.plan().packTarget().contentToken(), transaction.selectionDigest(), transaction.plan().generatedCopies()).write(storage);
			} catch (RuntimeException e) {
				throw new IOException("Generated-copy state is invalid", e);
			}
		}
		if (track.cursor.phase() == UpdateTransaction.Phase.COMMITTED) return finalizeCommitted(transaction, knownTarget);
		AtomicReference<FileEdit> current = new AtomicReference<>();
		boolean started = track.cursor.started();
		boolean preserveNewerSelection = started && drift.selection();
		UpdatePlan reviewed = transaction.plan();
		List<Lock> locks;
		ExecutionProofs proofs = new ExecutionProofs(storage.playerRedirects());
		try {
			transaction.resultStatus = null;
			transaction.resultOperation = null;
			transaction.resultPath = null;
			transaction.resultMessage = null;
			locks = applyModpackTransaction(transaction, current, track, preserveNewerSelection, knownTarget, proofs, drift);
			if (locks.isEmpty()) {
				transaction.plan = reviewed;
				transaction.planDigest = UpdateTransaction.planDigest(reviewed);
				track.advance(UpdateTransaction.Phase.COMMITTED);
				probe.reached(Step.COMMITTED);
			}
		} catch (IOException e) {
			FileEdit currentOperation = current.get();
			Path blockedPath = currentOperation == null
					? null
					: FileTrees.resolveConfined(storage.root(currentOperation.root(), overlayPackId(currentOperation, transaction)),
							UpdateTransactionValidator.normalizeOperationPath(currentOperation.relativePath()), "Operation target", UpdateTransactionValidator.rootTrust(currentOperation.root()),
							currentOperation.root() == Root.GAME_DIR ? storage.playerRedirects() : Set.of());
			if (e instanceof UpdateReplanRequiredException replan && blockedPath == null) blockedPath = replan.changedPath();
			if (blockedPath == null && e instanceof FileSystemException fileSystem && fileSystem.getFile() != null && !fileSystem.getFile().isBlank()) blockedPath = Path.of(fileSystem.getFile());
			String operationName = currentOperation == null ? null : currentOperation.operation().name();
			if (e instanceof UpdateReplanRequiredException) {
				recordResult(transaction, track, UpdateTransaction.Status.REPLAN_REQUIRED, operationName, blockedPath, e.getMessage(), e);
				return new ReplanRequired(transaction, operationName, blockedPath, e.getMessage());
			}
			long required = currentOperation == null || currentOperation.operation() == OperationType.DELETE ? 0 : Math.max(0, currentOperation.expectedSize());
			if (StorageConditions.isLockFailure(e, required)) return defer(transaction, track, List.of(new Lock(currentOperation, blockedPath != null ? blockedPath : storage.activeDirectory(), e)));
			IOException classified = StorageConditions.classified(e, required);
			if (classified != e) {
				// No wait fixes it, so it is a failure with the reason the player can act on, never a deferral that restarts.
				e = classified;
				LOGGER.error(e.getMessage());
			}
			recordResult(transaction, track, UpdateTransaction.Status.FAILED, operationName, blockedPath, e.getMessage(), e);
			throw new UpdateExecutionException(operationName, blockedPath, e);
		}
		if (!locks.isEmpty()) return defer(transaction, track, locks);
		// The tail retires the journal, so it sits outside the catch: a failure here would journal a FAILED receipt for a
		// transaction whose journal is already gone, and the next boot would replay a retired apply.
		return finalizeCommitted(transaction, knownTarget);
	}

	private Deferred defer(UpdateTransaction transaction, PhaseTrack track, List<Lock> locks) throws IOException {
		Lock first = locks.get(0);
		String held = WindowsLockProbe.describeHeld(first.path());
		if (held != null) LOGGER.warn("The update is blocked by paths held open by other processes: {}", held);
		String message = (locks.size() == 1 ? "" : locks.size() + " paths are held open, first ") + first.cause().getMessage() + (held == null ? "" : " (held: " + held + ")");
		String operationName = first.operation() == null ? null : first.operation().operation().name();
		recordResult(transaction, track, UpdateTransaction.Status.DEFERRED_LOCKED, operationName, first.path(), message, first.cause());
		return new Deferred(transaction, operationName, first.path(), message, held);
	}

	/**
	 * The one durable commit tail. A receipt publish is a full-state sweep, so it runs at commit start and here, never
	 * per file; a failed one only refuses the next collection.
	 */
	private Outcome finalizeCommitted(UpdateTransaction transaction, SelectedModpackTarget knownTarget) throws IOException {
		if (ProjectionMarker.owed(storage)) ProjectionMarker.settled(storage, transaction.transactionId);
		PublicationSweep.settleLegacyDirectories(storage);
		recordStateHistory(transaction);
		journal.retire();
		if (transaction.purpose == UpdateTransaction.Purpose.MODPACK_REMOVAL) {
			try {
				new ClientGenerationStore(storage).forgetModpack(transaction.plan().modpackId());
			} catch (IOException e) {
				LOGGER.warn("Modpack removal committed, but retained client state cleanup was deferred and can be retried", e);
			}
		}
		try {
			ClientObjectStore.publishOwnership(storage);
		} catch (IOException e) {
			LOGGER.error("Transaction {} committed, but the client object ownership receipt could not be published; content collection stays refused until one publishes", transaction.transactionId, e);
		}
		return new Applied(transaction, scannedChanges());
	}

	/** The checkpoint lands before the journal retires; a replay of the tail records the same single entry. */
	private void recordStateHistory(UpdateTransaction transaction) throws IOException {
		StateHistory.snapshotApplied(storage, transaction.plan(), snapshotKind(transaction), transaction.plan().modpackId(), transaction.transactionId);
	}

	private ClientStateJournal.Kind snapshotKind(UpdateTransaction transaction) throws IOException {
		ClientStateJournal.Kind declared = ClientStateJournal.Kind.parseDeclared(transaction.stateKind);
		if (declared != null) return declared;
		if (transaction.purpose != UpdateTransaction.Purpose.MODPACK_UPDATE) return switch (transaction.purpose) {
			case MODPACK_DEACTIVATION -> ClientStateJournal.Kind.DEACTIVATION;
			case MODPACK_REMOVAL -> ClientStateJournal.Kind.REMOVAL;
			case TIMELINE_RESTORE -> ClientStateJournal.Kind.RESTORE;
			case MODPACK_UPDATE -> throw new IllegalStateException();
		};
		String modpackId = transaction.plan().modpackId();
		boolean seen = ClientStateJournal.open(storage).entries().stream()
				.anyMatch(entry -> entry.modpackId().equals(modpackId) && (entry.kind() == ClientStateJournal.Kind.INSTALL || entry.kind() == ClientStateJournal.Kind.UPDATE));
		return seen ? ClientStateJournal.Kind.UPDATE : ClientStateJournal.Kind.INSTALL;
	}

	private List<Lock> applyModpackTransaction(UpdateTransaction transaction, AtomicReference<FileEdit> current, PhaseTrack track, boolean preserveNewerSelection,
			SelectedModpackTarget knownTarget, ExecutionProofs proofs, MutableInputDrift drift) throws IOException {
		Map<FileEdit, InFlight> preChecked = null;
		if (!track.cursor.started()) {
			if (drift.configuration()) throw new UpdateReplanRequiredException(null, "Client configuration changed after planning the update");
			requireLauncherWritable(transaction, knownTarget);
			preChecked = capturePinnedBytes(transaction, proofs);
		}
		boolean published = track.cursor.published();
		StateHistory.snapshotIfDirty(storage, StateHistory.planPaths(transaction.plan()), ClientStateJournal.Kind.LIVE, transaction.plan().modpackId(), transaction.transactionId,
				transaction.plan());
		if (!track.cursor.started()) track.advance(UpdateTransaction.Phase.PREPARING);
		List<Lock> owed = List.of();
		if (!published) {
			WorkStatus.phase(WorkStatus.Phase.APPLYING);
			owed = applyOperations(transaction, current, proofs, preChecked);
			current.set(null);
		}
		applyOverlayTombstones(transaction, knownTarget);
		if (!published) {
			probe.reached(Step.LIVE_APPLIED);
			if (!owed.isEmpty()) return owed;
		}
		if (!published) track.advance(UpdateTransaction.Phase.PROJECTED);
		// PROJECTED is durable only after every live operation landed and before the first projection write, so a
		// replay never writes a landed file again (an editable one is the player's).
		// A journal of an older version proved its publication only by these directories; PROJECTED is durable now.
		PublicationSweep.settleLegacyDirectories(storage);
		WorkStatus.phase(WorkStatus.Phase.FINISHING);
		List<Lock> held = convergeProjection(transaction);
		if (!held.isEmpty()) return held;
		finalizeModpackState(transaction, preserveNewerSelection, knownTarget);
		probe.reached(Step.FINALIZED);
		return List.of();
	}

	private enum InFlight {
		BASELINE, DESTINATION, DRIFT
	}

	private Map<FileEdit, InFlight> capturePinnedBytes(UpdateTransaction transaction, ExecutionProofs proofs) throws IOException {
		Map<FileEdit, InFlight> states = new IdentityHashMap<>();
		for (FileEdit operation : transaction.plan().operations()) {
			Path live = resolve(operation, transaction, proofs);
			InFlight state = inFlight(live, operation);
			if (state == InFlight.DRIFT)
				throw new UpdateReplanRequiredException(live, (operation.root() == Root.OVERLAY ? "Client overlay" : "Game-directory")
						+ (operation.expectedExistingHash() == null ? " target appeared after planning: " : " target changed after planning: ") + live);
			states.put(operation, state);
			if (state == InFlight.DESTINATION || operation.expectedExistingHash() == null) continue;
			Path object = storage.objectFile(operation.expectedExistingHash().toLowerCase(Locale.ROOT));
			long size = Files.size(live);
			if (!FileIntegrity.matchesNamed(object, size, operation.expectedExistingHash(), fileCache))
				VerifiedFileTransfer.copyAtomicImmutable(live, object, size, operation.expectedExistingHash(), fileCache);
		}
		return states;
	}

	private InFlight inFlight(Path live, FileEdit operation) throws IOException {
		FileCache.StatSnapshot snapshot;
		try {
			snapshot = FileCache.statSnapshot(live);
		} catch (NoSuchFileException e) {
			snapshot = null;
		}
		boolean atDestination = operation.operation() == OperationType.DELETE
				? snapshot == null
				: snapshot != null && FileIntegrity.observeNamed(live, operation.expectedSize(), operation.expectedHash(), fileCache);
		// The destination wins a tie: an operation whose target already holds its after-state is complete, whatever its
		// baseline was. Its before-bytes are either pinned by the attempt that moved them or are the destination object.
		if (atDestination) return InFlight.DESTINATION;
		if (operation.expectedExistingHash() == null) return snapshot == null ? InFlight.BASELINE : InFlight.DRIFT;
		return snapshot != null && snapshot.isTrackedRegularFile() && FileIntegrity.observe(live, snapshot.size(), operation.expectedExistingHash(), fileCache) ? InFlight.BASELINE : InFlight.DRIFT;
	}

	private record LiveInstallTask(FileEdit operation, Path target) {}

	private record LiveInstallOutcome(FileEdit operation, Path target, boolean touched, String scannedChange, Lock lock, IOException failure) {}

	/** Lands every owed live operation; installs before deletes, a drifted path is written over, and a held path stays owed. */
	private List<Lock> applyOperations(UpdateTransaction transaction, AtomicReference<FileEdit> current, ExecutionProofs proofs, Map<FileEdit, InFlight> preChecked) throws IOException {
		List<FileEdit> owed = new ArrayList<>();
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
					Path target = resolve(op, transaction, proofs);
					if (!batchTargets.add(target)) break;
					InFlight prior = preChecked == null ? null : preChecked.get(op);
					if (prior != InFlight.DESTINATION && (prior != null || inFlight(target, op) != InFlight.DESTINATION)) batch.add(new LiveInstallTask(op, target));
					index++;
				}
				int done = index - batch.size();
				if (batch.size() >= 4) {
					applyLiveInstallsParallel(batch, current, owed, locks, touchedDirectories, installedCache, done, operations.size());
				} else {
					for (LiveInstallTask task : batch) {
						WorkStatus.progress(++done, operations.size());
						current.set(task.operation());
						IOException failure = mergeInstall(installLive(task.operation(), task.target()), owed, locks, touchedDirectories, installedCache);
						if (failure != null) throw failure;
					}
				}
			}
			for (; index < operations.size(); index++) {
				FileEdit operation = operations.get(index);
				WorkStatus.progress(index + 1, operations.size());
				current.set(operation);
				Path target = resolve(operation, transaction, proofs);
				try {
					InFlight prior = preChecked == null ? null : preChecked.get(operation);
					if (prior == InFlight.DESTINATION || (prior == null && inFlight(target, operation) == InFlight.DESTINATION)) continue;
					if (operation.operation() == OperationType.DELETE) {
						probe.beforeWrite(target);
						Files.delete(target);
						if (target.getParent() != null) touchedDirectories.add(target.getParent());
						FileTrees.pruneEmptyAncestors(target, storage.root(operation.root(), overlayPackId(operation, transaction)));
						proofs.removed(operation.root(), overlayPackId(operation, transaction), target);
						probe.afterRemoval(target);
						String path = UpdateTransactionValidator.normalizeOperationPath(operation.relativePath());
						if (operation.root() == Root.GAME_DIR && ModpackPathPolicy.isModPath(path)) scannedChanges.add("deleted " + path);
					} else {
						IOException failure = mergeInstall(installLive(operation, target), owed, locks, touchedDirectories, installedCache);
						if (failure != null) throw failure;
					}
				} catch (IOException e) {
					long required = operation.operation() == OperationType.DELETE ? 0 : Math.max(0, operation.expectedSize());
					if (!StorageConditions.isLockFailure(e, required)) throw StorageConditions.classified(e, required);
					locks.add(new Lock(operation, target, e));
					owed.add(operation);
				}
			}
		} finally {
			if (!installedCache.isEmpty() && fileCache != null) {
				try {
					fileCache.overwriteCacheBatch(installedCache);
				} catch (IOException batchFailure) {
					for (Map.Entry<Path, String> entry : installedCache.entrySet()) {
						try {
							fileCache.overwriteCache(entry.getKey(), entry.getValue());
						} catch (IOException ignored) {
						}
					}
				}
			}
			for (Path directory : touchedDirectories) {
				if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) FileTrees.forceDirectory(directory);
			}
		}
		transaction.plan = transaction.plan().withOperations(owed);
		transaction.planDigest = UpdateTransaction.planDigest(transaction.plan);
		return locks;
	}

	private boolean parallelLiveInstalls() {
		if (!probe.parallelSafe() || Runtime.getRuntime().availableProcessors() < 2) return false;
		try {
			return ForceProfile.isNotRotationalStore(storage.gameDirectory());
		} catch (RuntimeException e) {
			return false;
		}
	}

	private LiveInstallOutcome installLive(FileEdit operation, Path target) {
		try {
			probe.beforeWrite(target);
			boolean written = VerifiedFileTransfer.copyAtomicBatched(storage.objectFile(operation.expectedHash()), target, operation.expectedSize(), operation.expectedHash(), fileCache,
					validatedSources);
			String path = UpdateTransactionValidator.normalizeOperationPath(operation.relativePath());
			String scannedChange = operation.root() == Root.GAME_DIR && ModpackPathPolicy.isModPath(path) ? "wrote " + path : null;
			return new LiveInstallOutcome(operation, target, written, scannedChange, null, null);
		} catch (IOException e) {
			long required = Math.max(0, operation.expectedSize());
			if (!StorageConditions.isLockFailure(e, required)) return new LiveInstallOutcome(operation, target, false, null, null, StorageConditions.classified(e, required));
			return new LiveInstallOutcome(operation, target, false, null, new Lock(operation, target, e), null);
		}
	}

	private IOException mergeInstall(LiveInstallOutcome outcome, List<FileEdit> owed, List<Lock> locks, Set<Path> touchedDirectories, Map<Path, String> installedCache) {
		if (outcome.failure() != null) return outcome.failure();
		if (outcome.lock() != null) {
			locks.add(outcome.lock());
			owed.add(outcome.operation());
			return null;
		}
		if (outcome.touched() && outcome.target().getParent() != null) touchedDirectories.add(outcome.target().getParent());
		installedCache.put(outcome.target(), outcome.operation().expectedHash());
		if (outcome.scannedChange() != null) scannedChanges.add(outcome.scannedChange());
		return null;
	}

	private void applyLiveInstallsParallel(List<LiveInstallTask> batch, AtomicReference<FileEdit> current, List<FileEdit> owed, List<Lock> locks, Set<Path> touchedDirectories,
			Map<Path, String> installedCache, int doneBefore, int total) throws IOException {
		AtomicBoolean abort = new AtomicBoolean();
		AtomicInteger done = new AtomicInteger(doneBefore);
		List<LiveInstallOutcome> outcomes = BoundedFanOut.map("AutoModpackLiveInstall", Math.min(MAX_LIVE_INSTALL_WORKERS, Runtime.getRuntime().availableProcessors()), batch, task -> {
			if (abort.get()) return null;
			LiveInstallOutcome outcome = installLive(task.operation(), task.target());
			if (outcome.lock() == null && outcome.failure() == null) WorkStatus.progress(done.incrementAndGet(), total);
			if (outcome.failure() != null) abort.set(true);
			return outcome;
		});
		LiveInstallOutcome firstFailure = null;
		for (LiveInstallOutcome outcome : outcomes) {
			if (outcome == null) continue;
			IOException failure = mergeInstall(outcome, owed, locks, touchedDirectories, installedCache);
			if (failure != null && firstFailure == null) firstFailure = outcome;
		}
		if (firstFailure != null) {
			current.set(firstFailure.operation());
			throw firstFailure.failure();
		}
	}

	/**
	 * Converges active/ onto the plan's whole final projection, never an operation diff, so a stacked plan or a replay
	 * from any crash point ends in the same tree. A held path keeps the marker dirty, so no gate loads a mixed tree.
	 */
	private List<Lock> convergeProjection(UpdateTransaction transaction) throws IOException {
		List<ProjectionMarker.Row> target = ProjectionConvergence.targetRows(transaction.plan());
		ProjectionConvergence.Result result = new ProjectionConvergence(storage, fileCache, new ProjectionConvergence.Writes() {
			@Override
			public void beforeWrite(Path target) throws IOException {
				probe.beforeWrite(target);
			}

			@Override
			public void marked() throws IOException {
				probe.reached(Step.PROJECTION_MARKED);
			}

			@Override
			public boolean parallelSafe() {
				return probe == Probe.NONE || probe.parallelSafe();
			}
		}, validatedSources).converge(transaction.transactionId, target, projectionHints(transaction, target));
		if (result.changed() && ProjectionAvailability.scanned(storage.gameDirectory()) && !scannedChanges.contains(PROJECTION_SCANNED_CHANGE)) scannedChanges.add(PROJECTION_SCANNED_CHANGE);
		if (!result.converged()) return result.held().stream().map(held -> new Lock(null, held.path(), held.cause())).toList();
		if (target.isEmpty()) ProjectionConvergence.deleteEmptyActiveDirectory(storage);
		probe.reached(Step.PROJECTION_CONVERGED);
		return List.of();
	}

	/** The objects current projection files are expected to be: an untouched target object, or a touched path's baseline; anything else answers from its cache record. */
	private static Map<String, String> projectionHints(UpdateTransaction transaction, List<ProjectionMarker.Row> target) throws IOException {
		Map<String, String> hints = new HashMap<>();
		for (ProjectionMarker.Row row : target) hints.put(row.path(), row.sha1());
		for (FileEdit file : transaction.plan().files()) {
			if (file.root() != Root.PROJECTION || !file.hasWork()) continue;
			String path = UpdateTransactionValidator.normalizeOperationPath(file.relativePath());
			if (file.after() != null) hints.remove(path);
			else if (file.expectedExistingHash() != null) hints.put(path, file.expectedExistingHash());
		}
		return hints;
	}

	private void finalizeModpackState(UpdateTransaction transaction, boolean preserveNewerSelection, SelectedModpackTarget knownTarget) throws IOException {
		storage.clearPendingInstall();
		if (transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE) {
			applyLauncherSwitch(transaction, null);
			InstanceTree target = ClientStateJournal.open(storage).tree(HashUtils.normalizeSha1(transaction.restoreTreeSha1));
			ClientGenerationStore generations = new ClientGenerationStore(storage);
			if (generations.reconcileActiveClaim(target.identity())) generations.reconcileProjectionOwnership();
			GeneratedCopyState.rebuildActive(storage);
			return;
		}
		SelectedModpackTarget resolved = knownTarget != null ? knownTarget : validator.resolvedTarget(transaction, validator.targetDocument(transaction));
		if (transaction.plan().plannedClientConfig() != null && !preserveNewerSelection)
			try {
				ClientConfigJsons.ClientConfigFieldsV3 stored = TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
						.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
				TomlConfigs.save(storage.clientConfigFile(), stored.rebase(transaction.expectedClientConfig, transaction.plan().plannedClientConfig()),
						ClientConfigJsons.ClientConfigFieldsV3.class, ClientConfigJsons.ClientConfigFieldsV3::new);
			} catch (IOException e) {
				throw new ConfigTools.ConfigException("Failed to save client configuration", e);
			}
		applyLauncherSwitch(transaction, resolved);
		if (transaction.purpose == UpdateTransaction.Purpose.MODPACK_UPDATE) {
			storage.writeActiveState(resolved.document(), resolved.selection().intent());
		} else if (transaction.purpose == UpdateTransaction.Purpose.MODPACK_REMOVAL) {
			GeneratedCopyState.prune(storage,
					state -> state.modpackId().equals(transaction.plan().modpackId()) && state.contentToken().equals(transaction.plan().packTarget().contentToken()));
			storage.clearActiveState();
		} else {
			storage.clearActiveState();
		}
	}

	private void applyLauncherSwitch(UpdateTransaction transaction, SelectedModpackTarget resolved) throws IOException {
		LauncherVersionSwapper.Switch launcherSwitch = transaction.plan().launcherSwitch(resolved == null ? null : resolved.flatTarget());
		if (launcherSwitch != null && LauncherVersionSwapper.apply(launcherSwitch, storage.gameDirectory())) scannedChanges.add("wrote launcher metadata");
	}

	private void requireLauncherWritable(UpdateTransaction transaction, SelectedModpackTarget knownTarget) throws IOException {
		SelectedModpackTarget resolved = transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE
				? null
				: knownTarget != null ? knownTarget : validator.resolvedTarget(transaction, validator.targetDocument(transaction));
		LauncherVersionSwapper.Switch launcherSwitch = transaction.plan().launcherSwitch(resolved == null ? null : resolved.flatTarget());
		if (launcherSwitch == null) return;
		try {
			LauncherVersionSwapper.requireWritable(launcherSwitch, storage.gameDirectory());
		} catch (IOException e) {
			throw new UpdateReplanRequiredException(null, "Launcher metadata for the planned version switch is unusable: " + e.getMessage(), e);
		}
	}

	private void recordResult(UpdateTransaction transaction, PhaseTrack track, UpdateTransaction.Status status, String operationName, Path blockedPath, String message, IOException cause)
			throws IOException {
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

	private void applyOverlayTombstones(UpdateTransaction transaction, SelectedModpackTarget knownTarget) throws IOException {
		if (transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE) {
			InstanceTree target = ClientStateJournal.open(storage).tree(HashUtils.normalizeSha1(transaction.restoreTreeSha1));
			Map<String, Set<String>> wanted = new TreeMap<>();
			for (InstanceTree.Tombstone tombstone : target.identity().tombstones()) wanted.put(tombstone.modpackId(), new TreeSet<>(tombstone.deletedPaths()));
			Set<String> packs = new TreeSet<>(new ClientGenerationStore(storage).installedPackIds());
			packs.addAll(wanted.keySet());
			for (String packId : packs) storage.writeOverlayState(packId, wanted.getOrDefault(packId, Set.of()));
			return;
		}
		if (transaction.purpose != UpdateTransaction.Purpose.MODPACK_UPDATE) return;
		String modpackId = transaction.plan().modpackId();
		SelectedModpackTarget resolved = knownTarget != null ? knownTarget : validator.resolvedTarget(transaction, validator.targetDocument(transaction));
		ModpackJsons.ModpackContentFields target = resolved.flatTarget();
		storage.writeOverlayState(modpackId, UpdatePlanner.retainedTombstones(storage.readOverlayState(modpackId).deletedPaths, target));
	}

	private static String overlayPackId(FileEdit operation, UpdateTransaction transaction) {
		if (operation.root() != Root.OVERLAY) return transaction.plan().modpackId();
		return !operation.overlayPackId().isEmpty() ? operation.overlayPackId() : transaction.plan().modpackId();
	}

	private Path resolve(FileEdit operation, UpdateTransaction transaction, ExecutionProofs proofs) throws IOException {
		Path rootPath = storage.root(operation.root(), overlayPackId(operation, transaction));
		return proofs.under(operation.root(), rootPath).resolve(UpdateTransactionValidator.normalizeOperationPath(operation.relativePath()), "Operation target");
	}

	private final class ExecutionProofs {
		private final Map<Path, FileTrees.Confinement> byRoot = new HashMap<>();
		private final Set<Path> playerRedirects;
		private ExecutionProofs(Set<Path> playerRedirects) {
			this.playerRedirects = Set.copyOf(playerRedirects);
		}

		private FileTrees.Confinement under(Root root, Path rootPath) {
			return byRoot.computeIfAbsent(rootPath.toAbsolutePath().normalize(),
					normalized -> FileTrees.Confinement.under(normalized, UpdateTransactionValidator.rootTrust(root), root == Root.GAME_DIR ? playerRedirects : Set.of()));
		}

		private void removed(Root root, String packId, Path target) {
			FileTrees.Confinement confinement = byRoot.get(storage.root(root, packId).toAbsolutePath().normalize());
			if (confinement != null) confinement.invalidate(target);
		}
	}

	private <T> T withFileCache(ClientStorageMutation.Operation<T> work) throws IOException {
		if (fileCache != null) return work.run();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			fileCache = cache;
			validatedSources = new ValidatedSources(cache);
			try {
				return work.run();
			} finally {
				fileCache = null;
				validatedSources = null;
			}
		}
	}
}
