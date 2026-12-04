package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.function.Predicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.UpdateDeferredException;

/**
 * The in-game apply tail every flow shares: commit the approved plan, ask for the restart it demands, hand a deferral to
 * the helper, and forget a pack whose generation content is gone. With no restart demand the flow keeps the screen.
 */
final class InGameApply {
	private static final Logger LOGGER = LogManager.getLogger(InGameApply.class);

	private InGameApply() {}

	enum Result {
		NO_RESTART, RESTART_ASKED, DEFERRED, FORGOTTEN, FAILED
	}

	record Outcome(Result result, ModpackApply.Applied applied) {}

	/** {@code quiet} names failures the player caused (a cancel), which end without a failure screen or deferred restart. */
	static Outcome run(ModpackApply apply, ModpackApply.Prepared approved, ModpackApply.RestartMode mode, UpdateType deferredRestart, Predicate<Throwable> quiet) {
		try {
			ModpackApply.Applied applied = apply.apply(approved);
			ModpackApply.RestartPlan restart = apply.restartPlan(applied, mode);
			if (restart.demand() == RestartDemand.NONE) return new Outcome(Result.NO_RESTART, applied);
			if (!applied.changelogs().changedOrRemovedPaths().isEmpty()) SessionUpdateState.markAppliedContentNotLoaded();
			LOGGER.info("Update applied with in-game restart demand {}; asking the player to restart", restart.demand());
			LOGGER.info("Restart required because: {}", String.join(", ", restart.reasonDescriptions()));
			ScreenManager.restart(restart.type(), applied.changelogs());
			return new Outcome(Result.RESTART_ASKED, applied);
		} catch (UpdateDeferredException e) {
			UpdateRecovery.handoffToHelper(e);
			if (!quiet.test(e)) new ReLauncher(deferredRestart, apply.lastChangelogs()).restart(false);
			return new Outcome(Result.DEFERRED, null);
		} catch (MissingGenerationContentException e) {
			try {
				BootRecovery.forgetUnresolvableModpack(apply.storage(), e);
				return new Outcome(Result.FORGOTTEN, null);
			} catch (IOException recoveryFailure) {
				recoveryFailure.addSuppressed(e);
				fail(recoveryFailure, quiet);
				return new Outcome(Result.FAILED, null);
			}
		} catch (Exception e) {
			fail(e, quiet);
			return new Outcome(Result.FAILED, null);
		}
	}

	/** An update or switch that needs no restart: its content counts as not loaded when it changed files, and the flow's screen completes. */
	static void completeWithoutRestart(ModpackApply.Applied applied) {
		if (!applied.changelogs().changedOrRemovedPaths().isEmpty()) SessionUpdateState.markAppliedContentNotLoaded();
		ScreenManager.completeWithoutRestart();
	}

	private static void fail(Exception e, Predicate<Throwable> quiet) {
		if (quiet.test(e)) LOGGER.info("Modpack apply was aborted by the player");
		else ModpackUpdater.showUpdateFailure(e);
	}
}
