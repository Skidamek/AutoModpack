package pl.skidam.automodpack_core.modpack;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.modpack.MrpackExporter.GameVersion;

/**
 * Writes files as a CurseForge modpack archive (manifest version 1), the one format the CurseForge app imports. Every
 * file is embedded, so the manifest names no CurseForge projects.
 */
public final class CurseForgeExporter {
	public static final String EXTENSION = ".zip";

	private CurseForgeExporter() {}

	public static void export(
			List<ModpackContentItem> items,
			String name,
			String version,
			GameVersion game,
			Function<String, Path> objects,
			Path archive) throws IOException {
		if (!game.complete()) throw new IOException("The Minecraft and mod loader versions are unknown");
		ModLoader loader = new ModLoader();
		loader.id = switch (game.loader().toLowerCase(Locale.ROOT)) {
			case "fabric", "forge", "neoforge" -> game.loader().toLowerCase(Locale.ROOT) + "-" + game.loaderVersion();
			default -> throw new IOException("The CurseForge format has no mod loader named " + game.loader());
		};
		Manifest manifest = new Manifest();
		manifest.minecraft.version = game.minecraft();
		manifest.minecraft.modLoaders = List.of(loader);
		manifest.name = name;
		manifest.version = version;
		LauncherArchive.write(archive, "manifest.json", manifest, items, objects);
	}

	/** {@code manifest.json}; the field names are the format's. */
	static final class Manifest {
		Minecraft minecraft = new Minecraft();
		String manifestType = "minecraftModpack";
		int manifestVersion = 1;
		String name = "";
		String version = "";
		String author = "AutoModpack";
		List<Object> files = List.of();
		String overrides = LauncherArchive.OVERRIDES;
	}

	static final class Minecraft {
		String version = "";
		List<ModLoader> modLoaders = List.of();
	}

	static final class ModLoader {
		String id = "";
		boolean primary = true;
	}
}
