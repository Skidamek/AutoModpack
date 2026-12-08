package pl.skidam.automodpack_loader_core_fabric.mods;

import static pl.skidam.automodpack_loader_core_fabric.mods.FabricLoaderImplAccessor.*;

import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.ModContainerImpl;
import net.fabricmc.loader.impl.discovery.DirectoryModCandidateFinder;
import net.fabricmc.loader.impl.discovery.ModCandidateImpl;
import net.fabricmc.loader.impl.discovery.ModDiscoverer;
import net.fabricmc.loader.impl.discovery.ModResolutionException;
import net.fabricmc.loader.impl.discovery.ModResolver;
import net.fabricmc.loader.impl.discovery.RuntimeModRemapper;
import net.fabricmc.loader.impl.gui.FabricGuiEntry;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import net.fabricmc.loader.impl.metadata.DependencyOverrides;
import net.fabricmc.loader.impl.metadata.VersionOverrides;
import net.fabricmc.loader.impl.util.SystemProperties;

import pl.skidam.automodpack_core.AutoModpack;
import pl.skidam.automodpack_core.loader.ModpackLoadRequest;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.loader.RequestedCandidates;

@SuppressWarnings({"unchecked", "unused"})
public class ModpackLoader implements ModpackLoaderService {
	private static final Logger LOGGER = LogManager.getLogger(ModpackLoader.class);

	private final Map<String, Set<ModCandidateImpl>> envDisabledMods = new HashMap<>();

	@Override
	public void loadModpack(ModpackLoadRequest request) {
		if (request.modpackMods().isEmpty()) return;
		Path activeModsDirectory = request.activeModsDirectory();

		try {
			LOGGER.info(
					"Discovering mods from {}",
					activeModsDirectory.getParent().getFileName() + "/" + activeModsDirectory.getFileName());

			List<ModCandidateImpl> discovered = (List<ModCandidateImpl>) discoverMods(activeModsDirectory);
			Set<String> loadedIds = loadedModIds();
			List<ModCandidateImpl> candidates = RequestedCandidates.keep(discovered, ACCESSOR, request, loadedIds);
			logLiveCopiesThatWon(discovered, candidates, loadedIds);
			candidates = (List<ModCandidateImpl>) resolveMods(candidates, loadedIds);

			METHOD_DUMP_MOD_LIST.invoke(FabricLoaderImpl.INSTANCE, candidates);

			addMods(candidates);
			setupLanguageAdapters(candidates);
		} catch (Exception e) {
			FabricGuiEntry.displayCriticalError(e, true);
		}
	}

	@Override
	public boolean discoversNestedConflicts() {
		return true;
	}

	private static final RequestedCandidates.Accessor<ModCandidateImpl> ACCESSOR = new RequestedCandidates.Accessor<>() {
		@Override
		public boolean isRoot(ModCandidateImpl candidate) {
			return candidate.isRoot();
		}

		@Override
		public List<Path> paths(ModCandidateImpl candidate) {
			return candidate.getPaths();
		}

		@Override
		public Collection<ModCandidateImpl> nestedMods(ModCandidateImpl candidate) {
			return candidate.getNestedMods();
		}

		@Override
		public Set<String> ids(ModCandidateImpl candidate) {
			Set<String> ids = new HashSet<>(candidate.getProvides());
			ids.add(candidate.getId());
			return ids;
		}
	};

	private Collection<ModCandidateImpl> discoverMods(Path modsDirectory)
			throws ModResolutionException, IllegalAccessException {
		ModDiscoverer discoverer = new ModDiscoverer(
				new VersionOverrides(), new DependencyOverrides(FabricLoaderImpl.INSTANCE.getConfigDir()));

		List<?> candidateFinders = List.of(
				new ModContainerModCandidateFinder(
						(List<ModContainer>) FabricLoaderMods.getAllMods().stream().toList()),
				new DirectoryModCandidateFinder(modsDirectory, FabricLoaderImpl.INSTANCE.isDevelopmentEnvironment()));

		FIELD_CANDIDATE_FINDERS.set(discoverer, candidateFinders);

		return discoverer.discoverMods(FabricLoaderImpl.INSTANCE, envDisabledMods);
	}

	private Collection<ModCandidateImpl> resolveMods(Collection<ModCandidateImpl> modCandidates, Set<String> loadedIds)
			throws ModResolutionException {
		var candidates = ModResolver
				.resolve(modCandidates, FabricLoaderImpl.INSTANCE.getEnvironmentType(), envDisabledMods);
		candidates.removeIf(it -> loadedIds.contains(it.getId()));
		// FabricLoaderImpl.dumpModList sizes its nest-depth array to candidates.size(), so every reachable nested child must remain in candidates.
		Set<ModCandidateImpl> kept = Collections.newSetFromMap(new IdentityHashMap<>());
		kept.addAll(candidates);
		for (ModCandidateImpl candidate : candidates) {
			Collection<ModCandidateImpl> nested = candidate.getNestedMods();
			if (!nested.isEmpty()) nested.removeIf(it -> !kept.contains(it));
		}
		candidates.forEach(it -> applyPaths(it, true));

		return candidates;
	}

