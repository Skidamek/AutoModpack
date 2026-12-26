package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.loader.LiveModService;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.LiveLoadStatus;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.OwedFiles;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdateLoopDetector;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * The commit of a planned move into the running game: which part goes live, whether the rest needs a restart, and the
 * screen that says so. It also keeps the note of a visit, a pack loaded only while the player is on its server.
 */
final class InGameCommit {
	private static final Logger LOGGER = LogManager.getLogger(InGameCommit.class);

	enum Result {
		NO_RESTART, RESTART_ASKED, DEFERRED, FORGOTTEN, FAILED
	}

	record Outcome(Result result, ModpackApply.Applied applied) {}

	private final ClientStorage storage;
	private final ModpackApply apply;
	private final HeldJoin join;
	/** Read at each commit; null while no mod loads mods into the running game. */
	private final Supplier<LiveModService> liveMods;
	private final UpdateLoopDetector updateLoopDetector;

	InGameCommit(ClientStorage storage, ModpackApply apply, HeldJoin join, Supplier<LiveModService> liveMods) {
		this.storage = storage;
		this.apply = apply;
		this.join = join;
		this.liveMods = liveMods;
		this.updateLoopDetector = UpdateLoopDetector.forRestart(storage);
	}

	/** Commits what the player, or a stored answer, approved; {@code quiet} says which failures are no failure to show. */
	Outcome reviewed(ModpackApply.Prepared approved, UpdateType deferredRestart, Predicate<Throwable> quiet)
			throws IOException {
		WorkStatus.phase(WorkStatus.Phase.APPLYING);
		LiveLoad live = LiveLoad.plan(storage, approved.plan(), liveMods.get());
		if (approved instanceof ModpackApply.Update update && joinsOtherPack(update) && goesLive(update, live)) {
			storage.noteVisit(update.modpackId());
			return run(approved, deferredRestart, quiet, Commit.visit(live));
		}
		return run(approved, deferredRestart, quiet, Commit.reviewed(live));
	}

	/** Commits inside the login, where only a required restart may show a screen. */
	Outcome silent(ModpackApply.Prepared approved) {
		return run(approved, UpdateType.UPDATE, e -> false, Commit.SILENT_CORRECTION);
	}

	/** Commits while the player plays, showing nothing. */
	Outcome inPlay(ModpackApply.Prepared approved, LiveLoad live) {
		return run(approved, UpdateType.UPDATE, e -> true, Commit.inPlay(live));
	}

	/** Commits the way back from a visit; false, with nothing changed, when the running game cannot take it. */
	boolean leaveVisit(ModpackApply.Prepared back) throws IOException {
		LiveLoad live = LiveLoad.plan(storage, back.plan(), liveMods.get());
		if (!goesLive(back, live)) return false;
		run(back, UpdateType.UPDATE, e -> false, Commit.visit(live));
		return true;
	}

	/** Whether packs load only on their server and this join brings a pack that is not the active one. */
	boolean joinsOtherPack(ModpackApply.Update update) {
		return apply.connection.fromServer() && PackVisits.enabled(storage)
				&& !update.modpackId().equals(storage.activeModpackId());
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
	private Outcome run(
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
			// The mods a visit brings start with its configs on disk, so nothing of it waits for a restart.
			if (!commit.visit() || restart.demand() != RestartDemand.NONE) {
				SessionUpdateState.markNotLoaded(notLoaded(applied.changelogs(), handled));
			}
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
					onContinue = join.takeOver();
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
			SessionUpdateState.markNotLoaded(notLoaded(apply.lastChangelogs(), handled));
			if (quiet.test(e)) UpdateRecovery.handoffToHelper(e);
			else handOff(e, deferredRestart);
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

	/** Leaves a commit whose files are in use to the helper, which ends it once the game closed, and restarts for it. */
	void handOff(UpdateDeferredException deferred, UpdateType restartType) {
		UpdateRecovery.handoffToHelper(deferred);
		new ReLauncher(restartType, apply.lastChangelogs()).restart(false);
	}

	private static Set<String> notLoaded(Changelogs changelogs, Set<String> handled) {
		Set<String> paths = new LinkedHashSet<>(changelogs.changedOrRemovedPaths());
		paths.removeAll(handled);
		return paths;
	}

	private void fail(Exception e, Predicate<Throwable> quiet) {
		if (quiet.test(e)) LOGGER.info("Modpack apply was aborted by the player");
		else PackSession.showUpdateFailure(e);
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
}
