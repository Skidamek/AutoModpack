package pl.skidam.automodpack_core.update;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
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
import java.util.function.Function;
import java.util.stream.Collectors;

import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.loader.NestedConflicts;
import pl.skidam.automodpack_core.loader.PinnedMods;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Conflict;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.ModInfo;
import pl.skidam.automodpack_core.update.UpdatePlan.NestedCopy;
import pl.skidam.automodpack_core.update.UpdatePlan.PreservationProof;
import pl.skidam.automodpack_core.update.UpdatePlan.RestartReason;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.SemanticVersion;

public final class UpdatePlanner {

	private UpdatePlanner() {}

	/**
	 * What one plan decides from: the manifests, the observed files, and every fact about them. A fact nobody names is
	 * empty; without a target manifest it is the input of a removal.
	 */
	public static final class Input {
		private final ModpackContentFields installed;
		private final ModpackContentFields target;
		private final Map<FileKey, FileState> files;
		private Set<String> forceCopyServicePaths = Set.of();
		private List<ModInfo> targetMods = List.of();
		private List<ModInfo> standardMods = List.of();
		private List<NestedCopy> previousNestedCopies = List.of();
		private List<NestedCandidate> nestedCandidates = List.of();
		private Set<String> listedPins = Set.of();
		private ExistingMods existingMods = ExistingMods.NONE;
		private Map<FileKey, FileKey> sameFiles = Map.of();
		private ClientOverlaySnapshot targetOverlay = ClientOverlaySnapshot.EMPTY;
		private ClientOverlaySnapshot installedOverlay = ClientOverlaySnapshot.EMPTY;
		private Map<String, TrackedFile> priorGameDir = Map.of();
		private Set<String> baselineObjects = Set.of();
		private Set<String> deselectedPaths = Set.of();
		private Map<String, ClientMergeResolver.ResolvedEdit> mergeEdits = Map.of();

		public Input(ModpackContentFields installed, ModpackContentFields target, Map<FileKey, FileState> files) {
			this.installed = installed;
			this.target = target;
			this.files = files;
		}

		public Input forceCopyServicePaths(Set<String> paths) {
			forceCopyServicePaths = paths;
			return this;
		}

		public Input targetMods(List<ModInfo> mods) {
			targetMods = mods;
			return this;
		}

		/** The jars in the standard mods folder. */
		public Input standardMods(List<ModInfo> mods) {
			standardMods = mods;
			return this;
		}

		public Input previousNestedCopies(List<NestedCopy> copies) {
			previousNestedCopies = copies;
			return this;
		}

		public Input nestedCandidates(List<NestedCandidate> candidates) {
			nestedCandidates = candidates;
			return this;
		}

		/** The player's pins: a pinned jar and what it depends on stay. */
		public Input pins(Collection<String> modIds) {
			listedPins = PinnedMods.index(modIds);
			return this;
		}

		public Input existingMods(ExistingMods mods) {
			existingMods = mods == null ? ExistingMods.NONE : mods;
			return this;
		}

		public Input sameFiles(Map<FileKey, FileKey> spellings) {
			sameFiles = spellings;
			return this;
		}

		/** The player's rows for the target pack, which answer its editable files. */
		public Input targetOverlay(ClientOverlaySnapshot overlay) {
			targetOverlay = overlay == null ? ClientOverlaySnapshot.EMPTY : overlay;
			return this;
		}

		/** The player's rows for the installed pack, which say which live copies are the player's edits. */
		public Input installedOverlay(ClientOverlaySnapshot overlay) {
			installedOverlay = overlay == null ? ClientOverlaySnapshot.EMPTY : overlay;
			return this;
		}

		/** The player's own game-directory files from before the pack held each path, and which of their bytes CAS still has. */
		public Input baseline(Map<String, TrackedFile> files, Set<String> availableObjects) {
			priorGameDir = files;
			baselineObjects = availableObjects.stream()
					.map(hash -> hash.toLowerCase(Locale.ROOT))
					.collect(Collectors.toSet());
			return this;
		}

		/** The paths the player lets go of by deselecting groups of the same pack that still ship them. */
		public Input deselectedPaths(Set<String> paths) {
			deselectedPaths = paths;
			return this;
		}

		/** Resolved {@code GAME_DIR} merge and revert edits for partial-config {@code merge = [...]} paths. */
		public Input mergeEdits(Map<String, ClientMergeResolver.ResolvedEdit> edits) {
			mergeEdits = new TreeMap<>(edits);
			return this;
		}
	}

