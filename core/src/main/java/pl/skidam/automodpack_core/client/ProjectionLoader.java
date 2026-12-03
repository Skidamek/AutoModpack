package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.loader.FileInspection;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoadRequest;
import pl.skidam.automodpack_core.loader.ModpackLoadSelection;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.loader.ServiceJarIndex;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.utils.JarUtils;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/** Loads an installed modpack projection into the running game without contacting the server. */
final class ProjectionLoader {
	private static final Logger LOGGER = LogManager.getLogger(ProjectionLoader.class);

	/**
	 * The installed projection view of the owning updater; reading it may observe the pending transaction. It must be
	 * called per read and never captured: a commit between two reads retires the journal an observed view would
	 * otherwise keep answering from.
	 */
	@FunctionalInterface
	interface StoredTarget {
		ModpackJsons.ModpackContentFields get() throws IOException;
	}

	private final ClientStorage storage;
	private final ModpackLoaderService modpackLoader;
	private final StoredTarget storedTarget;

	ProjectionLoader(ClientStorage storage, StoredTarget storedTarget, ModpackLoaderService modpackLoader) {
		this.modpackLoader = modpackLoader;
		this.storage = storage;
		this.storedTarget = storedTarget;
	}

	// Load the already-installed modpack without contacting the server or
	// reconciling local files against it. Used when update-on-launch is disabled
	// so the user can freely add/remove mods (e.g. a binary search) without
	// AutoModpack restoring or deleting them.
	void loadModpack() throws Exception {

		if (!Files.exists(storage.activeDirectory())) return;
		ProjectionAvailability.Refusal refusal = ProjectionAvailability.stateStanding(storage.gameDirectory());
		if (!refusal.none()) {
			LOGGER.error("Not loading the modpack projection because {}", refusal.reason());
			return;
		}
		try (var cache = FileCache.open(storage.fileCacheFile()); var modCache = ModFileCache.open(storage.modCacheFile())) {
			loadModpackMods(cache, modCache);
		}
	}