	/** The ids the game already has: every resolved live mod, nested ones included, plus the ids they provide. */
	private static Set<String> loadedModIds() {
		Set<String> ids = new HashSet<>();
		for (ModContainer mod : FabricLoaderMods.getAllMods()) {
			ids.add(mod.getMetadata().getId());
			ids.addAll(mod.getMetadata().getProvides());
		}
		return ids;
	}

	/**
	 * The receipt for every pack copy the selection left behind: the resolver never sees a candidate claiming an id the
	 * instance already provides, so without this line a jar that the player's own copy displaced would look like it was
	 * simply absent from the pack.
	 */
	private static void logLiveCopiesThatWon(
			Collection<ModCandidateImpl> discovered,
			Collection<ModCandidateImpl> kept,
			Set<String> loadedIds) {
		Set<ModCandidateImpl> candidates = Collections.newSetFromMap(new IdentityHashMap<>());
		candidates.addAll(kept);
		for (ModCandidateImpl candidate : discovered) {
			if (candidates.contains(candidate)) continue;
			Set<String> colliding = new TreeSet<>(ACCESSOR.ids(candidate));
			colliding.retainAll(loadedIds);
			if (colliding.isEmpty()) continue;
			LOGGER.warn(
					"Not loading {} ({}) from the active projection because the instance's own mods folder already provides {}; the live copy stays",
					candidate.getId(), candidate.getLocalPath(), colliding);
		}
	}

	private void addMods(Collection<ModCandidateImpl> candidates) {
		try {
			for (ModCandidateImpl candidate : candidates) {
				addMod(candidate);
			}
		} catch (Exception e) {
			FabricGuiEntry.displayCriticalError(e, true);
		}
	}

	public void addMod(ModCandidateImpl candidate) throws IllegalAccessException {
		ModContainerImpl container = new ModContainerImpl(candidate);
		FabricLoaderMods.addMod(container);

		var modMap = (Map<String, ModContainerImpl>) FIELD_MOD_MAP.get(FabricLoaderImpl.INSTANCE);

		modMap.put(candidate.getId(), container);

		for (String provides : candidate.getProvides()) {
			modMap.put(provides, container);
		}

		FIELD_MOD_MAP.set(FabricLoaderImpl.INSTANCE, modMap);

		if (!candidate.hasPath() && !candidate.isBuiltin()) applyPaths(candidate, true);

		for (Path it : candidate.getPaths()) {
			FabricLauncherBase.getLauncher().addToClassPath(it);
		}
	}

	private void applyPaths(ModCandidateImpl candidate, boolean remap) {
		try {
			Path cacheDir = FabricLoaderImpl.INSTANCE.getGameDir().resolve(FabricLoaderImpl.CACHE_DIR_NAME);
			Path processedModsDir = cacheDir.resolve("processedMods");

			if (remap && FabricLoaderImpl.INSTANCE.isDevelopmentEnvironment()
					&& System.getProperty(SystemProperties.REMAP_CLASSPATH_FILE) != null) {
				RuntimeModRemapper.remap(Collections.singleton(candidate), cacheDir.resolve("tmp"), processedModsDir);
			}

			if (!candidate.hasPath() && !candidate.isBuiltin()) {
				candidate.setPaths(Collections.singletonList(candidate.copyToDir(processedModsDir, false)));
			}
		} catch (Exception e) {
			FabricGuiEntry.displayCriticalError(e, true);
		}
	}

	private void setupLanguageAdapters(Collection<ModCandidateImpl> candidates) throws IllegalAccessException {
		var adapterMap = (Map<String, LanguageAdapter>) FIELD_ADAPTER_MAP.get(FabricLoaderImpl.INSTANCE);
		for (ModCandidateImpl candidate : candidates) {

			var definitions = candidate.getMetadata().getLanguageAdapterDefinitions();
			if (definitions.isEmpty()) continue;

			LOGGER.info("Setting up language adapter for {}", candidate.getId());

			for (var entry : definitions.entrySet()) {

				if (!candidate.getId().equals(AutoModpack.ID) && adapterMap.containsKey(entry.getKey())) {
					FabricGuiEntry.displayCriticalError(
							new IllegalArgumentException("Duplicate language adapter ID: " + entry.getKey()), true);
					continue;
				}

				try {
					Class<?> adapterClass = Class
							.forName(entry.getValue(), true, FabricLauncherBase.getLauncher().getTargetClassLoader());
					LanguageAdapter adapter = (LanguageAdapter) adapterClass.getConstructor().newInstance();
					adapterMap.put(entry.getKey(), adapter);
				} catch (Exception e) {
					FabricGuiEntry.displayCriticalError(
							new RuntimeException("Error setting up language adapter for " + entry.getKey(), e), true);
				}
			}
		}
	}
}
