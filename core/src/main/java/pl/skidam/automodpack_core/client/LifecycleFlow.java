package pl.skidam.automodpack_core.client;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.screen.ScreenManager;

/**
 * Modpack lifecycle: removal and deactivation of the installed modpack. SwitchFlow's sibling: the flow owns the dance -
 * plan, preview, confirm, apply - while {@link ModpackApply} owns the plan and the commit. The manager keeps the
 * released/removed navigation callbacks because they are page state, not engine state.
 */
final class LifecycleFlow {
	private static final Logger LOGGER = LogManager.getLogger(LifecycleFlow.class);

	private final ModpackUpdater updater;

	LifecycleFlow(ModpackUpdater updater) {
		this.updater = updater;
	}

	/**
	 * Reviews then commits the active pack's removal or deactivation: the preview takes the screen, the confirm click
	 * commits, and the caller's released (always) and removed (only when navigation makes sense) run on the client thread.
	 */
	void removeOrDeactivate(boolean deactivation, String modpackName, Runnable released, Runnable removed) {
		ModpackApply apply = updater.apply();
		updater.executor().execute(() -> {
			try {
				ModpackApply.Prepared prepared = apply.planRemoval(deactivation ? ModpackApply.RemovalKind.DEACTIVATION : ModpackApply.RemovalKind.REMOVAL, modpackName);
				boolean shown = ScreenManager.preview(apply.previewPayload(prepared, modpackName, updater.reviewConsent(),
						(Runnable) () -> ModpackUpdater.executor().execute(() -> execute(apply, prepared, released, removed)), released));
				if (!shown) {
					updater.close();
					ScreenManager.clientThread(released);
				}
			} catch (Exception e) {
				updater.close();
				ScreenManager.clientThread(released);
				ModpackUpdater.showUpdateFailure(e);
			}
		});
	}

	private void execute(ModpackApply apply, ModpackApply.Prepared prepared, Runnable released, Runnable removed) {
		boolean finishedWithoutRestart = false;
		try {
			ModpackApply.Prepared approved = apply.consent(prepared, ModpackApply.Consent.APPROVE);
			InGameApply.Outcome outcome = InGameApply.run(apply, approved, ModpackApply.RestartMode.IN_GAME_REMOVAL, UpdateType.UPDATE, e -> false);
			finishedWithoutRestart = removed != null && outcome.result() == InGameApply.Result.NO_RESTART;
		} catch (Exception e) {
			ModpackUpdater.showUpdateFailure(e);
		} finally {
			updater.close();
			boolean navigate = finishedWithoutRestart;
			ScreenManager.clientThread(() -> {
				released.run();
				if (navigate) removed.run();
			});
		}
	}
}