	void loadSelectedActiveProjection() throws Exception {
		if (!Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)) return;
		if (storage.readActiveState() == null) {
			LOGGER.warn("Skipping active modpack load after preload because the active state is missing");
			return;
		}
		// The scan-time gate could not decide, or refused by its state and this boot did not relaunch, so the loaders
		// that discover mods by directory never received the projection; loading only through the loader API would hide
		// that half-loaded state, so this boot refuses the projection and runs without it.
		ProjectionAvailability.Refusal withheld = ProjectionAvailability.loaderApiWithholding(storage.gameDirectory());
		if (!withheld.none()) {
			if (withheld.cause() != null) LOGGER.error("{}; not loading it through the loader API either", withheld.reason(), withheld.cause());
			else LOGGER.error("{}; not loading it through the loader API either", withheld.reason());
			return;
		}
		loadModpack();
	}

	// Load the modpack mods that aren't already present in the standard mods
	// directory, without requiring a restart.
	private void loadModpackMods(FileCache cache, ModFileCache modCache) throws Exception {
		if (!Environment.isPrelaunching()) {
			LOGGER.info("Modpack is already loaded");
			return;
		}

		Set<String> liveHashes = new HashSet<>();
		List<Set<String>> liveJarIds = new ArrayList<>();
		Set<String> liveModPaths = new HashSet<>();
		Path normalizedGameDir = storage.gameDirectory().toAbsolutePath().normalize();
		try (Stream<Path> standardModsStream = Files.list(storage.modsDirectory())) {
			for (Path path : standardModsStream.filter(JarUtils::isRegularJar).toList()) {
				String relative = LogicalPath.normalize(normalizedGameDir.relativize(path.toAbsolutePath().normalize()).toString());
				liveModPaths.add(relative);
				String hash = cache.getHashOrNull(path);
				if (hash != null) liveHashes.add(hash);
				FileInspection.Mod inspected = modCache.getModOrNull(path, cache);
				if (inspected != null) liveJarIds.add(inspected.IDs());
			}
		} catch (IOException e) {
			LOGGER.error("Failed to list standard mods directory", e);
		}

		Set<String> editableActiveModPaths = new HashSet<>();
		ModpackJsons.ModpackContentFields target = storedTarget.get();
		if (target != null && target.list != null) for (var item : target.list) {
			if (!item.editable) continue;
			final String relative;
			try {
				relative = LogicalPath.normalize(item.file);
			} catch (IllegalArgumentException invalid) {
				continue;
			}
			if (ModpackPathPolicy.isActiveCanonicalMod(relative)) editableActiveModPaths.add(relative);
		}
		ClientConfigJsons.ClientConfigFieldsV3 currentConfig = storage.clientConfig().current();
		List<String> pinnedModIds = currentConfig == null || currentConfig.pinnedModIds == null ? List.of() : currentConfig.pinnedModIds;
		Path activeModsDirectory = storage.activePath(ModpackPathPolicy.MODS_ROOT).toAbsolutePath().normalize();
		List<ModpackLoadSelection.Jar> projectionJars = new ArrayList<>();
		Map<Path, FileInspection.Inspection> inspections = new HashMap<>();
		if (Files.isDirectory(activeModsDirectory, LinkOption.NOFOLLOW_LINKS)) {
			try {
				FileCache.walkRegularFiles(activeModsDirectory, (path, snapshot) -> {
					if (!path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) return;
					String relative = activeModLogicalPath(activeModsDirectory, path);
					if (relative == null) return;
					// Only probe disk for nested relative paths not covered by the top-level mods/ listing above.
					if (relative.indexOf('/', ModpackPathPolicy.MODS_ROOT.length() + 1) >= 0 && Files.isRegularFile(storage.gamePath(relative), LinkOption.NOFOLLOW_LINKS))
						liveModPaths.add(relative);
					Path jar = storage.activePath(relative);
					String hash = cache.getImmutableHashCachedOnly(jar, snapshot);
					if (hash == null) hash = cache.getOrComputeHashEditable(jar, snapshot);
					FileInspection.Inspection inspection = modCache.getCachedInspectionOrNull(hash, jar);
					if (inspection == null) {
						try {
							inspection = modCache.inspect(jar, hash, cache);
						} catch (IOException e) {
							LOGGER.error("Failed to compute mod metadata for path: {}", jar, e);
						}
					}
					if (inspection != null) {
						inspections.put(jar, inspection);
						ServiceJarIndex.seedKnownServices(jar, inspection.services());
					}
					FileInspection.Mod inspected = inspection == null ? null : inspection.metadata();
					projectionJars.add(new ModpackLoadSelection.Jar(jar, relative, hash, editableActiveModPaths.contains(relative), inspected == null ? Set.of() : inspected.IDs()));
				});
			} catch (IOException e) {
				LOGGER.error("Failed to list modpack mods directory", e);
			}
		}

		ModpackLoadSelection.Selection selection = ModpackLoadSelection.select(projectionJars, liveModPaths, liveHashes, liveJarIds, pinnedModIds);
		long editableMods = selection.excludedBy(ModpackLoadSelection.Reason.EDITABLE);
		if (editableMods > 0) LOGGER.info("{} editable mod(s) of this modpack load from the standard mods folder", editableMods);
		for (ModpackLoadSelection.Excluded excluded : selection.excluded()) {
			if (excluded.reason() != ModpackLoadSelection.Reason.PINNED) continue;
			LOGGER.warn("Skipping load of projection mod {} ({}) because a pinned mod in the instance's mods folder already provides one of its ids", excluded.jar().path().getFileName(),
					excluded.jar().ids());
		}

		modpackLoader.loadModpack(new ModpackLoadRequest(activeModsDirectory, selection.paths(), inspections));
	}

	private static String activeModLogicalPath(Path activeModsDirectory, Path path) {
		Path normalized = path.toAbsolutePath().normalize();
		if (!normalized.startsWith(activeModsDirectory) || normalized.equals(activeModsDirectory)) return null;
		return ModpackPathPolicy.MODS_ROOT + "/" + LogicalPath.normalize(activeModsDirectory.relativize(normalized).toString());
	}
}
