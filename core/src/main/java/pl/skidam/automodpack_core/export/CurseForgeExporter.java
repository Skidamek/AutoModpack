package pl.skidam.automodpack_core.export;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup.CurseForgeFile;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup.PublicFile;

/**
 * Writes a CurseForge modpack archive (manifest version 1), the one format the CurseForge app imports. The app
 * recommends installing only the files the manifest names, so every file CurseForge has is named instead of embedded.
 */
final class CurseForgeExporter {
	private CurseForgeExporter() {}

	static LauncherPacks.Archive export(
			List<ModpackContentItem> items,
			String name,
			String version,
			GameVersion game,
			Function<String, Path> objects,
			Function<ModpackContentItem, PublicFile> served,
			Path archive) throws IOException {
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
		List<ModpackContentItem> embedded = new ArrayList<>();
		Set<Integer> projects = new HashSet<>();
		for (ModpackContentItem item : items) {
			CurseForgeFile file = served.apply(item).curseForge();
			// An instance holds one file of a project, so a second one can only come embedded.
			if (file == null || !item.file.equals(installedPath(file)) || !projects.add(file.projectId())) {
				embedded.add(item);
			} else {
				manifest.files.add(new ProjectFile(file));
			}
		}
		LauncherArchive.write(archive, "manifest.json", manifest, embedded, objects);
		return new LauncherPacks.Archive(archive, manifest.files.size(), embedded.size());
	}

	/** Where launchers put a file the manifest names: its project's kind picks the folder and CurseForge the name. Null for a kind packs do not hold. */
	private static String installedPath(CurseForgeFile file) {
		return switch (file.projectClass()) {
			case 6 -> "mods/" + file.fileName();
			case 12 -> "resourcepacks/" + file.fileName();
			case 6552 -> "shaderpacks/" + file.fileName();
			default -> null;
		};
	}

	/** {@code manifest.json}; the field names are the format's. */
	static final class Manifest {
		Minecraft minecraft = new Minecraft();
		String manifestType = "minecraftModpack";
		int manifestVersion = 1;
		String name = "";
		String version = "";
		String author = "AutoModpack";
		List<ProjectFile> files = new ArrayList<>();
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

	static final class ProjectFile {
		final int projectID;
		final int fileID;
		final boolean required = true;

		ProjectFile(CurseForgeFile file) {
			projectID = file.projectId();
			fileID = file.fileId();
		}
	}
}
