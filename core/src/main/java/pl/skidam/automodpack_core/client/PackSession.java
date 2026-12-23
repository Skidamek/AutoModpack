package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.LinkedHashSet;
import java.util.List;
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
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.loader.ImplStore;
import pl.skidam.automodpack_core.loader.LiveModService;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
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
import pl.skidam.automodpack_core.update.ActivePointerView;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.LiveReloaders;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.OwedFiles;
import pl.skidam.automodpack_core.update.PackMirror;
import pl.skidam.automodpack_core.update.PackVisit;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.update.ProjectionOwnership;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.RestartPolicy;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdateLoopDetector;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePreview;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * The one client update session over {@link ModpackApply}: every in-game entry point and the preload launch apply plan,
 * preview, and commit through the single review gate. A review awaits the player, a claim rejects a second confirm
 * click, and the started sentinel refuses a late cancel. Has no screen of its own on the launch path.
 */
class PackSession implements AutoCloseable, JoinSession.JoinUpdater {
	private static final Logger LOGGER = LogManager.getLogger(PackSession.class);
	private static final String MANUAL_DOWNLOAD_TITLE = "automodpack.preload.manualDownload.toast.title";
	private static final String MANUAL_DOWNLOAD_DESCRIPTION = "automodpack.preload.manualDownload.toast.description";
	private static final String LAUNCH_FAILURE = "Failed to apply the selected modpack; no projection changes were made outside the existing transaction guarantees";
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

	/** The player's explicit answer to the unverified jar gate. */
	enum Confirmation {
		ACCEPT, ACCEPT_UNVERIFIED
	}

	enum CancelOutcome {
		CANCELLED_REVIEW, CANCELLED_IDLE, IGNORED
	}

	/** One launch resolution: wait for the welcome, reuse the installed projection, or plan and decide. */
	record LaunchDecision(ApplyPolicy.LaunchAction action, ModpackApply.Prepared prepared) {}

	/** One review the player may confirm; its plan is absent until a first-install confirmed flow plans it. */
	static final class Review {
		private volatile ModpackApply.Prepared plan;
		private boolean confirmed;
		private boolean started;

		private Review(ModpackApply.Prepared plan) {
			this.plan = plan;
		}

		ModpackApply.Prepared plan() {
			return plan;
		}
	}

	@FunctionalInterface
	interface CommitAction<T> {
		T run(ModpackApply.Prepared approved) throws Exception;
	}

	private interface Body {
		void run() throws Exception;
	}

	final ModpackApply apply;
	private final ClientStorage storage;
	private final ProjectionLoader projectionLoader;
	private final UpdateLoopDetector updateLoopDetector;
	private InstallKind installKind = InstallKind.INSTALLED;
	private Set<String> firstInstallLocalModPaths = Set.of();
	private ExistingMods existingMods = ExistingMods.NONE;
	private boolean archiveLocalMods;
	private Boolean launchConsent;
	private Review current;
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

	PackSession(ClientStorage storage, ModpackLoaderService modpackLoader, SelectedModpackTarget target,
			ConnectionJsons.ConnectionInfo connection, PackTransport transport, String storedModpackId,
			boolean storedMayAskUser) {
		this(ModpackApply
				.open(target, storage, connection, transport, storedModpackId, storedMayAskUser, modpackLoader),
				storage, modpackLoader);
	}

	/** Gate-only construction for the review tests; the flow methods require the full storage constructor. */
	PackSession(ModpackApply apply) {
		this(apply, null, null);
	}

	private PackSession(ModpackApply apply, ClientStorage storage, ModpackLoaderService modpackLoader) {
		this.apply = apply;
		this.storage = storage;
		this.projectionLoader = storage == null ? null
				: new ProjectionLoader(storage, this::storedTarget, modpackLoader);
		this.updateLoopDetector = storage == null ? null : UpdateLoopDetector.forRestart(storage);
	}

	/** The actions and live polls a review-backed screen may drive; the seam type, backed by this session. */
	ReviewConsent reviewConsent() {
		return new ReviewConsent(
				this::setFirstInstallLocalModCleanup, this::setLocalModCleanup, this::localModArchive,
				this::startConfirmedUpdate, this::reselectAndPreview, this::setLaunchWritesUnverified,
				this::cancelConfirmation, this::cancelFromPlayer, this::reviewActive, this::reviewClosed,
				apply::sourceAvailability);
	}

