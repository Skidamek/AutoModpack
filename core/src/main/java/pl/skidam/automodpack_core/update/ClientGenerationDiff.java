package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.NestedConflicts;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * One observation of the committed client generation against a target manifest: the projection and game-directory
 * path inventory, the object census, the mod census, drift, and the pending journal's staged state. {@link ClientGenerationReconcile#reconcile}
 * is the one editable-state mutation, and {@link ClientGenerationMods#afterAcquisition} fills the target-jar half once acquisition made its
 * bytes available. {@link ClientGenerationVerdict} gives the quick sync verdict, {@link ClientGenerationInventory} the
 * full planning observation.
 */
public final class ClientGenerationDiff {
	private static final Logger LOGGER = LogManager.getLogger(ClientGenerationDiff.class);
	// OS and file-browser litter that is never pack content unless the pack ships that exact path; removed best effort.
	private static final Set<String> JUNK_NAMES = Set
			.of(".ds_store", "thumbs.db", "ehthumbs.db", "ehthumbs_vista.db", "desktop.ini", ".directory");

	private ClientGenerationDiff() {}

	public enum Verdict {
		CURRENT, UPDATE
	}

	public record ObjectCensus(
			Set<String> targetHashes,
			Set<String> present,
			Set<String> corrupt,
			Set<String> missing,
			Map<String, List<Path>> sources,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items,
			List<ModpackJsons.ModpackContentFields.ModpackContentItem> fetchItems) {
		public static final ObjectCensus EMPTY = new ObjectCensus(
				Set.of(), Set.of(), Set.of(), Set.of(), Map.of(), Map.of(), List.of());

		public ObjectCensus {
			targetHashes = canonical(targetHashes);
			present = canonical(present);
			corrupt = canonical(corrupt);
			missing = canonical(missing);
			Map<String, List<Path>> normalizedSources = new LinkedHashMap<>();
			if (sources != null) {
				for (var entry : sources.entrySet()) {
					normalizedSources.put(normalize(entry.getKey()), List.copyOf(entry.getValue()));
				}
			}
			sources = Collections.unmodifiableMap(normalizedSources);
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> normalizedItems = new LinkedHashMap<>();
			if (items != null) {
				for (var entry : items.entrySet()) normalizedItems.put(normalize(entry.getKey()), entry.getValue());
			}
			items = Collections.unmodifiableMap(normalizedItems);
			fetchItems = List.copyOf(fetchItems == null ? List.of() : fetchItems);
		}

		private static Set<String> canonical(Collection<String> values) {
			if (values == null) return Set.of();
			TreeSet<String> normalized = new TreeSet<>();
			for (String value : values) {
				if (value != null) normalized.add(normalize(value));
			}
			return Collections.unmodifiableSet(normalized);
		}

		/** The hashes not yet proven present, one named-tripwire check each after acquisition. */
		public Set<String> unresolved() {
			Set<String> hashes = new TreeSet<>(missing);
			hashes.addAll(corrupt);
			hashes.addAll(sources.keySet());
			hashes.removeAll(present);
			return hashes;
		}

		public ObjectCensus verified(Set<String> hashes) {
			Set<String> verified = canonical(hashes);
			Set<String> present = new TreeSet<>(this.present);
			present.addAll(verified);
			Set<String> missing = new TreeSet<>(this.missing);
			missing.removeAll(verified);
			Set<String> corrupt = new TreeSet<>(this.corrupt);
			corrupt.removeAll(verified);
			Map<String, List<Path>> remainingSources = new LinkedHashMap<>(this.sources);
			remainingSources.keySet().removeAll(verified);
			return new ObjectCensus(targetHashes, present, corrupt, missing, remainingSources, items, fetchItems);
		}
	}

	public record ModCensus(
			Set<String> forceCopyServices,
			List<UpdatePlan.ModInfo> targetMods,
			List<NestedConflicts.StandardRoot> standardRoots,
			List<UpdatePlan.ModInfo> standardMods,
			List<UpdatePlanner.NestedCandidate> nestedCandidates) {
		public static final ModCensus EMPTY = new ModCensus(Set.of(), List.of(), List.of(), List.of(), List.of());

		public ModCensus {
			forceCopyServices = Collections
					.unmodifiableSet(new TreeSet<>(forceCopyServices == null ? Set.of() : forceCopyServices));
			targetMods = List.copyOf(targetMods == null ? List.of() : targetMods);
			standardRoots = List.copyOf(standardRoots == null ? List.of() : standardRoots);
			standardMods = List.copyOf(standardMods == null ? List.of() : standardMods);
			nestedCandidates = List.copyOf(nestedCandidates == null ? List.of() : nestedCandidates);
		}
	}

	public record Baseline(Map<String, InstanceTree.TrackedFile> priorGameDir, Set<String> availableObjectHashes) {
		public static final Baseline EMPTY = new Baseline(Map.of(), Set.of());

		public Baseline {
			priorGameDir = Map.copyOf(priorGameDir == null ? Map.of() : priorGameDir);
			Set<String> hashes = new TreeSet<>();
			if (availableObjectHashes != null) {
				for (String hash : availableObjectHashes) {
					if (hash != null) hashes.add(normalize(hash));
				}
			}
			availableObjectHashes = Collections.unmodifiableSet(hashes);
		}
	}

	public record Result(
			Verdict verdict,
			ModpackJsons.ModpackContentFields target,
			ModpackJsons.ModpackContentFields installed,
			ActivePointerView active,
			PlanInputs planInputs,
			PendingUpdateView pending,
			Map<FileKey, FileState> files,
			Map<FileKey, FileKey> sameFiles,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems,
			Set<FileKey> drift,
			ObjectCensus objects,
			ModCensus mods,
			ClientOverlaySnapshot overlay,
			ClientOverlaySnapshot installedOverlay,
			List<UpdatePlan.NestedCopy> previousCopies,
			UpdatePlanner.SelectionContext selection,
			Baseline baseline,
			boolean projectionChanged) {

		public Result {
			files = Collections.unmodifiableMap(new LinkedHashMap<>(files == null ? Map.of() : files));
			sameFiles = Map.copyOf(sameFiles == null ? Map.of() : sameFiles);
			targetItems = targetItems == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(targetItems));
			installedItems = installedItems == null ? Map.of()
					: Collections.unmodifiableMap(new TreeMap<>(installedItems));
			Set<FileKey> ordered = new TreeSet<>(FileKey.ORDER);
			if (drift != null) ordered.addAll(drift);
			drift = Collections.unmodifiableSet(ordered);
			objects = objects == null ? ObjectCensus.EMPTY : objects;
			mods = mods == null ? ModCensus.EMPTY : mods;
			previousCopies = List.copyOf(previousCopies == null ? List.of() : previousCopies);
			baseline = baseline == null ? Baseline.EMPTY : baseline;
			planInputs = planInputs == null ? new PlanInputs() : planInputs;
		}

		/** An observation with only its identity set; every other part starts empty. */
		static Builder builder(
				Verdict verdict,
				ModpackJsons.ModpackContentFields target,
				ModpackJsons.ModpackContentFields installed,
				ActivePointerView active,
				PendingUpdateView pending) {
			Builder builder = new Builder();
			builder.verdict = verdict;
			builder.target = target;
			builder.installed = installed;
			builder.active = active;
			builder.pending = pending;
			return builder;
		}

		/** This observation with every part kept, for a later step that replaces a few by name. */
		Builder toBuilder() {
			Builder builder = builder(verdict, target, installed, active, pending);
			builder.planInputs = planInputs;
			builder.files = files;
			builder.sameFiles = sameFiles;
			builder.targetItems = targetItems;
			builder.installedItems = installedItems;
			builder.drift = drift;
			builder.objects = objects;
			builder.mods = mods;
			builder.overlay = overlay;
			builder.installedOverlay = installedOverlay;
			builder.previousCopies = previousCopies;
			builder.selection = selection;
			builder.baseline = baseline;
			builder.projectionChanged = projectionChanged;
			return builder;
		}

		static final class Builder {
			private Verdict verdict;
			private ModpackJsons.ModpackContentFields target;
			private ModpackJsons.ModpackContentFields installed;
			private ActivePointerView active;
			private PendingUpdateView pending;
			private PlanInputs planInputs;
			private Map<FileKey, FileState> files;
			private Map<FileKey, FileKey> sameFiles;
			private Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems;
			private Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems;
			private Set<FileKey> drift;
			private ObjectCensus objects;
			private ModCensus mods;
			private ClientOverlaySnapshot overlay;
			private ClientOverlaySnapshot installedOverlay;
			private List<UpdatePlan.NestedCopy> previousCopies;
			private UpdatePlanner.SelectionContext selection;
			private Baseline baseline;
			private boolean projectionChanged;

			private Builder() {}

			Builder planInputs(PlanInputs planInputs) {
				this.planInputs = planInputs;
				return this;
			}

			Builder items(
					Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> target,
					Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installed) {
				this.targetItems = target;
				this.installedItems = installed;
				return this;
			}

			Builder files(Map<FileKey, FileState> files) {
				this.files = files;
				return this;
			}

			Builder sameFiles(Map<FileKey, FileKey> sameFiles) {
				this.sameFiles = sameFiles;
				return this;
			}

			Builder drift(Set<FileKey> drift) {
				this.drift = drift;
				return this;
			}

			Builder objects(ObjectCensus objects) {
				this.objects = objects;
				return this;
			}

			Builder mods(ModCensus mods) {
				this.mods = mods;
				return this;
			}

			/** The rows answering the target pack and the rows answering the installed pack. */
			Builder overlays(ClientOverlaySnapshot target, ClientOverlaySnapshot installed) {
				this.overlay = target;
				this.installedOverlay = installed;
				return this;
			}

			Builder previousCopies(List<UpdatePlan.NestedCopy> copies) {
				this.previousCopies = copies;
				return this;
			}

			Builder selection(UpdatePlanner.SelectionContext selection) {
				this.selection = selection;
				return this;
			}

			Builder baseline(Baseline baseline) {
				this.baseline = baseline;
				return this;
			}

			Builder projectionChanged(boolean changed) {
				this.projectionChanged = changed;
				return this;
			}

			Result build() {
				return new Result(
						verdict, target, installed, active, planInputs, pending, files, sameFiles, targetItems,
						installedItems, drift, objects, mods, overlay, installedOverlay, previousCopies, selection,
						baseline, projectionChanged);
			}
		}

		/** Assembles the pure planner input from this one observation; the caller adds switch consequences and file-slot checks. */
		public UpdatePlanner.Input plannerInput(ExistingMods existingMods) {
			return plannerInput(existingMods, Map.of());
		}

		public UpdatePlanner.Input plannerInput(
				ExistingMods existingMods,
				Map<String, ClientMergeResolver.ResolvedEdit> mergeEdits) {
			return UpdatePlanner.Input.builder(installed, target, files)
					.forceCopyServicePaths(mods.forceCopyServices())
					.targetMods(mods.targetMods())
					.standardMods(mods.standardMods())
					.previousNestedCopies(previousCopies)
					.nestedCandidates(mods.nestedCandidates())
					.selection(selection)
					.planInputs(planInputs)
					.existingMods(existingMods)
					.owed(pending.owed())
					.sameFiles(sameFiles)
					.targetItems(targetItems)
					.installedItems(installedItems)
					.targetOverlay(overlay)
					.mergeEdits(mergeEdits)
					.build();
		}

		/** Assembles the removal planner input; the baseline was observed before reconcile, as removal requires. */
		public UpdatePlanner.RemovalInput removalInput() {
			return removalInput(Map.of());
		}

		public UpdatePlanner.RemovalInput removalInput(Map<String, ClientMergeResolver.ResolvedEdit> mergeEdits) {
			return UpdatePlanner.RemovalInput.builder(installed, files)
					.baseline(baseline.priorGameDir(), baseline.availableObjectHashes())
					.owed(pending.owed())
					.sameFiles(sameFiles)
					.installedOverlay(installedOverlay)
					.pins(mods.standardMods(), planInputs.pinnedModIds)
					.mergeEdits(mergeEdits)
					.build();
		}
	}

	/** A projection path that is OS or file-browser litter rather than pack content. */
	private static boolean isJunk(String relativePath) {
		return isJunkFileName(relativePath.substring(relativePath.lastIndexOf('/') + 1));
	}

	static boolean isJunkFileName(String name) {
		if (name == null) return false;
		String lower = name.toLowerCase(Locale.ROOT);
		return JUNK_NAMES.contains(lower) || lower.startsWith("._") || lower.startsWith(".nfs");
	}

	static Map<String, FileState> readProjection(
			ClientStorage storage,
			ModpackJsons.ModpackContentFields installed,
			PendingUpdateView pending) throws IOException {
		FileCache cache = storage.identity().files;
		Map<String, FileState> staged = pending.stagedProjectionFiles();
		if (!staged.isEmpty()) return staged;
		Map<String, FileState> files = new LinkedHashMap<>();
		Path activeDirectory = storage.activeDirectory();
		if (!Files.isDirectory(activeDirectory, LinkOption.NOFOLLOW_LINKS)
				|| FileTrees.isRedirectingLink(activeDirectory)) {
			return files;
		}
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> published = publishedItems(installed);
		FileCache.walkRegularFiles(activeDirectory, (path, snapshot) -> {
			String relative = LogicalPath.normalize(activeDirectory.relativize(path).toString());
			var item = published.get(relative);
			// Finder, Explorer and NFS litter is no drift: a staged swap drops it, and it never makes an update.
			if (item == null && isJunk(relative)) return;
			long size = snapshot.size();
			if (item != null && item.sha1 != null && item.size == size && FileIntegrity
					.matchesObject(path, snapshot, storage.objectFile(item.sha1), item.size, item.sha1, cache)) {
				files.put(relative, new FileState(HashUtils.normalizeSha1(item.sha1), size, true));
			} else {
				files.put(relative, new FileState(cache.getOrComputeHash(path, snapshot), size, true));
			}
		});
		return files;
	}

	static boolean tokenMatches(ModpackJsons.ModpackContentFields installed, ModpackJsons.ModpackContentFields target) {
		return installed != null && target != null && installed.modpackId.equals(target.modpackId)
				&& installed.contentToken.equals(target.contentToken);
	}

	static Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> publishedItems(
			ModpackJsons.ModpackContentFields manifest) {
		if (manifest == null || manifest.list == null) return Map.of();
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new TreeMap<>();
		for (var item : manifest.list) {
			if (item == null || item.file == null || item.sha1 == null) continue;
			items.put(LogicalPath.normalize(item.file), item);
		}
		return Collections.unmodifiableMap(items);
	}

	static Map<String, FileState> advertisedLiveFiles(
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems) {
		Map<String, FileState> advertised = new HashMap<>();
		installedItems.values().forEach(item -> putAdvertisedLive(advertised, item));
		targetItems.values().forEach(item -> putAdvertisedLive(advertised, item));
		return advertised;
	}

	private static void putAdvertisedLive(
			Map<String, FileState> advertised,
			ModpackJsons.ModpackContentFields.ModpackContentItem item) {
		if (item == null || item.file == null || item.sha1 == null) return;
		advertised.put(LogicalPath.normalize(item.file), new FileState(item.sha1, item.size, true));
	}

	static Set<String> gamePaths(
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems,
			ModpackJsons.ModpackContentFields installed,
			PendingUpdateView pending) throws IOException {
		Set<String> paths = new HashSet<>(targetItems.keySet());
		paths.addAll(installedItems.keySet());
		if (installed != null && installed.ownershipLedger != null && installed.ownershipLedger.entries != null) {
			for (var entry : installed.ownershipLedger.entries) {
				if (entry != null) paths.add(LogicalPath.normalize(entry.logicalPath));
			}
		}
		paths.addAll(pending.gamePaths());
		return paths;
	}

	static void putFileState(
			ClientStorage storage,
			Map<FileKey, FileState> files,
			Root root,
			Path normalizedRoot,
			Path path,
			FileCache cache,
			Map<String, FileState> advertised) throws IOException {
		String relative = LogicalPath.normalize(
				normalizedRoot.toAbsolutePath().normalize().relativize(path.toAbsolutePath().normalize()).toString());
		FileKey key = new FileKey(root, relative);
		if (files.containsKey(key)) return;
		FileCache.StatSnapshot snapshot;
		try {
			snapshot = FileCache.statSnapshot(path);
		} catch (IOException missing) {
			return;
		}
		if (!snapshot.isTrackedRegularFile()) return;
		long size = snapshot.size();
		FileState expected = advertised.get(relative);
		String hash = expected != null && expected.regularFile()
				? FileIntegrity.observedHash(path, expected.size(), expected.sha1(), cache, snapshot)
				: cache.getOrComputeHash(path, snapshot);
		files.put(key, new FileState(hash, size, true));
	}

	static Set<FileKey> drift(
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems,
			Map<FileKey, FileState> files) {
		Set<FileKey> drift = new TreeSet<>(FileKey.ORDER);
		for (var entry : installedItems.entrySet()) {
			FileState observed = files.get(new FileKey(Root.PROJECTION, entry.getKey()));
			boolean matches = observed != null && observed.regularFile()
					&& (entry.getValue().editable || observed.size() == entry.getValue().size
							&& entry.getValue().sha1.equalsIgnoreCase(observed.sha1()));
			if (!matches) drift.add(new FileKey(Root.PROJECTION, entry.getKey()));
		}
		return drift;
	}

	/** The one observation entry point: the quick sync verdict, the full planning inventory, the removal inventory, or the object report. */
	enum Mode {
		VERDICT, PLAN, REMOVAL, OBJECTS
	}

	static Result observe(
			ClientStorage storage,
			SelectedModpackTarget selectedTarget,
			ClientConfigJsons.ClientConfigFieldsV3 currentConfig,
			Mode mode) throws IOException {
		Objects.requireNonNull(storage, "storage");
		FileCache cache = storage.identity().files;
		PlanInputs planInputs = PlanInputs.of(currentConfig);
		ActiveState activeState = storage.activeState();
		ActivePointerView active = activeState == null ? null : activeState.pointer();
		PendingUpdateView pending = PendingUpdateView.observe(storage);
		ModpackJsons.ModpackContentFields committed = committed(
				storage, activeState, mode == Mode.OBJECTS || mode == Mode.VERDICT);
		ModpackJsons.ModpackContentFields target = selectedTarget == null ? null : selectedTarget.flatTarget();
		ModpackJsons.ModpackContentFields installed = pending.installed(committed);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems = target == null ? Map.of()
				: publishedItems(target);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems = publishedItems(installed);
		Map<FileKey, FileState> files = new LinkedHashMap<>();
		if (mode == Mode.OBJECTS) {
			return Result.builder(Verdict.CURRENT, target, installed, active, pending)
					.planInputs(planInputs)
					.items(targetItems, installedItems)
					.objects(census(storage, targetItems, installedItems, Baseline.EMPTY, Set.of(), pending))
					.build();
		}
		if (mode == Mode.VERDICT) {
			return verdict(
					storage, cache, target, installed, active, planInputs, pending, targetItems, installedItems, files);
		}

		for (var entry : readProjection(storage, installed, pending).entrySet()) {
			files.put(new FileKey(Root.PROJECTION, entry.getKey()), entry.getValue());
		}
		Map<String, FileState> advertised = advertisedLiveFiles(targetItems, installedItems);
		ClientOverlaySnapshot overlay = null;
		ClientOverlaySnapshot installedOverlay;
		String targetOverlayPack = target == null ? null : target.modpackId;
		if (targetOverlayPack != null && !targetOverlayPack.isBlank()) {
			overlay = storage.overlaySnapshot(targetOverlayPack);
		}
		String installedOverlayPack = installed == null ? targetOverlayPack : installed.modpackId;
		installedOverlay = overlay;
		if (installedOverlayPack != null && !installedOverlayPack.isBlank()
				&& !installedOverlayPack.equals(targetOverlayPack)) {
			installedOverlay = storage.overlaySnapshot(installedOverlayPack);
		}

		List<Path> modChildren = List.of();
		// A relocated mods/ directory is a supported setup, so the root itself may resolve through a symbolic link or
		// junction; every entry inside it is still checked on its own.
		if (Files.isDirectory(storage.modsDirectory())) {
			try (Stream<Path> stream = Files.list(storage.modsDirectory())) {
				modChildren = stream.toList();
			}
			for (Path path : modChildren) {
				putFileState(storage, files, Root.GAME_DIR, storage.gameDirectory(), path, cache, advertised);
			}
		}
		Set<String> listedMods = new HashSet<>();
		for (Path path : modChildren) listedMods.add(PathFold.key("mods/" + path.getFileName()));
		List<NestedConflicts.StandardRoot> standardRoots = List.of();
		List<UpdatePlan.ModInfo> standardMods = List.of();
		// A removal reads them too: a pinned jar and what it depends on stay when the pack leaves.
		if (target != null || installed != null) {
			standardRoots = standardRoots(storage, modChildren);
			standardMods = standardMods(standardRoots);
		}
		for (String gamePath : gamePaths(targetItems, installedItems, installed, pending)) {
			if (isDirectModsChild(gamePath) && !listedMods.contains(PathFold.key(gamePath))) continue;
			putFileState(
					storage, files, Root.GAME_DIR, storage.gameDirectory(), storage.gamePath(gamePath), cache,
					advertised);
		}
		putLedgerPaths(storage, files, installed, advertised);
		putLedgerPaths(storage, files, target, advertised);
		// A file can hold settings of a pack that is neither active nor the target, such as one the timeline brought back
		for (var merged : storage.mergeReceipts().values()) {
			for (String path : MergeReceipt.mergedPaths(merged)) {
				putFileState(
						storage, files, Root.GAME_DIR, storage.gameDirectory(), storage.gamePath(path), cache,
						advertised);
			}
		}

		Baseline baseline = Baseline.EMPTY;
		UpdatePlanner.SelectionContext selection = null;
		Set<String> deselected = Set.of();
		if (target != null && installed != null) {
			deselected = deselectedPaths(installed, selectedTarget);
			boolean switches = !installed.modpackId.equals(target.modpackId);
			if (switches || !deselected.isEmpty()) {
				Set<String> leavingKeys = deselected.stream().map(PathFold::key).collect(Collectors.toSet());
				baseline = readBaseline(storage, path -> switches || leavingKeys.contains(PathFold.key(path)));
			}
		}
		if (target == null && installed != null) baseline = readBaseline(storage, path -> true);

		Set<FileKey> drift = drift(installedItems, files);
		ObjectCensus objects = census(storage, targetItems, installedItems, baseline, drift, pending);
		ModCensus mods = new ModCensus(Set.of(), List.of(), standardRoots, standardMods, List.of());
		List<UpdatePlan.NestedCopy> previousCopies = target == null ? List.of()
				: previousCopies(storage, installed, pending);
		if (!baseline.priorGameDir().isEmpty()) {
			Set<String> available = new TreeSet<>();
			for (InstanceTree.TrackedFile file : baseline.priorGameDir().values()) {
				if (objects.present().contains(normalize(file.sha1()))) available.add(normalize(file.sha1()));
			}
			baseline = new Baseline(baseline.priorGameDir(), available);
		}
		if (target != null && installed != null) {
			selection = new UpdatePlanner.SelectionContext(
					installed.modpackId, installed, installedOverlay, baseline.priorGameDir(),
					baseline.availableObjectHashes(), deselected);
		}
		return Result.builder(Verdict.CURRENT, target, installed, active, pending)
				.planInputs(planInputs)
				.items(targetItems, installedItems)
				.files(files)
				.drift(drift)
				.objects(objects)
				.mods(mods)
				.overlays(overlay, installedOverlay)
				.previousCopies(previousCopies)
				.selection(selection)
				.baseline(baseline)
				.build();
	}

	private static Result verdict(
			ClientStorage storage,
			FileCache cache,
			ModpackJsons.ModpackContentFields target,
			ModpackJsons.ModpackContentFields installed,
			ActivePointerView active,
			PlanInputs planInputs,
			PendingUpdateView pending,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems,
			Map<FileKey, FileState> files) throws IOException {
		boolean projectionPresent = Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS);
		boolean projectionUsable = projectionPresent && active != null
				&& (target.contentToken.isBlank() || target.contentToken.equals(active.contentToken()));
		Map<String, FileState> projection = projectionUsable ? readProjection(storage, installed, pending) : Map.of();
		for (var entry : projection.entrySet()) {
			files.put(new FileKey(Root.PROJECTION, entry.getKey()), entry.getValue());
		}
		Map<String, FileState> advertised = advertisedLiveFiles(targetItems, installedItems);
		for (String gamePath : gamePaths(Map.of(), installedItems, installed, pending)) {
			putFileState(
					storage, files, Root.GAME_DIR, storage.gameDirectory(), storage.gamePath(gamePath), cache,
					advertised);
		}
		Verdict verdict = projectionPresent ? evaluate(active, target, files, projection) : Verdict.UPDATE;
		if (verdict == Verdict.CURRENT && ClientMergeResolver.resolve(storage, target).hasFileChanges()) {
			verdict = Verdict.UPDATE;
		}
		boolean projectionChanged = verdict == Verdict.UPDATE && tokenMatches(installed, target);
		return Result.builder(verdict, target, installed, active, pending)
				.planInputs(planInputs)
				.items(targetItems, installedItems)
				.files(files)
				.drift(drift(installedItems, files))
				.projectionChanged(projectionChanged)
				.build();
	}

	private static ModpackJsons.ModpackContentFields committed(
			ClientStorage storage,
			ActiveState active,
			boolean tolerant) throws IOException {
		if (active == null) return null;
		try {
			return new ClientGenerationStore(storage).readActiveTargetState(active)
					.map(SelectedModpackTarget::flatTarget)
					.orElse(null);
		} catch (IOException unavailable) {
			if (!tolerant) throw unavailable;
			LOGGER.info(
					"The installed generation cannot be reconstructed; treating the pack as an update", unavailable);
			return null;
		} catch (RuntimeException unavailable) {
			if (!tolerant) throw unavailable;
			LOGGER.info(
					"The installed generation cannot be reconstructed; treating the pack as an update", unavailable);
			return null;
		}
	}

	private static void putLedgerPaths(
			ClientStorage storage,
			Map<FileKey, FileState> files,
			ModpackJsons.ModpackContentFields manifest,
			Map<String, FileState> advertised) throws IOException {
		if (manifest == null || manifest.ownershipLedger == null) return;
		FileCache cache = storage.identity().files;
		for (String logicalPath : OwnershipLedger.fromFields(manifest.ownershipLedger).entries().keySet()) {
			Optional<FileKey> cleanup = UpdatePlanner.managedCleanupKey(logicalPath);
			if (cleanup.isEmpty() || cleanup.get().root() != Root.GAME_DIR || files.containsKey(cleanup.get())) {
				continue;
			}
			putFileState(
					storage, files, Root.GAME_DIR, storage.gameDirectory(),
					storage.gamePath(cleanup.get().relativePath()), cache, advertised);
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
	private static List<NestedConflicts.StandardRoot> standardRoots(ClientStorage storage, List<Path> children)
			throws IOException {
		FileCache cache = storage.identity().files;
		ModFileCache modCache = storage.identity().mods;
		List<NestedConflicts.StandardRoot> roots = new ArrayList<>();
		for (Path path : children.stream().filter(Files::isRegularFile).sorted().toList()) {
			JarFacts mod = modCache.getModOrNull(path, cache);
			if (mod == null) continue;
			String relativePath = LogicalPath
					.normalize(storage.gameDirectory().relativize(path.toAbsolutePath().normalize()).toString());
			if (ModpackPathPolicy.isGeneratedBundlePath(relativePath) || ModpackPathPolicy.isSelfMod(mod.ids())) {
				continue;
			}
			roots.add(new NestedConflicts.StandardRoot(relativePath, mod));
		}
		return roots;
	}

	/** A direct child of {@code mods/}: the directory listing already observed every one that exists, so one it did not list is absent. */
	private static boolean isDirectModsChild(String logicalPath) {
		return logicalPath.startsWith("mods/") && logicalPath.indexOf('/', "mods/".length()) < 0;
	}

	private static Baseline readBaseline(ClientStorage storage, Predicate<String> leaving) throws IOException {
		return new Baseline(StateHistory.priorGameDir(storage, leaving), Set.of());
	}

	private static ObjectCensus census(
			ClientStorage storage,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems,
			Baseline baseline,
			Set<FileKey> drift,
			PendingUpdateView pending) throws IOException {
		FileCache cache = storage.identity().files;
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashMap<>();
		Map<String, Long> sizes = new LinkedHashMap<>();
		Set<String> targetHashes = new TreeSet<>();
		Set<String> committedHashes = new TreeSet<>();
		for (var item : targetItems.values()) {
			if (item == null || item.sha1 == null) continue;
			String hash = normalize(item.sha1);
			targetHashes.add(hash);
			items.putIfAbsent(hash, item);
			sizes.putIfAbsent(hash, item.size);
			if (item.merge) {
				for (var source : item.effectiveMergeSources()) {
					if (source.sha1 == null) continue;
					String sourceHash = normalize(source.sha1);
					targetHashes.add(sourceHash);
					items.putIfAbsent(
							sourceHash, new ModpackJsons.ModpackContentFields.ModpackContentItem(
									item.file, source.size, source.editable, true, source.sha1, source.murmur, null));
					sizes.putIfAbsent(sourceHash, source.size);
				}
			}
		}
		for (var item : installedItems.values()) {
			if (item == null || item.sha1 == null) continue;
			String hash = normalize(item.sha1);
			committedHashes.add(hash);
			items.putIfAbsent(hash, item);
			sizes.putIfAbsent(hash, item.size);
		}
		Set<String> required = new TreeSet<>(targetHashes);
		for (FileKey key : drift) {
			var item = installedItems.get(key.relativePath());
			if (item != null && item.sha1 != null) required.add(normalize(item.sha1));
		}
		Set<String> baselineHashes = new TreeSet<>();
		for (InstanceTree.TrackedFile file : baseline.priorGameDir().values()) {
			String hash = normalize(file.sha1());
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
			if (baselineHashes.contains(hash) && !targetHashes.contains(hash) && !committedHashes.contains(hash)) {
				continue;
			}
			if (Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) corrupt.add(hash);
			List<Path> verified = new ArrayList<>();
			for (Path candidate : candidatePaths(storage, item, pending)) {
				if (FileIntegrity.matchesObject(candidate, object, size, hash, cache)) verified.add(candidate);
			}
			if (!verified.isEmpty()) sources.put(hash, List.copyOf(verified));
			else missing.add(hash);
		}
		List<ModpackJsons.ModpackContentFields.ModpackContentItem> fetchItems = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		for (var item : targetItems.values()) {
			if (item == null || item.sha1 == null) continue;
			if (item.merge) {
				for (var source : item.effectiveMergeSources()) {
					if (source.sha1 == null) continue;
					String sourceHash = normalize(source.sha1);
					if (!missing.contains(sourceHash) || !seen.add(sourceHash)) continue;
					fetchItems.add(
							new ModpackJsons.ModpackContentFields.ModpackContentItem(
									item.file, source.size, source.editable, true, source.sha1, source.murmur, null));
				}
				continue;
			}
			String hash = normalize(item.sha1);
			if (!missing.contains(hash) || !seen.add(hash)) continue;
			fetchItems.add(item);
		}
		return new ObjectCensus(targetHashes, present, corrupt, missing, sources, items, fetchItems);
	}

	public static List<Path> candidatePaths(
			ClientStorage storage,
			ModpackJsons.ModpackContentFields.ModpackContentItem item,
			PendingUpdateView pending) {
		if (item == null || item.file == null) return List.of();
		String relative = LogicalPath.normalize(item.file);
		List<Path> candidates = new ArrayList<>();
		candidates.add(storage.gamePath(relative));
		candidates.add(storage.activePath(relative));
		UpdateTransaction transaction = pending.pending();
		if (transaction != null && transaction.plan().files() != null) {
			for (UpdatePlan.FileEdit projected : transaction.plan().files()) {
				if (projected == null || projected.root() != Root.PROJECTION || projected.after() == null
						|| !HashUtils.isSha1(projected.expectedHash())) {
					continue;
				}
				if (!relative.equals(LogicalPath.normalize(projected.relativePath()))) continue;
				candidates.add(storage.objectFile(projected.expectedHash()));
			}
		}
		return candidates;
	}

	private static List<UpdatePlan.NestedCopy> previousCopies(
			ClientStorage storage,
			ModpackJsons.ModpackContentFields installed,
			PendingUpdateView pending) throws IOException {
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
		for (NestedConflicts.StandardRoot root : roots) {
			mods.add(
					new UpdatePlan.ModInfo(
							root.logicalPath(), root.mod().hash(), Files.size(root.mod().path()), root.mod().version(),
							root.mod().ids(), root.mod().deps()));
		}
		return mods;
	}

	private static Set<String> deselectedPaths(
			ModpackJsons.ModpackContentFields installed,
			SelectedModpackTarget target) {
		if (installed.selectedGroups == null || !installed.modpackId.equals(target.manifest().modpackId())) {
			return Set.of();
		}
		Set<String> paths = new HashSet<>();
		target.manifest().groups().forEach((groupId, group) -> {
			if (installed.selectedGroups.contains(groupId) && !target.selection().selectedGroups().contains(groupId)) {
				group.files().keySet().forEach(path -> paths.add(LogicalPath.normalize(path)));
			}
		});
		return paths;
	}

	/** Pure: the pointer the target token names holds, every advertised projection name is present and matching, and none is extra. */
	static Verdict evaluate(
			ActivePointerView active,
			ModpackJsons.ModpackContentFields target,
			Map<FileKey, FileState> files,
			Map<String, FileState> projection) {
		return evaluateToken(active == null ? null : active.contentToken(), target, files, projection);
	}

	/** Compatibility overload for the mutable schema-1 pointer DTO. */
	static Verdict evaluate(
			ClientStorageJsons.ClientGenerationStateFields active,
			ModpackJsons.ModpackContentFields target,
			Map<FileKey, FileState> files,
			Map<String, FileState> projection) {
		return evaluateToken(active == null ? null : active.contentToken, target, files, projection);
	}

	private static Verdict evaluateToken(
			String activeContentToken,
			ModpackJsons.ModpackContentFields target,
			Map<FileKey, FileState> files,
			Map<String, FileState> projection) {
		if (activeContentToken == null) return Verdict.UPDATE;
		if (target == null || target.list == null) return Verdict.UPDATE;
		if (!target.contentToken.isBlank() && !target.contentToken.equals(activeContentToken)) return Verdict.UPDATE;
		for (var item : target.list) {
			if (item == null || item.file == null || item.sha1 == null) return Verdict.UPDATE;
			FileState observed = files.get(new FileKey(Root.PROJECTION, LogicalPath.normalize(item.file)));
			if (observed == null || !observed.regularFile()) return Verdict.UPDATE;
			if (item.editable) continue;
			if (observed.size() != item.size || !item.sha1.equalsIgnoreCase(observed.sha1())) return Verdict.UPDATE;
		}
		Set<String> targetPaths = target.list.stream()
				.map(item -> LogicalPath.normalize(item.file))
				.collect(Collectors.toSet());
		for (String relative : projection.keySet()) {
			if (!targetPaths.contains(relative)) return Verdict.UPDATE;
		}
		return Verdict.CURRENT;
	}

	static String normalize(String hash) {
		return hash == null ? "" : hash.toLowerCase(Locale.ROOT);
	}
}