	/**
	 * In-memory planning input for one generated copy: the {@link NestedCopy} shape plus the standard roots whose
	 * survival requires the copy. Without collision knowledge (previous-state input) a candidate is never filtered.
	 */
	public record NestedCandidate(NestedCopy copy, Set<NestedConflicts.Collider> colliders) {
		public NestedCandidate {
			colliders = colliders == null ? Set.of() : Set.copyOf(colliders);
		}

		public static NestedCandidate previous(NestedCopy copy) {
			return new NestedCandidate(copy, Set.of());
		}
	}

	public static UpdatePlan planRemoval(Input input) {
		ModpackContentFields installed = Objects.requireNonNull(input.installed);
		ModpackId.requireValid(installed.modpackId);
		PackTarget packTarget = PackTarget.fromFlat(installed);
		OwnershipLedger ledger = OwnershipLedger.fromFields(installed.ownershipLedger);
		if (!installed.modpackId.equals(ledger.modpackId())) {
			throw new IllegalArgumentException("Removal ledger modpack ID does not match installed modpack");
		}
		PlanningSession session = new PlanningSession(input.files, input.sameFiles);
		Function<String, TrackedFile> priorGameDir = session.byFile(input.priorGameDir);
		session.restart(RestartReason.SELECTED_MODPACK);
		if (installed.list != null) {
			for (var item : installed.list) {
				FileKey key = new FileKey(Root.PROJECTION, LogicalPath.normalize(item.file));
				FileState state = session.projected(key);
				if (state != null && state.regularFile() && hashesEqual(state.sha1(), item.sha1)) {
					session.delete(key, item.sha1);
				}
			}
		}
		// The reserved path is the one game-directory file no manifest can ship, so removal owns it from the observation alone:
		// retiring the observed bytes keeps a stale bundle from loading on.
		FileKey reservedBundle = new FileKey(Root.GAME_DIR, ModpackPathPolicy.generatedBundlePath());
		if (!session.hasOperation(reservedBundle)) {
			FileState bundleState = session.projected(reservedBundle);
			if (bundleState != null && bundleState.regularFile() && bundleState.sha1() != null) {
				session.delete(reservedBundle, bundleState.sha1());
				session.restart(RestartReason.FIXED_NESTED_MODS);
			}
		}
		Set<String> pinned = pinnedWithDependencies(input.standardMods, input.listedPins);
		planMergeReverts(input.mergeEdits, Set.of(), session);
		for (OwnershipLedger.Entry ledgerEntry : ledger.entries().values()) {
			String normalized = LogicalPath.normalize(ledgerEntry.logicalPath());
			if (pinned.contains(normalized) || input.mergeEdits.containsKey(normalized)) continue;
			Optional<FileKey> key = managedCleanupKey(ledgerEntry.logicalPath());
			if (key.isEmpty()) continue;
			FileState state = session.projected(key.get());
			if (state == null || !state.regularFile() || state.sha1() == null || !owned(ledgerEntry, state)) continue;
			restoreOwnedLiveFile(
					key.get(), state, priorGameDir.apply(ledgerEntry.logicalPath()), input.baselineObjects,
					true, session);
		}
		if (installed.list != null) {
			for (var item : installed.list) {
				if (!item.editable || item.merge) continue;
				FileKey liveKey = liveKey(item);
				FileState live = session.projected(liveKey);
				FileState overlay = installedEdit(input, item);
				if (session.hasOperation(liveKey) || overlay == null || live == null
						|| !hashesEqual(live.sha1(), overlay.sha1())) {
					continue;
				}
				TrackedFile prior = priorGameDir.apply(LogicalPath.normalize(item.file));
				if (!matches(live, prior)) {
					retireEditedCopy(liveKey, live.sha1(), prior, input.baselineObjects, session);
				}
			}
		}
		return session.finalState(
				installed.modpackId, packTarget, installed.list == null ? Map.of() : sortedItems(installed.list),
				ledger, true, priorGameDir);
	}

