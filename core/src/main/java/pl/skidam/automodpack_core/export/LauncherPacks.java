package pl.skidam.automodpack_core.export;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup.PublicFile;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.storage.StoragePaths;

/**
 * One resolved pack target as the two files other launchers import: a {@code .mrpack}, and a {@code .zip} for the
 * CurseForge app. Each refers to the files its platform serves and embeds the rest, because launchers warn players about
 * embedded mods. Partial configs are in neither, because a launcher would write them as whole files.
 */
public record LauncherPacks(Archive mrpack, Archive curseForge, List<String> partialConfigs) {
	public LauncherPacks {
		partialConfigs = List.copyOf(partialConfigs);
	}

	/** One written file: how many pack files a launcher downloads for it, and how many it holds. */
	public record Archive(Path file, int linked, int embedded) {}

	/**
	 * Writes {@code <fileName>.mrpack} and {@code <fileName>.zip} into the instance's exports folder, replacing each
	 * whole. {@code platforms} is asked once for both; {@link PlatformSourceLookup#none()} embeds every file.
	 */
	public static LauncherPacks write(
			Path gameDirectory,
			String fileName,
			String name,
			ModpackContentFields target,
			Function<String, Path> objects,
			PlatformSourceLookup platforms) throws IOException {
		return write(gameDirectory, fileName, name, target, GameVersion.running(), objects, platforms);
	}

	static LauncherPacks write(
			Path gameDirectory,
			String fileName,
			String name,
			ModpackContentFields target,
			GameVersion running,
			Function<String, Path> objects,
			PlatformSourceLookup platforms) throws IOException {
		List<ModpackContentItem> items = new ArrayList<>();
		List<String> partialConfigs = new ArrayList<>();
		for (ModpackContentItem item : target.list) {
			if (item.merge) partialConfigs.add(item.file);
			else items.add(item);
		}
		items.sort(Comparator.comparing(item -> item.file));
		partialConfigs.sort(Comparator.naturalOrder());

		Map<String, PublicFile> known = platforms.publicFiles(queries(items, objects));
		Function<ModpackContentItem, PublicFile> served = item -> linkable(item)
				? known.getOrDefault(LauncherArchive.sha1(item), PublicFile.NONE)
				: PublicFile.NONE;
		GameVersion game = GameVersion.of(target, running);
		// The short form AutoModpack shows everywhere; empty for a pack that names no published version.
		String version = target.contentToken.substring(0, Math.min(target.contentToken.length(), 7));
		Path exports = gameDirectory.resolve(StoragePaths.EXPORTS_DIR).toAbsolutePath().normalize();
		return new LauncherPacks(
				MrpackExporter
						.export(items, name, version, game, objects, served, exports.resolve(fileName + ".mrpack")),
				CurseForgeExporter
						.export(items, name, version, game, objects, served, exports.resolve(fileName + ".zip")),
				partialConfigs);
	}

	private static Collection<PlatformSourceLookup.Query> queries(
			List<ModpackContentItem> items,
			Function<String, Path> objects) {
		Map<String, PlatformSourceLookup.Query> wanted = new LinkedHashMap<>();
		for (ModpackContentItem item : items) {
			if (!linkable(item)) continue;
			String sha1 = LauncherArchive.sha1(item);
			wanted.putIfAbsent(sha1, new PlatformSourceLookup.Query(sha1, item.size, objects.apply(sha1), item.murmur));
		}
		return wanted.values();
	}

	/** ATLauncher refuses the whole pack over a linked file in the game directory's root, so those are embedded. */
	private static boolean linkable(ModpackContentItem item) {
		return ModpackContentType.needsPlatformLookup(item.file) && item.file.indexOf('/') > 0;
	}
}
