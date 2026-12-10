package pl.skidam.automodpack_core.update;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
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
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.UpdatePlan.Conflict;
import pl.skidam.automodpack_core.update.UpdatePlan.Content;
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

	public record Input(
			ModpackContentFields installedManifest,
			ModpackContentFields targetManifest,
			Map<FileKey, FileState> files,
			Set<String> forceCopyServicePaths,
			List<ModInfo> targetMods,
			List<ModInfo> standardMods,
			List<NestedCopy> previousNestedCopies,
			List<NestedCandidate> nestedCandidates,
			SelectionContext selection,
			ClientConfigFieldsV3 plannedClientConfig,
			ExistingMods existingMods,
			Owed owed,
			Map<FileKey, FileKey> sameFiles,
			Map<String, ModpackContentItem> targetItems,
			Map<String, ModpackContentItem> installedItems,
			ClientOverlaySnapshot targetOverlay) {
		public Input {
			if (installedManifest != null && installedManifest.modpackId.equals(targetManifest.modpackId)
					&& existingMods != null && !existingMods.archived().isEmpty()) {
				throw new IllegalArgumentException(
						"Local-mod consent cannot be used for the installed pack's own update");
			}
			if (installedManifest != null && existingMods != null && existingMods.keepExisting()) {
				throw new IllegalArgumentException("Keeping existing mods can only be used on first install");
			}
			files = Collections.unmodifiableMap(new LinkedHashMap<>(files));
			forceCopyServicePaths = Collections.unmodifiableSet(new LinkedHashSet<>(forceCopyServicePaths));
			targetMods = List.copyOf(targetMods);
			standardMods = List.copyOf(standardMods);
			previousNestedCopies = List.copyOf(previousNestedCopies);
			nestedCandidates = List.copyOf(nestedCandidates);
			existingMods = existingMods == null ? ExistingMods.NONE : existingMods;
			owed = owed == null ? Owed.NOTHING : owed;
			sameFiles = Map.copyOf(sameFiles == null ? Map.of() : sameFiles);
			targetItems = targetItems == null ? null : Collections.unmodifiableMap(new TreeMap<>(targetItems));
			installedItems = installedItems == null ? null : Collections.unmodifiableMap(new TreeMap<>(installedItems));
			targetOverlay = targetOverlay == null ? ClientOverlaySnapshot.EMPTY : targetOverlay;
		}

		/** An input for planning {@code targetManifest} over {@code files}; every other field starts empty. */
		public static Builder builder(
				ModpackContentFields installedManifest,
				ModpackContentFields targetManifest,
				Map<FileKey, FileState> files) {
			return new Builder(installedManifest, targetManifest, files);
		}

		/** Names each optional planner fact, so two of the same type can never swap places. */
		public static final class Builder {
			private final ModpackContentFields installedManifest;
			private final ModpackContentFields targetManifest;
			private final Map<FileKey, FileState> files;
			private Set<String> forceCopyServicePaths = Set.of();
			private List<ModInfo> targetMods = List.of();
			private List<ModInfo> standardMods = List.of();
			private List<NestedCopy> previousNestedCopies = List.of();
			private List<NestedCandidate> nestedCandidates = List.of();
			private SelectionContext selection;
			private ClientConfigFieldsV3 plannedClientConfig;
			private ExistingMods existingMods = ExistingMods.NONE;
			private Owed owed = Owed.NOTHING;
			private Map<FileKey, FileKey> sameFiles = Map.of();
			private Map<String, ModpackContentItem> targetItems;
			private Map<String, ModpackContentItem> installedItems;
			private ClientOverlaySnapshot targetOverlay = ClientOverlaySnapshot.EMPTY;

			private Builder(ModpackContentFields installedManifest, ModpackContentFields targetManifest,
					Map<FileKey, FileState> files) {
				this.installedManifest = installedManifest;
				this.targetManifest = targetManifest;
				this.files = files;
			}

			public Builder forceCopyServicePaths(Set<String> paths) {
				this.forceCopyServicePaths = paths;
				return this;
			}

			public Builder targetMods(List<ModInfo> mods) {
				this.targetMods = mods;
				return this;
			}

			public Builder standardMods(List<ModInfo> mods) {
				this.standardMods = mods;
				return this;
			}

			public Builder previousNestedCopies(List<NestedCopy> copies) {
				this.previousNestedCopies = copies;
				return this;
			}

			public Builder nestedCandidates(List<NestedCandidate> candidates) {
				this.nestedCandidates = candidates;
				return this;
			}

			public Builder selection(SelectionContext selection) {
				this.selection = selection;
				return this;
			}

			public Builder plannedClientConfig(ClientConfigFieldsV3 config) {
				this.plannedClientConfig = config;
				return this;
			}

			public Builder existingMods(ExistingMods existingMods) {
				this.existingMods = existingMods;
				return this;
			}

			public Builder owed(Owed owed) {
				this.owed = owed;
				return this;
			}

			public Builder sameFiles(Map<FileKey, FileKey> sameFiles) {
				this.sameFiles = sameFiles;
				return this;
			}

			/** The target manifest's items by path, when the caller already sorted them; null sorts them again. */
			public Builder targetItems(Map<String, ModpackContentItem> items) {
				this.targetItems = items;
				return this;
			}

			/** The installed manifest's items by path, when the caller already sorted them; null sorts them again. */
			public Builder installedItems(Map<String, ModpackContentItem> items) {
				this.installedItems = items;
				return this;
			}

			/** The player's rows for the target pack, which answer its editable files. */
			public Builder targetOverlay(ClientOverlaySnapshot overlay) {
				this.targetOverlay = overlay;
				return this;
			}

			public Input build() {
				return new Input(
						installedManifest, targetManifest, files, forceCopyServicePaths, targetMods, standardMods,
						previousNestedCopies, nestedCandidates, selection, plannedClientConfig, existingMods, owed,
						sameFiles, targetItems, installedItems, targetOverlay);
			}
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

	/**
	 * Where the plan starts: the installed manifest and its pack's overlay ({@code installedOverlay}), which says which
	 * live copies are the player's edits. {@code deselectedPaths}: paths the player lets go of by deselecting groups of the
	 * same pack that still ship them.
	 */
	public record SelectionContext(
			String previousModpackId,
			ModpackContentFields previousManifest,
			ClientOverlaySnapshot installedOverlay,
			Map<String, InstanceTree.TrackedFile> priorGameDir,
			Set<String> availableBaselineObjects,
			Set<String> deselectedPaths) {
		public SelectionContext(String previousModpackId, ModpackContentFields previousManifest) {
			this(previousModpackId, previousManifest, ClientOverlaySnapshot.EMPTY, null, Set.of(), Set.of());
		}

		public SelectionContext(String previousModpackId, ModpackContentFields previousManifest,
				ClientOverlaySnapshot installedOverlay) {
			this(previousModpackId, previousManifest, installedOverlay, null, Set.of(), Set.of());
		}

		public SelectionContext {
			installedOverlay = installedOverlay == null ? ClientOverlaySnapshot.EMPTY : installedOverlay;
			priorGameDir = priorGameDir == null ? null : Map.copyOf(priorGameDir);
			availableBaselineObjects = lowercase(availableBaselineObjects);
			deselectedPaths = Set.copyOf(deselectedPaths == null ? Set.of() : deselectedPaths);
		}

		public SelectionContext withInstalledOverlay(ClientOverlaySnapshot overlay) {
			return new SelectionContext(
					previousModpackId, previousManifest, overlay, priorGameDir, availableBaselineObjects,
					deselectedPaths);
		}

		/** The player's bytes the installed live copy of {@code item} holds as an edit, or null when it holds none. */
		FileState installedEdit(ModpackContentItem item) {
			FileState edit = installedOverlay.intent(item.file, item.sha1, item.size);
			return edit != null && edit.regularFile() ? edit : null;
		}
	}

	/**
	 * What a pending transaction that started writing still owes, which every plan replacing it is built on top of: the
	 * landed part of its work is already on disk and observed as such, so only its operations are left to carry over.
	 */
	public record Owed(String modpackId, List<FileEdit> operations) {
		public static final Owed NOTHING = new Owed(null, List.of());

		public Owed {
			operations = List.copyOf(operations);
		}
	}

	public record RemovalInput(
			ModpackContentFields installedManifest,
			Map<String, InstanceTree.TrackedFile> priorGameDir,
			Map<FileKey, FileState> files,
			Set<String> availableBaselineObjects,
			ClientConfigFieldsV3 plannedClientConfig,
			Owed owed,
			Map<FileKey, FileKey> sameFiles,
			ClientOverlaySnapshot installedOverlay) {
		public RemovalInput {
			installedOverlay = installedOverlay == null ? ClientOverlaySnapshot.EMPTY : installedOverlay;
			owed = owed == null ? Owed.NOTHING : owed;
			sameFiles = Map.copyOf(sameFiles == null ? Map.of() : sameFiles);
			priorGameDir = Map.copyOf(priorGameDir == null ? Map.of() : priorGameDir);
			files = Collections.unmodifiableMap(new LinkedHashMap<>(files));
			availableBaselineObjects = lowercase(availableBaselineObjects);
		}

		/** A removal of {@code installedManifest} over {@code files}; every other field starts empty. */
		public static Builder builder(
				ModpackContentFields installedManifest,
				Map<FileKey, FileState> files,
				ClientConfigFieldsV3 plannedClientConfig) {
			return new Builder(installedManifest, files, plannedClientConfig);
		}

		public static final class Builder {
			private final ModpackContentFields installedManifest;
			private final Map<FileKey, FileState> files;
			private final ClientConfigFieldsV3 plannedClientConfig;
			private Map<String, InstanceTree.TrackedFile> priorGameDir = Map.of();
			private Set<String> availableBaselineObjects = Set.of();
			private Owed owed = Owed.NOTHING;
			private Map<FileKey, FileKey> sameFiles = Map.of();
			private ClientOverlaySnapshot installedOverlay = ClientOverlaySnapshot.EMPTY;

			private Builder(ModpackContentFields installedManifest, Map<FileKey, FileState> files,
					ClientConfigFieldsV3 plannedClientConfig) {
				this.installedManifest = installedManifest;
				this.files = files;
				this.plannedClientConfig = plannedClientConfig;
			}

			/** The player's own game-directory files from before the pack held each path, and which of their bytes CAS still has. */
			public Builder baseline(Map<String, InstanceTree.TrackedFile> priorGameDir, Set<String> availableObjects) {
				this.priorGameDir = priorGameDir;
				this.availableBaselineObjects = availableObjects;
				return this;
			}

			public Builder owed(Owed owed) {
				this.owed = owed;
				return this;
			}

			public Builder sameFiles(Map<FileKey, FileKey> sameFiles) {
				this.sameFiles = sameFiles;
				return this;
			}

			public Builder installedOverlay(ClientOverlaySnapshot overlay) {
				this.installedOverlay = overlay;
				return this;
			}

			public RemovalInput build() {
				return new RemovalInput(
						installedManifest, priorGameDir, files, availableBaselineObjects, plannedClientConfig, owed,
						sameFiles, installedOverlay);
			}
		}
	}

	public static UpdatePlan planRemoval(RemovalInput input) {
		Objects.requireNonNull(input);
		ModpackContentFields installed = Objects.requireNonNull(input.installedManifest());
		ModpackId.requireValid(installed.modpackId);
		PackTarget packTarget = PackTarget.fromFlat(installed);
		OwnershipLedger ledger = OwnershipLedger.fromFields(installed.ownershipLedger);
		if (!installed.modpackId.equals(ledger.modpackId())) {
			throw new IllegalArgumentException("Removal ledger modpack ID does not match installed modpack");
		}
		if (input.plannedClientConfig() == null) throw new IllegalArgumentException("Removal client config is missing");
		PlanningSession session = new PlanningSession(input.files(), input.sameFiles());
		Function<String, InstanceTree.TrackedFile> priorGameDir = session.byFile(input.priorGameDir());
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
		for (OwnershipLedger.Entry ledgerEntry : ledger.entries().values()) {
			Optional<FileKey> key = managedCleanupKey(ledgerEntry.logicalPath());
			if (key.isEmpty()) continue;
			FileState state = session.projected(key.get());
			if (state == null || !state.regularFile() || state.sha1() == null || !owned(ledgerEntry, state)) continue;
			restoreOwnedLiveFile(
					key.get(), state, priorGameDir.apply(ledgerEntry.logicalPath()), input.availableBaselineObjects(),
					true, session);
		}
		if (installed.list != null) {
			for (var item : installed.list) {
				if (!item.editable) continue;
				FileKey liveKey = liveKey(item);
				FileState live = session.projected(liveKey);
				FileState overlay = input.installedOverlay().intent(item.file, item.sha1, item.size);
				if (session.hasOperation(liveKey) || overlay == null || !overlay.regularFile() || live == null
						|| !hashesEqual(live.sha1(), overlay.sha1())) {
					continue;
				}
				InstanceTree.TrackedFile prior = priorGameDir.apply(LogicalPath.normalize(item.file));
				if (!matches(live, prior)) {
					retireEditedCopy(liveKey, live.sha1(), prior, input.availableBaselineObjects(), session);
				}
			}
		}
		inheritOwed(input.owed(), Set.of(), path -> false, session);
		return session.finalState(
				installed.modpackId, packTarget, input.plannedClientConfig(), input.files(),
				installed.list == null ? Map.of() : sortedItems(installed.list), ledger, true, priorGameDir);
	}

	public static UpdatePlan plan(Input input) {
		Objects.requireNonNull(input);
		ModpackContentFields target = Objects.requireNonNull(input.targetManifest());
		ModpackId.requireValid(target.modpackId);
		PackTarget packTarget = PackTarget.fromFlat(target);
		OwnershipLedger ledger = OwnershipLedger.fromFields(target.ownershipLedger);
		if (!target.modpackId.equals(ledger.modpackId())) {
			throw new IllegalArgumentException("Target ledger modpack ID does not match target");
		}
		if (input.installedManifest() != null) PackTarget.fromFlat(input.installedManifest());
		if (target.list == null) throw new IllegalArgumentException("Target manifest list is missing");
		Map<String, ModpackContentItem> targetItems = input.targetItems() == null ? sortedItems(target.list)
				: input.targetItems();
		Map<String, ModpackContentItem> installedItems;
		if (input.installedItems() != null) {
			installedItems = input.installedItems();
		} else if (input.installedManifest() == null || input.installedManifest().list == null) {
			installedItems = Map.of();
		} else {
			installedItems = sortedItems(input.installedManifest().list);
		}
		OwnershipLedger installedLedger = input.installedManifest() == null ? null
				: OwnershipLedger.fromFields(input.installedManifest().ownershipLedger);
		PlanningSession session = new PlanningSession(input.files(), input.sameFiles());
		Map<String, ModInfo> targetModsByPath = modsByPath(input.targetMods());
		Map<String, ModInfo> standardModsByPath = modsByPath(input.standardMods());
		Set<String> listedPins = listedPins(input);
		boolean switchesPack = input.installedManifest() != null
				&& !input.installedManifest().modpackId.equals(target.modpackId);
		Function<String, InstanceTree.TrackedFile> priorGameDir = session.byFile(
				input.selection() == null || input.selection().priorGameDir() == null ? Map.of()
						: input.selection().priorGameDir());
		// The target may respell a deselected path; a pack never ships two names one folds to, so the folded name is the path.
		Set<String> deselectedKeys = new HashSet<>();
		if (input.selection() != null) {
			for (String path : input.selection().deselectedPaths()) deselectedKeys.add(PathFold.key(path));
		}
		// The player's own file comes back only when the player leaves the path, by switching packs or deselecting its group; a path the pack dropped or moved away is just dropped.
		Function<String, InstanceTree.TrackedFile> baselines = path -> switchesPack
				|| deselectedKeys.contains(PathFold.key(path)) ? priorGameDir.apply(path) : null;
		Set<String> baselineObjects = input.selection() == null ? Set.of()
				: input.selection().availableBaselineObjects();
		planArchivedLocalMods(input, standardModsByPath, session);
		planInstalledRemovals(
				input, targetItems, installedItems, baselines, baselineObjects, listedPins, standardModsByPath,
				session);
		if (installedLedger != null) {
			planLedgerCleanup(
					installedLedger, installedItems.keySet(), targetItems.keySet(), baselines, baselineObjects,
					switchesPack, listedPins, standardModsByPath, session);
		}
		if (!(installedLedger == null && input.existingMods().keepExisting())) {
			planServerKnownCleanup(
					ledger.tombstonesSince(installedLedger, targetItems.keySet()), listedPins, standardModsByPath,
					session);
		}
		if (input.installedManifest() != null
				&& !Objects.equals(input.installedManifest().selectedGroups, target.selectedGroups)) {
			session.restart(RestartReason.CHANGED_GROUP_SELECTION);
		}
		if (input.installedManifest() == null || isSelectionChange(input.selection(), target.modpackId)) {
			session.restart(RestartReason.SELECTED_MODPACK);
		}
		Set<String> liveCopyPaths = new HashSet<>(input.forceCopyServicePaths());
		for (var entry : targetItems.entrySet()) {
			if (entry.getValue().editable) liveCopyPaths.add(entry.getKey());
		}
		Set<String> protectedIds = PinnedMods
				.protectedIds(listedPins, input.standardMods().stream().map(ModInfo::ids).toList());
		planTargetInstalls(input, targetItems, liveCopyPaths, protectedIds, targetModsByPath, session);
		// Duplicate disposition must precede nested-copy planning so a candidate's colliders are judged against
		// the plan that already decided the fate of the standard roots they collide with.
		planDuplicates(target.modpackId, input.targetMods(), input.standardMods(), liveCopyPaths, session, listedPins);
		List<NestedCopy> generatedCopies = survivingNestedCandidates(input.nestedCandidates(), session).stream()
				.map(NestedCandidate::copy)
				.sorted(Comparator.comparing(NestedCopy::relativePath))
				.toList();
		planNestedCopies(input.previousNestedCopies(), generatedCopies, session);
		inheritOwed(
				input.owed(), targetItems.keySet(), path -> pinnedLiveMod(listedPins, standardModsByPath, path),
				session);
		return session.finalState(
				target.modpackId, packTarget, input.plannedClientConfig(), input.files(), targetItems, ledger, false,
				path -> null);
	}

	/**
	 * The one step every planner entry ends its own decisions with: an owed delete of a file this plan neither ships nor
	 * already decides carries over while the path still holds the bytes it was planned to remove, so no stacked action
	 * leaves it behind. An owed install needs no carrying: the plan decides its path from the target either way.
	 */
	private static void inheritOwed(Owed owed, Set<String> shipped, Predicate<String> pinned, PlanningSession session) {
		for (FileEdit operation : owed.operations()) {
			if (operation.after() != null || operation.expectedExistingHash() == null
					|| operation.root() != Root.GAME_DIR) {
				continue;
			}
			FileKey key = new FileKey(operation.root(), LogicalPath.normalize(operation.relativePath()));
			if (shipped.contains(key.relativePath()) || session.hasOperation(key)) continue;
			FileState state = session.projected(key);
			if (state == null || !state.regularFile() || !hashesEqual(state.sha1(), operation.expectedExistingHash())) {
				continue;
			}
			if (pinned.test(key.relativePath())) continue;
			session.delete(key, state.sha1());
			noteStandardModsMutation(key, true, session);
		}
	}

	/**
	 * Removes installed content the target no longer ships: its projection entry and its player-edited live copy, which
	 * gives way to the player's own file {@code baselines} gives back for it, if any - unless a pin keeps the live jar.
	 */
	private static void planInstalledRemovals(
			Input input,
			Map<String, ModpackContentItem> targetItems,
			Map<String, ModpackContentItem> installedItems,
			Function<String, InstanceTree.TrackedFile> baselines,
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
			FileState previousOverlay = input.selection() == null || !entry.getValue().editable ? null
					: input.selection().installedEdit(entry.getValue());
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
			FileState overlay = item.editable ? input.targetOverlay().intent(relative, item.sha1, item.size) : null;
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

	private static void planArchivedLocalMods(
			Input input,
			Map<String, ModInfo> standardModsByPath,
			PlanningSession session) {
		if (input.installedManifest() != null
				&& input.installedManifest().modpackId.equals(input.targetManifest().modpackId)) {
			if (!input.existingMods().archived().isEmpty()) {
				throw new IllegalArgumentException(
						"Local-mod consent cannot be used for the installed pack's own update");
			}
			return;
		}
		Set<String> listedPins = listedPins(input);
		for (String relative : input.existingMods().archived()) {
			Path path = Path.of(relative);
			if (path.getNameCount() != 2 || !path.getName(0).toString().equals(ModpackPathPolicy.MODS_ROOT)) {
				throw new IllegalArgumentException(
						"First-install consent path must be a direct mods child: " + relative);
			}
			if (pinnedLiveMod(listedPins, standardModsByPath, relative)) continue;
			FileKey key = new FileKey(Root.GAME_DIR, relative);
			FileState current = session.projected(key);
			// The folder moved since the review: the path no longer holds a file, and the answer has nothing to move.
			if (current == null || !current.regularFile() || !HashUtils.isSha1(current.sha1())) continue;
			session.preserve(key, PreservationProof.PLAYER_CONSENT);
			session.delete(key, current.sha1());
			session.restart(RestartReason.REMOVED_LOCAL_MODS);
		}
	}

	private static ChangeSet consequences(
			List<FileEdit> operations,
			Map<FileKey, FileState> originalFiles,
			Map<String, ModpackContentItem> targetFiles,
			OwnershipLedger ledger,
			Set<RestartReason> restartReasons,
			boolean removal,
			Function<String, InstanceTree.TrackedFile> priorGameDir,
			UnaryOperator<FileKey> file) {
		Set<FileKey> operated = operations.stream()
				.map(operation -> file.apply(new FileKey(operation.root(), operation.relativePath())))
				.collect(Collectors.toSet());
		List<ChangeSet.Change> changes = new ArrayList<>();
		for (FileEdit operation : operations) {
			FileKey key = new FileKey(operation.root(), operation.relativePath());
			FileState before = originalFiles.get(key);
			ModpackContentItem after = targetFiles.get(operation.relativePath());
			OwnershipLedger.Entry ownership = ledger.entries().get(operation.relativePath());
			boolean deleted = operation.after() == null;
			ChangeSet.Kind kind;
			if (deleted) {
				kind = ChangeSet.Kind.REMOVED;
			} else if (before == null || !before.regularFile()) {
				kind = ChangeSet.Kind.ADDED;
			} else {
				kind = ChangeSet.Kind.MODIFIED;
			}
			String beforeHash = before == null || !HashUtils.isSha1(before.sha1()) ? null : before.sha1();
			String afterHash = deleted ? null : operation.expectedHash();
			String contentKind = after == null ? null : ModpackContentType.kindForPath(after.file);
			List<String> featureIds = ownership == null ? List.of() : List.copyOf(ownership.historicalGroupIds());
			long size;
			if (deleted) {
				size = before == null ? 0 : Math.max(0, before.size());
			} else {
				size = operation.expectedSize();
			}
			Long beforeSize = kind != ChangeSet.Kind.REMOVED && before != null && before.regularFile()
					? Math.max(0, before.size())
					: null;
			changes.add(
					new ChangeSet.Change(
							operation.relativePath(), kind,
							List.of(
									new ChangeSet.Occurrence(
											operation.root().name(), operation.relativePath(), size, beforeSize,
											beforeHash, afterHash, contentKind, featureIds, List.of()))));
		}
		Set<String> targetPaths = targetFiles.keySet();
		for (OwnershipLedger.Entry ledgerEntry : ledger.entries().values()) {
			if (!removal && targetPaths.contains(ledgerEntry.logicalPath())) continue;
			Optional<FileKey> optionalKey = managedCleanupKey(ledgerEntry.logicalPath());
			if (optionalKey.isEmpty()) continue;
			FileKey key = optionalKey.get();
			FileState current = originalFiles.get(key);
			if (current == null || operated.contains(file.apply(key))) continue;
			if (removal && matches(current, priorGameDir.apply(ledgerEntry.logicalPath()))) continue;
			ChangeSet.Kind kind;
			if (!current.regularFile()) {
				kind = ChangeSet.Kind.UNSAFE;
			} else if (!HashUtils.isSha1(current.sha1()) || current.size() < 0) {
				kind = ChangeSet.Kind.PRESERVED_UNAVAILABLE;
			} else if (!owned(ledgerEntry, current.sha1(), current.size())) {
				kind = ChangeSet.Kind.PRESERVED_CHANGED;
			} else {
				kind = removal ? ChangeSet.Kind.PRESERVED_UNAVAILABLE : ChangeSet.Kind.PRESERVED_OUTSIDE;
			}
			String beforeHash = HashUtils.isSha1(current.sha1()) ? current.sha1() : null;
			changes.add(
					new ChangeSet.Change(
							key.relativePath(), kind,
							List.of(
									new ChangeSet.Occurrence(
											key.root().name(), key.relativePath(), Math.max(0, current.size()), null,
											beforeHash, null, null, List.copyOf(ledgerEntry.historicalGroupIds()),
											List.of()))));
		}
		List<ChangeSet.Effect> effects = restartReasons.stream()
				.map(reason -> ChangeSet.Effect.restart(reason.name()))
				.toList();
		return ChangeSet.of(changes, effects);
	}

	private static boolean matches(FileState current, InstanceTree.TrackedFile prior) {
		return prior != null && current.regularFile() && prior.size() == current.size()
				&& prior.sha1().equalsIgnoreCase(current.sha1());
	}

	private static void planLedgerCleanup(
			OwnershipLedger ledger,
			Set<String> installedPaths,
			Set<String> targetPaths,
			Function<String, InstanceTree.TrackedFile> baselines,
			Set<String> baselineObjects,
			boolean preserveReplacedBytes,
			Set<String> listedPins,
			Map<String, ModInfo> standardModsByPath,
			PlanningSession session) {
		for (OwnershipLedger.Entry entry : ledger.entries().values()) {
			if (!installedPaths.contains(entry.logicalPath()) || targetPaths.contains(entry.logicalPath())) continue;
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
			InstanceTree.TrackedFile prior,
			Set<String> baselineObjects,
			PlanningSession session) {
		if (originalLost(prior, baselineObjects)) return;
		if (prior != null) session.install(liveKey, prior.sha1(), prior.size(), copyHash);
		else session.delete(liveKey, copyHash);
		noteStandardModsMutation(liveKey, prior == null, session);
	}

	/** The player had a file here but the store can no longer give it back, so the copy on disk is all that is left of it and stays. */
	private static boolean originalLost(InstanceTree.TrackedFile prior, Set<String> baselineObjects) {
		return prior != null && !baselineObjects.contains(prior.sha1());
	}

	private static boolean restoreOwnedLiveFile(
			FileKey key,
			FileState state,
			InstanceTree.TrackedFile prior,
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
		if (key.root() != Root.GAME_DIR || !ModpackPathPolicy.isModPath(key.relativePath())) return;
		session.restart(deleted ? RestartReason.REMOVED_STANDARD_MODS : RestartReason.CORRECTED_FILE_LOCATIONS);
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

	private static boolean isSelectionChange(SelectionContext selection, String targetModpackId) {
		return selection != null && selection.previousModpackId() != null && !selection.previousModpackId().isBlank()
				&& !selection.previousModpackId().equals(targetModpackId);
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

	/** Whether the challenger beats the incumbent on version, with a lexicographically smaller path breaking ties. */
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
			if (winner != null) duplicates.put(standard, winner);
		}
		Set<ModInfo> keep = new HashSet<>();
		for (ModInfo standard : sortedStandard) {
			if (!duplicates.containsKey(standard)) addDependencies(standard, sortedStandard, keep);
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
			// The live copy is byte-identical to the pack's own mod: the projection serves the same bytes, so the
			// redundant copy just goes - nothing of the player's to preserve and no conflict to ask about.
			boolean identicalRedundant = !keepStandard && oldKey.equals(targetKey)
					&& standard.sha1().equalsIgnoreCase(target.sha1());
			if (!identicalRedundant && (!oldKey.equals(targetKey) || !keepStandard || !targetAlreadyMatches)) {
				session.conflicts().add(conflict(modpackId, targetPath, target, standardPath, standard));
			}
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

	private static boolean owned(OwnershipLedger.Entry entry, FileState state) {
		return entry != null && state != null && owned(entry, state.sha1(), state.size());
	}

	private static boolean owned(OwnershipLedger.Entry entry, String hash, long size) {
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

	/**
	 * The mutable accumulator for one planning run. Every decision immediately updates the row map, so projected state is
	 * derived from the rows instead of being kept in parallel. Spellings the observation proved to name one file are that
	 * one file with one decision, named by the spelling that decided it last; every other spelling is a file of its own.
	 */
	static final class PlanningSession {
		private final Map<FileKey, FileKey> sameFiles;
		private final Map<FileKey, FileState> observed = new HashMap<>();
		private final Map<FileKey, FileKey> names = new HashMap<>();
		private final Map<FileKey, FileEdit> edits = new HashMap<>();
		private final Map<FileKey, Preserve> preservations = new HashMap<>();
		private final EnumSet<RestartReason> restartReasons = EnumSet.noneOf(RestartReason.class);
		private final List<Conflict> conflicts = new ArrayList<>();

		private record Preserve(FileKey spelling, PreservationProof proof) {}

		PlanningSession(Map<FileKey, FileState> files, Map<FileKey, FileKey> sameFiles) {
			this.sameFiles = sameFiles;
			for (FileKey key : files.keySet().stream().sorted(FileKey.ORDER).toList()) {
				if (names.putIfAbsent(file(key), key) == null) observed.put(file(key), files.get(key));
			}
		}

		private FileKey file(FileKey key) {
			return sameFiles.getOrDefault(key, key);
		}

		/** Game-directory rows by path, found under any spelling of their file. */
		<T> Function<String, T> byFile(Map<String, T> rows) {
			Map<FileKey, T> byFile = new HashMap<>();
			new TreeMap<>(rows).forEach((path, row) -> byFile.putIfAbsent(file(new FileKey(Root.GAME_DIR, path)), row));
			return path -> byFile.get(file(new FileKey(Root.GAME_DIR, path)));
		}

		FileState projected(FileKey key) {
			FileEdit edit = edits.get(file(key));
			return edit != null ? state(edit.after()) : observed.get(file(key));
		}

		boolean has(FileKey key) {
			return projected(key) != null;
		}

		boolean hasOperation(FileKey key) {
			return edits.containsKey(file(key));
		}

		Set<FileKey> projectedKeys() {
			Set<FileKey> keys = new LinkedHashSet<>();
			for (FileKey canonical : names.keySet()) {
				if (projected(canonical) != null) keys.add(names.get(canonical));
			}
			return Collections.unmodifiableSet(keys);
		}

		/** Every decision that moves bytes, projection rows included: the display projection still names a generation advance. */
		List<FileEdit> work() {
			return edits.values().stream().filter(FileEdit::hasWork).sorted(FileEdit.ORDER).toList();
		}

		List<Conflict> conflicts() {
			return conflicts;
		}

		void restart(RestartReason reason) {
			restartReasons.add(reason);
		}

		void preserve(FileKey key, PreservationProof proof) {
			preservations.put(file(key), new Preserve(key, proof));
		}

		void install(FileKey key, String hash, long size) {
			install(key, hash, size, null);
		}

		void install(FileKey key, String hash, long size, String expectedExistingHash) {
			FileKey canonical = file(key);
			FileEdit previous = edits.get(canonical);
			String expected = expectedExistingHash;
			if (expected == null && key.root() == Root.GAME_DIR) expected = expectedExistingHash(key);
			edits.put(
					canonical,
					new FileEdit(
							key.root(), key.relativePath(),
							previous != null ? previous.before() : existingContent(key, expected),
							new Content(hash, size),
							previous != null ? previous.beforeKnown() : knownBaseline(key, expected),
							previous == null ? null : previous.preservation(),
							previous == null ? null : previous.generatedCopy(), null));
			names.put(canonical, key);
		}

		/**
		 * A physical delete names the bytes it removes. A path absent before this plan (missing, or a tombstone) is already at
		 * its destination and gets no operation; a present one without a known hash keeps its baseline-less delete, which
		 * the commit's validation refuses loudly.
		 */
		void delete(FileKey key, String expectedHash) {
			FileKey canonical = file(key);
			String expected = expectedHash != null ? expectedHash : expectedExistingHash(key);
			if (expected == null && key.root() != Root.PROJECTION && absentBefore(key)) {
				edits.remove(canonical);
				if (!observed.containsKey(canonical)) names.remove(canonical);
				return;
			}
			FileEdit previous = edits.get(canonical);
			edits.put(
					canonical,
					new FileEdit(
							key.root(), key.relativePath(),
							previous != null ? previous.before() : existingContent(key, expected), null,
							previous != null ? previous.beforeKnown() : knownBaseline(key, expected),
							previous == null ? null : previous.preservation(),
							previous == null ? null : previous.generatedCopy(), null));
			names.put(canonical, key);
		}

		/** A baseline is known absent only when the observation really held nothing there; an unhashable present file is unknown. */
		private boolean knownBaseline(FileKey key, String expected) {
			return expected != null || absentBefore(key);
		}

		/** Marks the plan row for one generated copy; a copy already at its destination still enters the generated-copy index. */
		void generated(FileKey key, String hash, long size) {
			FileKey canonical = file(key);
			FileEdit edit = edits.get(canonical);
			if (edit != null) {
				edits.put(canonical, edit.generated());
				return;
			}
			FileState state = observed.get(canonical);
			if (state == null || !matches(state, hash, size)) return;
			edits.put(
					canonical,
					new FileEdit(
							key.root(), key.relativePath(), new Content(hash, state.size()), new Content(hash, size),
							Boolean.TRUE, null, Boolean.TRUE, null));
			names.put(canonical, key);
		}

		private boolean absentBefore(FileKey key) {
			FileState existing = observed.get(file(key));
			return existing == null || !existing.regularFile();
		}

		private String expectedExistingHash(FileKey key) {
			FileEdit previous = edits.get(file(key));
			if (previous != null) return previous.expectedExistingHash();
			FileState existing = observed.get(file(key));
			return existing != null && existing.regularFile() ? existing.sha1() : null;
		}

		private Content existingContent(FileKey key, String hash) {
			if (hash == null) return null;
			FileState state = observed.get(file(key));
			return new Content(
					hash, state != null && state.regularFile() && hashesEqual(state.sha1(), hash) ? state.size() : -1);
		}

		/** The canonical plan: one row per file, the review consequences derived from the work rows, and the sorted relations. */
		UpdatePlan finalState(
				String modpackId,
				PackTarget packTarget,
				ClientConfigFieldsV3 plannedClientConfig,
				Map<FileKey, FileState> originalFiles,
				Map<String, ModpackContentItem> targetItems,
				OwnershipLedger ledger,
				boolean removal,
				Function<String, InstanceTree.TrackedFile> priorGameDir) {
			List<FileEdit> rows = names.entrySet()
					.stream()
					.sorted(Comparator.comparing(Map.Entry::getValue, FileKey.ORDER))
					.map(entry -> {
						FileKey key = entry.getValue();
						FileEdit decision = edits.get(entry.getKey());
						Content before = decision != null ? decision.before()
								: existingContent(entry.getKey(), observedHash(entry.getKey()));
						Preserve preserve = preservations.get(entry.getKey());
						PreservationProof proof = preserve != null && preserve.spelling().equals(key) ? preserve.proof()
								: null;
						return new FileEdit(
								key.root(), key.relativePath(), before, content(projected(entry.getKey())),
								decision == null || decision.beforeKnown(), proof,
								decision != null && decision.generatedCopy(), null);
					})
					.toList();
			return new UpdatePlan(
					modpackId, packTarget, rows, plannedClientConfig, restartReasons,
					conflicts.stream().sorted(Comparator.comparing(Conflict::conflictId)).toList(),
					consequences(
							work(), originalFiles, targetItems, ledger, restartReasons, removal, priorGameDir,
							this::file));
		}

		private String observedHash(FileKey key) {
			FileState state = observed.get(key);
			return state != null && state.regularFile() ? state.sha1() : null;
		}

		private static FileState state(Content content) {
			return content == null ? null : new FileState(content.sha1(), content.size(), true);
		}

		private static Content content(FileState state) {
			return state == null || !state.regularFile() ? null : new Content(state.sha1(), state.size());
		}
	}

	private static boolean matches(FileState state, String hash, long size) {
		return state != null && state.regularFile() && state.size() == size && hashesEqual(state.sha1(), hash);
	}

	private static boolean hashesEqual(String first, String second) {
		return first != null && second != null && first.equalsIgnoreCase(second);
	}

	private static boolean intersects(Set<String> first, Set<String> second) {
		return first.stream().anyMatch(second::contains);
	}

	private static Set<String> listedPins(Input input) {
		return input.plannedClientConfig() == null ? Set.of()
				: PinnedMods.index(input.plannedClientConfig().pinnedModIds);
	}

	private static Set<String> lowercase(Collection<String> values) {
		Set<String> normalized = new LinkedHashSet<>();
		if (values != null) {
			for (String value : values) {
				if (value != null) normalized.add(value.toLowerCase(Locale.ROOT));
			}
		}
		return Collections.unmodifiableSet(normalized);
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
