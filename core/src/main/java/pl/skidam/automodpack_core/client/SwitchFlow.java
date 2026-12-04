package pl.skidam.automodpack_core.client;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.UpdatePreview;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * The installed-generation switch and its rollback: resolve the target, review the switch plan, and apply it through
 * {@link ModpackApply}. One preview and apply path serves every caller; the caller states only whether every switch
 * asks first or only a plan that needs an acknowledgement does. The release always lands on the client thread.
 */
public final class SwitchFlow {
	private static final Logger LOGGER = LogManager.getLogger(SwitchFlow.class);

	private SwitchFlow() {}

	/**
	 * A saved group selection already consented, so {@link #ON_GATE} asks only for an unverified jar or local mods the
	 * switch would leave behind; a sync path that has not asked uses {@link #ALWAYS}.
	 */
	enum PreviewPolicy {
		ALWAYS, ON_GATE
	}

	/** Switches an installed generation, reusing local objects and connecting only when the selected target needs more. */
	public static void start(ClientStorage storage, PackDocument record, SelectionIntent expectedSelection, SelectionIntent targetSelection, String modpackName, Runnable release, ModpackLoaderService modpackLoader) {
		ModpackUpdater.executor().execute(() -> {
			ModpackUpdater updater = null;
			try {
				SelectedModpackTarget target = SelectedModpackTarget.prepare(record, expectedSelection, targetSelection, ClientPlatform.effective(targetSelection));
				updater = new ModpackUpdater(target, storage, () -> StoredModpackConnection.openTransport(storage, target.manifest().modpackId(), true), modpackLoader);
				previewAndApply(updater, modpackName, PreviewPolicy.ON_GATE, false, release);
			} catch (Exception e) {
				if (updater != null) updater.close();
				ScreenManager.clientThread(release);
				ScreenManager.failure(FailureRequest.of(e, "automodpack.error.update", FailureCategory.UPDATE, FailureDestination.CURRENT_SCREEN, null));
			}
		});
	}

	/**
	 * Rolls the active pack back to one journal generation: the target document is reconstructed offline from the
	 * mirror and CAS, then the normal reviewed switch transaction previews and applies it. The rollback declares the
	 * pack detached; the server hosts only head objects, so a generation whose bytes the client no longer holds fails
	 * loudly instead of syncing.
	 */
	public static void rollback(ClientStorage storage, String modpackId, JournalEntry entry, String modpackName, Runnable release, ModpackLoaderService modpackLoader) {
		ModpackUpdater.executor().execute(() -> {
			ModpackUpdater updater = null;
			try {
				ClientGenerationStore generations = new ClientGenerationStore(storage);
				PackDocument record = generations.document(modpackId, entry);
				SelectionIntent appliedSelection = generations.appliedSelection(modpackId).orElse(null);
				SelectionIntent desiredSelection = storage.selections().get(modpackId).orElse(null);
				SelectionIntent targetSelection = desiredSelection == null ? SelectionIntent.DEFAULTS : desiredSelection;
				SelectedModpackTarget target = SelectedModpackTarget.prepare(record, appliedSelection, targetSelection, ClientPlatform.effective(targetSelection));
				updater = new ModpackUpdater(target, null, null, storage, modpackLoader);
				previewAndApply(updater, modpackName, PreviewPolicy.ALWAYS, true, release);
			} catch (Exception e) {
				if (updater != null) updater.close();
				ScreenManager.clientThread(release);
				ScreenManager.failure(FailureRequest.of(e, "automodpack.error.update", FailureCategory.UPDATE, FailureDestination.CURRENT_SCREEN, null));
			}
		});
	}

	/**
	 * The one switch preview and apply path. Acquisition is the only missing-object scan, and it opens the stored
	 * transport on first need; a rollback never opens one. The screen policy is the caller's only choice.
	 */
	static ModpackUpdater.UpdateOutcome previewAndApply(ModpackUpdater updater, String modpackName, PreviewPolicy policy, boolean rollback, Runnable release) {
		ModpackApply apply = updater.apply();
		try {
			WorkStatus.phase(WorkStatus.Phase.CHECKING);
			updater.reviewSession().resetLocalModCleanup();
			Optional<ModpackApply.Prepared> planned = rollback ? apply.planRollback() : apply.planSwitch();
			if (planned.isEmpty() || apply.isCancelled()) {
				closeAndRelease(updater, release);
				return ModpackUpdater.UpdateOutcome.INCOMPLETE;
			}
			ModpackApply.Prepared prepared = planned.get();
			UpdatePreview preview = apply.preview(prepared);
			int unverifiedPlanJarCount = apply.planUnverifiedJarCount(preview.plan());
			boolean requiresUnverifiedGate = unverifiedPlanJarCount > 0 && !apply.launchWritesUnverified();
			if (policy == PreviewPolicy.ON_GATE && !rollback && !requiresUnverifiedGate && preview.unownedLocalMods().isEmpty()) {
				applySwitch(updater, prepared, false, release);
				return ModpackUpdater.UpdateOutcome.APPLIED;
			}
			// One apply per review: a double confirm click must not start a second commit on the same plan.
			AtomicBoolean applyArmed = new AtomicBoolean(true);
			boolean shown = ScreenManager.preview(apply.previewPayload(prepared, modpackName, updater.reviewConsent(), (Runnable) () -> {
				if (!applyArmed.compareAndSet(true, false)) return;
				ModpackUpdater.executor().execute(() -> {
					if (!apply.isCurrent(prepared)) return;
					applySwitch(updater, prepared, true, release);
				});
			}, (Runnable) () -> closeAndRelease(updater, release)));
			if (!shown) {
				closeAndRelease(updater, release);
				return ModpackUpdater.UpdateOutcome.INCOMPLETE;
			}
			return ModpackUpdater.UpdateOutcome.REVIEW_OPENED;
		} catch (Exception e) {
			closeAndRelease(updater, release);
			showFailure(updater, e);
			return ModpackUpdater.UpdateOutcome.INCOMPLETE;
		}
	}

	private static void applySwitch(ModpackUpdater updater, ModpackApply.Prepared prepared, boolean reviewed, Runnable release) {
		ModpackApply apply = updater.apply();
		try {
			Boolean launchConsent = reviewed ? updater.reviewSession().stagedLaunchConsent() : null;
			boolean archive = reviewed && updater.reviewSession().localModArchive();
			ModpackApply.Prepared approved = apply.consent(prepared, new ModpackApply.Consent(archive, launchConsent));
			InGameApply.Outcome outcome = InGameApply.run(apply, approved, ModpackApply.RestartMode.IN_GAME_SWITCH, UpdateType.SELECT, e -> apply.isCancelled());
			if (outcome.result() == InGameApply.Result.NO_RESTART) InGameApply.completeWithoutRestart(outcome.applied());
			if (outcome.result() == InGameApply.Result.FAILED) closeAndRelease(updater, release);
			else updater.close();
		} catch (Exception e) {
			closeAndRelease(updater, release);
			showFailure(updater, e);
		}
	}

	private static void closeAndRelease(ModpackUpdater updater, Runnable release) {
		updater.close();
		if (release != null) ScreenManager.clientThread(release);
	}

	private static void showFailure(ModpackUpdater updater, Exception e) {
		if (!updater.apply().isCancelled()) ModpackUpdater.showUpdateFailure(e);
	}
}
