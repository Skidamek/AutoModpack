package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.loader.ImplStore;
import pl.skidam.automodpack_core.loader.LiveModService;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.protocol.CertificateTrustCancelledException;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.LiveLoadStatus;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ReviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.screen.VersionSwitchNotice;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.LiveReloaders;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.OwedFiles;
import pl.skidam.automodpack_core.update.PackMirror;
import pl.skidam.automodpack_core.update.PackVisit;
import pl.skidam.automodpack_core.update.ProjectionOwnership;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdateLoopDetector;
import pl.skidam.automodpack_core.update.UpdatePreview;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * One in-game change of the installed pack over {@link ModpackApply}, from the player's or the join's request to the
 * screen that ends it: what to ask, what to show, whether the running game can take the change, and how a held join goes
 * on. {@link ReviewGate} admits the commit and {@link ReviewAnswers} holds what the player ticked. The launch has no
 * screens and is {@link LaunchApply}'s.
 */
public final class PackSession implements AutoCloseable, JoinSession.JoinUpdater {
	private static final Logger LOGGER = LogManager.getLogger(PackSession.class);
	private static final ExecutorService APP_EXECUTOR = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "automodpack-update");
		t.setDaemon(true);
		return t;
	});

	public static ExecutorService executor() {
		return APP_EXECUTOR;
	}

	public record Source(
			ConnectionJsons.ConnectionInfo connection,
			PackTransport transport,
			String storedModpackId,
			boolean storedMayAskUser) {
		public static Source live(ConnectionJsons.ConnectionInfo connection, PackTransport transport) {
			return new Source(connection, transport, null, false);
		}

		public static Source offline() {
			return new Source(null, null, null, false);
		}
	}

	enum Result {
		NO_RESTART, RESTART_ASKED, DEFERRED, FORGOTTEN, FAILED
	}

	record Outcome(Result result, ModpackApply.Applied applied) {}

	public enum UpdateOutcome {
		/** A first-install welcome or a review preview took the screen; completion belongs to that flow now. */
		REVIEW_OPENED,
		/** The update applied inline; nothing is pending and the pack is current. */
		APPLIED,
		/** Cancelled by the player, deferred to a restart, or failed; the wait episode is settled. */
		INCOMPLETE
	}

	private interface Body {
		void run() throws Exception;
	}

	final ModpackApply apply;
	private final ClientStorage storage;
	final ReviewGate gate;
	final ReviewAnswers answers = new ReviewAnswers();
	private final UpdateLoopDetector updateLoopDetector;
	private volatile JoinContinuation joinContinuation;

	private record JoinContinuation(
			CompletableFuture<JoinOutcome> future,
			Runnable disconnectForRestart,
			AtomicBoolean settled) {
		JoinContinuation(CompletableFuture<JoinOutcome> future, Runnable disconnectForRestart) {
			this(future, disconnectForRestart, new AtomicBoolean());
		}

		void finish(JoinOutcome outcome, boolean disconnect) {
			if (!settled.compareAndSet(false, true)) return;
			if (disconnect && disconnectForRestart != null) disconnectForRestart.run();
			future.complete(outcome);
		}
	}

	public PackSession(ClientStorage storage, ModpackLoaderService modpackLoader, SelectedModpackTarget target,
			Source source) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.apply = new ModpackApply(target, storage, source, modpackLoader);
		this.gate = new ReviewGate(apply);
		this.updateLoopDetector = UpdateLoopDetector.forRestart(storage);
	}

	/** The actions and live polls a review-backed screen may drive; the seam type, backed by this session. */
	ReviewConsent reviewConsent() {
		return new ReviewConsent(
				this::setFirstInstallLocalModCleanup, answers::archiveLocalMods, answers::archiveLocalMods,
				this::startConfirmedUpdate, this::reselectAndPreview, answers::launchWritesUnverified,
				this::cancelConfirmation, this::cancelFromPlayer, gate::isActive, gate::isClosed,
				apply.sources::availability);
	}

	/** The game's screens for a run this session's player waits for. */
	AcquisitionView screens() {
		return new GameAcquisitionView(storage, apply.connection, apply.target());
	}

	public void cancelFromPlayer() {
		ReviewGate.CancelOutcome outcome = gate.cancel();
		if (outcome == ReviewGate.CancelOutcome.IGNORED) return;
		LOGGER.info("Modpack update cancelled by the player");
		finishJoin(JoinOutcome.JOIN_CANCELLED, true);
		if (outcome == ReviewGate.CancelOutcome.CANCELLED_REVIEW) close();
	}

	@Override
	public CompletableFuture<JoinOutcome> processJoinUpdate(Runnable disconnectForRestart) {
		CompletableFuture<JoinOutcome> future = new CompletableFuture<>();
		this.joinContinuation = new JoinContinuation(future, disconnectForRestart);
		processModpackUpdate(true);
		return future;
	}

	/** Ends the held join once; the summary screen takes it over when its Continue enters the world. */
	private void finishJoin(JoinOutcome outcome, boolean disconnect) {
		JoinContinuation continuation = joinContinuation;
		if (continuation != null) continuation.finish(outcome, disconnect);
	}

	/** What a play-state update did: whether it applied in place, whether a restart still owes part of it, and its changes. */
	public record InPlay(boolean applied, boolean restartNeeded, ChangeSet changes) {}

	/**
	 * Applies a play-state update in place when the player cannot notice it: an installed pack, the launch's trust
	 * gates, and every changed path either a pack mod the live mod service loads or a pack the game does not show. Any
	 * other update is left for the update stage; the returned changes describe it either way.
	 */
	public InPlay applyInPlay() {
		ChangeSet changes = ChangeSet.empty();
		try {
			apply.connection.requireLive();
			if (!new ClientGenerationStore(storage).hasLocalState(apply.target().manifest().modpackId())
					|| storage.activePointer() == null
					|| !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)) {
				return new InPlay(false, false, changes);
			}
			apply.lookUpSources();
			// Trust and noticeability are decided before any byte is fetched.
			ModpackApply.Prepared preview = apply.previewUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			changes = preview.plan().consequences();
			if (!preview.plan().conflicts().isEmpty() || apply.leavesNewLocalMods(preview)
					|| ApplyPolicy.hasFatalVersionSwitch(preview.plan().restartReasons())
					|| !gate.allowsWithoutAsking(preview)) {
				return new InPlay(false, false, changes);
			}
			Set<String> liveClaimed = LiveReloaders
					.claim(storage.gameDirectory(), LiveReloaders.plannedGameDirChanges(preview.plan()));
			LiveModService service = LoaderServices.liveModsOrNull();
			boolean modsLive = LiveLoad.mayLoad(preview.plan(), service) && service.refusal().isEmpty()
					&& service.openingPrompt() == null;
			if (!modsLive && liveClaimed.size() < preview.plan().changedPaths().size()) {
				return new InPlay(false, false, changes);
			}
			ModpackApply.Prepared prepared = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			LiveLoad live = modsLive ? LiveLoad.plan(storage, prepared.plan(), service) : LiveLoad.NONE;
			Set<String> preparedClaimed = LiveReloaders
					.claim(storage.gameDirectory(), LiveReloaders.plannedGameDirChanges(prepared.plan()));
			Set<String> remaining = new LinkedHashSet<>(prepared.plan().changedPaths());
			remaining.removeAll(preparedClaimed);
			remaining.removeAll(live.handledPaths());
			if (live.isRefused()
					|| ApplyPolicy.inGameRestartPlan(InstallKind.INSTALLED, prepared.plan().restartReasons(), remaining)
							.demand() != RestartDemand.NONE) {
				return new InPlay(false, false, changes);
			}
			Outcome outcome = runCommit(
					apply.consent(prepared, ModpackApply.Consent.APPROVE), UpdateType.UPDATE, e -> true,
					Commit.inPlay(live));
			if (outcome.applied() != null) announceNewGroups(outcome.applied());
			boolean applied = outcome.result() == Result.NO_RESTART || outcome.result() == Result.RESTART_ASKED
					|| outcome.result() == Result.DEFERRED;
			return new InPlay(applied, applied && outcome.result() != Result.NO_RESTART, changes);
		} catch (Exception e) {
			LOGGER.warn("The update could not apply in play; the player is told it is ready", e);
			return new InPlay(false, false, changes);
		} finally {
			// Play state owns the screen: only the apply session closes, never ScreenManager.restore().
			apply.close();
		}
	}

	public void attachAndSync() {
		requestAttach();
		processModpackUpdate(true);
	}

	public void requestAttach() {
		apply.requestAttach();
	}

	public UpdateOutcome processModpackUpdate(boolean showWaitingScreen) {
		try {
			apply.connection.requireLive();
			if (showWaitingScreen) ScreenManager.waiting(this::cancelFromPlayer);

			if (!new ClientGenerationStore(storage).hasLocalState(apply.target().manifest().modpackId())) {
				beginFirstInstallReview();
				return UpdateOutcome.REVIEW_OPENED;
			}
			if (storage.activePointer() == null
					|| !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)) {
				return reactivate();
			}
			return startUpdate();
		} catch (Exception e) {
			return failed(e);
		}
	}

	private UpdateOutcome failed(Exception e) {
		close();
		if (e instanceof UpdateDeferredException deferred) {
			if (!isCancelledByPlayer()) handoffDeferred(deferred, UpdateType.UPDATE, null, null);
		} else if (!abortedByPlayer(e)) {
			showUpdateFailure(e);
		}
		return UpdateOutcome.INCOMPLETE;
	}

	/** Hands a locked update transaction to the detached helper and requests the appropriate restart. */
	private void handoffDeferred(
			UpdateDeferredException deferred,
			UpdateType restartType,
			Set<String> handled,
			Predicate<Throwable> quiet) {
		UpdateRecovery.handoffToHelper(deferred);
		Changelogs changelogs = apply.lastChangelogs();
		if (handled != null && changelogs != null) {
			Set<String> notLoaded = new LinkedHashSet<>(changelogs.changedOrRemovedPaths());
			notLoaded.removeAll(handled);
			SessionUpdateState.markNotLoaded(notLoaded);
		}
		if (quiet == null || !quiet.test(deferred)) new ReLauncher(restartType, changelogs).restart(false);
	}

	/** The player pressed continue on a first-install welcome; the plan is built and committed under the same review. */
	void startConfirmedUpdate() {
		ReviewGate.Review review = gate.current();
		if (review == null) return;
		ScreenManager.waiting(this::cancelFromPlayer);
		executor().execute(() -> commitReviewed(review, this::prepareUpdatePlan));
	}

	private void commitReviewed(ReviewGate.Review review, Callable<ModpackApply.Prepared> preparation) {
		try {
			gate.commit(
					review, preparation, answers.consent(), ReviewGate.Confirmation.ACCEPT_UNVERIFIED,
					this::applyApproved);
		} catch (Exception e) {
			if (isCancelledByPlayer()) close();
			else failed(e);
		}
	}

	void reselectAndPreview(SelectionIntent intent) {
		if (!gate.isActive()) throw new IllegalStateException("Modpack review is no longer open");
		apply.acquisition.stopBackground();
		apply.reselectTarget(intent);
		if (answers.firstInstall()) {
			gate.open();
			ScreenManager.welcome(payload());
			return;
		}
		ScreenManager.waiting(this::cancelFromPlayer);
		executor().execute(this::startUpdate);
	}

	private ModpackApply.Prepared prepareUpdatePlan() throws Exception {
		apply.connection.requireLive();
		answers.beginPreview();
		if (isCancelledByPlayer()) throw new InterruptedException("Modpack update cancelled by the player");
		apply.lookUpSources();
		if (isCancelledByPlayer()) throw new InterruptedException("Modpack update cancelled by the player");
		return answers.firstInstall() ? apply.planUpdate(answers.existingMods(), screens())
				: apply.previewUpdate(ExistingMods.NONE, screens());
	}

	private UpdateOutcome startUpdate() {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		try {
			ReviewGate.Review review = gate.open();
			ModpackApply.Prepared prepared = prepareUpdatePlan();
			if (isCancelledByPlayer()) {
				close();
				return UpdateOutcome.INCOMPLETE;
			}
			if (answers.firstInstall() || !ApplyPolicy.needsReview(prepared) || returnsUnchanged(prepared)) {
				ReviewGate.Confirmation confirmation = answers.firstInstall()
						? ReviewGate.Confirmation.ACCEPT_UNVERIFIED
						: ReviewGate.Confirmation.ACCEPT;
				UpdateOutcome outcome = gate.commit(
						review, () -> apply.complete(prepared), answers.consent(), confirmation, this::applyApproved);
				return outcome == null ? UpdateOutcome.INCOMPLETE : outcome;
			}
			ReviewGate.Review previewReview = gate.open(prepared);
			apply.fetchAhead(prepared);
			Runnable continueAction = () -> {
				WorkStatus.phase(WorkStatus.Phase.APPLYING);
				commitReviewed(previewReview, () -> apply.complete(prepared));
			};
			Runnable cancelAction = () -> {
				apply.acquisition.stopBackground();
				gate.drop();
				detachOnDeclinedUpdate();
				finishJoin(JoinOutcome.JOIN_CANCELLED, true);
				close();
			};
			UpdateOutcome outcome = confirm(prepared, apply.modpackName(), continueAction, cancelAction)
					? UpdateOutcome.REVIEW_OPENED
					: UpdateOutcome.INCOMPLETE;
			if (outcome != UpdateOutcome.REVIEW_OPENED) {
				apply.acquisition.stopBackground();
				close();
			}
			return outcome;
		} catch (Exception e) {
			return failed(e);
		}
	}

	private UpdateOutcome applyApproved(ModpackApply.Prepared prepared) throws IOException {
		if (isCancelledByPlayer()) {
			finishJoin(JoinOutcome.JOIN_CANCELLED, true);
			close();
			return UpdateOutcome.INCOMPLETE;
		}
		try {
			if (!LiveLoad.mayLoad(prepared.plan(), LoaderServices.liveModsOrNull()) && ApplyPolicy
					.inGameRestartPlan(
							prepared.installKind(), prepared.plan().restartReasons(), prepared.plan().changedPaths())
					.demand() == RestartDemand.REQUIRED) {
				// A restart is owed whatever happens, so the server slot is not held through the download.
				finishJoin(JoinOutcome.UPDATE_REQUIRED, true);
			}
			long start = System.currentTimeMillis();
			Outcome outcome = commitApproved(prepared, UpdateType.UPDATE, this::abortedByPlayer);
			if (outcome.result() == Result.NO_RESTART) {
				goOn();
			} else {
				finishJoin(JoinOutcome.UPDATE_REQUIRED, true);
			}
			if (outcome.result() == Result.DEFERRED || outcome.result() == Result.FAILED) {
				return UpdateOutcome.INCOMPLETE;
			}
			LOGGER.info("Update completed! Took: {}ms", System.currentTimeMillis() - start);
			return UpdateOutcome.APPLIED;
		} finally {
			close();
		}
	}

	/** Nothing waits for a restart: a held join goes on into the world, any other flow returns to its screen. */
	private void goOn() {
		if (joinContinuation == null) {
			ScreenManager.completeWithoutRestart();
			return;
		}
		ScreenManager.restore();
		finishJoin(JoinOutcome.CONTINUE, false);
	}

	/** Declining a reviewed advance of the active generation is local sovereignty: the pack stops syncing until the player attaches again. */
	private void detachOnDeclinedUpdate() {
		try {
			SelectedModpackTarget target = apply.target();
			new ProjectionOwnership(storage)
					.detachOnDeclinedAdvance(target.manifest().modpackId(), target.document().contentToken());
		} catch (IOException e) {
			LOGGER.warn("The declined update could not be recorded as detachment", e);
		}
	}

	/** What a commit inside the login did. */
	public enum SilentOutcome {
		/** Committed; the login continues. */
		CONTINUE,
		/** A demanded restart or a failure owns the screen; the connection is updating. */
		UPDATING,
		/** Nothing was committed and the session stays open: the plan needs the reviewed update. */
		NEEDS_REVIEW
	}

	/**
	 * Commits with no update screen: a write-back of a drifted projection, or a new generation that changes nothing the
	 * player would review. A plan that does need review, or writes a jar the pack's stored launch consent has not
	 * trusted, is handed back uncommitted.
	 */
	public SilentOutcome processSilentUpdate() {
		boolean handedBack = false;
		try {
			ModpackApply.Prepared prepared = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			if (ApplyPolicy.reviewsNewGeneration(prepared)) {
				handedBack = true;
				return SilentOutcome.NEEDS_REVIEW;
			}
			if (!gate.allowsWithoutAsking(prepared)) {
				// A platform hit missing from the local cache is not unverified: ask the lookup before blocking an untrusted write.
				apply.lookUpSources();
				if (!gate.allowsWithoutAsking(prepared)) {
					handedBack = true;
					return SilentOutcome.NEEDS_REVIEW;
				}
			}
			Outcome outcome = runCommit(
					apply.consent(prepared, ModpackApply.Consent.APPROVE), UpdateType.UPDATE, e -> false,
					Commit.SILENT_CORRECTION);
			if (outcome.result() != Result.NO_RESTART) return SilentOutcome.UPDATING;
			announceNewGroups(outcome.applied());
			LOGGER.info("Committed the modpack without an update screen");
			return SilentOutcome.CONTINUE;
		} catch (ManualDownloadRequiredException e) {
			LOGGER.info("The silent update needs the player: {}", e.getMessage());
			handedBack = true;
			return SilentOutcome.NEEDS_REVIEW;
		} catch (Exception e) {
			showUpdateFailure(e);
			return SilentOutcome.UPDATING;
		} finally {
			if (!handedBack) close();
		}
	}

	/** No screen showed this update, so a notice names the optional groups it brought. */
	private void announceNewGroups(ModpackApply.Applied applied) {
		if (!applied.newGroups().isEmpty()) {
			ProjectionLoader.postUpdatedNotice(storage, apply.target().manifest(), applied.newGroups());
		}
	}

	// --- the in-game flows ---

	public void removeOrDeactivate(boolean deactivation, String modpackName, Runnable released, Runnable removed) {
		inGame(
				released,
				() -> remove(
						deactivation ? ModpackApply.RemovalKind.DEACTIVATION : ModpackApply.RemovalKind.REMOVAL,
						modpackName, released, removed));
	}

	/** Goes back to one timeline snapshot; the timeline screen already showed what changes and asked the player. */
	public void restoreState(long seq, Runnable restoredLive) {
		inGame(null, () -> {
			ReviewGate.Review review = gate.open(apply.planRestore(seq));
			// The snapshot's files were all in this instance before, so no jar needs a new acknowledgement.
			Outcome outcome = gate.commit(
					review, null, ModpackApply.Consent.APPROVE, ReviewGate.Confirmation.ACCEPT_UNVERIFIED,
					approved -> commitApproved(approved, UpdateType.UPDATE, e -> false));
			close();
			if (outcome != null && outcome.result() == Result.NO_RESTART) ScreenManager.clientThread(restoredLive);
		});
	}

	@Override
	public void close() {
		gate.close();
		finishJoin(isCancelledByPlayer() ? JoinOutcome.JOIN_CANCELLED : JoinOutcome.UPDATE_REQUIRED, true);
		apply.close();
		ScreenManager.restore();
	}

	/** Goes to another selection or version of an installed pack; whether a review preview took the screen. */
	boolean switchPack(String modpackName, Runnable released) throws Exception {
		return select(() -> apply.planSwitch(screens()), modpackName, released, this::switchNeedsPreview);
	}

	/** Goes to a version kept on this computer, always behind a preview, and leaves the pack detached. */
	boolean rollBack(String modpackName, Runnable released) throws Exception {
		return select(() -> apply.planRollback(screens()), modpackName, released, prepared -> true);
	}

	/** Plans and presents one switch or rollback; returns whether a review preview took the screen. */
	private boolean select(
			Callable<Optional<ModpackApply.Prepared>> plan,
			String modpackName,
			Runnable released,
			Predicate<ModpackApply.Prepared> needsPreview) throws Exception {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		answers.beginPreview();
		Optional<ModpackApply.Prepared> planned = plan.call();
		if (planned.isEmpty() || apply.acquisition.isCancelled()) {
			closeAndRelease(released);
			return false;
		}
		ModpackApply.Prepared prepared = planned.get();
		ReviewGate.Review review = gate.open(prepared);
		if (!needsPreview.test(prepared)) {
			applySwitch(review, false, released);
			return false;
		}
		if (confirm(
				prepared, modpackName, () -> inGame(released, () -> applySwitch(review, true, released)),
				() -> closeAndRelease(released))) {
			return true;
		}
		closeAndRelease(released);
		return false;
	}

	/** A switch previews for a fatal version switch, a jar it would write without stored launch consent, or a local mod it would leave behind. */
	boolean switchNeedsPreview(ModpackApply.Prepared plan) {
		if (plan.update() == null) return false;
		try {
			UpdatePreview preview = apply.preview(plan);
			return ApplyPolicy.switchNeedsPreview(
					ApplyPolicy.hasFatalVersionSwitch(plan.plan().restartReasons()),
					apply.sources.unlistedJars(preview.plan()) > 0, apply.launchWritesUnverified(),
					!preview.unownedLocalMods().isEmpty());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	void applySwitch(ReviewGate.Review review, boolean reviewed, Runnable released) throws Exception {
		Outcome outcome = gate.commit(
				review, null, reviewed ? answers.consent() : ModpackApply.Consent.APPROVE,
				reviewed ? ReviewGate.Confirmation.ACCEPT_UNVERIFIED : ReviewGate.Confirmation.ACCEPT,
				approved -> commitApproved(approved, UpdateType.SELECT, this::abortedByPlayer));
		if (outcome == null) {
			closeAndRelease(released);
			return;
		}
		boolean committed = outcome.result() == Result.NO_RESTART || outcome.result() == Result.RESTART_ASKED;
		if (!committed) {
			closeAndRelease(released);
			return;
		}
		if (outcome.result() == Result.NO_RESTART) goOn();
		close();
	}

	private void remove(ModpackApply.RemovalKind kind, String modpackName, Runnable released, Runnable removed)
			throws Exception {
		ModpackApply.Prepared prepared = apply.planRemoval(kind);
		ReviewGate.Review review = gate.open(prepared);
		boolean shown = confirm(prepared, modpackName, () -> inGame(released, () -> {
			Outcome outcome = gate.commit(
					review, null, ModpackApply.Consent.APPROVE, ReviewGate.Confirmation.ACCEPT,
					approved -> commitApproved(approved, UpdateType.UPDATE, e -> false));
			if (outcome == null) {
				closeAndRelease(released);
				return;
			}
			close();
			boolean navigate = removed != null && outcome.result() == Result.NO_RESTART;
			ScreenManager.clientThread(() -> {
				if (released != null) released.run();
				if (navigate) removed.run();
			});
		}), () -> closeAndRelease(released));
		if (!shown) closeAndRelease(released);
	}

	private UpdateOutcome reactivate() throws Exception {
		return select(
				() -> apply.planSwitch(screens()), apply.modpackName(), null, prepared -> !returnsUnchanged(prepared))
						? UpdateOutcome.REVIEW_OPENED
						: UpdateOutcome.INCOMPLETE;
	}

	// --- visits: a pack loaded only while the player is on its server ---

	/**
	 * Whether this join only brings back the exact pack version the player last had here, beside the same local mods, so
	 * there is nothing to review: packs load only on their server, the plan can go into the running game, and every jar it
	 * writes is trusted.
	 */
	private boolean returnsUnchanged(ModpackApply.Prepared prepared) {
		try {
			SelectedModpackTarget target = prepared.target();
			if (!joinsOtherPack(target)) return false;
			String modpackId = target.manifest().modpackId();
			String lastApplied = StateHistory.lastContentToken(storage, modpackId).orElse("");
			return target.document().contentToken().equals(lastApplied) && prepared.plan().conflicts().isEmpty()
					&& !apply.leavesNewLocalMods(prepared)
					&& RestartDemand.atPreload(prepared.plan().restartReasons(), false) == RestartDemand.NONE
					&& gate.allowsWithoutAsking(prepared);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Whether packs load only on their server and this join brings a pack that is not the active one. */
	private boolean joinsOtherPack(SelectedModpackTarget target) {
		return target != null && apply.connection.fromServer() && PackVisits.enabled(storage)
				&& !target.manifest().modpackId().equals(storage.activeModpackId());
	}

	/** Whether the running game takes this change without a restart. */
	private boolean goesLive(ModpackApply.Prepared prepared, LiveLoad live) throws IOException {
		if (live.isRefused()) return false;
		Set<String> changed = new LinkedHashSet<>(prepared.plan().changedPaths());
		changed.addAll(OwedFiles.observe(storage).changedPaths());
		changed.removeAll(live.handledPaths());
		return ApplyPolicy.inGameRestartPlan(prepared.installKind(), prepared.plan().restartReasons(), changed)
				.demand() != RestartDemand.REQUIRED;
	}

	/** Goes back to what was active before the visit; false, with nothing changed, when the running game cannot. */
	boolean leaveVisit(PackVisit visit) throws Exception {
		try {
			ModpackApply.Prepared prepared = apply.planVisitEnd(visit);
			LiveLoad live = LiveLoad.plan(storage, prepared.plan(), LoaderServices.liveModsOrNull());
			if (!goesLive(prepared, live)) return false;
			runCommit(prepared, UpdateType.UPDATE, e -> false, Commit.visit(live));
			return true;
		} finally {
			// The player is elsewhere by now: only the apply session closes, never ScreenManager.restore().
			apply.close();
		}
	}

	private Outcome commitApproved(
			ModpackApply.Prepared approved,
			UpdateType deferredRestart,
			Predicate<Throwable> quiet) throws IOException {
		WorkStatus.phase(WorkStatus.Phase.APPLYING);
		LiveLoad live = LiveLoad.plan(storage, approved.plan(), LoaderServices.liveModsOrNull());
		boolean visit = joinsOtherPack(approved.target()) && goesLive(approved, live);
		if (visit) storage.noteVisit(approved.target().manifest().modpackId());
		return runCommit(approved, deferredRestart, quiet, visit ? Commit.visit(live) : Commit.reviewed(live));
	}

	/**
	 * How one commit ends: a join's silent correction and a visit's coming and going keep only a required restart, a
	 * reviewed change shows the restart screen or the live-load summary, and an in-play change shows nothing.
	 */
	private record Commit(boolean silentCorrection, boolean showsScreen, boolean visit, LiveLoad live) {
		static final Commit SILENT_CORRECTION = new Commit(true, true, false, LiveLoad.NONE);

		static Commit visit(LiveLoad live) {
			return new Commit(true, true, true, live);
		}

		static Commit reviewed(LiveLoad live) {
			return new Commit(false, true, false, live);
		}

		static Commit inPlay(LiveLoad live) {
			return new Commit(false, false, false, live);
		}
	}

	/** The one commit every in-game move goes through, whatever it moves to. */
	private Outcome runCommit(
			ModpackApply.Prepared approved,
			UpdateType deferredRestart,
			Predicate<Throwable> quiet,
			Commit commit) {
		Set<String> handled = new LinkedHashSet<>();
		try {
			ModpackApply.Applied applied;
			try {
				// Between the commit's two stages: arriving mods start with the pack's configs on disk, and the leaving
				// jars are turned off before the commit replaces them.
				applied = apply.apply(approved, commit.live()::apply);
			} catch (Exception | Error e) {
				if (commit.live().loaded() && !(e instanceof UpdateDeferredException)) RunningMods.lose();
				throw e;
			} finally {
				if (commit.live().loaded()) handled.addAll(commit.live().handledPaths());
			}
			handled.addAll(applied.handledPaths());
			ApplyPolicy.RestartPlan restart = restartPlan(applied, commit.silentCorrection(), handled);
			Set<String> notLoaded = new LinkedHashSet<>(applied.changelogs().changedOrRemovedPaths());
			notLoaded.removeAll(handled);
			// The mods a visit brings start with its configs on disk, so nothing of it waits for a restart.
			if (!commit.visit() || restart.demand() != RestartDemand.NONE) SessionUpdateState.markNotLoaded(notLoaded);
			// A restart the player is asked for starts into this pack, so it is no visit anymore.
			if (restart.demand() == RestartDemand.REQUIRED) forgetVisit();
			LiveLoadStatus liveStatus = commit.live().status(restart.demand());
			if (restart.demand() == RestartDemand.NONE
					&& (commit.visit() || liveStatus.kind() != LiveLoadStatus.Kind.LOADED)) {
				return new Outcome(Result.NO_RESTART, applied);
			}
			if (commit.showsScreen()) {
				Runnable onContinue = null;
				if (restart.demand() == RestartDemand.NONE) {
					// The summary's Continue now owns the held join: it enters the world without a reconnect.
					JoinContinuation continuation = joinContinuation;
					joinContinuation = null;
					if (continuation != null) {
						onContinue = () -> {
							ScreenManager.restore();
							continuation.finish(JoinOutcome.CONTINUE, false);
						};
					}
				} else {
					LOGGER.info(
							"Update applied with in-game restart demand {}; asking the player to restart",
							restart.demand());
					LOGGER.info("Restart required because: {}", applied.restartReasons());
				}
				ScreenManager.restart(restart.type(), applied.changelogs(), liveStatus, onContinue);
			}
			return new Outcome(
					restart.demand() == RestartDemand.NONE && !commit.showsScreen() ? Result.NO_RESTART
							: Result.RESTART_ASKED,
					applied);
		} catch (UpdateDeferredException e) {
			forgetVisit();
			handoffDeferred(e, deferredRestart, handled, quiet);
			return new Outcome(Result.DEFERRED, null);
		} catch (MissingGenerationContentException e) {
			try {
				BootRecovery.forgetUnresolvableModpack(storage, e);
				return new Outcome(Result.FORGOTTEN, null);
			} catch (IOException recoveryFailure) {
				recoveryFailure.addSuppressed(e);
				fail(recoveryFailure, quiet);
				return new Outcome(Result.FAILED, null);
			}
		} catch (Exception e) {
			forgetVisitThatNeverStarted();
			fail(e, quiet);
			return new Outcome(Result.FAILED, null);
		}
	}

	private void forgetVisit() {
		try {
			storage.forgetVisit();
		} catch (IOException e) {
			LOGGER.error("The visit note could not be cleared; the next launch unloads this modpack", e);
		}
	}

	/** A commit that failed before it moved the active pointer leaves a note no pack answers to. */
	private void forgetVisitThatNeverStarted() {
		try {
			if (storage.openVisit() == null) storage.forgetVisit();
		} catch (IOException e) {
			LOGGER.error("The visit note could not be read; the next launch clears it", e);
		}
	}

	/** The one preview payload builder: every flow states only its name, its screen actions, and what continue/cancel do. */
	private PreviewPayload previewPayload(
			ModpackApply.Prepared plan,
			String modpackName,
			ReviewConsent actions,
			Runnable continueAction,
			Runnable cancelAction) throws IOException {
		UpdatePreview preview = apply.preview(plan);
		if (plan.update() == null) {
			return PreviewPayload.storageRemoval(
					preview, modpackName, apply.connection.origin(), actions, continueAction, cancelAction);
		}
		boolean updateOrRollback = preview.mode() == UpdatePreview.Mode.UPDATE
				|| preview.mode() == UpdatePreview.Mode.ROLLBACK;
		int unverifiedPlanJarCount = updateOrRollback ? apply.sources.unlistedJars(preview.plan()) : 0;
		return PreviewPayload.review(
				preview, modpackName, apply.connection.origin(), unverifiedPlanJarCount, plan.target(),
				apply.sources.unlistedJars(apply.target()), apply.launchWritesUnverified(), apply.sources.unreachable(),
				actions, continueAction, cancelAction);
	}

	boolean confirm(ModpackApply.Prepared prepared, String modpackName, Runnable onConfirm, Runnable onCancel)
			throws IOException {
		PreviewPayload payload = previewPayload(
				prepared, modpackName, reviewConsent(), () -> executor().execute(onConfirm), onCancel);
		// The player already moved exactly these mods for this pack, so the box opens on that answer.
		answers.archiveLocalMods(
				payload.preview().mode() == UpdatePreview.Mode.UPDATE && StateHistory.lastArrivalMovedAway(
						storage, prepared.target().manifest().modpackId(), prepared.update().unownedLocalMods()));
		return ScreenManager.preview(payload);
	}

	private void inGame(Runnable released, Body body) {
		executor().execute(() -> {
			try {
				PackVisits.awaitLeave();
				body.run();
			} catch (Exception e) {
				close();
				if (released != null) ScreenManager.clientThread(released);
				if (!abortedByPlayer(e)) showUpdateFailure(e);
			}
		});
	}

	private void closeAndRelease(Runnable released) {
		close();
		if (released != null) ScreenManager.clientThread(released);
	}

	private void fail(Exception e, Predicate<Throwable> quiet) {
		if (quiet.test(e)) LOGGER.info("Modpack apply was aborted by the player");
		else showUpdateFailure(e);
	}

	/** The in-game restart plan; mod paths a live apply handled need no restart, and a silent correction keeps only a required one. */
	ApplyPolicy.RestartPlan restartPlan(
			ModpackApply.Applied applied,
			boolean silentCorrection,
			Set<String> handledPaths) {
		Set<String> changed = new LinkedHashSet<>(applied.changelogs().changedOrRemovedPaths());
		changed.addAll(applied.changedPaths());
		changed.removeAll(handledPaths);
		ApplyPolicy.RestartPlan inGame = ApplyPolicy
				.inGameRestartPlan(applied.installKind(), applied.restartReasons(), changed);
		if (inGame.demand() == RestartDemand.NONE) updateLoopDetector.clear();
		return !silentCorrection || inGame.demand() == RestartDemand.REQUIRED ? inGame
				: ApplyPolicy.silentCorrectionRestart(inGame);
	}

	private void setFirstInstallLocalModCleanup(boolean archive) {
		if (answers.firstInstall() && gate.isActive()) answers.archiveExistingMods(archive);
	}

	boolean isCancelledByPlayer() {
		return apply.acquisition.isCancelled();
	}

	boolean abortedByPlayer(Throwable cause) {
		return isCancelledByPlayer() || CertificateTrustCancelledException.is(cause)
				|| Throwables.findCause(cause, InterruptedException.class) != null;
	}

	private void cancelConfirmation() {
		if (gate.drop()) close();
	}

	private ReviewPayload payload() {
		long uncached;
		try {
			uncached = apply.acquisition.remainingBytes(apply.target());
		} catch (IOException e) {
			LOGGER.warn("Cannot measure the first-install download cost", e);
			uncached = -1;
		}
		SelectedModpackTarget target = apply.target();
		Boolean launchConsent = answers.launchWritesUnverified();
		return new ReviewPayload(
				target, catalogue(target), patchNotes(target), apply.connection.origin(),
				apply.sources.unlistedJars(apply.target()), List.copyOf(answers.existingModPaths()),
				uncached < 0 ? OptionalLong.empty() : OptionalLong.of(uncached), answers.existingMods().keepExisting(),
				launchConsent != null ? launchConsent : apply.launchWritesUnverified(), apply.sources.unreachable(),
				firstInstallVersionSwitch(target), reviewConsent());
	}

	/**
	 * The switch the first install brings, for the welcome banner only: it trusts every version name, because the plan
	 * built on confirm still asks the launcher meta server and refuses loudly before writing an unknown version.
	 */
	private VersionSwitchNotice firstInstallVersionSwitch(SelectedModpackTarget target) {
		LauncherVersionSwapper.Versions advertised = LauncherVersionSwapper.Versions.advertisedBy(target.flatTarget());
		if (advertised == null) return VersionSwitchNotice.NONE;
		ClientConfigFieldsV3 config = storage.clientConfig().current();
		boolean syncVersions = config == null || config.syncVersions;
		LauncherVersionSwapper.SwitchPlan plan = LauncherVersionSwapper.planSwitch(
				advertised.loader(), advertised.loaderVersion(), advertised.mcVersion(), syncVersions,
				Environment.current().loader(), Environment.current().mcVersion(),
				LauncherVersionSwapper.detect(storage.gameDirectory()), (uid, version) -> true,
				ImplStore::runningJarCovers);
		if (plan.refused() || !plan.required()) return VersionSwitchNotice.NONE;
		if (plan.manual()) return VersionSwitchNotice.MANUAL;
		boolean fatal = plan.axes().contains(LauncherVersionSwapper.Axis.GAME_VERSION)
				|| plan.axes().contains(LauncherVersionSwapper.Axis.LOADER_TYPE);
		return fatal ? VersionSwitchNotice.AUTOMATIC : VersionSwitchNotice.NONE;
	}

	private ChangeSet catalogue(SelectedModpackTarget target) {
		return ChangeSet.catalogue(target.manifest(), ChangeSet.Kind.ADDED, target.selection().selectedGroups())
				.withReferences(apply.sources.pagesOf(target));
	}

	private List<JournalEntry> patchNotes(SelectedModpackTarget target) {
		try {
			return new PackMirror(storage).journalEntries(target.manifest().modpackId());
		} catch (IOException e) {
			LOGGER.warn("Journal mirror is unreadable; first-install history is unavailable", e);
			return List.of();
		}
	}

	/**
	 * Opens the first-install review: scans the loader-visible mods for the cleanup consent, installs the review, and
	 * shows the welcome screen. The caller has already established that the pack has no local state.
	 */
	void beginFirstInstallReview() throws IOException, InterruptedException {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		LOGGER.info("First-time install; scanning existing mods before the review screen");
		apply.lookUpSources();
		if (apply.acquisition.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		answers.beginFirstInstall(ExistingMods.scan(storage));
		if (apply.acquisition.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		gate.open();
		ScreenManager.welcome(payload());
	}

	static void showUpdateFailure(Exception e) {
		ScreenManager.failure(
				FailureRequest.of(
						e, "automodpack.error.update", FailureCategory.UPDATE, FailureDestination.CURRENT_SCREEN,
						null));
	}
}
