package pl.skidam.automodpack_core.launchers;

import java.io.IOException;
import java.util.EnumSet;

/**
 * One supported launcher's instance metadata, found by probing the file layout around the game directory.
 * Implementations read and write the launcher's own version records; the game never launches itself, so every
 * write only has to be in place before the player's next manual launch.
 */
public interface LauncherAdapter {
	boolean detected();

	LauncherVersionSwapper.Versions currentVersions() throws IOException;

	EnumSet<LauncherVersionSwapper.Axis> requiredAxes(
			String targetLoader,
			String targetLoaderVersion,
			String targetMcVersion) throws IOException;

	boolean apply(
			EnumSet<LauncherVersionSwapper.Axis> axes,
			String targetLoader,
			String targetLoaderVersion,
			String targetMcVersion) throws IOException;
}
