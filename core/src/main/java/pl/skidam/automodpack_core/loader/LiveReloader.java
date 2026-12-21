package pl.skidam.automodpack_core.loader;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/**
 * One live reloader for files written to the game directory while the game is running. Reloaders run in {@link Phase}
 * order after live mod changes are applied; any path a reloader fails to reload is left unconsumed so the restart
 * policy falls back to offering a restart.
 */
public interface LiveReloader {
	enum Phase {
		/** Options and active resource packs; runs after live mod changes so new mods' keybinds and packs exist. */
		OPTIONS_AND_RESOURCES,
		/** Shader packs and shader mod configs; chains after resource reloads. */
		SHADERS,
		/** Mod configs (e.g. Forge/NeoForge ConfigTracker) and future opt-in mod reloaders. */
		CONFIGS
	}

	/** Whether reloading can pause rendering or rebuild resources; informative only (still runs in-play by default). */
	enum Impact {
		SILENT, DISRUPTIVE
	}

	/** How a game-directory path changed during a commit or restore. */
	enum ChangeKind {
		WRITTEN, DELETED
	}

	Phase phase();

	default Impact impact() {
		return Impact.SILENT;
	}

	/**
	 * Normalized logical paths from {@code changes} this reloader can absorb live before the commit runs (used for
	 * previews and in-play eligibility). {@code gameDirectory} may be null when a caller has no directory handle.
	 * Implementations must not mutate game state here.
	 */
	Set<String> claim(Path gameDirectory, Map<String, ChangeKind> changes);

	/**
	 * Reloads claimed paths from disk into the running game and returns the normalized logical paths actually reloaded.
	 * Throwing is treated as a failed reload (zero paths consumed) so the caller falls back to offering a restart.
	 */
	Set<String> reload(Path gameDirectory, Map<String, ChangeKind> changes);
}
