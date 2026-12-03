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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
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
import pl.skidam.automodpack_core.update.UpdatePlan.Operation;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.ForceProfile;
import pl.skidam.automodpack_core.utils.ValidatedSources;
import pl.skidam.automodpack_core.utils.VerifiedFileTransfer;
import pl.skidam.automodpack_core.utils.WindowsLockProbe;
import pl.skidam.automodpack_core.utils.WorkStatus;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The one durable client commit module: applies a reviewed plan or replays the persisted journal. Every apply - fresh,
 * recovered, rebuilt - goes through these doors, so the durability ordering (transaction persisted and ownership receipt
 * published before the first mutation), the replan budget, and the defer receipt are facts of this module instead of
 * choreography each caller re-derives.
 *
 * <p>
 * Every apply is best effort and rolls forward. Before the first live write a drifted input replans: the plan no longer
 * describes what the player approved. From the first write on nothing replans or rolls back. Each live operation that
 * has not landed is written over whatever its path holds - the state history snapshot taken at the start of every run
 * keeps those bytes - and a path some process holds open stays owed while the rest of the transaction runs. The journal
 * then keeps exactly the operations still owed, and the projection is published only once none are left, so a started
 * publication proves every live operation landed, the invariant journals of earlier versions share. A file that changes
 * after its operation landed is therefore never this module's business again: reconciliation keeps an editable file as
 * the player's edit and resets a pack-owned one. An action started while another is still owed plans on top of it, and
 * replacing the owed journal needs no gate: the replacement rebuilds the working directories and inherits its deletes.
 *
 * <p>
 * The replan budget: a rebuild at a drift trigger gets one apply, and that apply's own replan-required result is
 * terminal. Callers supply the rebuild as {@link Replan} - the rebuild is policy (the session gates it on the player's
 * review, boot gates it on outcome compatibility), the budget never is. A null {@link Replan} makes every drift
 * terminal, which is the helper process's spelling. A rebuild that refuses comes back as data through
 * {@link #rebuildOrRefuse} no matter which door asked for it, so one callback has exactly one error convention.
 *
 * <p>
 * Each live operation is baseline, destination, or drift: still the planned before-state, already this apply's
 * after-state, or neither. A sharing violation while observing or writing the live path is a lock, not drift: the
 * operation stays owed and the helper or the next boot retries it. {@link UpdatePlan#baselineCaptures()} names CAS
 * retention and history; it is not an apply-time gate.
 */
public final class UpdateCommit {
	private static final Logger LOGGER = LogManager.getLogger(UpdateCommit.class);
	private static final int MAX_LIVE_INSTALL_WORKERS = 2;

	private final ClientStorage storage;
	private final UpdateJournal journal;
	private final UpdateTransactionValidator validator;
	private final Probe probe;
	private FileCache fileCache;
	/** The sources this apply has already proved, valid for the one transaction its cache lifetime covers. */
	private ValidatedSources validatedSources;
	/** The loader-scanned paths this committer changed, in order: a boot that does not relaunch after them names them. */
	private final List<String> scannedChanges = new ArrayList<>();
	/** The scanned change of a projection a directory-scanning loader took before preload. */
	static final String PROJECTION_SCANNED_CHANGE = "changed the modpack projection";

	/** The loader-scanned paths every run of this committer changed so far, a failed one's included. */
	public List<String> scannedChanges() {
		return List.copyOf(scannedChanges);
	}

	/** A transaction to apply now. {@code unpublishedTarget} names the target document when it is not yet in the generation store; null otherwise. */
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

	/** Supplies the transaction to apply. Called once per apply attempt, so per-attempt object pinning rides it. */
	@FunctionalInterface
	public interface TransactionSource {
		Built build() throws IOException;
	}

	/** Why a rebuild is being asked for: the transaction the attempt ended with, and its failure facts. Never a null transaction. */
	public record Cause(UpdateTransaction transaction, Path blockedPath, String message) {}

	/** Rebuilds the plan from mutable inputs; the caller owns the review or compatibility gate the rebuild must pass. */
	@FunctionalInterface
	public interface Replan {
		Built rebuild(Cause cause) throws IOException;
	}

	/** One apply request: a fresh transaction, or a replay of the persisted journal. */
	public record Fresh(TransactionSource source, Replan rebuild) {}
	public record Recover(Replan rebuild) {}

	/** Nothing was pending; for recovery policy this is the same as applied - there is nothing left to do. */
	public record Idle() implements Outcome {
		public UpdateTransaction.Status status() {
			return UpdateTransaction.Status.SUCCESS;
		}
	}

	/** The transaction landed whole. {@code scannedChanges}: the {@code mods/} files and launcher metadata this committer changed, which a running loader scanned before it. */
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

	/** The transaction an attempt ended with and the facts of why it did not apply, shared by both blocked outcomes. */
	public sealed interface Blocked permits Deferred, ReplanRequired {
		UpdateTransaction transaction();

		String operation();

		Path blockedPath();

		String message();

		/** The lock probe's holder receipt, or null when this outcome captured none. */
		String held();
	}

	public sealed interface Outcome permits Applied, Deferred, ReplanRequired, Idle {
		/** The journal status spelling of this outcome, for the receipts logs and policy code already speak. */
		UpdateTransaction.Status status();

		/** Whether the attempt is over: nothing is left to apply and nothing left to rebuild. */
		default boolean settled() {
			return this instanceof Applied || this instanceof Idle;
		}
	}

	/** The durable steps of one apply, in order; the test probe crashes between them. */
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

		/** Called after a live delete and its empty-directory pruning landed; a test uses it to swap a proven prefix. */
		default void afterRemoval(Path target) throws IOException {}

		/**
		 * Whether these hooks may be called from the projection's bounded install pool. A hook that crashes or records a
		 * global order keeps the sequential path; production's no-op probe allows the pool.
		 */
		default boolean parallelSafe() {
			return false;
		}
	}

	/** A path some process held open, and the operation that owes it; a null operation is a path of the projection convergence. */
	private record Lock(Operation operation, Path path, IOException cause) {}

	public UpdateCommit(ClientStorage storage) {
		this(storage, Probe.NONE);
	}

	UpdateCommit(ClientStorage storage, Probe probe) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.journal = new UpdateJournal(storage);
		this.validator = new UpdateTransactionValidator(storage);
		this.probe = Objects.requireNonNull(probe, "probe");
	}

	/**
	 * The reviewed-commit door: applies the plan, rebuilds once on drift, and returns the plan that durably applied.
	 * Throws {@link UpdateExecutionException} after journaling a FAILED receipt, {@link UpdateReplanRequiredException} when
	 * the apply exhausts its rebuild, {@link UpdateDeferredException} when a held file keeps part of the apply owed, and
	 * {@link IOException} for physical trouble.
	 */
	public UpdatePlan commit(TransactionSource source, Replan rebuild) throws IOException {
		Outcome outcome = run(new Fresh(source, rebuild));
		if (outcome instanceof Applied applied) return applied.transaction().plan();
		if (outcome instanceof ReplanRequired replan) throw new UpdateReplanRequiredException(replan.blockedPath(), replan.message());
		if (outcome instanceof Deferred deferred) throw new UpdateDeferredException(deferred.transaction().transactionId, deferred.blockedPath(), deferred.message());
		throw new IllegalStateException("A fresh commit cannot be idle");
	}

	/** Applies a fresh transaction, replanning once at the first drift; a replan-required result past that rebuild is data, and {@link #commit} is the door that turns it into an exception. */
	public Outcome run(Fresh fresh) throws IOException {
		Outcome outcome = apply(fresh.source().build());
		if (!(outcome instanceof ReplanRequired replan) || fresh.rebuild() == null) return outcome;
		LOGGER.warn("The update apply needs a replan: {}; rebuilding the plan from mutable inputs", replan.message());
		// The first attempt's reason is the receipt for why a replan is happening at all; never let the retry swallow it.
		return rebuildOrRefuse(fresh.rebuild(), new Cause(replan.transaction(), replan.blockedPath(), replan.message())).outcome();
	}

	/**
	 * Replays the persisted journal. Before its first live write a drifted journal may be rebuilt twice - once for the
	 * drift the replay found, once for a drift the rebuilt apply found - and a started one is only ever rolled forward.
	 * The journal is read once and replayed under the mutation lock, which every replay re-validates against the live
	 * tree, so the read never needs to be a second one. Every blocked or replan-required outcome is returned as data.
	 */
	public Outcome run(Recover recover) throws IOException {
		UpdateJournal.Cursor pending = journal.read();
		if (pending == null) return new Idle();
		return withFileCache(cache -> recoverPending(pending, recover.rebuild()));
	}

	/** One recovery pass: the advisory drift trigger runs unlocked, so a rebuild is never spent on an input that already moved; the authoritative re-check lives in {@link #executeRecovered}. */
	private Outcome recoverPending(UpdateJournal.Cursor pending, Replan rebuild) throws IOException {
		if (pending.started() || rebuild == null || !replanRequired(pending)) return executeRecovered(pending);
		LOGGER.warn("The pending update's inputs moved after planning; rebuilding the plan from mutable inputs");
		Rebuilt first = rebuildOrRefuse(rebuild, new Cause(pending.transaction(), null, "Pending update input changed after planning"));
		if (first.refused() || !(first.outcome() instanceof ReplanRequired replan)) return first.outcome();
		LOGGER.warn("The rebuilt recovery needs a replan of its own: {}; rebuilding the plan from mutable inputs", replan.message());
		return rebuildOrRefuse(rebuild, new Cause(replan.transaction(), replan.blockedPath(), replan.message())).outcome();
	}

	/** One rebuild's answer, and whether the caller refused to produce a plan at all - a refusal no second rebuild can improve on. */
	private record Rebuilt(Outcome outcome, boolean refused) {}

	/** The one error convention of the rebuild callback: a refusal is terminal and comes back as data, whoever asked for the rebuild. */
	private Rebuilt rebuildOrRefuse(Replan rebuild, Cause cause) throws IOException {
		try {
			return new Rebuilt(apply(rebuild.rebuild(cause)), false);
		} catch (UpdateReplanRequiredException refused) {
			// The reviewed or compatible outcome no longer holds, and only the next fresh review can re-approve it.
			return new Rebuilt(new ReplanRequired(cause.transaction(), null, refused.changedPath(), refused.getMessage()), true);
		}
	}

	/** The fresh-apply path: validate, settle whatever was pending, persist this journal, then execute it. */
	private Outcome apply(Built built) throws IOException {
		UpdateTransaction transaction = built.transaction();
		return ClientStorageMutation.run(storage, () -> withFileCache(cache -> {
			UpdateJournal.Cursor fresh = new UpdateJournal.Cursor(transaction, UpdateTransaction.Phase.PLANNED);
			validator.validate(transaction, built.unpublishedTarget(), fresh, cache, validatedSources);
			verifySelectionUnchanged(fresh);
			replacePending();
			journal.write(transaction);
			// Receipt before the first mutation: other processes sharing the store see this instance only through
			// its ownership receipt, so the journaled plan's objects must be pinned by name before apply runs.
			ClientObjectStore.publishOwnership(storage);
			probe.reached(Step.JOURNALED);
			// The fresh target is already resolved and validated; the apply gates reuse it instead of rebuilding the
			// generation document from the journal it just wrote.
			return executeTransaction(new PhaseTrack(journal, fresh), built.unpublishedTarget());
		}));
	}

	/**
	 * The replay path: re-reads the journal inside the mutation lock so if another process (such as the detached
	 * update helper) already finished and retired the transaction while we waited on the lock, we do not re-run it.
	 */
	private Outcome executeRecovered(UpdateJournal.Cursor pending) throws IOException {
		return ClientStorageMutation.run(storage, () -> {
			UpdateJournal.Cursor current = journal.read();
			if (current == null) return new Idle();
			if (!current.started() && replanRequired(current)) return new ReplanRequired(current.transaction(), null, null, "Pending update input changed after planning");
			validator.validate(current.transaction(), null, current, fileCache, validatedSources);
			if (!current.started()) verifySelectionUnchanged(current);
			return executeTransaction(new PhaseTrack(journal, current), null);
		});
	}

	/**
	 * A fresh action replaces whatever is pending. A committed journal only lacks its tail, which runs here; any other one
	 * was planned on top of, so its working directories are settled and the new journal takes over what it still owed.
	 */
	private void replacePending() throws IOException {
		if (Files.exists(storage.repairJournalFile(), LinkOption.NOFOLLOW_LINKS)) throw new IOException("An offline repair must finish before an update can start");
		UpdateJournal.Cursor pending = journal.read();
		if (pending != null && pending.phase() == UpdateTransaction.Phase.COMMITTED) {
			// A crash can land after the COMMITTED phase persisted but before its state-history checkpoint; replaying the tail here
			// records the entry before the record that produced it retires.
			recordStateHistory(pending.transaction());
			journal.retire();
		}
		PublicationSweep.sweepUnpinnedDirectories(storage);
	}

	private Outcome executeTransaction(PhaseTrack track, SelectedModpackTarget knownTarget) throws IOException {
		UpdateTransaction transaction = track.transaction();
		if (transaction.purpose == UpdateTransaction.Purpose.MODPACK_UPDATE)
			// The copies' ownership record is rewritten before every apply run, recovery replays included, so a crash
			// mid-apply never leaves installed copies unowned; a doc of a run that never applied is inert until it does.
			GeneratedCopyState.fromCopies(transaction.plan().modpackId(), transaction.plan().packTarget().contentToken(), transaction.selectionDigest(), transaction.plan().generatedCopies()).write(storage);
		if (track.phase() == UpdateTransaction.Phase.COMMITTED) return finalizeCommitted(transaction, knownTarget);
		AtomicReference<Operation> current = new AtomicReference<>();
		boolean started = track.started();
		boolean preserveNewerSelection = started && validator.mutableInputDrift(transaction, track.cursor(), fileCache).selection();
		UpdatePlan reviewed = transaction.plan();
		List<Lock> locks;
		ExecutionProofs proofs = new ExecutionProofs(storage.playerRedirects());
		try {
			transaction.resultStatus = null;
			transaction.resultOperation = null;
			transaction.resultPath = null;
			transaction.resultMessage = null;
			locks = applyModpackTransaction(transaction, current, track, preserveNewerSelection, knownTarget, proofs);
			if (locks.isEmpty()) {
				// Only an owed journal is trimmed; the one that lands whole keeps the plan this run was handed.
				transaction.plan = reviewed;
				track.advance(UpdateTransaction.Phase.COMMITTED);
				probe.reached(Step.COMMITTED);
			}
		} catch (IOException e) {
			Operation currentOperation = current.get();
			Path blockedPath = currentOperation == null ? null : resolve(currentOperation, transaction);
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

	/** The defer receipt: the journal keeps what is still owed and names the first held path, so every later boot re-announces who held the update. */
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
	 * The one durable commit tail, shared by the live path and the recovery of a crash after the COMMITTED phase
	 * persisted: drop the working directories, checkpoint the state history, retire the journal, and refresh the
	 * ownership receipt. The receipt published at commit start names every object the journal pinned, and retiring it
	 * is the only reference loss since, so the stale on-disk receipt protected everything until this refresh replaces
	 * it with exactly the durable set. A publish is a full-state sweep whose cost tracks durable history, not the
	 * files this update changed (pinned by {@code ClientObjectStoreTest.referenceSweepStaysCheapOnATwoHundredEntryJournal}),
	 * so a commit publishes at its start and here, and never per file. The publish is bookkeeping and stays out of the
	 * failure path: it runs under
	 * the lock, every collection republishes it before deleting anything, so a failed one only makes the next collection
	 * refuse, while failing a committed apply here would report a failure over bytes that already landed.
	 */
	private Outcome finalizeCommitted(UpdateTransaction transaction, SelectedModpackTarget knownTarget) throws IOException {
		// P2: the converged tree is loadable from the moment the transaction it belongs to committed; a replayed tail settles it again.
		if (ProjectionState.owed(storage)) ProjectionState.settled(storage, transaction.transactionId);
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

	/**
	 * The instance state history entry of a committed transaction: one complete checkpoint of every tracked file plus
	 * the changes and before-state captures that produced it. The append lands before the transaction record retires,
	 * and {@link StateHistory#snapshotApplied} records nothing when the history head already holds this tree, so a crash
	 * between append and retirement replays to the same single entry and the checkpoint is always durable before the
	 * record that produced it can be forgotten.
	 */
	private void recordStateHistory(UpdateTransaction transaction) throws IOException {
		StateHistory.snapshotApplied(storage, transaction.plan(), snapshotKind(transaction), transaction.plan().modpackId(), transaction.transactionId);
	}

	private void snapshotBefore(UpdateTransaction transaction) throws IOException {
		StateHistory.snapshotIfDirty(storage, StateHistory.planPaths(transaction.plan()), ClientStateJournal.Kind.LIVE, transaction.plan().modpackId(), transaction.transactionId,
				transaction.plan());
	}

	private ClientStateJournal.Kind snapshotKind(UpdateTransaction transaction) throws IOException {
		ClientStateJournal.Kind declared = ClientStateJournal.Kind.parseDeclared(transaction.stateKind);
		if (declared != null) return declared;
		return switch (transaction.purpose) {
			case MODPACK_UPDATE -> {
				String modpackId = transaction.plan().modpackId();
				boolean seen = ClientStateJournal.open(storage).entries().stream()
						.anyMatch(entry -> entry.modpackId().equals(modpackId) && (entry.kind() == ClientStateJournal.Kind.INSTALL || entry.kind() == ClientStateJournal.Kind.UPDATE));
				yield seen ? ClientStateJournal.Kind.UPDATE : ClientStateJournal.Kind.INSTALL;
			}
			case MODPACK_DEACTIVATION -> ClientStateJournal.Kind.DEACTIVATION;
			case MODPACK_REMOVAL -> ClientStateJournal.Kind.REMOVAL;
			case TIMELINE_RESTORE -> ClientStateJournal.Kind.RESTORE;
		};
	}

	/**
	 * The modpack apply sequence: the pre-mutation gates and pins, the live operations still owed, the tombstone step,
	 * the durable PROJECTED phase, the projection convergence, and durable finalization. PROJECTED is persisted only
	 * once every live operation landed and before the first projection write, so a replay of a published journal never
	 * writes a live file again (#580: a landed editable file is the player's). Returns the held paths that keep the
	 * transaction owed.
	 */
	private List<Lock> applyModpackTransaction(UpdateTransaction transaction, AtomicReference<Operation> current, PhaseTrack track, boolean preserveNewerSelection,
			SelectedModpackTarget knownTarget, ExecutionProofs proofs) throws IOException {
		Map<Operation, InFlight> preChecked = null;
		if (!track.started()) {
			if (validator.mutableInputDrift(transaction, track.cursor(), fileCache).configuration()) throw new UpdateReplanRequiredException(null, "Client configuration changed after planning the update");
			requireLauncherWritable(transaction, knownTarget);
			preChecked = capturePinnedBytes(transaction, proofs);
		}
		boolean published = track.published();
		snapshotBefore(transaction);
		if (!track.started()) track.advance(UpdateTransaction.Phase.PREPARING);
		if (!published) {
			WorkStatus.phase(WorkStatus.Phase.APPLYING);
			List<Lock> owed = applyOperations(transaction, current, proofs, preChecked);
			current.set(null);
			applyOverlayTombstones(transaction, knownTarget);
			probe.reached(Step.LIVE_APPLIED);
			if (!owed.isEmpty()) return owed;
		} else {
			applyOverlayTombstones(transaction, knownTarget);
		}
		if (!published) track.advance(UpdateTransaction.Phase.PROJECTED);
		// A journal of an older version proved its publication only by these directories; PROJECTED is durable now.
		PublicationSweep.settleLegacyDirectories(storage);
		WorkStatus.phase(WorkStatus.Phase.FINISHING);
		List<Lock> held = convergeProjection(transaction);
		if (!held.isEmpty()) return held;
		finalizeModpackState(transaction, preserveNewerSelection, knownTarget);
		probe.reached(Step.FINALIZED);
		return List.of();
	}

	/** Still the planned before-state, already this apply's after-state, or neither. */
	private enum InFlight {
		BASELINE, DESTINATION, DRIFT
	}

	/** Pin remaining before-bytes of every live operation so a later mutation of this attempt still has them in CAS; a drift here still replans. */
	private Map<Operation, InFlight> capturePinnedBytes(UpdateTransaction transaction, ExecutionProofs proofs) throws IOException {
		Map<Operation, InFlight> states = new IdentityHashMap<>();
		for (Operation operation : transaction.plan().operations()) {
			if (operation.root() == Root.PROJECTION) continue;
			Path live = resolve(operation, transaction, proofs);
			InFlight state = inFlight(live, operation);
			if (state == InFlight.DRIFT) throw new UpdateReplanRequiredException(live, driftStory(operation, live));
			states.put(operation, state);
			if (state == InFlight.DESTINATION || operation.expectedExistingHash() == null) continue;
			// atBaseline() just proved live matches expectedExistingHash under the mutation lock, so pin directly into CAS.
			Path object = storage.objectFile(operation.expectedExistingHash().toLowerCase(Locale.ROOT));
			long size = Files.size(live);
			if (!FileIntegrity.matchesNamed(object, size, operation.expectedExistingHash(), fileCache))
				VerifiedFileTransfer.copyAtomicImmutable(live, object, size, operation.expectedExistingHash(), fileCache);
		}
		return states;
	}

	private InFlight inFlight(Path live, Operation operation) throws IOException {
		FileCache.StatSnapshot snapshot = snapshotIfPresent(live);
		boolean atDestination = operation.operation() == OperationType.DELETE
				? snapshot == null
				: snapshot != null && FileIntegrity.observeNamed(live, operation.expectedSize(), operation.expectedObjectHash(), fileCache);
		// The destination wins a tie: an operation whose target already holds its after-state is complete, whatever its
		// baseline was. Its before-bytes are either pinned by the attempt that moved them or are the destination object.
		if (atDestination) return InFlight.DESTINATION;
		return atBaseline(operation, snapshot, live) ? InFlight.BASELINE : InFlight.DRIFT;
	}

	private static FileCache.StatSnapshot snapshotIfPresent(Path live) throws IOException {
		try {
			return FileCache.statSnapshot(live);
		} catch (NoSuchFileException e) {
			return null;
		}
	}

	private boolean atBaseline(Operation operation, FileCache.StatSnapshot snapshot, Path live) throws IOException {
		if (operation.expectedExistingHash() == null) return snapshot == null;
		return snapshot != null && snapshot.isTrackedRegularFile() && FileIntegrity.observe(live, snapshot.size(), operation.expectedExistingHash(), fileCache);
	}

	private static String driftStory(Operation operation, Path live) {
		String described = operation.root() == Root.OVERLAY ? "Client overlay" : "Game-directory";
		return described + (operation.expectedExistingHash() == null ? " target appeared after planning: " : " target changed after planning: ") + live;
	}

	private record LiveInstallTask(Operation operation, Path target, Path source) {}

	private record LiveInstallOutcome(Operation operation, Path target, boolean touched, Lock lock, IOException failure) {}

	/**
	 * Lands every live operation that has not landed, each with one atomic rename or delete, installs before deletes. A
	 * drifted path is written over - this run's history snapshot holds its bytes - and a held one stays owed while the
	 * rest go on. The plan keeps exactly the owed operations, so the journal a deferral persists is the remaining work.
	 */
	private List<Lock> applyOperations(UpdateTransaction transaction, AtomicReference<Operation> current, ExecutionProofs proofs, Map<Operation, InFlight> preChecked) throws IOException {
		List<Operation> owed = new ArrayList<>();
		List<Lock> locks = new ArrayList<>();
		Set<Path> touchedDirectories = new LinkedHashSet<>();
		Map<Path, String> installedCache = new LinkedHashMap<>();
		List<Operation> operations = transaction.plan().operations();
		try {
			int index = 0;
			if (parallelLiveInstalls()) {
				List<LiveInstallTask> batch = new ArrayList<>();
				Set<Path> batchTargets = new LinkedHashSet<>();
				while (index < operations.size()) {
					Operation op = operations.get(index);
					if (op.root() == Root.PROJECTION) {
						owed.add(op);
						index++;
						continue;
					}
					if (op.operation() != OperationType.INSTALL_OBJECT) break;
					Path target = resolve(op, transaction, proofs);
					if (!batchTargets.add(target)) break;
					InFlight prior = preChecked == null ? null : preChecked.get(op);
					if (prior != InFlight.DESTINATION && (prior != null || inFlight(target, op) != InFlight.DESTINATION))
						batch.add(new LiveInstallTask(op, target, storage.objectFile(op.expectedObjectHash())));
					index++;
				}
				if (batch.size() >= 4) {
					applyLiveInstallsParallel(batch, current, owed, locks, touchedDirectories, installedCache);
				} else {
					for (LiveInstallTask task : batch) applySingleLiveInstall(task, current, owed, locks, touchedDirectories, installedCache);
				}
			}
			for (; index < operations.size(); index++) {
				Operation operation = operations.get(index);
				WorkStatus.progress(index + 1, operations.size());
				if (operation.root() == Root.PROJECTION) {
					owed.add(operation);
					continue;
				}
				current.set(operation);
				Path target = resolve(operation, transaction, proofs);
				try {
					InFlight prior = preChecked == null ? null : preChecked.get(operation);
					if (prior == InFlight.DESTINATION || (prior == null && inFlight(target, operation) == InFlight.DESTINATION)) continue;
					probe.beforeWrite(target);
					if (operation.operation() == OperationType.DELETE) {
						Files.delete(target);
						if (target.getParent() != null) touchedDirectories.add(target.getParent());
						FileTrees.pruneEmptyAncestors(target, storage.root(operation.root(), overlayPackId(operation, transaction)));
						proofs.removed(operation.root(), overlayPackId(operation, transaction), target);
						probe.afterRemoval(target);
					} else {
						if (VerifiedFileTransfer.copyAtomicBatched(storage.objectFile(operation.expectedObjectHash()), target, operation.expectedSize(), operation.expectedObjectHash(), fileCache,
								validatedSources) && target.getParent() != null)
							touchedDirectories.add(target.getParent());
						installedCache.put(target, operation.expectedObjectHash());
					}
					String path = UpdateTransactionValidator.normalizeOperationPath(operation.relativePath());
					if (operation.root() == Root.GAME_DIR && ModpackPathPolicy.isModPath(path)) scannedChanges.add((operation.operation() == OperationType.DELETE ? "deleted " : "wrote ") + path);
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

	private void applySingleLiveInstall(LiveInstallTask task, AtomicReference<Operation> current, List<Operation> owed, List<Lock> locks, Set<Path> touchedDirectories,
			Map<Path, String> installedCache) throws IOException {
		Operation operation = task.operation();
		Path target = task.target();
		current.set(operation);
		try {
			probe.beforeWrite(target);
			if (VerifiedFileTransfer.copyAtomicBatched(task.source(), target, operation.expectedSize(), operation.expectedObjectHash(), fileCache, validatedSources) && target.getParent() != null)
				touchedDirectories.add(target.getParent());
			installedCache.put(target, operation.expectedObjectHash());
			String path = UpdateTransactionValidator.normalizeOperationPath(operation.relativePath());
			if (operation.root() == Root.GAME_DIR && ModpackPathPolicy.isModPath(path)) scannedChanges.add("wrote " + path);
		} catch (IOException e) {
			long required = Math.max(0, operation.expectedSize());
			if (!StorageConditions.isLockFailure(e, required)) throw StorageConditions.classified(e, required);
			locks.add(new Lock(operation, target, e));
			owed.add(operation);
		}
	}

	private void applyLiveInstallsParallel(List<LiveInstallTask> batch, AtomicReference<Operation> current, List<Operation> owed, List<Lock> locks, Set<Path> touchedDirectories,
			Map<Path, String> installedCache) throws IOException {
		int workers = Math.min(MAX_LIVE_INSTALL_WORKERS, Runtime.getRuntime().availableProcessors());
		AtomicBoolean abort = new AtomicBoolean();
		ExecutorService pool = Executors.newFixedThreadPool(workers, task -> {
			Thread thread = new Thread(task, "AutoModpackLiveInstall");
			thread.setDaemon(true);
			return thread;
		});
		List<Future<LiveInstallOutcome>> futures = new ArrayList<>(batch.size());
		try {
			for (LiveInstallTask task : batch) {
				futures.add(pool.submit(() -> {
					if (abort.get()) return null;
					Operation op = task.operation();
					try {
						probe.beforeWrite(task.target());
						boolean written = VerifiedFileTransfer.copyAtomicBatched(task.source(), task.target(), op.expectedSize(), op.expectedObjectHash(), fileCache, validatedSources);
						return new LiveInstallOutcome(op, task.target(), written, null, null);
					} catch (IOException e) {
						long required = Math.max(0, op.expectedSize());
						if (!StorageConditions.isLockFailure(e, required)) {
							abort.set(true);
							return new LiveInstallOutcome(op, task.target(), false, null, StorageConditions.classified(e, required));
						}
						return new LiveInstallOutcome(op, task.target(), false, new Lock(op, task.target(), e), null);
					}
				}));
			}
			List<LiveInstallOutcome> outcomes = new ArrayList<>(futures.size());
			LiveInstallOutcome firstFailure = null;
			for (Future<LiveInstallOutcome> future : futures) {
				try {
					LiveInstallOutcome outcome = future.get();
					outcomes.add(outcome);
					if (outcome != null && outcome.failure() != null && firstFailure == null) firstFailure = outcome;
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IOException("Interrupted while applying live operations", e);
				} catch (ExecutionException e) {
					if (firstFailure == null) {
						Throwable cause = e.getCause();
						if (cause instanceof IOException io) throw io;
						if (cause instanceof RuntimeException runtime) throw runtime;
						throw new IOException("Live install failed", cause);
					}
				}
			}
			for (LiveInstallOutcome outcome : outcomes) {
				if (outcome == null) continue;
				if (outcome.failure() != null) continue;
				if (outcome.lock() != null) {
					locks.add(outcome.lock());
					owed.add(outcome.operation());
					continue;
				}
				if (outcome.touched() && outcome.target().getParent() != null) touchedDirectories.add(outcome.target().getParent());
				installedCache.put(outcome.target(), outcome.operation().expectedObjectHash());
				String path = UpdateTransactionValidator.normalizeOperationPath(outcome.operation().relativePath());
				if (outcome.operation().root() == Root.GAME_DIR && ModpackPathPolicy.isModPath(path)) scannedChanges.add("wrote " + path);
			}
			if (firstFailure != null) {
				current.set(firstFailure.operation());
				throw firstFailure.failure();
			}
		} finally {
			pool.shutdownNow();
		}
	}

	/**
	 * Converges {@code active/} onto the plan's whole final projection from CAS ({@link ProjectionConvergence}): never
	 * an operation diff, so a stacked plan, a replay from any crash point, and an older version's half-published journal
	 * all end in the same tree. A held path stays owed and the projection state stays converging, so no loader gate takes
	 * the mixed tree; the projection state settles with the COMMITTED tail ({@link #finalizeCommitted}).
	 */
	private List<Lock> convergeProjection(UpdateTransaction transaction) throws IOException {
		List<ProjectionState.Row> target = ProjectionConvergence.targetRows(transaction.plan());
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
		if (result.changed()) noteProjectionChange();
		if (!result.converged()) return result.held().stream().map(held -> new Lock(null, held.path(), held.cause())).toList();
		if (target.isEmpty()) {
			Path active = storage.activeDirectory();
			if (Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS)) {
				try (var entries = Files.list(active)) {
					if (entries.findAny().isEmpty()) {
						Files.delete(active);
						FileTrees.forceDirectory(active.getParent());
					}
				}
			}
		}
		probe.reached(Step.PROJECTION_CONVERGED);
		return List.of();
	}

	/**
	 * The objects the current projection files are expected to be, so the fallback answers by identity before any hash:
	 * a file the plan does not touch is already its target object, and one it touches is the baseline its operation
	 * names. Anything else - a player's file, a stale one - answers from its cache record.
	 */
	private static Map<String, String> projectionHints(UpdateTransaction transaction, List<ProjectionState.Row> target) throws IOException {
		Map<String, String> hints = new HashMap<>();
		for (ProjectionState.Row row : target) hints.put(row.path(), row.sha1());
		for (Operation operation : transaction.plan().operations()) {
			if (operation.root() != Root.PROJECTION) continue;
			String path = UpdateTransactionValidator.normalizeOperationPath(operation.relativePath());
			if (operation.expectedExistingHash() != null) hints.put(path, operation.expectedExistingHash());
			else hints.remove(path);
		}
		return hints;
	}

	/** A directory-scanning loader that already took {@code active/} this boot learns of the change through the scanned changes (P5). */
	private void noteProjectionChange() {
		if (ProjectionAvailability.scanned(storage.gameDirectory()) && !scannedChanges.contains(PROJECTION_SCANNED_CHANGE)) scannedChanges.add(PROJECTION_SCANNED_CHANGE);
	}

	private void finalizeModpackState(UpdateTransaction transaction, boolean preserveNewerSelection, SelectedModpackTarget knownTarget) throws IOException {
		storage.clearPendingInstall();
		if (transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE) {
			applyLauncherSwitch(transaction, null);
			InstanceTree target = InstanceTree.read(storage, transaction.restoreTreeSha1);
			ClientGenerationStore generations = new ClientGenerationStore(storage);
			boolean reconciled = generations.reconcileActiveClaim(target.identity());
			if (reconciled) generations.reconcileProjectionOwnership();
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
			GeneratedCopyState.removeGeneration(storage, transaction.plan().modpackId(), transaction.plan().packTarget().contentToken());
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

	/** Persists the terminal result fields of an interrupted transaction onto its journal record. */
	private void recordResult(UpdateTransaction transaction, PhaseTrack track, UpdateTransaction.Status status, String operationName, Path blockedPath, String message, IOException cause)
			throws IOException {
		transaction.resultStatus = status;
		transaction.resultOperation = operationName;
		transaction.resultPath = blockedPath == null ? null : blockedPath.toString();
		transaction.resultMessage = message;
		try {
			journal.writeResult(transaction, track.phase());
		} catch (IOException journalFailure) {
			cause.addSuppressed(journalFailure);
			return;
		}
	}

	/**
	 * One execution's phase. Every advance goes through the journal and the copy held here is the record just written,
	 * so the phase a result records is always the phase the file says.
	 */
	private static final class PhaseTrack {
		private final UpdateJournal journal;
		private UpdateJournal.Cursor cursor;

		private PhaseTrack(UpdateJournal journal, UpdateJournal.Cursor cursor) {
			this.journal = journal;
			this.cursor = cursor;
		}

		private UpdateTransaction transaction() {
			return cursor.transaction();
		}

		private UpdateJournal.Cursor cursor() {
			return cursor;
		}

		private UpdateTransaction.Phase phase() {
			return cursor.phase();
		}

		private boolean started() {
			return cursor.started();
		}

		private boolean published() {
			return cursor.published();
		}

		private void advance(UpdateTransaction.Phase phase) throws IOException {
			journal.advance(cursor.transaction(), phase);
			cursor = new UpdateJournal.Cursor(cursor.transaction(), phase);
		}
	}

	/** The recovery triggers' question before the first live write: has any mutable input moved such that the plan must be built again. */
	private boolean replanRequired(UpdateJournal.Cursor pending) throws IOException {
		return validator.mutableInputDrift(pending.transaction(), pending, fileCache).any();
	}

	/** The selection gate a fresh commit and an unstarted recovery both run before anything moves. */
	private void verifySelectionUnchanged(UpdateJournal.Cursor pending) throws IOException {
		if (validator.mutableInputDrift(pending.transaction(), pending, fileCache).selection())
			throw new IOException("Group selection changed after planning for modpack " + pending.transaction().plan().modpackId());
	}

	private void applyOverlayTombstones(UpdateTransaction transaction, SelectedModpackTarget knownTarget) throws IOException {
		if (transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE) {
			InstanceTree target = InstanceTree.read(storage, transaction.restoreTreeSha1);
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

	private static String overlayPackId(Operation operation, UpdateTransaction transaction) {
		if (operation.root() != Root.OVERLAY) return transaction.plan().modpackId();
		return !operation.overlayPackId().isEmpty() ? operation.overlayPackId() : transaction.plan().modpackId();
	}

	private Path resolve(Operation operation, UpdateTransaction transaction) throws IOException {
		return FileTrees.resolveConfined(storage.root(operation.root(), overlayPackId(operation, transaction)), UpdateTransactionValidator.normalizeOperationPath(operation.relativePath()),
				"Operation target", rootTrust(operation.root()), playerRedirects(operation.root()));
	}

	private Set<Path> playerRedirects(Root root) {
		return root == Root.GAME_DIR ? storage.playerRedirects() : Set.of();
	}

	private Path resolve(Operation operation, UpdateTransaction transaction, ExecutionProofs proofs) throws IOException {
		Path rootPath = storage.root(operation.root(), overlayPackId(operation, transaction));
		return proofs.under(operation.root(), rootPath).resolve(UpdateTransactionValidator.normalizeOperationPath(operation.relativePath()), "Operation target");
	}

	private static FileTrees.RootTrust rootTrust(Root root) {
		return root == Root.GAME_DIR ? FileTrees.RootTrust.PLAYER_CONFIGURED : FileTrees.RootTrust.MANAGED;
	}

	private final class ExecutionProofs {
		private final Map<Path, FileTrees.Confinement> byRoot = new HashMap<>();
		private final Set<Path> playerRedirects;

		private ExecutionProofs(Set<Path> playerRedirects) {
			this.playerRedirects = Set.copyOf(playerRedirects);
		}

		private FileTrees.Confinement under(Root root, Path rootPath) {
			Path normalized = rootPath.toAbsolutePath().normalize();
			FileTrees.Confinement confinement = byRoot.get(normalized);
			if (confinement == null) {
				confinement = FileTrees.Confinement.under(normalized, rootTrust(root), root == Root.GAME_DIR ? playerRedirects : Set.of());
				byRoot.put(normalized, confinement);
			}
			return confinement;
		}

		private void removed(Root root, String packId, Path target) {
			FileTrees.Confinement confinement = byRoot.get(storage.root(root, packId).toAbsolutePath().normalize());
			if (confinement != null) confinement.invalidate(target);
		}
	}

	private interface FileCacheWork<T> {
		T run(FileCache cache) throws IOException;
	}

	private <T> T withFileCache(FileCacheWork<T> work) throws IOException {
		if (fileCache != null) return work.run(fileCache);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			fileCache = cache;
			validatedSources = new ValidatedSources(cache);
			try {
				return work.run(cache);
			} finally {
				fileCache = null;
				validatedSources = null;
			}
		}
	}
}
