package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Callable;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.loader.PreloadProgress;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.generation.HeadRequirementsException;
import pl.skidam.automodpack_core.modpack.generation.HeadRequires;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.Prompts;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.update.ActivePointerView;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.PackVisit;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdateLoopDetector;
import pl.skidam.automodpack_core.update.UpdatePlan.RestartReason;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * The launch's apply: one decision between waiting for the player, keeping the installed files and applying, then the
 * restart that apply may need. No screen exists yet, so whatever only the player can answer waits for the join.
 */
final class LaunchApply implements AutoCloseable {
	private static final Logger LOGGER = LogManager.getLogger(LaunchApply.class);
	private static final String MANUAL_DOWNLOAD_TITLE = "automodpack.preload.manualDownload.toast.title";
	private static final String MANUAL_DOWNLOAD_DESCRIPTION = "automodpack.preload.manualDownload.toast.description";
	private static final String FAILURE = "Failed to apply the selected modpack; no projection changes were made outside the existing transaction guarantees";

	/** {@code prepared} is null when the launch was settled without a plan. */
	record Decision(ApplyPolicy.LaunchAction action, ModpackApply.Update prepared) {}

	private final ClientStorage storage;
	private final ModpackApply apply;
	private final ProjectionLoader projectionLoader;
	private final UpdateLoopDetector updateLoopDetector;
	private final PreloadProgress progress;

	LaunchApply(ClientStorage storage, ModpackLoaderService modpackLoader, SelectedModpackTarget target,
			PackSession.Source source, PreloadProgress progress) {
		this.storage = storage;
		this.apply = new ModpackApply(target, storage, source, modpackLoader);
		this.progress = progress;
		this.projectionLoader = new ProjectionLoader(storage, modpackLoader);
		this.updateLoopDetector = UpdateLoopDetector.forRestart(storage);
	}

