package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Callable;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ClientStorageJsons;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdateLoopDetector;
import pl.skidam.automodpack_core.update.UpdatePlan;

/**
 * The preload apply: decides from ApplyPolicy, applies, and owns the preload restart tail. Has no screen and no review
 * gate.
 */
final class LaunchApply {
	private static final Logger LOGGER = LogManager.getLogger(LaunchApply.class);
	private static final String LAUNCH_FAILURE = "Failed to apply the selected modpack; no projection changes were made outside the existing transaction guarantees";

	record Decision(ApplyPolicy.LaunchAction action, ModpackApply.Prepared prepared) {}

	private final ModpackApply apply;
	private final ClientStorage storage;
	private final ProjectionLoader projectionLoader;
	private final UpdateLoopDetector loopDetector;

	LaunchApply(ModpackApply apply, ClientStorage storage, ProjectionLoader projectionLoader, UpdateLoopDetector loopDetector) {
		this.apply = apply;
		this.storage = storage;
		this.projectionLoader = projectionLoader;
		this.loopDetector = loopDetector;
	}

	/**
	 * Applies the selected pack during launch. Preload has no review screen. The plan's restart reasons are the
	 * authority: a deferred transaction restarts for the detached helper. First install waits for in-game review unless
	 * {@code applyFirstInstall} is set (trusted bootstrap). Offline skips the live-connection guard because the target
	 * was resolved from local storage; acquisition still fails loudly when content is missing locally.
	 */
	void run(boolean applyFirstInstall, boolean offline, Callable<Boolean> needsWork) {
		try {
			Decision decision = decide(applyFirstInstall, offline, needsWork);
			if (decision.action() == ApplyPolicy.LaunchAction.APPLY) {
				long start = System.currentTimeMillis();
				ModpackApply.Applied applied = apply.apply(apply.consent(decision.prepared(), ModpackApply.Consent.APPROVE));
				if (applyFirstInstall) rememberLaunchConsent();
				recordLaunchApplyReceipt(applied.changelogs());
				ApplyPolicy.RestartPlan restart = restartPlan(applied);
				LOGGER.info("Launch apply completed; restart demand: {} Took: {}ms", restart.demand(), System.currentTimeMillis() - start);
				restartAfterLaunchApply(applied, restart);
			} else if (decision.action() == ApplyPolicy.LaunchAction.REUSE_ACTIVE) {
				if (applyFirstInstall) rememberLaunchConsent();
				if (decision.prepared() != null) LaunchApplyState.recordStandardModsFingerprint(storage);
			}
			apply.reconcileStaging();
		} catch (UpdateDeferredException e) {
			UpdateRecovery.handoffToHelper(e);
			new ReLauncher(UpdateType.UPDATE, apply.lastChangelogs()).restart(true);
		} catch (MissingGenerationContentException e) {
			try {
				BootRecovery.forgetUnresolvableModpack(storage, e);
			} catch (IOException recoveryFailure) {
				recoveryFailure.addSuppressed(e);
				PreloadErrors.error(LOGGER, LAUNCH_FAILURE, recoveryFailure);
			}
		} catch (Exception e) {
			PreloadErrors.error(LOGGER, LAUNCH_FAILURE, e);
		} finally {
			try {
				projectionLoader.loadSelectedActiveProjection();
			} catch (Exception e) {
				PreloadErrors.error(LOGGER, "Failed to load the active modpack projection after launch apply", e);
			}
		}
	}

	/** One launch resolution: wait for the welcome, reuse the installed projection, or plan and decide. */
	Decision decide(boolean trustedBootstrap, boolean offline, Callable<Boolean> needsWork) throws Exception {
		SelectedModpackTarget target = apply.targetOrNull();
		if (target == null) {
			LOGGER.info("Skipping launch apply because no resolved target is available");
			return new Decision(ApplyPolicy.LaunchAction.SKIP_NO_TARGET, null);
		}
		if (!offline) apply.requireLiveConnection();
		boolean firstInstall = !new ClientGenerationStore(storage).hasLocalState(target.manifest().modpackId());
		if (ApplyPolicy.waitsForFirstInstallReview(firstInstall, trustedBootstrap)) {
			apply.preacquire();
			LOGGER.info("Launch apply is waiting for first-install review");
			return new Decision(ApplyPolicy.LaunchAction.WAIT_FOR_REVIEW, null);
		}
		boolean canReuse = !firstInstall && launchCanReuse(needsWork);
		if (ApplyPolicy.reusesBeforePlanning(firstInstall, canReuse)) {
			LOGGER.info("Launch apply reused the active projection");
			return new Decision(ApplyPolicy.LaunchAction.REUSE_ACTIVE, null);
		}
		apply.sources().startSourceFetch();
		ModpackApply.Prepared prepared = apply.planUpdate(null, ExistingMods.NONE, false, false);
		ApplyPolicy.LaunchAction action = ApplyPolicy.launchDecision(prepared.installKind(),
				prepared.plan().restartReasons().contains(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH), apply.sources().planWritesUnverifiedJar(prepared.plan()),
				trustedBootstrap, launchWritesUnverified(), ApplyPolicy.needsReview(prepared));
		if (action == ApplyPolicy.LaunchAction.SKIP_MANUAL_VERSION) {
			LOGGER.warn(
					"Launch apply skipped: the selected pack needs Minecraft {} ({}) and this launcher cannot switch versions automatically - join the server in-game to sync it, then set the instance's version manually",
					target.flatTarget().mcVersion, target.flatTarget().loader);
		} else if (action == ApplyPolicy.LaunchAction.SKIP_UNVERIFIED_JARS) {
			LOGGER.warn("Launch apply aborted: unverified jars will not be written during preload; leaving the live pack unchanged");
		} else if (action == ApplyPolicy.LaunchAction.REUSE_ACTIVE) {
			LOGGER.info("Launch apply reused the active projection");
		}
		return new Decision(action, prepared);
	}

