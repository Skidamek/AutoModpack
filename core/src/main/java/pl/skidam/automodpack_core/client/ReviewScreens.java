package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.List;
import java.util.OptionalLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.loader.ImplStore;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ReviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.VersionSwitchNotice;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.PackMirror;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdatePreview;

/** Shows one session's plan to the player: the preview of a change, and the welcome of a first install. */
final class ReviewScreens {
	private static final Logger LOGGER = LogManager.getLogger(ReviewScreens.class);

	private final ClientStorage storage;
	private final ModpackApply apply;
	private final SourceLookup sources;
	private final PackConnection connection;
	private final ReviewAnswers answers;
	private final ReviewConsent actions;

	ReviewScreens(ClientStorage storage, ModpackApply apply, ReviewAnswers answers, ReviewConsent actions) {
		this.storage = storage;
		this.apply = apply;
		this.sources = apply.sources;
		this.connection = apply.connection;
		this.answers = answers;
		this.actions = actions;
	}

	/** Shows an update, switch or rollback; false when no screen took it. */
	boolean confirm(ModpackApply.Update plan, String modpackName, Runnable onConfirm, Runnable onCancel)
			throws IOException {
		UpdatePreview preview = plan.preview();
		// The player already moved exactly these mods for this pack, so the box opens on that answer.
		answers.archiveLocalMods(
				preview.mode() == UpdatePreview.Mode.UPDATE
						&& StateHistory.lastArrivalMovedAway(storage, plan.modpackId(), plan.unownedLocalMods()));
		return ScreenManager.preview(
				PreviewPayload.review(
						preview, modpackName, connection.origin(), sources.unlistedJars(plan.plan()), plan.target(),
						sources.unlistedJars(plan.target()), apply.launchWritesUnverified(), sources.unreachable(),
						actions, inBackground(onConfirm), onCancel));
	}

	/** Shows leaving a pack; false when no screen took it. */
	boolean confirm(ModpackApply.Leaving plan, String modpackName, Runnable onConfirm, Runnable onCancel)
			throws IOException {
		answers.archiveLocalMods(false);
		return ScreenManager.preview(
				PreviewPayload.storageRemoval(
						plan.preview(), modpackName, connection.origin(), actions, inBackground(onConfirm), onCancel));
	}

	private static Runnable inBackground(Runnable work) {
		return () -> PackSession.executor().execute(work);
	}

	/** What the first-install welcome shows. */
	ReviewPayload welcome() {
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
				target, catalogue(target), patchNotes(target), connection.origin(),
				sources.unlistedJars(apply.target()), List.copyOf(answers.existingModPaths()),
				uncached < 0 ? OptionalLong.empty() : OptionalLong.of(uncached), answers.existingMods().keepExisting(),
				launchConsent != null ? launchConsent : apply.launchWritesUnverified(), sources.unreachable(),
				firstInstallVersionSwitch(target), actions);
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
				.withReferences(sources.pagesOf(target));
	}

	private List<JournalEntry> patchNotes(SelectedModpackTarget target) {
		try {
			return new PackMirror(storage).journalEntries(target.manifest().modpackId());
		} catch (IOException e) {
			LOGGER.warn("Journal mirror is unreadable; first-install history is unavailable", e);
			return List.of();
		}
	}
}
