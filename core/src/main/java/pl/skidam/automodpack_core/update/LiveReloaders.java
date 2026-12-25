package pl.skidam.automodpack_core.update;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.loader.LiveReloader;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * Runs the registered {@link LiveReloader}s in {@link LiveReloader.Phase} order after game-directory files land and
 * combines their reloaded paths with unnoticed (inactive) resource and shader packs. Every reloader is fail-open:
 * throwing logs a warning and consumes nothing so {@link RestartDemand} falls back to offering a restart.
 */
public final class LiveReloaders {
	private static final Logger LOGGER = LogManager.getLogger(LiveReloaders.class);

	private LiveReloaders() {}

	/**
	 * Outcome of running the pipeline: {@code reloadedPaths} were reloaded into live memory (and should be cleared from
	 * {@link InGameSession}), {@code unnoticedPaths} are inactive packs the running game does not show, and
	 * {@link #handledPaths()} is their union for {@link RestartDemand#inGame}.
	 */
	public record Result(Set<String> reloadedPaths, Set<String> unnoticedPaths) {
		public static final Result EMPTY = new Result(Set.of(), Set.of());

		public Result {
			reloadedPaths = Set.copyOf(reloadedPaths);
			unnoticedPaths = Set.copyOf(unnoticedPaths);
		}

		public Set<String> handledPaths() {
			if (reloadedPaths.isEmpty()) return unnoticedPaths;
			if (unnoticedPaths.isEmpty()) return reloadedPaths;
			Set<String> all = new LinkedHashSet<>(reloadedPaths);
			all.addAll(unnoticedPaths);
			return Set.copyOf(all);
		}
	}

	/** Predicts which changed game-directory paths will be absorbed without a restart. Must not mutate game state. */
	public static Set<String> claim(Path gameDirectory, Map<String, LiveReloader.ChangeKind> changes) {
		Map<String, LiveReloader.ChangeKind> normalized = normalize(changes);
		Set<String> claimed = unnoticed(gameDirectory, normalized.keySet());
		claimed.addAll(ask(normalized, "claim", (reloader, view) -> reloader.claim(gameDirectory, view)));
		return Set.copyOf(claimed);
	}

	/** Reloads mutated game-directory paths in phase order and classifies inactive packs as unnoticed. */
	public static Result reload(Path gameDirectory, Map<String, LiveReloader.ChangeKind> changes) {
		Map<String, LiveReloader.ChangeKind> normalized = normalize(changes);
		Set<String> reloaded = ask(normalized, "reload", (reloader, view) -> reloader.reload(gameDirectory, view));
		Set<String> unnoticed = unnoticed(gameDirectory, normalized.keySet());
		unnoticed.removeAll(reloaded);
		return new Result(reloaded, unnoticed);
	}

	private interface Question {
		Set<String> ask(LiveReloader reloader, Map<String, LiveReloader.ChangeKind> changes);
	}

	/** The changed paths any reloader answered for; one that throws answers for none, so its paths wait for a restart. */
	private static Set<String> ask(Map<String, LiveReloader.ChangeKind> changes, String step, Question question) {
		Set<String> answered = new LinkedHashSet<>();
		if (changes.isEmpty()) return answered;
		Map<String, LiveReloader.ChangeKind> view = Collections.unmodifiableMap(changes);
		for (LiveReloader reloader : LoaderServices.liveReloaders()) {
			try {
				Set<String> paths = question.ask(reloader, view);
				if (paths == null) continue;
				for (String path : paths) {
					String normalized = LogicalPath.normalize(path);
					if (changes.containsKey(normalized)) answered.add(normalized);
				}
			} catch (RuntimeException | LinkageError e) {
				LOGGER.warn(
						"Live reloader {} failed to {}; leaving its paths for a restart",
						reloader.getClass().getSimpleName(), step, e);
			}
		}
		return answered;
	}

	/** The paths of packs the running game does not show. */
	private static Set<String> unnoticed(Path gameDirectory, Set<String> paths) {
		Set<String> unnoticed = new LinkedHashSet<>();
		if (gameDirectory == null || paths.isEmpty()) return unnoticed;
		ActivePacks packs = ActivePacks.read(gameDirectory);
		for (String path : paths) {
			if (packs.unnoticed(path)) unnoticed.add(path);
		}
		return unnoticed;
	}

	/** Extracts game-directory file edits with work from a plan as a normalized path-to-kind map. */
	public static Map<String, LiveReloader.ChangeKind> plannedGameDirChanges(UpdatePlan plan) {
		if (plan == null) return Map.of();
		Map<String, LiveReloader.ChangeKind> changes = new LinkedHashMap<>();
		for (FileEdit file : plan.files()) {
			if (file.root() != Root.GAME_DIR || !file.hasWork()) continue;
			if (file.relativePath() == null || file.relativePath().isBlank()) continue;
			String path = LogicalPath.normalize(file.relativePath());
			changes.put(path, file.after() == null ? LiveReloader.ChangeKind.DELETED : LiveReloader.ChangeKind.WRITTEN);
		}
		return changes;
	}

	private static Map<String, LiveReloader.ChangeKind> normalize(Map<String, LiveReloader.ChangeKind> changes) {
		Map<String, LiveReloader.ChangeKind> normalized = new LinkedHashMap<>();
		if (changes == null) return normalized;
		for (Map.Entry<String, LiveReloader.ChangeKind> entry : changes.entrySet()) {
			if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) continue;
			normalized.put(LogicalPath.normalize(entry.getKey()), entry.getValue());
		}
		return normalized;
	}
}
