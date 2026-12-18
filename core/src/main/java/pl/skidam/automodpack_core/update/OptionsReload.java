package pl.skidam.automodpack_core.update;

import java.util.Collection;
import java.util.Set;

import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;

/** The running game's reload of options.txt after a transaction or restore writes it. */
public final class OptionsReload {
	private OptionsReload() {}

	public static boolean isOptionsPath(String logicalPath) {
		return ModpackPathPolicy.MINECRAFT_OPTIONS_FILE.equals(logicalPath);
	}

	/** Whether the running game can reload options.txt in this process. */
	public static boolean isAvailable() {
		return LoaderServices.hasOptionsReloader();
	}

	/** Reloads the running game's options from options.txt; false when no game handles it. */
	public static boolean reload() {
		return LoaderServices.reloadOptions();
	}

	/** Marks options.txt as handled by the commit when the game reloaded it. */
	public static void addHandled(Set<String> handledPaths, boolean reloaded) {
		if (reloaded) handledPaths.add(ModpackPathPolicy.MINECRAFT_OPTIONS_FILE);
	}

	/** Drops options.txt from changed paths when the game reloaded it. */
	public static void excludeHandled(Collection<String> paths, boolean reloaded) {
		if (reloaded) paths.remove(ModpackPathPolicy.MINECRAFT_OPTIONS_FILE);
	}
}