	public static UpdatePlan plan(Input input) {
		ModpackContentFields target = Objects.requireNonNull(input.target);
		ModpackContentFields installed = input.installed;
		ModpackId.requireValid(target.modpackId);
		PackTarget packTarget = PackTarget.fromFlat(target);
		OwnershipLedger ledger = OwnershipLedger.fromFields(target.ownershipLedger);
		if (!target.modpackId.equals(ledger.modpackId())) {
			throw new IllegalArgumentException("Target ledger modpack ID does not match target");
		}
		if (installed != null) PackTarget.fromFlat(installed);
		if (target.list == null) throw new IllegalArgumentException("Target manifest list is missing");
		Map<String, ModpackContentItem> targetItems = sortedItems(target.list);
		Map<String, ModpackContentItem> installedItems = installed == null || installed.list == null ? Map.of()
				: sortedItems(installed.list);
		OwnershipLedger installedLedger = installed == null ? null
				: OwnershipLedger.fromFields(installed.ownershipLedger);
		PlanningSession session = new PlanningSession(input.files, input.sameFiles);
		Map<String, ModInfo> targetModsByPath = modsByPath(input.targetMods);
		Map<String, ModInfo> standardModsByPath = modsByPath(input.standardMods);
		Set<String> listedPins = input.listedPins;
		boolean switchesPack = installed != null && !installed.modpackId.equals(target.modpackId);
		Function<String, TrackedFile> priorGameDir = session.byFile(input.priorGameDir);
		// The target may respell a deselected path; a pack never ships two names one folds to, so the folded name is the path.
		Set<String> deselectedKeys = input.deselectedPaths.stream().map(PathFold::key).collect(Collectors.toSet());
		// The player's own file comes back only when the player leaves the path, by switching packs or deselecting its group; a path the pack dropped or moved away is just dropped.
		Function<String, TrackedFile> baselines = path -> switchesPack || deselectedKeys.contains(PathFold.key(path))
				? priorGameDir.apply(path)
				: null;
		Set<String> baselineObjects = input.baselineObjects;
		planArchivedLocalMods(input, standardModsByPath, session);
		planInstalledRemovals(
				input, targetItems, installedItems, baselines, baselineObjects, listedPins, standardModsByPath,
				session);
		planMergeReverts(input.mergeEdits, targetItems.keySet(), session);
		if (installedLedger != null) {
			planLedgerCleanup(
					installedLedger, installedItems.keySet(), targetItems.keySet(), input.mergeEdits.keySet(),
					baselines, baselineObjects, switchesPack, listedPins, standardModsByPath, session);
		}
		planServerKnownCleanup(
				ledger.tombstonesSince(installedLedger, targetItems.keySet()), listedPins, standardModsByPath, session);
		if (installed != null && !Objects.equals(installed.selectedGroups, target.selectedGroups)) {
			session.restart(RestartReason.CHANGED_GROUP_SELECTION);
		}
		if (installed == null || switchesPack) {
			session.restart(RestartReason.SELECTED_MODPACK);
		}
		Set<String> liveCopyPaths = new HashSet<>(input.forceCopyServicePaths);
		for (var entry : targetItems.entrySet()) {
			if (entry.getValue().editable) liveCopyPaths.add(entry.getKey());
		}
		Set<String> protectedIds = PinnedMods
				.protectedIds(listedPins, input.standardMods.stream().map(ModInfo::ids).toList());
		planTargetInstalls(input, targetItems, liveCopyPaths, protectedIds, targetModsByPath, session);
		// Duplicate disposition must precede nested-copy planning so a candidate's colliders are judged against
		// the plan that already decided the fate of the standard roots they collide with.
		planDuplicates(target.modpackId, input.targetMods, input.standardMods, liveCopyPaths, session, listedPins);
		List<NestedCopy> generatedCopies = survivingNestedCandidates(input.nestedCandidates, session).stream()
				.map(NestedCandidate::copy)
				.sorted(Comparator.comparing(NestedCopy::relativePath))
				.toList();
		planNestedCopies(input.previousNestedCopies, generatedCopies, session);
		return session.finalState(target.modpackId, packTarget, targetItems, ledger, false, path -> null);
	}

	/**
	 * Removes installed content the target no longer ships: its projection entry and its player-edited live copy, which
	 * gives way to the player's own file {@code baselines} gives back for it, if any - unless a pin keeps the live jar.
	 */
	private static void planInstalledRemovals(
			Input input,
			Map<String, ModpackContentItem> targetItems,
			Map<String, ModpackContentItem> installedItems,
			Function<String, TrackedFile> baselines,
			Set<String> baselineObjects,
			Set<String> listedPins,
			Map<String, ModInfo> standardModsByPath,
			PlanningSession session) {
		for (var entry : installedItems.entrySet()) {
			if (targetItems.containsKey(entry.getKey())) continue;
			FileKey modpackKey = new FileKey(Root.PROJECTION, LogicalPath.normalize(entry.getKey()));
			session.delete(modpackKey, null);
			// The overlay row stays: the edit answers again whenever this version of the path comes back.
			FileKey liveKey = liveKey(entry.getValue());
			FileState live = session.projected(liveKey);
			FileState previousOverlay = entry.getValue().editable ? installedEdit(input, entry.getValue()) : null;
			if (previousOverlay == null || live == null || !hashesEqual(live.sha1(), previousOverlay.sha1())) {
				continue;
			}
			if (pinnedLiveMod(listedPins, standardModsByPath, entry.getKey())) continue;
			retireEditedCopy(
					liveKey, previousOverlay.sha1(), baselines.apply(entry.getKey()), baselineObjects, session);
		}
		for (FileKey key : session.projectedKeys()) {
			if (key.root() != Root.PROJECTION || targetItems.containsKey(key.relativePath())
					|| session.hasOperation(key)) {
				continue;
			}
			FileState extra = session.projected(key);
			session.delete(key, extra == null ? null : extra.sha1());
		}
	}

