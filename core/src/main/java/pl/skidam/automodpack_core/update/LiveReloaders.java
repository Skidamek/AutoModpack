package pl.skidam.automodpack_core.update;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.loader.LiveReloader;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.storage.LogicalPath;

/**
 * Runs the registered {@link LiveReloader}s in {@link LiveReloader.Phase} order after game-directory files land and
 * combines their reloaded paths with unnoticed (inactive) resource and shader packs. Every reloader is fail-open:
 * throwing logs a warning and consumes nothing so {@link RestartPolicy} falls back to offering a restart.
 */
public final class LiveReloaders {
	private static final Logger LOGGER = LogManager.getLogger(LiveReloaders.class);

	private LiveReloaders() {}

	/**
	 * Outcome of running the pipeline: {@code reloadedPaths} were reloaded into live memory (and should be cleared from
	 * {@link InGameSession}), {@code unnoticedPaths} are inactive packs the running game does not show, and
	 * {@link #handledPaths()} is their union for {@link RestartPolicy#inGame}.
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
		if (changes == null || changes.isEmpty()) return Set.of();
		Map<String, LiveReloader.ChangeKind> normalized = normalize(changes);
		Set<String> claimed = new LinkedHashSet<>();
		if (gameDirectory != null) {
			ActivePacks packs = ActivePacks.read(gameDirectory);
			for (String path : normalized.keySet()) {
				if (packs.unnoticed(path)) claimed.add(path);
			}
		}
		List<LiveReloader> reloaders = LoaderServices.liveReloaders();
		if (!reloaders.isEmpty()) {
			Map<String, LiveReloader.ChangeKind> view = Collections.unmodifiableMap(normalized);
			for (LiveReloader reloader : reloaders) {
				try {
					Set<String> paths = reloader.claim(gameDirectory, view);
					if (paths != null) {
						for (String path : paths) {
							String norm = LogicalPath.normalize(path);
							if (normalized.containsKey(norm)) claimed.add(norm);
						}
					}
				} catch (RuntimeException | LinkageError e) {
					LOGGER.warn("Live reloader {} failed during claim", reloader.getClass().getSimpleName(), e);
				}
			}
		}
		return Set.copyOf(claimed);
	}

	/** Reloads mutated game-directory paths in phase order and classifies inactive packs as unnoticed. */
	public static Result reload(Path gameDirectory, Map<String, LiveReloader.ChangeKind> changes) {
		if (changes == null || changes.isEmpty()) return Result.EMPTY;
		Map<String, LiveReloader.ChangeKind> normalized = normalize(changes);
		Set<String> reloaded = new LinkedHashSet<>();
		List<LiveReloader> reloaders = LoaderServices.liveReloaders();
		if (!reloaders.isEmpty()) {
			Map<String, LiveReloader.ChangeKind> view = Collections.unmodifiableMap(normalized);
			for (LiveReloader reloader : reloaders) {
				try {
					Set<String> done = reloader.reload(gameDirectory, view);
					if (done != null) {
						for (String path : done) {
							String norm = LogicalPath.normalize(path);
							if (normalized.containsKey(norm)) reloaded.add(norm);
						}
					}
				} catch (RuntimeException | LinkageError e) {
					LOGGER.warn(
							"Live reloader {} failed; leaving its paths for a restart",
							reloader.getClass().getSimpleName(), e);
				}
			}
		}
		Set<String> unnoticed = new LinkedHashSet<>();
		if (gameDirectory != null) {
			ActivePacks packs = ActivePacks.read(gameDirectory);
			for (String path : normalized.keySet()) {
				if (!reloaded.contains(path) && packs.unnoticed(path)) unnoticed.add(path);
			}
		}
		return new Result(reloaded, unnoticed);
	}

	/** Reloads a single restored or written game-directory file. */
	public static Result reloadSingle(Path gameDirectory, String logicalPath, LiveReloader.ChangeKind kind) {
		if (logicalPath == null || logicalPath.isBlank()) return Result.EMPTY;
		return reload(gameDirectory, Map.of(LogicalPath.normalize(logicalPath), kind));
	}

	/** Extracts game-directory file edits with work from a plan as a normalized path-to-kind map. */
	public static Map<String, LiveReloader.ChangeKind> plannedGameDirChanges(UpdatePlan plan) {
		if (plan == null) return Map.of();
		Map<String, LiveReloader.ChangeKind> changes = new LinkedHashMap<>();
		for (UpdatePlan.FileEdit file : plan.files()) {
			if (file.root() != UpdatePlan.Root.GAME_DIR || !file.hasWork()) continue;
			if (file.relativePath() == null || file.relativePath().isBlank()) continue;
			String path = LogicalPath.normalize(file.relativePath());
			changes.put(path, file.after() == null ? LiveReloader.ChangeKind.DELETED : LiveReloader.ChangeKind.WRITTEN);
		}
		return changes;
	}

	private static Map<String, LiveReloader.ChangeKind> normalize(Map<String, LiveReloader.ChangeKind> changes) {
		Map<String, LiveReloader.ChangeKind> normalized = new LinkedHashMap<>(changes.size());
		for (Map.Entry<String, LiveReloader.ChangeKind> entry : changes.entrySet()) {
			if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) continue;
			normalized.put(LogicalPath.normalize(entry.getKey()), entry.getValue());
		}
		return normalized;
	}
}