	public void cancelFromPlayer() {
		CancelOutcome outcome = cancel();
		if (outcome == CancelOutcome.IGNORED) return;
		LOGGER.info("Modpack update cancelled by the player");
		finishJoin(JoinOutcome.JOIN_CANCELLED, true);
		if (outcome == CancelOutcome.CANCELLED_REVIEW) close();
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
			apply.requireLiveConnection();
			if (!new ClientGenerationStore(storage).hasLocalState(apply.target().manifest().modpackId())
					|| storage.activePointer() == null
					|| !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)) {
				return new InPlay(false, false, changes);
			}
			apply.startSourceFetch();
			// Trust and noticeability are decided before any byte is fetched.
			ModpackApply.Prepared preview = apply
					.planUpdate(InstallKind.INSTALLED, ExistingMods.NONE, false, false, false);
			changes = preview.plan().consequences();
			if (!preview.plan().conflicts().isEmpty() || leavesNewLocalMods(preview)
					|| ApplyPolicy.hasFatalVersionSwitch(preview.plan().restartReasons())
					|| !allowsUnverified(preview, ModpackApply.Consent.APPROVE, Confirmation.ACCEPT)) {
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
			ModpackApply.Prepared prepared = apply.planUpdate(InstallKind.INSTALLED, ExistingMods.NONE, false, true);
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
			apply.requireLiveConnection();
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
			if (isCancelledByPlayer()) return UpdateOutcome.INCOMPLETE;
			handoffDeferred(deferred, UpdateType.UPDATE, false, null, null);
			return UpdateOutcome.INCOMPLETE;
		}
		if (abortedByPlayer(e)) return UpdateOutcome.INCOMPLETE;
		showUpdateFailure(e);
		return UpdateOutcome.INCOMPLETE;
	}

	/** Hands a locked update transaction to the detached helper and requests the appropriate restart. */
	private void handoffDeferred(
			UpdateDeferredException deferred,
			UpdateType restartType,
			boolean preload,
			Set<String> handled,
			Predicate<Throwable> quiet) {
		UpdateRecovery.handoffToHelper(deferred);
		Changelogs changelogs = apply.lastChangelogs();
		if (handled != null && changelogs != null) {
			Set<String> notLoaded = new LinkedHashSet<>(changelogs.changedOrRemovedPaths());
			notLoaded.removeAll(handled);
			SessionUpdateState.markNotLoaded(notLoaded);
		}
		if (quiet == null || !quiet.test(deferred)) new ReLauncher(restartType, changelogs).restart(preload);
	}

	/** The player pressed continue on a first-install welcome; the plan is built and committed under the same review. */
	void startConfirmedUpdate() {
		Review review = currentReview();
		if (review == null) return;
		ScreenManager.waiting(this::cancelFromPlayer);
		executor().execute(() -> {
			try {
				commit(
						review, this::prepareUpdatePlan, new ModpackApply.Consent(archiveLocalMods, launchConsent),
						Confirmation.ACCEPT_UNVERIFIED, this::applyApproved);
			} catch (Exception e) {
				if (isCancelledByPlayer()) close();
				else failed(e);
			}
		});
	}

	void reselectAndPreview(SelectionIntent intent) {
		if (!reviewActive()) throw new IllegalStateException("Modpack review is no longer open");
		apply.cancelBackgroundPrefetch();
		apply.reselectTarget(intent);
		if (installKind == InstallKind.FIRST_INSTALL) {
			review();
			ScreenManager.welcome(payload());
			return;
		}
		ScreenManager.waiting(this::cancelFromPlayer);
		executor().execute(this::startUpdate);
	}

	private ModpackApply.Prepared prepareUpdatePlan() throws Exception {
		apply.requireLiveConnection();
		resetForNewPreview();
		if (isCancelledByPlayer()) throw new InterruptedException("Modpack update cancelled by the player");
		apply.startSourceFetch();
		if (isCancelledByPlayer()) throw new InterruptedException("Modpack update cancelled by the player");
		boolean acquireUpFront = installKind == InstallKind.FIRST_INSTALL;
		return apply.planUpdate(
				installKind, installKind == InstallKind.FIRST_INSTALL ? existingMods : ExistingMods.NONE, true, false,
				acquireUpFront);
	}

	private UpdateOutcome startUpdate() {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		try {
			Review review = review();
			ModpackApply.Prepared prepared = prepareUpdatePlan();
			if (isCancelledByPlayer()) {
				close();
				return UpdateOutcome.INCOMPLETE;
			}
			if (installKind == InstallKind.FIRST_INSTALL || !ApplyPolicy.needsReview(prepared)
					|| returnsUnchanged(prepared)) {
				Confirmation confirmation = installKind == InstallKind.FIRST_INSTALL ? Confirmation.ACCEPT_UNVERIFIED
						: Confirmation.ACCEPT;
				UpdateOutcome outcome = commit(
						review, () -> apply.completeAcquiredPlan(prepared, true),
						new ModpackApply.Consent(false, launchConsent), confirmation, this::applyApproved);
				return outcome == null ? UpdateOutcome.INCOMPLETE : outcome;
			}
			Review previewReview = review(prepared);
			apply.startBackgroundPrefetch(prepared);
			Runnable continueAction = () -> {
				try {
					WorkStatus.phase(WorkStatus.Phase.APPLYING);
					commit(
							previewReview, () -> apply.completeAcquiredPlan(prepared, true),
							new ModpackApply.Consent(archiveLocalMods, launchConsent), Confirmation.ACCEPT_UNVERIFIED,
							this::applyApproved);
				} catch (Exception e) {
					if (isCancelledByPlayer()) close();
					else failed(e);
				}
			};
			Runnable cancelAction = () -> {
				apply.cancelBackgroundPrefetch();
				cancelReview();
				detachOnDeclinedUpdate();
				finishJoin(JoinOutcome.JOIN_CANCELLED, true);
				close();
			};
			UpdateOutcome outcome = confirm(prepared, prepared.modpackName(), continueAction, cancelAction)
					? UpdateOutcome.REVIEW_OPENED
					: UpdateOutcome.INCOMPLETE;
			if (outcome != UpdateOutcome.REVIEW_OPENED) {
				apply.cancelBackgroundPrefetch();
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
			ModpackApply.Prepared prepared = apply.planUpdate(InstallKind.INSTALLED, ExistingMods.NONE, false, false);
			if (ApplyPolicy.reviewsNewGeneration(prepared)) {
				handedBack = true;
				return SilentOutcome.NEEDS_REVIEW;
			}
			if (!allowsUnverified(prepared, ModpackApply.Consent.APPROVE, Confirmation.ACCEPT)) {
				// A platform hit missing from the local cache is not unverified: ask the lookup before blocking an untrusted write.
				apply.startSourceFetch();
				if (!allowsUnverified(prepared, ModpackApply.Consent.APPROVE, Confirmation.ACCEPT)) {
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

	// --- the preload launch apply: decide, apply, and own the restart tail ---

	/** Applies the selected pack during launch, then closes the session, as every launch exit did. */
	void applyLaunch(boolean applyFirstInstall, boolean offline, Callable<Boolean> needsWork) throws Exception {
		apply.preloadProgress(LoaderServices.preloadProgress());
		try {
			launch(applyFirstInstall, offline, needsWork);
		} finally {
			close();
		}
	}

	private void launch(boolean applyFirstInstall, boolean offline, Callable<Boolean> needsWork) throws Exception {
		try {
			LaunchDecision decision = decideLaunch(applyFirstInstall, offline, needsWork);
			if (decision.action() == ApplyPolicy.LaunchAction.APPLY) {
				long start = System.currentTimeMillis();
				ModpackApply.Applied applied = apply
						.apply(apply.consent(decision.prepared(), ModpackApply.Consent.APPROVE));
				if (applyFirstInstall) rememberLaunchConsent();
				if (decision.prepared().installKind() == InstallKind.INSTALLED) recordLaunchApplyReceipt(applied);
				ApplyPolicy.RestartPlan restart = launchRestartPlan(applied);
				LOGGER.info(
						"Launch apply completed; restart demand: {} Took: {}ms", restart.demand(),
						System.currentTimeMillis() - start);
				restartAfterLaunchApply(applied, restart);
			} else if (decision.action() == ApplyPolicy.LaunchAction.REUSE_ACTIVE) {
				if (applyFirstInstall) rememberLaunchConsent();
				if (decision.prepared() != null) LaunchApplyState.recordStandardModsFingerprint(storage);
			}
			apply.reconcileStaging();
		} catch (UpdateDeferredException e) {
			handoffDeferred(e, UpdateType.UPDATE, true, null, null);
		} catch (MissingGenerationContentException e) {
			BootRecovery.forgetUnresolvableModpack(storage, e);
		} catch (Exception e) {
			PreloadErrors.error(LOGGER, LAUNCH_FAILURE, e);
		}
		// A failed apply keeps the previous projection, so the game still boots with it. A projection that cannot load
		// crashes the boot, as it does when no apply ran.
		projectionLoader.loadSelectedActiveProjection();
	}

	/**
	 * One launch resolution: wait for the welcome, reuse the installed projection, or plan and decide. First install
	 * waits for in-game review unless {@code trustedBootstrap} is set. Offline skips the live-connection guard because
	 * the target was resolved from local storage; acquisition still fails loudly when content is missing locally.
	 */
	LaunchDecision decideLaunch(boolean trustedBootstrap, boolean offline, Callable<Boolean> needsWork)
			throws Exception {
		SelectedModpackTarget target = apply.targetOrNull();
		if (target == null) {
			LOGGER.info("Skipping launch apply because no resolved target is available");
			return new LaunchDecision(ApplyPolicy.LaunchAction.SKIP_NO_TARGET, null);
		}
		if (!offline) apply.requireLiveConnection();
		boolean firstInstall = !new ClientGenerationStore(storage).hasLocalState(target.manifest().modpackId());
		if (firstInstall && !trustedBootstrap) {
			try {
				apply.preacquire();
			} catch (ManualDownloadRequiredException e) {
				LOGGER.info("The first install will ask the player for some files: {}", e.getMessage());
			}
			LOGGER.info("Launch apply is waiting for first-install review");
			return new LaunchDecision(ApplyPolicy.LaunchAction.WAIT_FOR_REVIEW, null);
		}
		if (!firstInstall && launchCanReuse(needsWork)) {
			LOGGER.info("Launch apply reused the active projection");
			return new LaunchDecision(ApplyPolicy.LaunchAction.REUSE_ACTIVE, null);
		}
		apply.startSourceFetch();
		ModpackApply.Prepared prepared;
		try {
			prepared = apply.planUpdate(null, ExistingMods.NONE, false, false);
		} catch (ManualDownloadRequiredException e) {
			LOGGER.warn("Launch apply skipped: {}. Joining the server opens them", e.getMessage());
			SessionNotices.postKey(
					MANUAL_DOWNLOAD_TITLE, MANUAL_DOWNLOAD_DESCRIPTION,
					InstalledPacks.noticeName(storage, target.manifest()));
			return new LaunchDecision(ApplyPolicy.LaunchAction.SKIP_MANUAL_DOWNLOAD, null);
		}
		ApplyPolicy.LaunchAction action = ApplyPolicy.launchDecision(
				prepared.installKind(),
				prepared.plan().restartReasons().contains(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH),
				leavesNewLocalMods(prepared), apply.planWritesUnverifiedJar(prepared.plan()), trustedBootstrap,
				launchWritesUnverified(), ApplyPolicy.needsReview(prepared));
		if (action == ApplyPolicy.LaunchAction.SKIP_MANUAL_VERSION) {
			LOGGER.warn(
					"Launch apply skipped: the selected pack needs Minecraft {} ({}) and this launcher cannot switch versions automatically - join the server in-game to sync it, then set the instance's version manually",
					target.flatTarget().mcVersion, target.flatTarget().loader);
		} else if (action == ApplyPolicy.LaunchAction.WAIT_FOR_REVIEW) {
			LOGGER.info(
					"Launch apply skipped: joining the server asks about mods this pack never ran with: {}",
					prepared.update().unownedLocalMods().keySet());
		} else if (action == ApplyPolicy.LaunchAction.SKIP_UNVERIFIED_JARS) {
			LOGGER.warn(
					"Launch apply aborted: unverified jars will not be written during preload; leaving the live pack unchanged");
		} else if (action == ApplyPolicy.LaunchAction.REUSE_ACTIVE) {
			LOGGER.info("Launch apply reused the active projection");
		}
		return new LaunchDecision(action, prepared);
	}

	/** One launch restart tail: relaunch at preload when the applied plan needs it, with the loop guard. */
	private void restartAfterLaunchApply(ModpackApply.Applied applied, ApplyPolicy.RestartPlan restart) {
		if (restart.demand() != RestartDemand.REQUIRED) {
			LOGGER.info("Launch apply needs no restart at preload; hot-loading the fresh pack in this boot");
			return;
		}
		if (restart.guard() == ApplyPolicy.RestartGuard.SUPPRESSED) {
			PreloadErrors.error(
					LOGGER,
					"Automatic restart loop detected. AutoModpack already requested two rapid restarts for the same correction state.");
			LOGGER.error("Corrections were applied but still require a restart: {}", applied.restartReasons());
			LOGGER.error(
					"Another automatic restart was suppressed. The modpack may not be fully active; inspect the surrounding logs and report recurring issues at https://github.com/Skidamek/AutoModpack/issues");
			markNotLoaded(applied);
			return;
		}
		if (restart.guard() == ApplyPolicy.RestartGuard.FAILED) {
			PreloadErrors.error(
					LOGGER,
					"Refusing the automatic restart because the restart-loop state could not be read or written; the modpack may not be fully active until the state files are writable again.");
			LOGGER.error("Corrections were applied but still require a restart: {}", applied.restartReasons());
			markNotLoaded(applied);
			return;
		}
		LOGGER.info("Restart required because: {}", applied.restartReasons());
		LoaderServices.preloadProgress().stage("Restart required");
		new ReLauncher(restart.type(), applied.changelogs()).restart(true);
	}

	ApplyPolicy.RestartPlan launchRestartPlan(ModpackApply.Applied applied) {
		boolean absorbStandardModsMutations = Environment.isPrelaunching() && Environment.installed() != null
				&& Environment.installed().runsBeforeModsDiscovery() && !applied.touchedStandardEarlyServiceMod();
		ApplyPolicy.RestartPlan plan = ApplyPolicy
				.launchRestartPlan(applied.installKind(), applied.restartReasons(), absorbStandardModsMutations);
		return plan.demand() == RestartDemand.REQUIRED
				? new ApplyPolicy.RestartPlan(plan.demand(), plan.type(), restartGuard(applied))
				: plan;
	}

	private boolean launchCanReuse(Callable<Boolean> needsWork) throws Exception {
		return !hasPendingProjectionWork() && !isDetachedActive() && standardModsUnchanged() && !needsWork.call();
	}

	private boolean standardModsUnchanged() {
		try {
			String recorded = storage.standardModsFingerprint();
			return !recorded.isEmpty() && recorded.equals(LaunchApplyState.standardModsFingerprint(storage));
		} catch (IOException | RuntimeException e) {
			return false;
		}
	}

	private boolean isDetachedActive() {
		try {
			ActivePointerView active = storage.activePointer();
			return active == null || active.detached();
		} catch (IOException e) {
			return true;
		}
	}

	private boolean hasPendingProjectionWork() {
		return UpdateCommit.transactionPending(storage)
				|| !ProjectionAvailability.stateStanding(storage.gameDirectory()).none();
	}

	private boolean launchWritesUnverified() {
		SelectedModpackTarget target = apply.targetOrNull();
		return storage != null && target != null
				&& LaunchApplyState.allowsUnverifiedLaunchWrites(storage, target.manifest().modpackId());
	}

	private void rememberLaunchConsent() {
		SelectedModpackTarget target = apply.targetOrNull();
		if (target != null) {
			LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, target.manifest().modpackId(), true);
		}
	}

	/** No screen showed this update, so a notice names the optional groups it brought. */
	private void announceNewGroups(ModpackApply.Applied applied) {
		if (!applied.newGroups().isEmpty()) {
			ProjectionLoader.postUpdatedNotice(storage, apply.target().manifest(), applied.newGroups());
		}
	}

	private void recordLaunchApplyReceipt(ModpackApply.Applied applied) {
		SelectedModpackTarget target = apply.targetOrNull();
		if (target != null
				&& (!applied.changelogs().changedOrRemovedPaths().isEmpty() || !applied.newGroups().isEmpty())) {
			LaunchApplyState.recordUnseenApply(storage, target.manifest().modpackId(), applied.newGroups());
		}
	}

	/**
	 * Records the restart and reports the loop guard's verdict; a guard state that cannot be read or written fails
	 * closed, because the next boot would have no record of this restart and could loop forever.
	 */
	private ApplyPolicy.RestartGuard restartGuard(ModpackApply.Applied applied) {
		try {
			return updateLoopDetector.evaluateAndRecord(stateFingerprint(applied))
					.decision() == UpdateLoopDetector.Decision.SUPPRESS ? ApplyPolicy.RestartGuard.SUPPRESSED
							: ApplyPolicy.RestartGuard.ALLOW;
		} catch (IOException e) {
			PreloadErrors.error(
					LOGGER,
					"Cannot record the restart-loop state; refusing the automatic restart rather than restarting unguarded",
					e);
			return ApplyPolicy.RestartGuard.FAILED;
		}
	}

	private String stateFingerprint(ModpackApply.Applied applied) throws IOException {
		ActivePointerView state = storage.activePointer();
		String contentToken = state == null ? "none" : state.contentToken();
		List<String> reasonIds = applied.restartReasons().stream().map(Enum::name).toList();
		return String.join(
				"\n", storage.activeDirectory().toAbsolutePath().normalize().toString(), contentToken,
				String.join(",", reasonIds));
	}

	// --- the in-game flows ---

	void loadModpack() throws Exception {
		projectionLoader.loadModpack();
	}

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
			Review review = review(apply.planRestore(seq));
			// The snapshot's files were all in this instance before, so no jar needs a new acknowledgement.
			Outcome outcome = commit(
					review, null, ModpackApply.Consent.APPROVE, Confirmation.ACCEPT_UNVERIFIED,
					approved -> commitApproved(approved, UpdateType.UPDATE, e -> false));
			close();
			if (outcome != null && outcome.result() == Result.NO_RESTART) ScreenManager.clientThread(restoredLive);
		});
	}

	@Override
	public void close() {
		synchronized (this) {
			current = null;
		}
		finishJoin(isCancelledByPlayer() ? JoinOutcome.JOIN_CANCELLED : JoinOutcome.UPDATE_REQUIRED, true);
		apply.close();
		ScreenManager.restore();
	}

	/** Plans and presents one switch or rollback; returns whether a review preview took the screen. */
	boolean select(
			Callable<Optional<ModpackApply.Prepared>> plan,
			String modpackName,
			Runnable released,
			boolean alwaysPreview) throws Exception {
		return select(plan, modpackName, released, prepared -> alwaysPreview || switchNeedsPreview(prepared));
	}

	private boolean select(
			Callable<Optional<ModpackApply.Prepared>> plan,
			String modpackName,
			Runnable released,
			Predicate<ModpackApply.Prepared> needsPreview) throws Exception {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		resetForNewPreview();
		Optional<ModpackApply.Prepared> planned = plan.call();
		if (planned.isEmpty() || apply.isCancelled()) {
			closeAndRelease(released);
			return false;
		}
		ModpackApply.Prepared prepared = planned.get();
		Review review = review(prepared);
		if (!needsPreview.test(prepared)) {
			applySwitch(review, prepared, false, released);
			return false;
		}
		if (confirm(
				prepared, modpackName, () -> inGame(released, () -> applySwitch(review, prepared, true, released)),
				() -> closeAndRelease(released))) {
			return true;
		}
		closeAndRelease(released);
		return false;
	}

	/** A switch previews for a fatal version switch, a jar it would write without stored launch consent, or a local mod it would leave behind. */
	boolean switchNeedsPreview(ModpackApply.Prepared plan) {
		if (plan.update() == null) {
			return ApplyPolicy.switchNeedsPreview(false, false, false, false, false);
		}
		try {
			UpdatePreview preview = apply.preview(plan);
			return ApplyPolicy.switchNeedsPreview(
					true, ApplyPolicy.hasFatalVersionSwitch(plan.plan().restartReasons()),
					apply.planWritesUnverifiedJar(preview.plan()), launchWritesUnverified(),
					!preview.unownedLocalMods().isEmpty());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	void applySwitch(Review review, ModpackApply.Prepared prepared, boolean reviewed, Runnable released)
			throws Exception {
		Outcome outcome = commit(
				review, null, new ModpackApply.Consent(reviewed && archiveLocalMods, reviewed ? launchConsent : null),
				reviewed ? Confirmation.ACCEPT_UNVERIFIED : Confirmation.ACCEPT,
				approved -> commitApproved(approved, UpdateType.SELECT, e -> apply.isCancelled()));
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
		ModpackApply.Prepared prepared = apply.planRemoval(kind, modpackName);
		Review review = review(prepared);
		boolean shown = confirm(prepared, modpackName, () -> inGame(released, () -> {
			Outcome outcome = commit(
					review, null, ModpackApply.Consent.APPROVE, Confirmation.ACCEPT,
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
		return select(apply::planSwitch, apply.modpackName(), null, prepared -> !returnsUnchanged(prepared))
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
					&& !leavesNewLocalMods(prepared)
					&& RestartPolicy.atPreload(prepared.plan().restartReasons(), false) == RestartDemand.NONE
					&& allowsUnverified(prepared, ModpackApply.Consent.APPROVE, Confirmation.ACCEPT);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Whether the plan leaves local mods beside the pack that were not there when it last ran, so only the player can say. */
	private boolean leavesNewLocalMods(ModpackApply.Prepared prepared) throws IOException {
		return !StateHistory
				.lastRanWith(storage, prepared.target().manifest().modpackId(), prepared.update().unownedLocalMods());
	}

	/** Whether packs load only on their server and this join brings a pack that is not the active one. */
	private boolean joinsOtherPack(SelectedModpackTarget target) {
		return target != null && apply.fromServer() && PackVisits.enabled(storage)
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
			ModpackApply.Prepared prepared = planLeave();
			LiveLoad live = LiveLoad.plan(storage, prepared.plan(), LoaderServices.liveModsOrNull());
			if (!goesLive(prepared, live)) return false;
			Outcome outcome = runCommit(prepared, UpdateType.UPDATE, e -> false, Commit.visit(live));
			if (outcome.applied() != null || outcome.result() == Result.DEFERRED) detachAgain(visit);
			return true;
		} finally {
			// The player is elsewhere by now: only the apply session closes, never ScreenManager.restore().
			apply.close();
		}
	}

	/** Goes back to what was active before the visit while no mod is loaded yet. */
	void endVisitAtLaunch(PackVisit visit) throws Exception {
		apply.preloadProgress(LoaderServices.preloadProgress());
		try {
			ModpackApply.Applied applied = apply.apply(planLeave());
			detachAgain(visit);
			restartAfterLaunchApply(applied, launchRestartPlan(applied));
		} catch (UpdateDeferredException e) {
			handoffDeferred(e, UpdateType.UPDATE, true, null, null);
		} finally {
			apply.close();
		}
	}

	private ModpackApply.Prepared planLeave() throws Exception {
		ModpackApply.Prepared prepared = apply.targetOrNull() == null
				? apply.planRemoval(ModpackApply.RemovalKind.DEACTIVATION, "")
				: apply.planReturn();
		return apply.consent(prepared, ModpackApply.Consent.APPROVE);
	}

	private void detachAgain(PackVisit visit) throws IOException {
		if (visit.previousDetached() && storage.activeModpackId().equals(visit.previousModpackId())) {
			new ProjectionOwnership(storage).declareDetached(visit.previousModpackId());
		}
	}

	private ModpackJsons.ModpackContentFields storedTarget() throws IOException {
		return new ClientGenerationStore(storage).readActiveTarget()
				.map(SelectedModpackTarget::flatTarget)
				.orElse(null);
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
			handoffDeferred(e, deferredRestart, false, handled, quiet);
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
			return PreviewPayload
					.storageRemoval(preview, modpackName, apply.joinOrigin(), actions, continueAction, cancelAction);
		}
		boolean updateOrRollback = preview.mode() == UpdatePreview.Mode.UPDATE
				|| preview.mode() == UpdatePreview.Mode.ROLLBACK;
		int unverifiedPlanJarCount = updateOrRollback ? apply.planUnverifiedJarCount(preview.plan()) : 0;
		return PreviewPayload.review(
				preview, modpackName, apply.joinOrigin(), unverifiedPlanJarCount, plan.target(),
				apply.unverifiedSelectedJarPaths(), apply.selectedJarSourceCounts(), launchWritesUnverified(),
				apply.unreachableProviders(), actions, continueAction, cancelAction);
	}

	boolean confirm(ModpackApply.Prepared prepared, String modpackName, Runnable onConfirm, Runnable onCancel)
			throws IOException {
		PreviewPayload payload = previewPayload(
				prepared, modpackName, reviewConsent(), () -> executor().execute(onConfirm), onCancel);
		// The player already moved exactly these mods for this pack, so the box opens on that answer.
		archiveLocalMods = payload.preview().mode() == UpdatePreview.Mode.UPDATE && StateHistory.lastArrivalMovedAway(
				storage, prepared.target().manifest().modpackId(), prepared.update().unownedLocalMods());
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
				if (!apply.isCancelled()) showUpdateFailure(e);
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

	/** The in-game restart plan; a silent correction keeps only a required restart. */
	ApplyPolicy.RestartPlan restartPlan(ModpackApply.Applied applied, boolean silentCorrection) {
		return restartPlan(applied, silentCorrection, Set.of());
	}

	/** The in-game restart plan; mod paths a live apply handled need no restart, so only the rest counts. */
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
		if (installKind != InstallKind.FIRST_INSTALL || !reviewActive()) return;
		existingMods = archive ? ExistingMods.archive(firstInstallLocalModPaths) : ExistingMods.keep();
	}

	private void setLocalModCleanup(boolean archive) {
		archiveLocalMods = archive;
	}

	private boolean localModArchive() {
		return archiveLocalMods;
	}

	private void setLaunchWritesUnverified(boolean allowed) {
		launchConsent = allowed;
	}

	/** A new review starts from keep and the stored consent; an earlier dialog's answer is never written by this one. */
	void resetForNewPreview() {
		archiveLocalMods = false;
		if (installKind != InstallKind.FIRST_INSTALL) launchConsent = null;
	}

	Boolean stagedLaunchConsent() {
		return launchConsent;
	}

	ExistingMods existingMods() {
		return existingMods;
	}

	InstallKind installKind() {
		return installKind;
	}

	boolean isCancelledByPlayer() {
		return apply.isCancelled();
	}

	boolean abortedByPlayer(Throwable cause) {
		return isCancelledByPlayer() || CertificateTrustCancelledException.is(cause)
				|| Throwables.findCause(cause, InterruptedException.class) != null;
	}

	private void cancelConfirmation() {
		if (cancelReview()) close();
	}

	private ReviewPayload payload() {
		long uncached;
		try {
			uncached = apply.remainingSelectedBytes();
		} catch (IOException e) {
			LOGGER.warn("Cannot measure the first-install download cost", e);
			uncached = -1;
		}
		SelectedModpackTarget target = apply.target();
		return new ReviewPayload(
				target, catalogue(target), patchNotes(target), apply.joinOrigin(), apply.unverifiedSelectedJarPaths(),
				apply.selectedJarSourceCounts(), List.copyOf(firstInstallLocalModPaths),
				uncached < 0 ? OptionalLong.empty() : OptionalLong.of(uncached), existingMods.keepExisting(),
				launchConsent != null ? launchConsent : launchWritesUnverified(), apply.unreachableProviders(),
				firstInstallVersionSwitch(target), reviewConsent());
	}

	/**
	 * The switch the first install brings, for the welcome banner only: it trusts every version name, because the plan
	 * built on confirm still asks the launcher meta server and refuses loudly before writing an unknown version.
	 */
	private VersionSwitchNotice firstInstallVersionSwitch(SelectedModpackTarget target) {
		LauncherVersionSwapper.Versions advertised = LauncherVersionSwapper.Versions.advertisedBy(target.flatTarget());
		if (advertised == null) return VersionSwitchNotice.NONE;
		ClientConfigJsons.ClientConfigFieldsV3 config = storage.clientConfig().current();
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
				.withReferences(apply::mainPageUrlsForCatalogue);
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
		installKind = InstallKind.FIRST_INSTALL;
		LOGGER.info("First-time install; scanning existing mods before the review screen");
		apply.startSourceFetch();
		if (apply.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		firstInstallLocalModPaths = ExistingMods.scan(storage);
		existingMods = ExistingMods.keep();
		launchConsent = null;
		if (apply.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		review();
		ScreenManager.welcome(payload());
	}

	// --- the review gate ---

	synchronized Review review() {
		return install(null);
	}

	synchronized Review review(ModpackApply.Prepared plan) {
		return install(plan);
	}

	private Review install(ModpackApply.Prepared plan) {
		if (current != null && current.started) throw new IllegalStateException("The modpack commit already began");
		return current = new Review(plan);
	}

	synchronized Review currentReview() {
		return current;
	}

	synchronized boolean reviewActive() {
		return current != null && !current.confirmed;
	}

	synchronized boolean reviewClosed() {
		return current == null;
	}

	synchronized boolean isStarted() {
		return current != null && current.started;
	}

	/**
	 * Claims the review, optionally plans, records consent, crosses the commit gate, and runs the action. Returns null
	 * when the review was already confirmed, replaced, cancelled, or refuses an unverified jar without an explicit
	 * acknowledgement; the action never runs in those cases.
	 */
	<T> T commit(
			Review review,
			Callable<ModpackApply.Prepared> preparation,
			ModpackApply.Consent consent,
			Confirmation confirmation,
			CommitAction<T> action) throws Exception {
		ModpackApply.Prepared plan = preparation == null ? review.plan : null;
		if (preparation == null) {
			if (!stillCurrent(review)) return null;
			if (!allowsUnverified(plan, consent, confirmation)) return refuseUnverified();
			synchronized (this) {
				if (current != review || review.confirmed) return null;
				review.confirmed = true;
			}
		} else {
			synchronized (this) {
				if (!stillCurrent(review) || review.confirmed) return null;
				review.confirmed = true;
			}
			plan = preparation.call();
			if (plan == null) throw new IllegalStateException("The modpack review has no plan to commit");
			review.plan = plan;
			if (!stillCurrent(review)) return null;
			if (!allowsUnverified(plan, consent, confirmation)) return refuseUnverified();
		}
		ModpackApply.Prepared approved = apply.consent(plan, consent);
		review.plan = approved;
		if (!stillCurrent(review)) return null;
		synchronized (this) {
			if (current != review || review.started) return null;
			review.started = true;
		}
		return action.run(approved);
	}

	private synchronized boolean stillCurrent(Review review) {
		return current == review && !apply.isCancelled();
	}

	private boolean allowsUnverified(
			ModpackApply.Prepared plan,
			ModpackApply.Consent consent,
			Confirmation confirmation) {
		if (plan == null) return true;
		boolean acknowledged = confirmation == Confirmation.ACCEPT_UNVERIFIED
				|| consent != null && Boolean.TRUE.equals(consent.launchWritesUnverified());
		return ApplyPolicy.allowsUnverifiedJarWrite(
				apply.planWritesUnverifiedJar(plan.plan()), acknowledged, launchWritesUnverified());
	}

	/** Unreachable while the previews ask the same gate, so reaching it is a bug that must surface, not a quiet no-op. */
	private static <T> T refuseUnverified() {
		throw new IllegalStateException(
				"Refusing to commit an unverified jar without an explicit acknowledgement or stored launch consent");
	}

	/** Cancels the current review or the idle session; a started commit is a durable fact and refuses the cancel. */
	synchronized CancelOutcome cancel() {
		Review review = current;
		if (review != null && review.started) {
			LOGGER.info("Ignoring modpack update cancellation because the commit already began");
			return CancelOutcome.IGNORED;
		}
		current = null;
		if (!apply.cancelFromPlayer()) return CancelOutcome.IGNORED;
		return review != null ? CancelOutcome.CANCELLED_REVIEW : CancelOutcome.CANCELLED_IDLE;
	}

	/** Drops an open review without cancelling the engine; an executing review refuses. */
	synchronized boolean cancelReview() {
		if (current == null || current.started) return false;
		current = null;
		return true;
	}

	static void showUpdateFailure(Exception e) {
		ScreenManager.failure(
				FailureRequest.of(
						e, "automodpack.error.update", FailureCategory.UPDATE, FailureDestination.CURRENT_SCREEN,
						null));
	}

	private static void markNotLoaded(ModpackApply.Applied applied) {
		SessionUpdateState.markNotLoaded(applied.changelogs().changedOrRemovedPaths());
	}
}