	/**
	 * Installs every target manifest item into the projection, its overlay, and - when not protected from the player's mods directory - the live copy. AutoModpack's own jar is skipped: clients receive it through the
	 * self-update flow.
	 */
	private static void planTargetInstalls(
			Input input,
			Map<String, ModpackContentItem> targetItems,
			Set<String> liveCopyPaths,
			Set<String> protectedIds,
			Map<String, ModInfo> targetModsByPath,
			PlanningSession session) {
		for (var item : targetItems.values()) {
			String relative = LogicalPath.normalize(item.file);
			boolean activeMod = ModpackPathPolicy.isActiveCanonicalMod(relative);
			FileKey modpackKey = new FileKey(Root.PROJECTION, relative);
			FileState existing = session.projected(modpackKey);
			// The player's answer to exactly this version of the path; a row made against another version is set aside.
			// Plans only read rows: reconcile records them, and nothing a plan does deletes one.
			FileState overlay = item.editable ? input.targetOverlay.intent(relative, item.sha1, item.size) : null;
			if (ModpackPathPolicy.isSelfMod(idsForPath(targetModsByPath, relative))) {
				if (existing != null && existing.regularFile()) {
					session.delete(modpackKey, existing.sha1());
					session.restart(RestartReason.REMOVED_DUPLICATE_MODS);
				}
				continue;
			}
			if (!matches(existing, item.sha1, item.size)) session.install(modpackKey, item.sha1, item.size);
			// Non-mod pack files always live in the working directory; mod files join them when they are editable or the loader requires their services there.
			if (PinnedMods.protects(protectedIds, idsForPath(targetModsByPath, relative))
					|| activeMod && !liveCopyPaths.contains(relative)) {
				continue;
			}
			FileKey liveKey = liveKey(item);
			FileState live = session.projected(liveKey);
			if (item.merge) {
				applyMergeEdit(liveKey, live, input.mergeEdits.get(relative), session);
				continue;
			}
			if (overlay != null && !overlay.regularFile()) {
				if (live != null) session.delete(liveKey, live.sha1());
			} else {
				String liveHash = overlay == null ? item.sha1 : overlay.sha1();
				long liveSize = overlay == null ? item.size : overlay.size();
				if (!matches(live, liveHash, liveSize)) {
					session.install(liveKey, liveHash, liveSize);
					if (activeMod) session.restart(RestartReason.CORRECTED_FILE_LOCATIONS);
				}
			}
		}
	}

	/** The player's bytes the installed live copy of {@code item} holds as an edit, or null when it holds none. */
	private static FileState installedEdit(Input input, ModpackContentItem item) {
		FileState edit = input.installedOverlay.intent(item.file, item.sha1, item.size);
		return edit != null && edit.regularFile() ? edit : null;
	}

	private static void planArchivedLocalMods(
			Input input,
			Map<String, ModInfo> standardModsByPath,
			PlanningSession session) {
		for (String relative : input.existingMods.archived()) {
			Path path = Path.of(relative);
			if (path.getNameCount() != 2 || !path.getName(0).toString().equals(ModpackPathPolicy.MODS_ROOT)) {
				throw new IllegalArgumentException(
						"First-install consent path must be a direct mods child: " + relative);
			}
			if (pinnedLiveMod(input.listedPins, standardModsByPath, relative)) continue;
			FileKey key = new FileKey(Root.GAME_DIR, relative);
			FileState current = session.projected(key);
			// The folder moved since the review: the path no longer holds a file, and the answer has nothing to move.
			if (current == null || !current.regularFile() || !HashUtils.isSha1(current.sha1())) continue;
			session.preserve(key, PreservationProof.PLAYER_CONSENT);
			session.delete(key, current.sha1());
			session.restart(RestartReason.REMOVED_LOCAL_MODS);
		}
	}

