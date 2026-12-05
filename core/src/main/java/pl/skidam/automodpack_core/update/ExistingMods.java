package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.loader.FileInspection;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.PinnedMods;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * What the plan does with mod files the player already had: keep them, or archive the named paths to the timeline. Keep
 * also stops the pack's own tombstones from applying. Paths, not bytes: the plan archives whatever the path holds when it
 * runs, so a mods folder touched while the review was open still gets a well-defined answer.
 */
public record ExistingMods(boolean keepExisting, Set<String> archived) {
	public static final ExistingMods NONE = new ExistingMods(false, Set.of());
	public static ExistingMods keep() {
		return new ExistingMods(true, Set.of());
	}

	public static ExistingMods archive(Collection<String> paths) {
		return new ExistingMods(false, new TreeSet<>(paths));
	}

	public ExistingMods {
		Objects.requireNonNull(archived, "archived paths");
		TreeSet<String> normalized = new TreeSet<>();
		for (String path : archived) normalized.add(LogicalPath.normalize(path));
		archived = Collections.unmodifiableSortedSet(normalized);
		if (keepExisting && !archived.isEmpty()) throw new IllegalArgumentException("Existing mods are either kept or archived, never both");
	}

	/** Direct regular files currently visible in the loader's standard mods directory, excluding this jar and pinned mods. */
	public static Set<String> scan(ClientStorage storage) throws IOException {
		Path modsDirectory = storage.modsDirectory();
		if (Files.notExists(modsDirectory, LinkOption.NOFOLLOW_LINKS)) return Set.of();
		FileTrees.requirePlayerDirectory(modsDirectory, "Loader-visible mods directory");
		Environment environment = Environment.installed();
		Path thisModJar = environment == null ? null : environment.thisModJar();
		Path loadedMod = thisModJar == null ? null : thisModJar.toAbsolutePath().normalize();
		TreeSet<String> observed = new TreeSet<>();
		ClientConfigJsons.ClientConfigFieldsV3 currentConfig = storage.clientConfig().current();
		Set<String> listedPins = PinnedMods.index(currentConfig == null ? List.of() : currentConfig.pinnedModIds);
		try (var cache = FileCache.open(storage.fileCacheFile()); var modCache = ModFileCache.open(storage.modCacheFile()); Stream<Path> stream = Files.list(modsDirectory)) {
			for (Path path : stream.toList()) {
				if (FileTrees.isRedirectingLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
				Path normalized = path.toAbsolutePath().normalize();
				if (loadedMod != null && normalized.equals(loadedMod)) continue;
				if (!listedPins.isEmpty()) {
					FileInspection.Mod inspected = modCache.getModOrNull(normalized, cache);
					if (inspected != null && PinnedMods.matches(listedPins, inspected.IDs())) continue;
				}
				observed.add(LogicalPath.normalize(storage.gameDirectory().relativize(normalized).toString()));
			}
		}
		return Collections.unmodifiableSortedSet(observed);
	}
}