	/** One launch restart tail: relaunch at preload when the applied plan needs it, with the loop guard. */
	private void restartAfterLaunchApply(ModpackApply.Applied applied, ApplyPolicy.RestartPlan restart) {
		if (restart.demand() != RestartDemand.REQUIRED) {
			LOGGER.info("Launch apply needs no restart at preload; hot-loading the fresh pack in this boot");
			return;
		}
		if (restart.guard() == ApplyPolicy.RestartGuard.SUPPRESSED) {
			PreloadErrors.error(LOGGER, "Automatic restart loop detected. AutoModpack already requested two rapid restarts for the same correction state.");
			LOGGER.error("Corrections were applied but still require a restart: {}", applied.restartReasons());
			LOGGER.error("Another automatic restart was suppressed. The modpack may not be fully active; inspect the surrounding logs and report recurring issues at https://github.com/Skidamek/AutoModpack/issues");
			if (!applied.changelogs().changedOrRemovedPaths().isEmpty()) SessionUpdateState.markAppliedContentNotLoaded();
			return;
		}
		if (restart.guard() == ApplyPolicy.RestartGuard.FAILED) {
			PreloadErrors.error(LOGGER, "Refusing the automatic restart because the restart-loop state could not be read or written; the modpack may not be fully active until the state files are writable again.");
			LOGGER.error("Corrections were applied but still require a restart: {}", applied.restartReasons());
			if (!applied.changelogs().changedOrRemovedPaths().isEmpty()) SessionUpdateState.markAppliedContentNotLoaded();
			return;
		}
		LOGGER.info("Restart required because: {}", applied.restartReasons());
		new ReLauncher(restart.type(), applied.changelogs()).restart(true);
	}

	ApplyPolicy.RestartPlan restartPlan(ModpackApply.Applied applied) {
		boolean absorbStandardModsMutations = canAbsorbStandardModsMutations(applied);
		RestartDemand demand = ApplyPolicy.launchRestartDemand(applied.restartReasons(), absorbStandardModsMutations);
		return ApplyPolicy.launchRestartPlan(applied.installKind(), applied.restartReasons(), demand,
				demand == RestartDemand.REQUIRED ? restartGuard(applied) : ApplyPolicy.RestartGuard.ALLOW);
	}

	private boolean standardModsUnchanged() {
		try {
			String recorded = storage.standardModsFingerprint();
			return !recorded.isEmpty() && recorded.equals(LaunchApplyState.standardModsFingerprint(storage));
		} catch (IOException | RuntimeException e) {
			return false;
		}
	}

	private boolean launchWritesUnverified() {
		SelectedModpackTarget target = apply.targetOrNull();
		return target != null && LaunchApplyState.allowsUnverifiedLaunchWrites(storage, target.manifest().modpackId());
	}

	private void rememberLaunchConsent() {
		SelectedModpackTarget target = apply.targetOrNull();
		if (target != null) LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, target.manifest().modpackId(), true);
	}

	private void recordLaunchApplyReceipt(Changelogs changelogs) {
		SelectedModpackTarget target = apply.targetOrNull();
		if (target != null && !changelogs.changedOrRemovedPaths().isEmpty()) LaunchApplyState.recordUnseenApply(storage, target.manifest().modpackId());
	}

	private static boolean canAbsorbStandardModsMutations(ModpackApply.Applied applied) {
		Environment environment = Environment.installed();
		return Environment.isPrelaunching() && environment != null && environment.runsBeforeModsDiscovery() && !applied.touchedStandardEarlyServiceMod();
	}

	/**
	 * Records the restart and reports the loop guard's verdict; a guard state that cannot be read or written fails
	 * closed, because the next boot would have no record of this restart and could loop forever.
	 */
	private ApplyPolicy.RestartGuard restartGuard(ModpackApply.Applied applied) {
		try {
			return loopDetector.evaluateAndRecord(stateFingerprint(applied)).decision() == UpdateLoopDetector.Decision.SUPPRESS
					? ApplyPolicy.RestartGuard.SUPPRESSED
					: ApplyPolicy.RestartGuard.ALLOW;
		} catch (IOException e) {
			PreloadErrors.error(LOGGER, "Cannot record the restart-loop state; refusing the automatic restart rather than restarting unguarded", e);
			return ApplyPolicy.RestartGuard.FAILED;
		}
	}

	private String stateFingerprint(ModpackApply.Applied applied) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = storage.readActiveState();
		String contentToken = state == null ? "none" : state.contentToken;
		List<String> reasonIds = applied.restartReasons().stream().map(Enum::name).toList();
		return String.join("\n", storage.activeDirectory().toAbsolutePath().normalize().toString(), contentToken, String.join(",", reasonIds));
	}

	private boolean launchCanReuse(Callable<Boolean> needsWork) throws Exception {
		return !hasPendingProjectionWork() && !isDetachedActive() && standardModsUnchanged() && !needsWork.call();
	}

	private boolean isDetachedActive() {
		try {
			var active = storage.readActiveState();
			return active == null || active.detached;
		} catch (IOException e) {
			return true;
		}
	}

	private boolean hasPendingProjectionWork() {
		return UpdateCommit.transactionPending(storage)
				|| ProjectionAvailability.hasPendingSwap(storage.gameDirectory())
				|| !ProjectionAvailability.stateStanding(storage.gameDirectory()).none();
	}
}