	static boolean matches(FileState current, TrackedFile prior) {
		return prior != null && current.regularFile() && prior.size() == current.size()
				&& prior.sha1().equalsIgnoreCase(current.sha1());
	}

	private static void planMergeReverts(
			Map<String, ClientMergeResolver.ResolvedEdit> mergeEdits,
			Set<String> targetPaths,
			PlanningSession session) {
		for (var entry : mergeEdits.entrySet()) {
			String relative = entry.getKey();
			if (targetPaths.contains(relative)) continue;
			FileKey liveKey = new FileKey(Root.GAME_DIR, relative);
			applyMergeEdit(liveKey, session.projected(liveKey), entry.getValue(), session);
		}
	}

	private static void applyMergeEdit(
			FileKey liveKey,
			FileState live,
			ClientMergeResolver.ResolvedEdit edit,
			PlanningSession session) {
		if (edit == null || edit.action() == ClientMergeResolver.Action.NOOP) return;
		if (edit.action() == ClientMergeResolver.Action.DELETE) {
			if (live != null) session.delete(liveKey, live.sha1());
		} else if (edit.action() == ClientMergeResolver.Action.INSTALL) {
			if (!matches(live, edit.sha1(), edit.size())) {
				session.install(liveKey, edit.sha1(), edit.size());
			}
		}
	}

	private static void planLedgerCleanup(
			OwnershipLedger ledger,
			Set<String> installedPaths,
			Set<String> targetPaths,
			Set<String> mergedPaths,
			Function<String, TrackedFile> baselines,
			Set<String> baselineObjects,
			boolean preserveReplacedBytes,
			Set<String> listedPins,
			Map<String, ModInfo> standardModsByPath,
			PlanningSession session) {
		for (OwnershipLedger.Entry entry : ledger.entries().values()) {
			if (!installedPaths.contains(entry.logicalPath()) || targetPaths.contains(entry.logicalPath())) continue;
			if (mergedPaths.contains(LogicalPath.normalize(entry.logicalPath()))) continue;
			if (pinnedLiveMod(listedPins, standardModsByPath, entry.logicalPath())) continue;
			Optional<FileKey> candidateKey = managedCleanupKey(entry.logicalPath());
			if (candidateKey.isEmpty()) continue;
			FileKey key = candidateKey.get();
			FileState state = session.projected(key);
			if (state == null || !state.regularFile() || state.sha1() == null || !owned(entry, state)) continue;
			restoreOwnedLiveFile(
					key, state, baselines.apply(entry.logicalPath()), baselineObjects, preserveReplacedBytes, session);
		}
	}

	/** The pack's copy of an editable file, edited or not, leaves with the pack: the player's own file from before takes its place, or nothing does. */
	private static void retireEditedCopy(
			FileKey liveKey,
			String copyHash,
			TrackedFile prior,
			Set<String> baselineObjects,
			PlanningSession session) {
		if (originalLost(prior, baselineObjects)) return;
		if (prior != null) session.install(liveKey, prior.sha1(), prior.size(), copyHash);
		else session.delete(liveKey, copyHash);
		noteStandardModsMutation(liveKey, prior == null, session);
	}

	/** The player had a file here but the store can no longer give it back, so the copy on disk is all that is left of it and stays. */
	private static boolean originalLost(TrackedFile prior, Set<String> baselineObjects) {
		return prior != null && !baselineObjects.contains(prior.sha1());
	}

	private static boolean restoreOwnedLiveFile(
			FileKey key,
			FileState state,
			TrackedFile prior,
			Set<String> availableBaselineObjects,
			boolean preserveReplacedBytes,
			PlanningSession session) {
		if (matches(state, prior)) return false;
		String currentHash = state.sha1().toLowerCase(Locale.ROOT);
		if (prior == null) {
			session.preserve(key, PreservationProof.ACTIVE_LEDGER);
			session.delete(key, currentHash);
			noteStandardModsMutation(key, true, session);
			return true;
		}
		if (originalLost(prior, availableBaselineObjects)) return false;
		if (preserveReplacedBytes) session.preserve(key, PreservationProof.ACTIVE_LEDGER);
		session.install(key, prior.sha1(), prior.size(), currentHash);
		noteStandardModsMutation(key, false, session);
		return true;
	}

