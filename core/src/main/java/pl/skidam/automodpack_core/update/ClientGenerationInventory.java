package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.NestedConflicts;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.PathFold;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * One observation of the committed client generation for the planner, the removal planner, and the object report: the
 * projection and game-directory path inventory, the object census, and the mod census. Acquisition fills the target-jar
 * half later in {@link ClientGenerationDiff#afterAcquisition}.
 */
public final class ClientGenerationInventory {
	private static final Logger LOGGER = LogManager.getLogger(ClientGenerationInventory.class);

	private ClientGenerationInventory() {}

	public static ClientGenerationDiff.Result plan(ClientStorage storage, SelectedModpackTarget target, ClientConfigJsons.ClientConfigFieldsV3 currentConfig) throws IOException {
		Objects.requireNonNull(target, "target");
		return observe(storage, target, currentConfig);
	}

	public static ClientGenerationDiff.Result removal(ClientStorage storage, ClientConfigJsons.ClientConfigFieldsV3 currentConfig) throws IOException {
		return observe(storage, null, currentConfig);
	}

	public static ClientGenerationDiff.Result objects(ClientStorage storage, SelectedModpackTarget target, ClientConfigJsons.ClientConfigFieldsV3 currentConfig) throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(target, "target");
		ClientConfigJsons.ClientConfigFieldsV3 config = currentConfig == null
				? new ClientConfigJsons.ClientConfigFieldsV3()
				: new ClientConfigJsons.ClientConfigFieldsV3(currentConfig);

		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		PendingUpdateView pending = PendingUpdateView.observe(storage);
		boolean repairPending = Files.exists(storage.repairJournalFile(), LinkOption.NOFOLLOW_LINKS);
		ModpackJsons.ModpackContentFields committed = null;
		if (active != null) {
			try {
				committed = committed(storage, active);
			} catch (IOException | RuntimeException unavailable) {
				LOGGER.info("The installed generation cannot be reconstructed; treating the pack as an update", unavailable);
			}
		}
		ModpackJsons.ModpackContentFields targetFields = target.flatTarget();
		ModpackJsons.ModpackContentFields installed = pending.installed(committed);
		ClientConfigJsons.ClientConfigFieldsV3 expectedConfig = TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
				.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
		ClientConfigJsons.ClientConfigFieldsV3 logicalConfig = pending.logicalConfig(config, expectedConfig);
		ClientConfigJsons.ClientConfigFieldsV3 plannedConfig = new ClientConfigJsons.ClientConfigFieldsV3(logicalConfig);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems = ClientGenerationDiff.publishedItems(targetFields);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems = ClientGenerationDiff.publishedItems(installed);
		Set<FileKey> drift = Set.of();
		ClientGenerationDiff.ObjectCensus objects = census(storage, targetItems, installedItems, ClientGenerationDiff.Baseline.EMPTY, drift, pending);
		return new ClientGenerationDiff.Result(ClientGenerationDiff.Verdict.CURRENT, targetFields, installed, active, expectedConfig, logicalConfig, plannedConfig, pending,
				new LinkedHashMap<>(), Map.of(), targetItems, installedItems, drift, objects, ClientGenerationDiff.ModCensus.EMPTY, null, null, null, null,
				ClientGenerationDiff.Baseline.EMPTY, repairPending, false);
	}

	private static ClientGenerationDiff.Result observe(ClientStorage storage, SelectedModpackTarget selectedTarget, ClientConfigJsons.ClientConfigFieldsV3 currentConfig) throws IOException {
		Objects.requireNonNull(storage, "storage");
		FileCache cache = storage.identity().files;
		ClientConfigJsons.ClientConfigFieldsV3 config = currentConfig == null
				? new ClientConfigJsons.ClientConfigFieldsV3()
				: new ClientConfigJsons.ClientConfigFieldsV3(currentConfig);

		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		PendingUpdateView pending = PendingUpdateView.observe(storage);
		boolean repairPending = Files.exists(storage.repairJournalFile(), LinkOption.NOFOLLOW_LINKS);
		ModpackJsons.ModpackContentFields committed = active == null ? null : committed(storage, active);
		ModpackJsons.ModpackContentFields target = selectedTarget == null ? null : selectedTarget.flatTarget();
		ModpackJsons.ModpackContentFields installed = pending.installed(committed);
		ClientConfigJsons.ClientConfigFieldsV3 expectedConfig = TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
				.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
		ClientConfigJsons.ClientConfigFieldsV3 logicalConfig = pending.logicalConfig(config, expectedConfig);
		ClientConfigJsons.ClientConfigFieldsV3 plannedConfig = new ClientConfigJsons.ClientConfigFieldsV3(logicalConfig);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems = target == null
				? Map.of()
				: ClientGenerationDiff.publishedItems(target);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems = ClientGenerationDiff.publishedItems(installed);

		Map<FileKey, FileState> files = new LinkedHashMap<>();
		for (var entry : ClientGenerationDiff.readProjection(storage, active, installed, pending).entrySet())
			files.put(new FileKey(Root.PROJECTION, entry.getKey()), entry.getValue());

		Map<String, FileState> advertised = ClientGenerationDiff.advertisedLiveFiles(targetItems, installedItems);
		ClientOverlaySnapshot overlay = null;
		ClientOverlaySnapshot installedOverlay = null;
		ClientOverlaySnapshot previousOverlay = null;
		String targetOverlayPack = target == null ? null : target.modpackId;
		if (targetOverlayPack != null && !targetOverlayPack.isBlank()) overlay = storage.overlaySnapshot(targetOverlayPack);
		String installedOverlayPack = installed == null ? targetOverlayPack : installed.modpackId;
		installedOverlay = overlay;
		if (installedOverlayPack != null && !installedOverlayPack.isBlank() && !installedOverlayPack.equals(targetOverlayPack))
			installedOverlay = storage.overlaySnapshot(installedOverlayPack);
		if (overlay != null) for (var entry : overlay.files().entrySet()) files.put(new FileKey(Root.OVERLAY, entry.getKey()), entry.getValue());

		List<Path> modChildren = List.of();
		if (Files.isDirectory(storage.modsDirectory(), LinkOption.NOFOLLOW_LINKS)) {
			try (Stream<Path> stream = Files.list(storage.modsDirectory())) {
				modChildren = stream.toList();
			}
			for (Path path : modChildren) ClientGenerationDiff.putFileState(storage, files, Root.GAME_DIR, storage.gameDirectory(), path, cache, advertised);
		}
		Set<String> listedMods = new HashSet<>();
		for (Path path : modChildren) listedMods.add(PathFold.key("mods/" + path.getFileName()));
		List<NestedConflicts.StandardRoot> standardRoots = List.of();
		List<UpdatePlan.ModInfo> standardMods = List.of();
		if (target != null) {
			standardRoots = standardRoots(storage, modChildren);
			standardMods = standardMods(standardRoots);
		}

		for (String gamePath : ClientGenerationDiff.gamePaths(targetItems, installedItems, installed, pending)) {
			if (isDirectModsChild(gamePath) && !listedMods.contains(PathFold.key(gamePath))) continue;
			ClientGenerationDiff.putFileState(storage, files, Root.GAME_DIR, storage.gameDirectory(), storage.gamePath(gamePath), cache, advertised);
		}
		putLedgerPaths(storage, files, installed, advertised);
		putLedgerPaths(storage, files, target, advertised);

		ClientGenerationDiff.Baseline baseline = ClientGenerationDiff.Baseline.EMPTY;
		UpdatePlanner.SelectionContext selection = null;
		Set<String> deselected = Set.of();
		if (target != null && installed != null) {
			if (!installed.modpackId.equals(target.modpackId)) previousOverlay = storage.overlaySnapshot(installed.modpackId);
			deselected = deselectedPaths(installed, selectedTarget);
			boolean switches = !installed.modpackId.equals(target.modpackId);
			if (switches || !deselected.isEmpty()) {
				Set<String> leavingKeys = deselected.stream().map(PathFold::key).collect(Collectors.toSet());
				baseline = readBaseline(storage, path -> switches || leavingKeys.contains(PathFold.key(path)));
			}
		}
		if (target == null && installed != null) baseline = readBaseline(storage, path -> true);

		Set<FileKey> drift = ClientGenerationDiff.drift(installedItems, files);
		ClientGenerationDiff.ObjectCensus objects = census(storage, targetItems, installedItems, baseline, drift, pending);
		ClientGenerationDiff.ModCensus mods = new ClientGenerationDiff.ModCensus(Set.of(), List.of(), standardRoots, standardMods, List.of());
		List<UpdatePlan.NestedCopy> previousCopies = target == null ? List.of() : previousCopies(storage, installed, pending);
		if (!baseline.priorGameDir().isEmpty()) {
			Set<String> available = new TreeSet<>();
			for (InstanceTree.TrackedFile file : baseline.priorGameDir().values())
				if (objects.present().contains(ClientGenerationDiff.normalize(file.sha1()))) available.add(ClientGenerationDiff.normalize(file.sha1()));
			baseline = new ClientGenerationDiff.Baseline(baseline.priorGameDir(), available);
		}
		if (target != null && installed != null) {
			Map<String, FileState> previousEditableOverlays = previousOverlay != null ? previousOverlay.files() : overlay == null ? Map.of() : overlay.files();
			selection = new UpdatePlanner.SelectionContext(installed.modpackId, installed, previousEditableOverlays, baseline.priorGameDir(), baseline.availableObjectHashes(),
					deselected);
		}

		return new ClientGenerationDiff.Result(ClientGenerationDiff.Verdict.CURRENT, target, installed, active, expectedConfig, logicalConfig, plannedConfig, pending, files,
				Map.of(), targetItems, installedItems, drift, objects, mods, overlay, installedOverlay, previousCopies, selection, baseline, repairPending, false);
	}

	private static ModpackJsons.ModpackContentFields committed(ClientStorage storage, ClientStorageJsons.ClientGenerationStateFields active) throws IOException {
		return new ClientGenerationStore(storage).readActiveTarget(active).map(SelectedModpackTarget::flatTarget).orElse(null);
	}

	private static void putLedgerPaths(ClientStorage storage, Map<FileKey, FileState> files, ModpackJsons.ModpackContentFields manifest,
			Map<String, FileState> advertised) throws IOException {
		if (manifest == null || manifest.ownershipLedger == null) return;
		FileCache cache = storage.identity().files;
		for (String logicalPath : OwnershipLedger.fromFields(manifest.ownershipLedger).entries().keySet()) {
			Optional<FileKey> cleanup = UpdatePlanner.managedCleanupKey(logicalPath);
			if (cleanup.isEmpty() || cleanup.get().root() != Root.GAME_DIR || files.containsKey(cleanup.get())) continue;
			ClientGenerationDiff.putFileState(storage, files, Root.GAME_DIR, storage.gameDirectory(), storage.gamePath(cleanup.get().relativePath()), cache, advertised);
		}
	}

	/** The player's own jars directly in the mods folder, with the ids pinning and conflicts are judged by. */
	public static List<NestedConflicts.StandardRoot> standardRoots(ClientStorage storage) throws IOException {
		if (!Files.isDirectory(storage.modsDirectory())) return List.of();
		try (Stream<Path> stream = Files.list(storage.modsDirectory())) {
			return standardRoots(storage, stream.toList());
		}
	}

	/** The same roots over a listing the caller already took, so one planning pass lists the mods folder once. */
	private static List<NestedConflicts.StandardRoot> standardRoots(ClientStorage storage, List<Path> children) {
		FileCache cache = storage.identity().files;
		ModFileCache modCache = storage.identity().mods;
		List<NestedConflicts.StandardRoot> roots = new ArrayList<>();
		for (Path path : children.stream().filter(Files::isRegularFile).sorted().toList()) {
			JarFacts mod = modCache.getModOrNull(path, cache);
			if (mod == null) continue;
			String relativePath = LogicalPath.normalize(storage.gameDirectory().relativize(path.toAbsolutePath().normalize()).toString());
			if (ModpackPathPolicy.isGeneratedBundlePath(relativePath) || ModpackPathPolicy.isSelfMod(mod.ids())) continue;
			roots.add(new NestedConflicts.StandardRoot(relativePath, mod));
		}
		return roots;
	}

	/** A direct child of {@code mods/}: the directory listing already observed every one that exists, so one it did not list is absent. */
	private static boolean isDirectModsChild(String logicalPath) {
		return logicalPath.startsWith("mods/") && logicalPath.indexOf('/', "mods/".length()) < 0;
	}

	private static ClientGenerationDiff.Baseline readBaseline(ClientStorage storage, Predicate<String> leaving) throws IOException {
		return new ClientGenerationDiff.Baseline(StateHistory.priorGameDir(storage, leaving), Set.of());
	}

	private static ClientGenerationDiff.ObjectCensus census(ClientStorage storage, Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems, ClientGenerationDiff.Baseline baseline, Set<FileKey> drift,
			PendingUpdateView pending) throws IOException {
		FileCache cache = storage.identity().files;
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashMap<>();
		Map<String, Long> sizes = new LinkedHashMap<>();
		Set<String> targetHashes = new TreeSet<>();
		Set<String> committedHashes = new TreeSet<>();
		for (var item : targetItems.values()) {
			if (item == null || item.sha1 == null) continue;
			String hash = ClientGenerationDiff.normalize(item.sha1);
			targetHashes.add(hash);
			items.putIfAbsent(hash, item);
			sizes.putIfAbsent(hash, item.size);
		}
		for (var item : installedItems.values()) {
			if (item == null || item.sha1 == null) continue;
			String hash = ClientGenerationDiff.normalize(item.sha1);
			committedHashes.add(hash);
			items.putIfAbsent(hash, item);
			sizes.putIfAbsent(hash, item.size);
		}
		Set<String> required = new TreeSet<>(targetHashes);
		for (FileKey key : drift) {
			var item = installedItems.get(key.relativePath());
			if (item != null && item.sha1 != null) required.add(ClientGenerationDiff.normalize(item.sha1));
		}
		Set<String> baselineHashes = new TreeSet<>();
		for (InstanceTree.TrackedFile file : baseline.priorGameDir().values()) {
			String hash = ClientGenerationDiff.normalize(file.sha1());
			baselineHashes.add(hash);
			required.add(hash);
			sizes.putIfAbsent(hash, file.size());
		}

		Set<String> present = new TreeSet<>();
		Set<String> corrupt = new TreeSet<>();
		Set<String> missing = new TreeSet<>();
		Map<String, List<Path>> sources = new LinkedHashMap<>();
		for (String hash : required) {
			var item = items.get(hash);
			Long knownSize = sizes.get(hash);
			long size = knownSize == null ? -1 : knownSize;
			Path object = storage.objectFile(hash);
			if (FileIntegrity.matchesNamed(object, size, hash, cache)) {
				present.add(hash);
				continue;
			}
			// A baseline object that is not in CAS is already reported by the empty availability set; it is never fetched.
			if (baselineHashes.contains(hash) && !targetHashes.contains(hash) && !committedHashes.contains(hash)) continue;
			if (Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) corrupt.add(hash);
			List<Path> verified = new ArrayList<>();
			for (Path candidate : candidatePaths(storage, item, pending))
				if (FileIntegrity.matchesObject(candidate, object, size, hash, cache)) verified.add(candidate);
			if (!verified.isEmpty()) sources.put(hash, List.copyOf(verified));
			else missing.add(hash);
		}
		List<ModpackJsons.ModpackContentFields.ModpackContentItem> fetchItems = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		for (var item : targetItems.values()) {
			if (item == null || item.sha1 == null) continue;
			String hash = ClientGenerationDiff.normalize(item.sha1);
			if (!missing.contains(hash) || !seen.add(hash)) continue;
			fetchItems.add(item);
		}
		return new ClientGenerationDiff.ObjectCensus(targetHashes, present, corrupt, missing, sources, items, fetchItems);
	}

	static List<Path> candidatePaths(ClientStorage storage, ModpackJsons.ModpackContentFields.ModpackContentItem item, PendingUpdateView pending) {
		if (item == null || item.file == null) return List.of();
		String relative = LogicalPath.normalize(item.file);
		List<Path> candidates = new ArrayList<>();
		candidates.add(storage.gamePath(relative));
		candidates.add(storage.activePath(relative));
		UpdateTransaction transaction = pending.pending();
		if (transaction != null && transaction.plan().files() != null) {
			for (UpdatePlan.FileEdit projected : transaction.plan().files()) {
				if (projected == null || projected.root() != Root.PROJECTION || projected.after() == null || !HashUtils.isSha1(projected.expectedHash())) continue;
				if (!relative.equals(LogicalPath.normalize(projected.relativePath()))) continue;
				candidates.add(storage.objectFile(projected.expectedHash()));
			}
		}
		return candidates;
	}

	private static List<UpdatePlan.NestedCopy> previousCopies(ClientStorage storage, ModpackJsons.ModpackContentFields installed, PendingUpdateView pending) throws IOException {
		UpdateTransaction transaction = pending.pending();
		if (transaction != null) {
			if (transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE) return List.of();
			return transaction.plan().generatedCopies();
		}
		if (installed == null) return List.of();
		UpdatePlan.NestedCopy bundle = storage.activeBundle();
		return bundle == null ? List.of() : List.of(bundle);
	}

	private static List<UpdatePlan.ModInfo> standardMods(List<NestedConflicts.StandardRoot> roots) throws IOException {
		List<UpdatePlan.ModInfo> mods = new ArrayList<>();
		for (NestedConflicts.StandardRoot root : roots)
			mods.add(new UpdatePlan.ModInfo(root.logicalPath(), root.mod().hash(), Files.size(root.mod().path()), root.mod().version(), root.mod().ids(), root.mod().deps()));
		return mods;
	}

	private static Set<String> deselectedPaths(ModpackJsons.ModpackContentFields installed, SelectedModpackTarget target) {
		if (installed.selectedGroups == null || !installed.modpackId.equals(target.manifest().modpackId())) return Set.of();
		Set<String> paths = new HashSet<>();
		target.manifest().groups().forEach((groupId, group) -> {
			if (installed.selectedGroups.contains(groupId) && !target.selection().selectedGroups().contains(groupId))
				group.files().keySet().forEach(path -> paths.add(LogicalPath.normalize(path)));
		});
		return paths;
	}
}
