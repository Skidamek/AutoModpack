package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.UpdateDeferredException;

/**
 * The client flow facade over {@link ModpackApply}: launch, join, manager, switch, and lifecycle callers get one
 * object that owns the engine, the review, and the screen that outlives them. Every apply decision and commit lives
 * in {@link ModpackApply}; this class only turns its data into screens, hot-loads, and relaunches.
 */
public class ModpackUpdater implements AutoCloseable {
	private static final Logger LOGGER = LogManager.getLogger(ModpackUpdater.class);

	/** The update engine's background pool: one daemon-thread pool for flow, review, and controller dispatch on the client; the transport keeps its own. */
	private static final ExecutorService APP_EXECUTOR = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "automodpack-update");
		t.setDaemon(true);
		return t;
	});

	/** The app's client-side background pool. */
	public static ExecutorService executor() {
		return APP_EXECUTOR;
	}

	private final ModpackApply apply;
	private final ClientStorage storage;
	private final ProjectionLoader projectionLoader;
	private final ReviewSession review;
	private final LifecycleFlow lifecycle;

	public ModpackUpdater(SelectedModpackTarget selectedTarget, ConnectionJsons.ConnectionInfo connectionInfo, Secrets.Secret secret, ClientStorage storage, ModpackLoaderService modpackLoader) {
		this(ModpackApply.open(selectedTarget, connectionInfo, secret, storage, modpackLoader));
	}

	public ModpackUpdater(ConnectionJsons.ConnectionInfo connectionInfo, Secrets.Secret secret, ClientStorage storage, ModpackLoaderService modpackLoader) {
		this(ModpackApply.open(null, connectionInfo, secret, storage, modpackLoader));
	}

	public ModpackUpdater(SelectedModpackTarget selectedTarget, ConnectionJsons.ConnectionInfo connectionInfo, Secrets.Secret secret, ClientStorage storage, PackTransport transport,
			ModpackLoaderService modpackLoader) {
		this(ModpackApply.open(selectedTarget, connectionInfo, secret, storage, transport, modpackLoader));
	}

	ModpackUpdater(SelectedModpackTarget selectedTarget, ClientStorage storage, ModpackApply.TransferSessionOpener transferSessionOpener, ModpackLoaderService modpackLoader) {
		this(ModpackApply.open(selectedTarget, storage, transferSessionOpener, modpackLoader));
	}

	private ModpackUpdater(ModpackApply apply) {
		this.apply = apply;
		this.storage = apply.storage();
		this.projectionLoader = new ProjectionLoader(storage, apply::storedTarget, apply.modpackLoader());
		this.review = new ReviewSession(this, apply, storage);
		this.lifecycle = new LifecycleFlow(this);
	}

	ModpackApply apply() {
		return apply;
	}

	ClientStorage storage() {
		return storage;
	}

	private String getModpackName() {
		return apply.modpackName();
	}

	/** The review this engine drives; package-visible so the state machine tests drive the same instance the engine does. */
	ReviewSession reviewSession() {
		return review;
	}

	/** The actions and live polls a review-backed screen may drive; the seam type, backed by this engine's review. */
	ReviewConsent reviewConsent() {
		return review.reviewConsent();
	}

	public void cancelFromPlayer() {
		review.cancelFromPlayer();
	}

	/** Explicit attach of a detached pack: the player asked to sync to the server head, so the reviewed update runs and its commit dissolves the detachment. */
	public void attachAndSync() {
		requestAttach();
		processModpackUpdate(true);
	}

	/** Declares the attaching intent of an explicitly requested sync; an attached pack simply stays attached. */
	public void requestAttach() {
		apply.requestAttach();
	}

	/** How an update attempt ended: a player-facing review took over the screen, the update applied inline, or nothing was applied. */
	public enum UpdateOutcome {
		/** A first-install welcome or a review preview took the screen; completion belongs to that flow now. */
		REVIEW_OPENED,
		/** The update applied inline; nothing is pending and the pack is current. */
		APPLIED,
		/** Cancelled by the player, deferred to a restart, or failed; the wait episode is settled. */
		INCOMPLETE
	}

	/**
	 * When {@code showWaitingScreen} is false a player-facing screen already owns the wait and shows its own busy state.
	 * Returns {@link UpdateOutcome#APPLIED} exactly when the update ran inline to completion; {@link
	 * UpdateOutcome#REVIEW_OPENED} when a player-facing flow took over (first-install welcome, or a review preview
	 * accepted for display); {@link UpdateOutcome#INCOMPLETE} when the flow was cancelled, deferred to a restart, or
	 * failed. A wait episode never outlives this call: a successor screen or {@link ScreenManager#restore()} settled it.
	 */
	public UpdateOutcome processModpackUpdate(boolean showWaitingScreen) {
		try {
			apply.requireLiveConnection();
			if (showWaitingScreen) ScreenManager.waiting(review::cancelFromPlayer);
			apply.target();

			// Handle a modpack installed for the first time: the local-mod consent and group defaults only apply here
			if (!apply.hasLocalState()) {
				review.beginFirstInstallReview();
				return UpdateOutcome.REVIEW_OPENED;
			}
			// Handle an installed modpack without an active projection: reactivate it through the reviewed switch plan
			if (apply.activeProjectionMissing()) return SwitchFlow.previewAndApply(this, getModpackName(), SwitchFlow.PreviewPolicy.ALWAYS, false, null);
			return review.startUpdate(showWaitingScreen);
		} catch (UpdateDeferredException e) {
			Changelogs changelogs = apply.lastChangelogs();
			close();
			if (review.isCancelledByPlayer()) return UpdateOutcome.INCOMPLETE;
			UpdateRecovery.handoffToHelper(e);
			new ReLauncher(UpdateType.UPDATE, changelogs).restart(false);
			return UpdateOutcome.INCOMPLETE;
		} catch (Exception e) {
			close();
			if (review.abortedByPlayer(e)) return UpdateOutcome.INCOMPLETE;
			showUpdateFailure(e);
			return UpdateOutcome.INCOMPLETE;
		}
	}

	/**
	 * Applies the selected pack during launch. Preload has no review screen. The plan's restart reasons are the
	 * authority: a deferred transaction restarts for the detached helper. First install waits for in-game review unless
	 * {@code applyFirstInstall} is set (trusted bootstrap). Offline skips the live-connection guard because the target
	 * was resolved from local storage; acquisition still fails loudly when content is missing locally.
	 */
	void applyLaunch(boolean applyFirstInstall, boolean offline, Callable<Boolean> needsWork) {
		runReviewedFlow(new ApplyFlow(() -> new ReLauncher(UpdateType.UPDATE, apply.lastChangelogs()).restart(true),
				e -> PreloadErrors.error(LOGGER, "Failed to apply the selected modpack; no projection changes were made outside the existing transaction guarantees", e), this::closeLaunchApply),
				() -> launchApply(applyFirstInstall, offline, needsWork));
	}

	private void launchApply(boolean applyFirstInstall, boolean offline, Callable<Boolean> needsWork) throws Exception {
		ModpackApply.LaunchDecision gate = apply.gateLaunch(applyFirstInstall, offline, needsWork);
		switch (gate.action()) {
			case SKIP_NO_TARGET -> LOGGER.info("Skipping launch apply because no resolved target is available");
			case WAIT_FOR_REVIEW -> {
			}
			case REUSE_ACTIVE -> {
				if (applyFirstInstall) apply.rememberLaunchConsent();
			}
			case NEEDS_PLAN -> {
				apply.startSourceLookup();
				long start = System.currentTimeMillis();
				ModpackApply.Prepared prepared = apply.planUpdate(null, ExistingMods.NONE, false, false);
				ModpackApply.LaunchDecision decision = apply.decideLaunch(prepared, applyFirstInstall);
				switch (decision.action()) {
					case APPLY -> {
						ModpackApply.Prepared approved = apply.consent(decision.prepared(), ModpackApply.Consent.APPROVE);
						ModpackApply.Applied applied = apply.apply(approved);
						if (applyFirstInstall) apply.rememberLaunchConsent();
						apply.recordLaunchApplyReceipt(applied.changelogs());
						ModpackApply.RestartPlan restart = apply.restartPlan(applied, ModpackApply.RestartMode.LAUNCH);
						LOGGER.info("Launch apply completed; restart demand: {} Took: {}ms", restart.demand(), System.currentTimeMillis() - start);
						restartAfterLaunchApply(applied, restart);
					}
					case REUSE_ACTIVE -> {
						if (applyFirstInstall) apply.rememberLaunchConsent();
						apply.recordStandardModsFingerprint();
					}
					default -> {
					}
				}
			}
			default -> {
			}
		}
	}

	/** Launch apply's close handling: hot-load the active projection, then close. */
	private void closeLaunchApply() {
		try {
			projectionLoader.loadSelectedActiveProjection();
		} catch (Exception e) {
			PreloadErrors.error(LOGGER, "Failed to load the active modpack projection after launch apply", e);
		}
		close();
	}

	/** The one launch restart tail: relaunch at preload when the applied plan needs it, with the loop guard. */
	private void restartAfterLaunchApply(ModpackApply.Applied applied, ModpackApply.RestartPlan restart) {
		if (restart.demand() != RestartDemand.REQUIRED) {
			LOGGER.info("Launch apply needs no restart at preload; hot-loading the fresh pack in this boot");
			return;
		}
		if (restart.suppressed()) {
			PreloadErrors.error(LOGGER, "Automatic restart loop detected. AutoModpack already requested two rapid restarts for the same correction state.");
			LOGGER.error("Corrections were applied but still require a restart: {}", String.join(", ", restart.reasonDescriptions()));
			LOGGER.error("Another automatic restart was suppressed. The modpack may not be fully active; inspect the surrounding logs and report recurring issues at https://github.com/Skidamek/AutoModpack/issues");
			if (!applied.changelogs().changedOrRemovedPaths().isEmpty()) SessionUpdateState.markAppliedContentNotLoaded();
			return;
		}
		LOGGER.info("Restart required because: {}", String.join(", ", restart.reasonDescriptions()));
		new ReLauncher(restart.type(), applied.changelogs()).restart(true);
	}

	void loadModpack() throws Exception {
		projectionLoader.loadModpack();
	}

	/** Removal and deactivation of the installed modpack: the lifecycle flow owns the dance, the facade is its construction point. */
	public void removeOrDeactivate(boolean deactivation, String modpackName, Runnable released, Runnable removed) {
		lifecycle.removeOrDeactivate(deactivation, modpackName, released, removed);
	}

	/** Runs the reviewed plan's flow through the shared harness; the review drives it, the engine owns the tails. */
	static void showUpdateFailure(Exception e) {
		ScreenManager.failure(FailureRequest.of(e, "automodpack.error.update", FailureCategory.UPDATE, FailureDestination.CURRENT_SCREEN, null));
	}

	@Override
	public void close() {
		review.confirmationClosed();
		apply.close();
		ScreenManager.restore();
	}

	/** One launch flow's tail decisions, stated by the flow instead of absorbed into the harness. */
	private record ApplyFlow(Runnable deferredRestart, Consumer<Exception> failed, Runnable closed) {}

	@FunctionalInterface
	private interface FlowBody {
		void run() throws Exception;
	}

	/**
	 * The launch apply harness: a deferred transaction takes the launch deferred restart, missing generation content
	 * forgets the pack through the shared boot recovery instead of a launch failure, a failure goes to the launch
	 * failure handling, and every exit closes through the launch close handling.
	 */
	private void runReviewedFlow(ApplyFlow flow, FlowBody body) {
		try {
			body.run();
			apply.reconcileStaging();
		} catch (UpdateDeferredException e) {
			UpdateRecovery.handoffToHelper(e);
			flow.deferredRestart().run();
		} catch (MissingGenerationContentException e) {
			try {
				BootRecovery.forgetUnresolvableModpack(storage, e);
			} catch (IOException recoveryFailure) {
				recoveryFailure.addSuppressed(e);
				flow.failed().accept(recoveryFailure);
			}
		} catch (Exception e) {
			flow.failed().accept(e);
		} finally {
			flow.closed().run();
		}
	}
}