	/** First install and a switch apply every tombstone of the target; an update of the same pack only those it has not seen, so a long-deleted file a player put back stays. */
	private static void planServerKnownCleanup(
			List<OwnershipLedger.Entry> tombstones,
			Set<String> listedPins,
			Map<String, ModInfo> standardModsByPath,
			PlanningSession session) {
		for (OwnershipLedger.Entry entry : tombstones) {
			if (pinnedLiveMod(listedPins, standardModsByPath, entry.logicalPath())) continue;
			Optional<FileKey> key = managedCleanupKey(entry.logicalPath());
			if (key.isEmpty()) continue;
			FileState state = session.projected(key.get());
			if (state == null || !state.regularFile() || state.sha1() == null || !owned(entry, state)) continue;
			session.preserve(key.get(), PreservationProof.SERVER_LEDGER);
			session.delete(key.get(), state.sha1());
			noteStandardModsMutation(key.get(), true, session);
		}
	}

	private static void noteStandardModsMutation(FileKey key, boolean deleted, PlanningSession session) {
		standardModsMutation(key, deleted).ifPresent(session::restart);
	}

	/** Why writing or deleting this file needs a relaunch: the running game loaded the standard mods folder itself. */
	static Optional<RestartReason> standardModsMutation(FileKey key, boolean deleted) {
		if (key.root() != Root.GAME_DIR || !ModpackPathPolicy.isModPath(key.relativePath())) return Optional.empty();
		return Optional.of(deleted ? RestartReason.REMOVED_STANDARD_MODS : RestartReason.CORRECTED_FILE_LOCATIONS);
	}

	/** Every such reason among {@code files}. */
	static Set<RestartReason> standardModsMutations(Collection<FileEdit> files) {
		Set<RestartReason> reasons = EnumSet.noneOf(RestartReason.class);
		for (FileEdit file : files) {
			if (file.hasWork()) standardModsMutation(file.key(), file.after() == null).ifPresent(reasons::add);
		}
		return reasons;
	}

	public static Optional<FileKey> managedCleanupKey(String logicalPath) {
		final String normalized;
		try {
			normalized = LogicalPath.normalize(logicalPath);
		} catch (RuntimeException e) {
			return Optional.empty();
		}
		if (ModpackPathPolicy.isClientOwnedPath(normalized)) return Optional.empty();
		return Optional.of(new FileKey(Root.GAME_DIR, normalized));
	}

	private static void planNestedCopies(
			List<NestedCopy> previousCopies,
			List<NestedCopy> copies,
			PlanningSession session) {
		Map<String, NestedCopy> previousByPath = previousCopies.stream()
				.collect(Collectors.toMap(NestedCopy::relativePath, Function.identity(), (first, second) -> {
					throw new IllegalArgumentException(
							"Duplicate previous generated-copy path: " + first.relativePath());
				}, TreeMap::new));
		Set<String> targetPaths = copies.stream().map(NestedCopy::relativePath).collect(Collectors.toSet());
		for (NestedCopy previous : previousCopies.stream()
				.sorted(Comparator.comparing(NestedCopy::relativePath))
				.toList()) {
			if (targetPaths.contains(previous.relativePath())) continue;
			FileKey key = new FileKey(Root.GAME_DIR, LogicalPath.normalize(previous.relativePath()));
			FileState current = session.projected(key);
			if (matches(current, previous.sha1(), previous.size())) {
				session.delete(key, previous.sha1());
				session.restart(RestartReason.FIXED_NESTED_MODS);
			}
		}
		for (NestedCopy copy : copies) {
			FileKey key = new FileKey(Root.GAME_DIR, LogicalPath.normalize(copy.relativePath()));
			FileState current = session.projected(key);
			if (!matches(current, copy.sha1(), copy.size())) {
				NestedCopy previous = previousByPath.get(copy.relativePath());
				if (current != null && (previous == null || !matches(current, previous.sha1(), previous.size()))) {
					continue;
				}
				// A copy the scan saw absent installs as absent-at-apply: expecting the recorded bytes would demand a file known to be missing and replan-loop on every apply.
				session.install(key, copy.sha1(), copy.size(), current == null ? null : previous.sha1());
				session.restart(RestartReason.FIXED_NESTED_MODS);
			}
			session.generated(key, copy.sha1(), copy.size());
		}
	}

	/** A candidate is owned only while a colliding standard root survives the plan; without collision knowledge nothing filters it. */
	private static List<NestedCandidate> survivingNestedCandidates(
			List<NestedCandidate> candidates,
			PlanningSession session) {
		List<NestedCandidate> surviving = new ArrayList<>();
		for (NestedCandidate candidate : candidates) {
			if (candidate.colliders().isEmpty()
					|| candidate.colliders().stream().anyMatch(collider -> survives(collider, session))) {
				surviving.add(candidate);
			}
		}
		return surviving;
	}