	/** Applies the selected pack and loads it. {@code needsWork} is asked only when nothing else settled the launch. */
	void run(boolean trustedBootstrap, boolean offline, Callable<Boolean> needsWork) throws Exception {
		try {
			Decision decision = decide(trustedBootstrap, offline, needsWork);
			if (decision.action() == ApplyPolicy.LaunchAction.APPLY) {
				progress.stage("Applying updates...");
				long start = System.currentTimeMillis();
				ModpackApply.Applied applied = apply
						.apply(apply.consent(decision.prepared(), ModpackApply.Consent.APPROVE));
				if (trustedBootstrap) rememberLaunchConsent();
				if (decision.prepared().installKind() == InstallKind.INSTALLED) recordLaunchApplyReceipt(applied);
				ApplyPolicy.RestartPlan restart = restartPlan(applied);
				LOGGER.info(
						"Launch apply completed; restart demand: {} Took: {}ms", restart.demand(),
						System.currentTimeMillis() - start);
				restartAfter(applied, restart);
			} else if (decision.action() == ApplyPolicy.LaunchAction.REUSE_ACTIVE) {
				if (trustedBootstrap) rememberLaunchConsent();
				if (decision.prepared() != null) LaunchApplyState.recordStandardModsFingerprint(storage);
			}
			apply.acquisition.dropUnneededSlices(apply.targetOrNull());
		} catch (UpdateDeferredException e) {
			handOff(e);
		} catch (MissingGenerationContentException e) {
			BootRecovery.forgetUnresolvableModpack(storage, e);
		} catch (Exception e) {
			HeadRequirementsException requires = Throwables.findCause(e, HeadRequirementsException.class);
			Sha1CollisionException collision = Throwables.findCause(e, Sha1CollisionException.class);
			if (requires != null) {
				String ourVersion = Environment.installed() == null ? "" : Environment.installed().modVersion();
				boolean offer = HeadRequires.isNewer(requires.serverAutomodpackVersion(), ourVersion);
				LOGGER.warn("Launch apply skipped: {}", requires.getMessage());
				SessionNotices.postPrompt(
						Prompts.requiresNewerMod(
								requires.serverAutomodpackVersion(), ourVersion, offer,
								FailureDestination.CURRENT_SCREEN),
						answer -> {
							if (offer && Prompts.UPDATE.equals(answer)) {
								PackSession.executor().execute(() -> {
									ModpackContentFields content = new ModpackContentFields();
									content.automodpackVersion = requires.serverAutomodpackVersion();
									SelfUpdater.update(content);
								});
							}
						});
			} else if (collision != null) {
				PreloadErrors.error(LOGGER, "Launch apply stopped due to a SHA-1 collision", collision);
				SessionNotices.postPrompt(
						Prompts.collision(
								collision.fileName(),
								SharedObjectOwnership.ownersHolding(storage.dataLocation(), collision.sha1()),
								FailureDestination.CURRENT_SCREEN),
						answer -> {});
			} else {
				PreloadErrors.error(LOGGER, FAILURE, e);
			}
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
	Decision decide(boolean trustedBootstrap, boolean offline, Callable<Boolean> needsWork) throws Exception {
		SelectedModpackTarget target = apply.targetOrNull();
		if (target == null) {
			LOGGER.info("Skipping launch apply because no resolved target is available");
			return new Decision(ApplyPolicy.LaunchAction.SKIP_NO_TARGET, null);
		}
		if (!offline) apply.connection.requireLive();
		boolean firstInstall = !new ClientGenerationStore(storage).hasLocalState(target.manifest().modpackId());
		AcquisitionView view = AcquisitionView.launch(progress);
		if (firstInstall && !trustedBootstrap) {
			try {
				apply.acquisition.acquire(target, view);
			} catch (ManualDownloadRequiredException e) {
				LOGGER.info("The first install will ask the player for some files: {}", e.getMessage());
			}
			LOGGER.info("Launch apply is waiting for first-install review");
			return new Decision(ApplyPolicy.LaunchAction.WAIT_FOR_REVIEW, null);
		}
		if (!firstInstall && launchCanReuse(needsWork)) {
			LOGGER.info("Launch apply reused the active projection");
			return new Decision(ApplyPolicy.LaunchAction.REUSE_ACTIVE, null);
		}
		apply.lookUpSources();
		ModpackApply.Update prepared;
		try {
			prepared = apply.planUpdate(ExistingMods.NONE, view);
		} catch (ManualDownloadRequiredException e) {
			LOGGER.warn("Launch apply skipped: {}. Joining the server opens them", e.getMessage());
			SessionNotices.postKey(
					MANUAL_DOWNLOAD_TITLE, MANUAL_DOWNLOAD_DESCRIPTION,
					InstalledPacks.noticeName(storage, target.manifest()));
			return new Decision(ApplyPolicy.LaunchAction.SKIP_MANUAL_DOWNLOAD, null);
		}
		ApplyPolicy.LaunchAction action = ApplyPolicy.launchDecision(
				prepared.installKind(), prepared.plan().restartReasons().contains(RestartReason.MANUAL_VERSION_SWITCH),
				prepared.leavesNewLocalMods(), apply.sources.unlistedJars(prepared.plan()) > 0, trustedBootstrap,
				apply.launchWritesUnverified(), ApplyPolicy.needsReview(prepared));
		if (action == ApplyPolicy.LaunchAction.SKIP_MANUAL_VERSION) {
			LOGGER.warn(
					"Launch apply skipped: the selected pack needs Minecraft {} ({}) and this launcher cannot switch versions automatically - join the server in-game to sync it, then set the instance's version manually",
					target.flatTarget().mcVersion, target.flatTarget().loader);
		} else if (action == ApplyPolicy.LaunchAction.WAIT_FOR_REVIEW) {
			LOGGER.info(
					"Launch apply skipped: joining the server asks about mods this pack never ran with: {}",
					prepared.unownedLocalMods().keySet());
		} else if (action == ApplyPolicy.LaunchAction.SKIP_UNVERIFIED_JARS) {
			LOGGER.warn(
					"Launch apply aborted: unverified jars will not be written during preload; leaving the live pack unchanged");
		} else if (action == ApplyPolicy.LaunchAction.REUSE_ACTIVE) {
			LOGGER.info("Launch apply reused the active projection");
		}
		return new Decision(action, prepared);
	}

	/** One launch restart tail: relaunch at preload when the applied plan needs it, with the loop guard. */
	private void restartAfter(ModpackApply.Applied applied, ApplyPolicy.RestartPlan restart) {
		if (restart.demand() != RestartDemand.REQUIRED) {
			LOGGER.info("Launch apply needs no restart at preload; hot-loading the fresh pack in this boot");
			return;
		}
		if (restart.guard() != ApplyPolicy.RestartGuard.ALLOW) {
			boolean loop = restart.guard() == ApplyPolicy.RestartGuard.SUPPRESSED;
			PreloadErrors.error(
					LOGGER,
					loop ? "Automatic restart loop detected. AutoModpack already requested two rapid restarts for the same correction state."
							: "Refusing the automatic restart because the restart-loop state could not be read or written; the modpack may not be fully active until the state files are writable again.");
			LOGGER.error("Corrections were applied but still require a restart: {}", applied.restartReasons());
			if (loop) {
				LOGGER.error(
						"Another automatic restart was suppressed. The modpack may not be fully active; inspect the surrounding logs and report recurring issues at https://github.com/Skidamek/AutoModpack/issues");
			}
			SessionUpdateState.markNotLoaded(applied.changelogs().changedOrRemovedPaths());
			return;
		}
		LOGGER.info("Restart required because: {}", applied.restartReasons());
		progress.stage("Restart required");
		new ReLauncher(restart.type(), applied.changelogs()).restart(true);
	}

	ApplyPolicy.RestartPlan restartPlan(ModpackApply.Applied applied) {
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

	private void rememberLaunchConsent() {
		SelectedModpackTarget target = apply.targetOrNull();
		if (target != null) {
			LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, target.manifest().modpackId(), true);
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

	/** Goes back to what was active before the visit while no mod is loaded yet. */
	void endVisit(PackVisit visit) throws Exception {
		progress.stage("Applying updates...");
		try {
			ModpackApply.Applied applied = apply.apply(apply.planVisitEnd(visit));
			restartAfter(applied, restartPlan(applied));
		} catch (UpdateDeferredException e) {
			handOff(e);
		}
	}

	private void handOff(UpdateDeferredException deferred) {
		UpdateRecovery.handoffToHelper(deferred);
		new ReLauncher(UpdateType.UPDATE, apply.lastChangelogs()).restart(true);
	}

	@Override
	public void close() {
		apply.close();
	}
}