	private static boolean survives(NestedConflicts.Collider collider, PlanningSession session) {
		FileState state = session.projected(new FileKey(Root.GAME_DIR, LogicalPath.normalize(collider.logicalPath())));
		return state != null && state.regularFile() && hashesEqual(state.sha1(), collider.sha1());
	}

	/**
	 * Settles every mod the player's folder and the pack share. A jar with the pack's own bytes stays: the loaders already
	 * leave the pack's copy out for it, so nothing the game runs changes. Any other version gives way to the pack's.
	 */
	private static void planDuplicates(
			String modpackId,
			List<ModInfo> targetMods,
			List<ModInfo> standardMods,
			Set<String> liveCopyPaths,
			PlanningSession session,
			Set<String> listedPins) {
		List<ModInfo> sortedTarget = targetMods.stream()
				.filter(mod -> session.has(new FileKey(Root.PROJECTION, LogicalPath.normalize(mod.relativePath()))))
				.sorted(Comparator.comparing(ModInfo::relativePath))
				.toList();
		List<ModInfo> sortedStandard = standardMods.stream()
				.filter(mod -> session.has(new FileKey(Root.GAME_DIR, LogicalPath.normalize(mod.relativePath()))))
				.sorted(Comparator.comparing(ModInfo::relativePath))
				.toList();
		// One disposition per standard source file: the pack mod sharing an id that wins on version (smaller path on
		// ties) speaks for the source, so a file never gets two conflict rows.
		Map<ModInfo, ModInfo> duplicates = new LinkedHashMap<>();
		for (ModInfo standard : sortedStandard) {
			// A live-copy path is resolved by editable-state reconciliation, not by duplicate resolution: neither its projection row
			// nor the player's standard-directory jar may be deleted, vaulted or conflict-flagged as a duplicate of the other.
			if (liveCopyPaths.contains(LogicalPath.normalize(standard.relativePath()))
					|| ModpackPathPolicy.isSelfMod(standard.ids())) {
				continue;
			}
			ModInfo winner = sortedTarget.stream()
					.filter(
							target -> !liveCopyPaths.contains(LogicalPath.normalize(target.relativePath()))
									&& !ModpackPathPolicy.isSelfMod(target.ids()))
					.filter(target -> intersects(target.ids(), standard.ids()))
					.reduce(
							(
									first,
									second) -> SemanticVersion.wins(
											second.version(), second.relativePath(), first.version(),
											first.relativePath()) ? second : first)
					.orElse(null);
			if (winner == null) continue;
			FileState live = session
					.projected(new FileKey(Root.GAME_DIR, LogicalPath.normalize(standard.relativePath())));
			if (live == null || !hashesEqual(live.sha1(), winner.sha1())) duplicates.put(standard, winner);
		}
		Set<ModInfo> keep = new HashSet<>();
		for (ModInfo standard : sortedStandard) {
			if (!duplicates.containsKey(standard) || PinnedMods.matches(listedPins, standard.ids())) {
				addDependencies(standard, sortedStandard, keep);
			}
		}
		Set<String> idsToKeep = keep.stream().flatMap(mod -> mod.ids().stream()).collect(Collectors.toSet());
		for (var duplicate : duplicates.entrySet()) {
			ModInfo standard = duplicate.getKey();
			ModInfo target = duplicate.getValue();
			String targetPath = LogicalPath.normalize(target.relativePath());
			String standardPath = LogicalPath.normalize(standard.relativePath());
			if (PinnedMods.matches(listedPins, standard.ids())) continue;
			FileKey oldKey = new FileKey(Root.GAME_DIR, standardPath);
			boolean keepStandard = target.ids().stream().anyMatch(idsToKeep::contains);
			FileKey targetKey = new FileKey(Root.GAME_DIR, targetPath);
			boolean targetAlreadyMatches = matches(session.projected(targetKey), target.sha1(), target.size());
			session.conflicts().add(conflict(modpackId, targetPath, target, standardPath, standard));
			if (!keepStandard) {
				session.delete(oldKey, standard.sha1());
				session.restart(RestartReason.REMOVED_DUPLICATE_MODS);
				continue;
			}
			if (!targetAlreadyMatches) {
				session.install(
						targetKey, target.sha1(), target.size(), oldKey.equals(targetKey) ? standard.sha1() : null);
				session.restart(RestartReason.REMOVED_DUPLICATE_MODS);
			}
			if (!oldKey.equals(targetKey)) session.delete(oldKey, standard.sha1());
		}
	}

	static boolean owned(OwnershipLedger.Entry entry, FileState state) {
		return entry != null && state != null && owned(entry, state.sha1(), state.size());
	}

	static boolean owned(OwnershipLedger.Entry entry, String hash, long size) {
		return entry != null && entry.historicalHashes().contains(new ContentRef(hash.toLowerCase(Locale.ROOT), size));
	}

	private static Conflict conflict(
			String modpackId,
			String targetPath,
			ModInfo target,
			String standardPath,
			ModInfo standard) {
		Set<String> ids = new TreeSet<>(target.ids());
		ids.addAll(standard.ids());
		return new Conflict(
				modpackId, conflictId(target, targetPath, standard, standardPath), ids, standardPath, targetPath);
	}

	private static String conflictId(ModInfo target, String targetPath, ModInfo standard, String standardPath) {
		String value = String.join(
				"\n", targetPath, target.sha1().toLowerCase(Locale.ROOT), standardPath,
				standard.sha1().toLowerCase(Locale.ROOT),
				String.join(",", new TreeSet<>(target.ids()).stream().map(id -> id.toLowerCase(Locale.ROOT)).toList()),
				String.join(
						",", new TreeSet<>(standard.ids()).stream().map(id -> id.toLowerCase(Locale.ROOT)).toList()));
		return HashUtils.sha1(value);
	}

	/** The paths of the pinned standard mods and the standard mods they depend on: the jars a pin keeps in place. */
	private static Set<String> pinnedWithDependencies(List<ModInfo> standardMods, Set<String> listedPins) {
		Set<ModInfo> keep = new HashSet<>();
		for (ModInfo mod : standardMods) {
			if (PinnedMods.matches(listedPins, mod.ids())) addDependencies(mod, standardMods, keep);
		}
		Set<String> paths = new HashSet<>();
		for (ModInfo mod : keep) paths.add(LogicalPath.normalize(mod.relativePath()));
		return paths;
	}

	private static void addDependencies(ModInfo mod, List<ModInfo> all, Set<ModInfo> result) {
		if (!result.add(mod)) return;
		for (String dependency : mod.dependencies()) {
			for (ModInfo candidate : all) {
				if (candidate.ids().stream().anyMatch(id -> id.equalsIgnoreCase(dependency))) {
					addDependencies(candidate, all, result);
				}
			}
		}
	}

	private static Map<String, ModpackContentItem> sortedItems(Set<ModpackContentItem> items) {
		return items.stream()
				.sorted(Comparator.comparing(UpdatePlanner::normalizedManifestPath))
				.collect(
						Collectors
								.toMap(UpdatePlanner::normalizedManifestPath, Function.identity(), (first, second) -> {
									throw new IllegalArgumentException(
											"Duplicate normalized manifest path: " + first.file);
								}, LinkedHashMap::new));
	}

	private static String normalizedManifestPath(ModpackContentItem item) {
		if (item == null) throw new IllegalArgumentException("Manifest item is incomplete");
		String normalized = LogicalPath.normalize(item.file);
		if (!ModpackPathPolicy.isValidCanonicalPublishedPath(normalized)) {
			throw new IllegalArgumentException("Invalid manifest path: " + item.file);
		}
		return normalized;
	}

	private static FileKey liveKey(ModpackContentItem item) {
		return new FileKey(Root.GAME_DIR, LogicalPath.normalize(item.file));
	}

	static boolean matches(FileState state, String hash, long size) {
		return state != null && state.regularFile() && state.size() == size && hashesEqual(state.sha1(), hash);
	}

	static boolean hashesEqual(String first, String second) {
		return first != null && second != null && first.equalsIgnoreCase(second);
	}

	private static boolean intersects(Set<String> first, Set<String> second) {
		return first.stream().anyMatch(second::contains);
	}

	/** Indexes scanned mods by normalized logical path once per plan; the first mod on a path wins, matching the linear-scan lookups this replaces. */
	private static Map<String, ModInfo> modsByPath(List<ModInfo> mods) {
		Map<String, ModInfo> byPath = new HashMap<>();
		for (ModInfo mod : mods) byPath.putIfAbsent(LogicalPath.normalize(mod.relativePath()), mod);
		return byPath;
	}

	private static Set<String> idsForPath(Map<String, ModInfo> modsByPath, String relative) {
		ModInfo mod = modsByPath.get(relative);
		return mod == null ? Set.of() : mod.ids();
	}

	/** Whether a scanned live jar on the path carries a listed pin; a pin only acts on a jar actually present in the standard mods directory. */
	private static boolean pinnedLiveMod(
			Set<String> listedPins,
			Map<String, ModInfo> standardModsByPath,
			String relative) {
		return PinnedMods.matches(listedPins, idsForPath(standardModsByPath, relative));
	}

}
