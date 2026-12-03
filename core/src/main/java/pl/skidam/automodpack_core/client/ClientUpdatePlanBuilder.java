package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.util.*;
import java.util.HexFormat;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.launchers.PrismMeta;
import pl.skidam.automodpack_core.loader.FileInspection;
import pl.skidam.automodpack_core.loader.GeneratedBundle;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.loader.NestedConflicts;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientOverlaySnapshot;
import pl.skidam.automodpack_core.update.ClientProjectionView;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.GeneratedCopyState;
import pl.skidam.automodpack_core.update.InstanceTree;
import pl.skidam.automodpack_core.update.PlannedAgainst;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePlanner;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.JarUtils;
import pl.skidam.automodpack_core.utils.PathFold;
import pl.skidam.automodpack_core.utils.VerifiedFileTransfer;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * Builds client update plans in two phases.
 *
 * <p>
 * <strong>Inspection</strong> observes the live game directory, overlays and projection, and produces the plan via
 * {@link UpdatePlanner}: {@link #buildPlan} and {@link #prepareRemoval}. Inspection never edits live, overlay or
 * vault state; it only fills the content-addressed object store with verified content-identical copies and hashes
 * files into the shared metadata cache.
 * </p>
 *
 * <p>
 * <strong>Reconciliation</strong> is the explicit mutating counterpart, {@link #reconcileEditableState}: it deletes
 * superseded overlay files, checkpoints drifted-file resets into the state history, rewrites
 * overlay tombstones, and silently resets drifted server-owned non-mod files. Callers run it immediately before
 * {@link #buildPlan} so the plan observes post-reconciliation state.
 * </p>
 *
 * <p>
 * {@link #prepareRemoval} still runs reconciliation internally at its historical point, because its baseline
 * availability check must observe pre-reconciliation object-store state while its file inspection must observe
 * post-reconciliation state; that ordering makes an external split a behavior change, so the side effect stays,
 * explicitly named and documented.
 * </p>
 *
 * <p>
 * The only other durable client mutation point is UpdateCommit applying the reviewed plan (plus the
 * state history and CAS helpers it drives under the mutation lock).
 * </p>
 */
final class ClientUpdatePlanBuilder {
	private static final Logger LOGGER = LogManager.getLogger(ClientUpdatePlanBuilder.class);

	private final ClientStorage storage;
	private final ModpackLoaderService modpackLoader;
	private final String loaderType;
	private final BiPredicate<String, String> launcherVersionKnown;

	ClientUpdatePlanBuilder(ClientStorage storage, ModpackLoaderService modpackLoader, String loaderType) {
		this(storage, modpackLoader, loaderType, PrismMeta::isVersionResolvable);
	}

	/** {@code launcherVersionKnown}: whether the launcher's meta server resolves a component version, the one network question planning asks. */
	ClientUpdatePlanBuilder(ClientStorage storage, ModpackLoaderService modpackLoader, String loaderType, BiPredicate<String, String> launcherVersionKnown) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.modpackLoader = Objects.requireNonNull(modpackLoader, "modpackLoader");
		this.loaderType = Objects.requireNonNull(loaderType, "loaderType");
		this.launcherVersionKnown = Objects.requireNonNull(launcherVersionKnown, "launcherVersionKnown");
	}

	record Input(SelectedModpackTarget selectedTarget, ConnectionJsons.ConnectionInfo connectionInfo,
			ClientConfigJsons.ClientConfigFieldsV3 currentConfig, ExistingMods existingMods) {
		Input {
			Objects.requireNonNull(selectedTarget, "selectedTarget");
			Objects.requireNonNull(currentConfig, "currentConfig");
			existingMods = existingMods == null ? ExistingMods.NONE : existingMods;
		}

		Input(SelectedModpackTarget selectedTarget, ConnectionJsons.ConnectionInfo connectionInfo, ClientConfigJsons.ClientConfigFieldsV3 currentConfig) {
			this(selectedTarget, connectionInfo, currentConfig, ExistingMods.NONE);
		}

		/** The target's flat manifest, a validated component of the selected target rather than a separately carried copy. */
		ModpackJsons.ModpackContentFields target() {
			return selectedTarget.flatTarget();
		}
	}

	record PreparedPlan(UpdatePlan plan, Map<UpdatePlan.FileKey, UpdatePlan.FileState> originalFiles, Map<String, UpdatePlan.FileState> unownedLocalMods, String overlayDigest,
			PlannedAgainst plannedAgainst) {
		PreparedPlan {
			originalFiles = Map.copyOf(originalFiles);
			unownedLocalMods = Map.copyOf(unownedLocalMods);
			if (!HashUtils.isCanonicalSha1(overlayDigest)) throw new IllegalArgumentException("Prepared overlay digest is invalid");
			plannedAgainst = Objects.requireNonNull(plannedAgainst, "plannedAgainst");
		}
	}

	record RemovalPreparation(UpdatePlan plan, ModpackJsons.ModpackContentFields installed,
			Map<String, InstanceTree.TrackedFile> priorGameDir, SelectionIntent expectedPriorIntent, ClientConfigJsons.ClientConfigFieldsV3 currentConfig,
			ClientConfigJsons.ClientConfigFieldsV3 plannedConfig, Map<UpdatePlan.FileKey, UpdatePlan.FileState> files, PlannedAgainst plannedAgainst) {
		RemovalPreparation {
			files = Map.copyOf(files);
			plannedAgainst = Objects.requireNonNull(plannedAgainst, "plannedAgainst");
		}
	}

	private record AvailablePreInstall(Map<String, InstanceTree.TrackedFile> priorGameDir, Set<String> objectHashes) {}

	/** Inspection phase: observes live, overlay and projection state and produces the plan; expects {@link #reconcileEditableState} to have run already. */
	PreparedPlan buildPlan(Input input, ClientProjectionView projectionView, FileCache cache, ModFileCache modCache) throws IOException {
		ClientProjectionView.Snapshot projection = projectionView.snapshot(cache);
		ClientConfigJsons.ClientConfigFieldsV3 expectedClientConfig = TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
				.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
		ClientConfigJsons.ClientConfigFieldsV3 logicalConfig = projectionView.logicalConfig(input.currentConfig(), expectedClientConfig);
		ModpackJsons.ModpackContentFields installed = projection.target();
		Map<String, ClientOverlaySnapshot> overlaySnapshots = new HashMap<>();
		ClientOverlaySnapshot targetOverlay = storage.overlaySnapshot(input.target().modpackId, cache);
		overlaySnapshots.put(input.target().modpackId, targetOverlay);
		UpdatePlanner.SelectionContext selection = selectionContext(projection, input.selectedTarget(), cache, overlaySnapshots);
		GeneratedCopyState previousGeneratedState = installed == null ? null : projection.generatedCopies();
		Map<UpdatePlan.FileKey, UpdatePlan.FileState> files = inspectFiles(input.target(), installed, selection, projection,
				previousGeneratedState == null ? List.of() : previousGeneratedState.nestedCopies(), cache, overlaySnapshots);
		ActiveModInspection activeMods = inspectActiveMods(input.target(), projection, cache, modCache);
		List<NestedConflicts.StandardRoot> standardRoots = standardRoots(storage, cache, modCache);
		List<UpdatePlan.ModInfo> standardMods = new ArrayList<>();
		for (NestedConflicts.StandardRoot root : standardRoots)
			standardMods.add(new UpdatePlan.ModInfo(root.logicalPath(), root.mod().hash(), Files.size(root.mod().path()), root.mod().version(), root.mod().IDs(), root.mod().deps()));
		List<UpdatePlan.NestedCopy> previousCopies = previousGeneratedState == null ? List.of() : previousGeneratedState.nestedCopies();
		List<UpdatePlanner.NestedCandidate> nestedCandidates = inspectNestedCopies(cache, activeMods.targetMods(), activeMods.packRoots(), standardRoots, previousCopies,
				activeMods.forceCopyServices());
		ClientConfigJsons.ClientConfigFieldsV3 plannedConfig = input.connectionInfo() == null || !input.connectionInfo().isComplete()
				? ModpackUtils.planCachedModpackSelection(input.target().modpackId, logicalConfig)
				: ModpackUtils.planModpackSelection(input.target().modpackId, input.connectionInfo(), logicalConfig);

		UpdatePlan plan = UpdatePlanner.plan(new UpdatePlanner.Input(installed, input.target(), files, activeMods.forceCopyServices(), activeMods.targetMods(), standardMods,
				previousCopies, nestedCandidates, selection, plannedConfig, input.existingMods(), projection.owed(), sameFiles(files, input.target().modpackId)));
		requireFileSlots(plan);
		UpdatePlan planned = withSwitchConsequences(plan, LauncherVersionSwapper.Versions.advertisedBy(input.target()), projection, logicalConfig.syncVersions);
		return new PreparedPlan(planned, files, UnownedLocalMods.of(storage, installed, files, planned, standardMods, input.currentConfig()), targetOverlay.digest(),
				new PlannedAgainst(expectedClientConfig, installed == null ? null : installed.ownershipLedger));
	}

	/**
	 * Refuses a pack this client cannot run, plans the launcher-metadata switch (with its restart demand) when it can, and
	 * marks the manual switches. Every action plans on top of the result of the ones before it: each version the pack
	 * leaves blank is the one an owed switch still lands, and a switch that ends up the owed one is carried on as it was
	 * planned, so a removal, a deactivation, or a pack advertising no versions needs no launcher or network check.
	 */
	private UpdatePlan withSwitchConsequences(UpdatePlan plan, LauncherVersionSwapper.Versions advertised, ClientProjectionView.Snapshot projection, boolean syncVersions)
			throws IOException {
		LauncherVersionSwapper.Switch owed = projection.owedLauncherSwitch();
		LauncherVersionSwapper.Versions target = LauncherVersionSwapper.Versions.merge(advertised, owed == null ? null : owed.versions());
		if (target == null) return plan;
		if (owed != null && target.equals(owed.versions())) return plan.withLauncherSwitch(owed);
		BiPredicate<String, String> versionKnown = (uid, version) -> owed != null && owed.vouchesFor(uid, version) || launcherVersionKnown.test(uid, version);
		LauncherVersionSwapper.SwitchPlan switchPlan = LauncherVersionSwapper.planSwitch(target.loader(), target.loaderVersion(), target.mcVersion(), syncVersions, loaderType, Environment.current().mcVersion(),
				LauncherVersionSwapper.detect(storage.gameDirectory()), versionKnown);
		if (switchPlan.refused()) throw new IOException(switchPlan.refusedReason());
		if (!switchPlan.required()) return plan;
		if (switchPlan.manual()) return plan.withRestartReason(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH);
		return plan.withLauncherSwitch(new LauncherVersionSwapper.Switch(switchPlan.axes(), target));
	}

	RemovalPreparation prepareRemoval() throws Exception {
		ClientProjectionView projectionView = ClientProjectionView.observe(storage);
		ModpackJsons.ModpackContentFields installed = projectionView.target();
		ClientStorageJsons.ClientGenerationStateFields activeState = storage.readActiveState();
		if (activeState == null || installed == null) throw new IOException("Active modpack generation state is missing");
		ClientConfigJsons.ClientConfigFieldsV3 expectedClientConfig = TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
				.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
		ClientConfigJsons.ClientConfigFieldsV3 currentConfig = projectionView.logicalConfig(expectedClientConfig, expectedClientConfig);
		ClientConfigJsons.ClientConfigFieldsV3 plannedConfig = currentConfig;
		SelectionIntent expectedPriorIntent = new ClientGenerationStore(storage).appliedSelection(installed.modpackId).orElse(null);

		try (var cache = FileCache.open(storage.fileCacheFile())) {
			AvailablePreInstall availablePreInstall = readAvailablePreInstall(path -> true, cache);
			reconcileEditableState(cache, projectionView, null);
			ClientProjectionView.Snapshot projection = projectionView.snapshot(cache);
			GeneratedCopyState generatedCopies = projection.generatedCopies();
			Map<UpdatePlan.FileKey, UpdatePlan.FileState> files = inspectFiles(installed, installed, null, projection,
					generatedCopies == null ? List.of() : generatedCopies.nestedCopies(), cache,
					Map.of(installed.modpackId, storage.overlaySnapshot(installed.modpackId, cache)));
			UpdatePlan plan = UpdatePlanner.planRemoval(new UpdatePlanner.RemovalInput(installed, availablePreInstall.priorGameDir(), files, availablePreInstall.objectHashes(), generatedCopies, plannedConfig,
					projection.owed(), sameFiles(files, installed.modpackId)));
			requireFileSlots(plan);
			plan = withSwitchConsequences(plan, null, projection, currentConfig.syncVersions);
			return new RemovalPreparation(plan, installed, availablePreInstall.priorGameDir(), expectedPriorIntent, currentConfig, plannedConfig, files,
					new PlannedAgainst(expectedClientConfig, installed.ownershipLedger));
		}
	}

	/**
	 * Every game-directory path the plan names must hold a file or nothing, reached without a symbolic link, exactly as the
	 * commit will require: anything else refuses the plan before a single byte moves.
	 */
	private void requireFileSlots(UpdatePlan plan) throws IOException {
		FileTrees.Confinement confinement = FileTrees.Confinement.under(storage.gameDirectory(), FileTrees.RootTrust.PLAYER_CONFIGURED, storage.playerRedirects());
		for (UpdatePlan.ProjectedFile file : plan.projectedFinalState()) {
			if (file.root() != UpdatePlan.Root.GAME_DIR) continue;
			Path path = confinement.resolve(file.relativePath(), "Pack path");
			if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
				throw new IOException("Pack path is taken by a directory or another non-file, move it away to sync: " + path);
		}
	}

	void populateStoreFromLogicalProjection(Collection<ModpackJsons.ModpackContentFields.ModpackContentItem> items, ClientProjectionView projectionView, FileCache cache) throws IOException {
		populateStoreFromProjection(items, projectionView.snapshot(cache), cache);
	}

	private void populateStoreFromProjection(Collection<ModpackJsons.ModpackContentFields.ModpackContentItem> items, ClientProjectionView.Snapshot projection, FileCache cache) throws IOException {
		populateStoreFromSources(items, cache, item -> projection.sourceCandidates(item.file));
	}

	Set<ModpackJsons.ModpackContentFields.ModpackContentItem> populateStoreFromCachedLocations(Collection<ModpackJsons.ModpackContentFields.ModpackContentItem> items,
			ClientProjectionView projectionView, FileCache cache) throws IOException {
		ClientProjectionView.Snapshot projection = projectionView.snapshot(cache);
		return populateStoreFromSources(items, cache, item -> cachedSourceCandidates(projection, item));
	}

	/** Where a target file may already live on this machine: the projection's sources and the live game file. */
	List<Path> cachedSourceCandidates(ClientProjectionView.Snapshot projection, ModpackJsons.ModpackContentFields.ModpackContentItem item) {
		List<Path> candidates = new ArrayList<>(projection.sourceCandidates(item.file));
		candidates.add(livePath(item));
		return candidates;
	}

	void preparePlanObjects(UpdatePlan plan, ModpackJsons.ModpackContentFields targetManifest, ClientProjectionView projectionView, FileCache cache) throws IOException {
		ClientProjectionView.Snapshot projection = projectionView.snapshot(cache);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> itemsByHash = targetManifest.list.stream()
				.collect(Collectors.toMap(item -> item.sha1.toLowerCase(Locale.ROOT), item -> item, (first, second) -> first));
		for (UpdatePlan.Operation operation : plan.operations()) {
			if (operation.operation() != UpdatePlan.OperationType.INSTALL_OBJECT) continue;
			Path storeFile = storage.objectFile(operation.expectedObjectHash());
			if (FileIntegrity.matchesNamed(storeFile, operation.expectedSize(), operation.expectedObjectHash(), cache)) continue;
			if (operation.root() == UpdatePlan.Root.OVERLAY) {
				Path overlay = storage.overlayFile(targetManifest.modpackId, operation.relativePath());
				if (FileIntegrity.matches(overlay, operation.expectedSize(), operation.expectedObjectHash(), cache)) {
					VerifiedFileTransfer.copyAtomicImmutable(overlay, storeFile, operation.expectedSize(), operation.expectedObjectHash(), cache);
					continue;
				}
				throw new IOException("Required editable overlay object is unavailable: " + operation.expectedObjectHash());
			}
			var item = itemsByHash.get(operation.expectedObjectHash().toLowerCase(Locale.ROOT));
			if (item == null) throw new IOException("Planned CAS object is unavailable: " + operation.expectedObjectHash());
			List<Path> candidates = new ArrayList<>(projection.sourceCandidates(item.file));
			candidates.add(livePath(item));
			if (ClientObjectStore.acquireVerified(storeFile, operation.expectedObjectHash(), operation.expectedSize(), candidates, cache, ClientObjectStore.CorruptObjectPolicy.KEEP).missing())
				throw new IOException("Required object is absent from CAS and verified live locations: " + operation.expectedObjectHash());
		}
	}

	private UpdatePlanner.SelectionContext selectionContext(ClientProjectionView.Snapshot projection, SelectedModpackTarget target, FileCache cache,
			Map<String, ClientOverlaySnapshot> overlaySnapshots) throws IOException {
		ModpackJsons.ModpackContentFields previousManifest = projection.target();
		if (previousManifest == null) return null;
		String previousId = previousManifest.modpackId;
		ClientOverlaySnapshot snapshot = overlaySnapshots.get(previousId);
		if (snapshot == null) {
			snapshot = storage.overlaySnapshot(previousId, cache);
			overlaySnapshots.put(previousId, snapshot);
		}
		Set<String> deselected = deselectedPaths(previousManifest, target);
		Set<String> leavingKeys = new HashSet<>();
		for (String path : deselected) leavingKeys.add(PathFold.key(path));
		boolean switches = !previousId.equals(target.manifest().modpackId());
		// Only a path the player leaves gets its original back, so a plan that leaves nothing never walks the history.
		AvailablePreInstall preInstall = !switches && deselected.isEmpty()
				? new AvailablePreInstall(Map.of(), Set.of())
				: readAvailablePreInstall(path -> switches || leavingKeys.contains(PathFold.key(path)), cache);
		return new UpdatePlanner.SelectionContext(previousId, previousManifest, snapshot.files(), preInstall.priorGameDir(), preInstall.objectHashes(), deselected);
	}

	/**
	 * Paths the target still places in a group the installed selection had and this one does not: the player let go of
	 * them. An installed manifest that recorded no selection lets go of nothing, so its dropped paths are just dropped.
	 */
	private static Set<String> deselectedPaths(ModpackJsons.ModpackContentFields installed, SelectedModpackTarget target) {
		if (installed.selectedGroups == null || !installed.modpackId.equals(target.manifest().modpackId())) return Set.of();
		Set<String> paths = new HashSet<>();
		target.manifest().groups().forEach((groupId, group) -> {
			if (installed.selectedGroups.contains(groupId) && !target.selection().selectedGroups().contains(groupId))
				group.files().keySet().forEach(path -> paths.add(LogicalPath.normalize(path)));
		});
		return paths;
	}

	private AvailablePreInstall readAvailablePreInstall(Predicate<String> leaving, FileCache cache) throws IOException {
		Map<String, InstanceTree.TrackedFile> priorGameDir = StateHistory.priorGameDir(storage, leaving);
		Set<String> availableObjects = new HashSet<>();
		for (InstanceTree.TrackedFile file : priorGameDir.values())
			if (FileIntegrity.matchesNamed(storage.objectFile(file.sha1()), file.size(), file.sha1(), cache)) availableObjects.add(file.sha1());
		return new AvailablePreInstall(priorGameDir, Set.copyOf(availableObjects));
	}

	/**
	 * Reconciles mutable editable client state against the active generation: deletes superseded overlay files,
	 * rewrites overlay tombstones, and silently resets drifted server-owned non-mod files. The instance timeline
	 * already snapshotted live if it was dirty; drift does not add another row. Callers run this immediately before
	 * planning so the plan observes post-reconciliation state.
	 *
	 * @param target
	 *            the modpack the plan will install, used to detect server-side replacements of editable files; {@code null} for removal planning
	 */
	void reconcileEditableState(FileCache cache, ClientProjectionView projectionView, ModpackJsons.ModpackContentFields target) throws IOException {
		ClientProjectionView.Snapshot projection = projectionView.snapshot(cache);
		ModpackJsons.ModpackContentFields activeTarget = projection.target();
		if (activeTarget == null || activeTarget.list == null) return;
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems = new HashMap<>();
		if (target != null && target.list != null) target.list.forEach(item -> targetItems.put(LogicalPath.normalize(item.file), item));
		boolean sameModpackTarget = target != null && target.modpackId.equals(activeTarget.modpackId);
		Set<String> initialDeletedPaths = Set.copyOf(storage.readOverlayState(activeTarget.modpackId).deletedPaths);
		Set<String> deletedPaths = new TreeSet<>(UpdatePlanner.retainedTombstones(initialDeletedPaths, activeTarget));
		boolean[] snapshotted = {false};
		boolean mutated = false;
		for (var item : activeTarget.list) {
			if (!item.editable) {
				mutated |= resetDriftedServerFile(cache, projection, activeTarget, targetItems, item, snapshotted);
				continue;
			}
			Path live = livePath(item);
			Path overlay = storage.overlayFile(activeTarget.modpackId, item.file);
			var targetItem = sameModpackTarget ? targetItems.get(LogicalPath.normalize(item.file)) : null;
			if (!Files.isRegularFile(live, LinkOption.NOFOLLOW_LINKS)) {
				if (projection.matchesPendingGameState(item.file, new UpdatePlan.FileState(null, -1, false))) continue;
				if (targetItem != null && !targetItem.sha1.equalsIgnoreCase(item.sha1)) {
					// The pack replaced the content while the file was removed: the removal intent is spent and the new version comes back.
					if (Files.exists(overlay, LinkOption.NOFOLLOW_LINKS)) {
						snapshotBeforeReconcile(activeTarget, snapshotted);
						Files.deleteIfExists(overlay);
					}
					deletedPaths.remove(LogicalPath.normalize(item.file));
					continue;
				}
				if (Files.exists(overlay, LinkOption.NOFOLLOW_LINKS)) {
					snapshotBeforeReconcile(activeTarget, snapshotted);
					Files.deleteIfExists(overlay);
				}
				deletedPaths.add(LogicalPath.normalize(item.file));
				continue;
			}
			long size = Files.size(live);
			String hash = FileIntegrity.observedHash(live, item.size, item.sha1, cache);
			UpdatePlan.FileState state = new UpdatePlan.FileState(hash, size, true);
			if (projection.matchesPendingGameState(item.file, state)) continue;
			if (item.sha1.equalsIgnoreCase(state.sha1()) && item.size == state.size()) {
				if (Files.exists(overlay, LinkOption.NOFOLLOW_LINKS)) {
					snapshotBeforeReconcile(activeTarget, snapshotted);
					Files.deleteIfExists(overlay);
				}
				deletedPaths.remove(LogicalPath.normalize(item.file));
				continue;
			}
			if (targetItem != null && !targetItem.sha1.equalsIgnoreCase(item.sha1)) {
				// The pack owner replaced the file: leave the player's bytes in place and let the plan install the new
				// server version once; the update entry's captures pin the replaced bytes for the state history.
				if (Files.exists(overlay, LinkOption.NOFOLLOW_LINKS)) {
					snapshotBeforeReconcile(activeTarget, snapshotted);
					Files.deleteIfExists(overlay);
				}
				deletedPaths.remove(LogicalPath.normalize(item.file));
				continue;
			}
			snapshotBeforeReconcile(activeTarget, snapshotted);
			Path object = storage.objectFile(hash);
			if (!FileIntegrity.matchesNamed(object, size, hash, cache)) VerifiedFileTransfer.copyAtomicImmutable(live, object, size, hash, cache);
			VerifiedFileTransfer.copyAtomic(object, overlay, size, hash, cache);
			mutated = true;
			deletedPaths.remove(LogicalPath.normalize(item.file));
		}
		if (!deletedPaths.equals(initialDeletedPaths)) {
			snapshotBeforeReconcile(activeTarget, snapshotted);
			storage.writeOverlayState(activeTarget.modpackId, deletedPaths);
			mutated = true;
		}
		if (mutated) projectionView.invalidateLiveSnapshot();
	}

	private void snapshotBeforeReconcile(ModpackJsons.ModpackContentFields activeTarget, boolean[] snapshotted) throws IOException {
		if (snapshotted[0]) return;
		snapshotted[0] = true;
		Set<InstanceTree.Key> extra = new TreeSet<>(InstanceTree.Key.ORDER);
		for (var item : activeTarget.list) {
			String rel = LogicalPath.normalize(item.file);
			if (item.editable || !ModpackPathPolicy.isActiveCanonicalMod(rel)) extra.add(new InstanceTree.Key(UpdatePlan.Root.GAME_DIR, "", rel));
		}
		StateHistory.snapshotIfDirty(storage, extra, ClientStateJournal.Kind.LIVE, activeTarget.modpackId, "before-reconcile");
	}

	/** A drifted file the pack owns: the drifted bytes are acquired for the state history and the live file gets the pack version back, without a review. */
	private UpdatePlan.FileState resetDriftedFile(FileCache cache, ModpackJsons.ModpackContentFields.ModpackContentItem item, Path live, UpdatePlan.FileState drift) throws IOException {
		long packSize = item.size;
		Path object = storage.objectFile(item.sha1);
		if (!FileIntegrity.matchesNamed(object, packSize, item.sha1, cache)) {
			LOGGER.warn("Pack version is unavailable locally; keeping the drifted file in place: {}", item.file);
			return null;
		}
		Path driftObject = storage.objectFile(drift.sha1());
		if (!FileIntegrity.matchesNamed(driftObject, drift.size(), drift.sha1(), cache)) VerifiedFileTransfer.copyAtomicImmutable(live, driftObject, drift.size(), drift.sha1(), cache);
		VerifiedFileTransfer.copyAtomic(object, live, packSize, item.sha1, cache);
		return new UpdatePlan.FileState(item.sha1, packSize, true);
	}

	/** Silently resets client-side drift of an unchanged server-provided non-mod file so it never becomes an update prompt; the server changing the file stays a reviewable update. Returns whether a reset happened. */
	private boolean resetDriftedServerFile(FileCache cache, ClientProjectionView.Snapshot projection, ModpackJsons.ModpackContentFields activeTarget,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems, ModpackJsons.ModpackContentFields.ModpackContentItem item, boolean[] snapshotted)
			throws IOException {
		if (targetItems.isEmpty()) return false;
		String relative = LogicalPath.normalize(item.file);
		var targetItem = targetItems.get(relative);
		if (targetItem == null || !targetItem.sha1.equalsIgnoreCase(item.sha1) || ModpackPathPolicy.isActiveCanonicalMod(relative)) return false;
		Path live = livePath(item);
		if (!Files.isRegularFile(live, LinkOption.NOFOLLOW_LINKS)) return false;
		long packSize = item.size;
		long size = Files.size(live);
		if (size == packSize && FileIntegrity.matchesNamed(live, packSize, item.sha1, cache)) return false;
		UpdatePlan.FileState state = new UpdatePlan.FileState(cache.getOrComputeHash(live), size, true);
		if (projection.matchesPendingGameState(item.file, state)) return false;
		if (state.sha1().equalsIgnoreCase(item.sha1) && packSize == state.size()) return false;
		snapshotBeforeReconcile(activeTarget, snapshotted);
		return resetDriftedFile(cache, item, live, state) != null;
	}

	private Path livePath(ModpackJsons.ModpackContentFields.ModpackContentItem item) {
		return storage.gameDirectory().resolve(LogicalPath.normalize(item.file));
	}

	private Set<ModpackJsons.ModpackContentFields.ModpackContentItem> populateStoreFromSources(Collection<ModpackJsons.ModpackContentFields.ModpackContentItem> items, FileCache cache,
			Function<ModpackJsons.ModpackContentFields.ModpackContentItem, List<Path>> sourceResolver) throws IOException {
		Set<ModpackJsons.ModpackContentFields.ModpackContentItem> stillMissing = new HashSet<>();
		if (items == null || items.isEmpty()) return stillMissing;
		for (var item : items) {
			if (ClientObjectStore.acquireVerified(storage.objectFile(item.sha1), item.sha1, item.size, sourceResolver.apply(item), cache, ClientObjectStore.CorruptObjectPolicy.KEEP).missing())
				stillMissing.add(item);
		}
		return stillMissing;
	}

	private Map<UpdatePlan.FileKey, UpdatePlan.FileState> inspectFiles(ModpackJsons.ModpackContentFields target, ModpackJsons.ModpackContentFields installed,
			UpdatePlanner.SelectionContext selection, ClientProjectionView.Snapshot projection, List<UpdatePlan.NestedCopy> previousGeneratedCopies, FileCache cache,
			Map<String, ClientOverlaySnapshot> overlaySnapshots) throws IOException {
		Map<UpdatePlan.FileKey, UpdatePlan.FileState> files = new HashMap<>();
		for (Map.Entry<String, UpdatePlan.FileState> entry : projection.files().entrySet()) files.put(new UpdatePlan.FileKey(UpdatePlan.Root.PROJECTION, entry.getKey()), entry.getValue());
		ClientOverlaySnapshot targetOverlay = overlaySnapshots.get(target.modpackId);
		if (targetOverlay == null) {
			targetOverlay = storage.overlaySnapshot(target.modpackId, cache);
			overlaySnapshots.put(target.modpackId, targetOverlay);
		}
		for (var entry : targetOverlay.files().entrySet()) files.put(new UpdatePlan.FileKey(UpdatePlan.Root.OVERLAY, entry.getKey()), entry.getValue());
		Map<String, UpdatePlan.FileState> advertisedLive = advertisedLiveFiles(target, installed);
		Set<String> gamePaths = new HashSet<>();
		if (target.list != null) target.list.forEach(item -> gamePaths.add(item.file));
		if (installed != null && installed.list != null) installed.list.forEach(item -> gamePaths.add(item.file));
		if (selection != null && selection.previousManifest() != null && selection.previousManifest().list != null)
			selection.previousManifest().list.forEach(item -> gamePaths.add(item.file));
		previousGeneratedCopies.forEach(copy -> gamePaths.add(copy.relativePath()));
		if (installed != null && installed.ownershipLedger != null && installed.ownershipLedger.entries != null)
			installed.ownershipLedger.entries.forEach(entry -> {
				if (entry != null) gamePaths.add(entry.logicalPath);
			});
		gamePaths.addAll(projection.gamePaths());
		Path normalizedGameDir = storage.gameDirectory().toAbsolutePath().normalize();
		for (String gamePath : gamePaths) putFileState(files, UpdatePlan.Root.GAME_DIR, normalizedGameDir, storage.gamePath(gamePath), cache, advertisedLive);
		if (Files.isDirectory(storage.modsDirectory(), LinkOption.NOFOLLOW_LINKS)) {
			try (Stream<Path> stream = Files.list(storage.modsDirectory())) {
				for (Path path : stream.toList()) putFileState(files, UpdatePlan.Root.GAME_DIR, normalizedGameDir, path, cache, advertisedLive);
			}
		}
		OwnershipLedger ledger = OwnershipLedger.fromFields(target.ownershipLedger);
		for (String logicalPath : ledger.entries().keySet()) {
			Optional<UpdatePlan.FileKey> cleanupKey = UpdatePlanner.managedCleanupKey(logicalPath);
			if (cleanupKey.isEmpty()) continue;
			UpdatePlan.FileKey key = cleanupKey.get();
			if (key.root() != UpdatePlan.Root.GAME_DIR || files.containsKey(key)) continue;
			Path path = normalizedGameDir.resolve(key.relativePath()).normalize();
			if (path.startsWith(normalizedGameDir)) putFileState(files, key.root(), normalizedGameDir, path, cache, advertisedLive);
		}
		return files;
	}

	private static Map<String, UpdatePlan.FileState> advertisedLiveFiles(ModpackJsons.ModpackContentFields target, ModpackJsons.ModpackContentFields installed) {
		Map<String, UpdatePlan.FileState> advertised = new HashMap<>();
		if (installed != null && installed.list != null) for (var item : installed.list) putAdvertisedLive(advertised, item);
		if (target != null && target.list != null) for (var item : target.list) putAdvertisedLive(advertised, item);
		return advertised;
	}

	private static void putAdvertisedLive(Map<String, UpdatePlan.FileState> advertised, ModpackJsons.ModpackContentFields.ModpackContentItem item) {
		if (item == null || item.file == null || item.sha1 == null) return;
		advertised.put(LogicalPath.normalize(item.file), new UpdatePlan.FileState(item.sha1, item.size, true));
	}

	private GeneratedCopyState readGeneratedCopyState(ModpackJsons.ModpackContentFields manifest, SelectionIntent intent) throws IOException {
		String digest = UpdateTransaction.digest(intent);
		if (digest.isEmpty()) throw new IOException("Cannot read generated-copy state without a selected group intent");
		return GeneratedCopyState.read(storage, manifest.modpackId, manifest.contentToken, digest);
	}

	private void putFileState(Map<UpdatePlan.FileKey, UpdatePlan.FileState> files, UpdatePlan.Root root, Path normalizedRoot, Path path,
			FileCache cache, Map<String, UpdatePlan.FileState> advertisedLive) throws IOException {
		String relative = LogicalPath.normalize(normalizedRoot.relativize(path.toAbsolutePath().normalize()).toString());
		UpdatePlan.FileKey key = new UpdatePlan.FileKey(root, relative);
		if (files.containsKey(key)) return;
		FileCache.StatSnapshot snapshot;
		try {
			snapshot = FileCache.statSnapshot(path);
		} catch (IOException missing) {
			return;
		}
		if (!snapshot.isTrackedRegularFile()) return;
		long size = snapshot.size();
		UpdatePlan.FileState advertised = advertisedLive.get(relative);
		String hash = advertised != null && advertised.regularFile() ? FileIntegrity.observedHash(path, advertised.size(), advertised.sha1(), cache, snapshot) : cache.getOrComputeHash(path, snapshot);
		files.put(key, new UpdatePlan.FileState(hash, size, true));
	}

	/**
	 * Observed spellings the filesystem itself resolves to one file, each mapped to the first spelling of that file. Only
	 * names a broad fold joins are asked about, and only the filesystem's answer joins them: no volume, directory or
	 * normalization rule is assumed.
	 */
	private Map<UpdatePlan.FileKey, UpdatePlan.FileKey> sameFiles(Map<UpdatePlan.FileKey, UpdatePlan.FileState> files, String modpackId) throws IOException {
		Map<UpdatePlan.FileKey, List<UpdatePlan.FileKey>> candidates = new HashMap<>();
		for (UpdatePlan.FileKey key : files.keySet().stream().sorted(UpdatePlan.FileKey.ORDER).toList())
			candidates.computeIfAbsent(new UpdatePlan.FileKey(key.root(), PathFold.key(key.relativePath())), ignored -> new ArrayList<>()).add(key);
		Map<UpdatePlan.FileKey, UpdatePlan.FileKey> sameFiles = new HashMap<>();
		for (List<UpdatePlan.FileKey> spellings : candidates.values()) for (int index = 1; index < spellings.size(); index++) {
			UpdatePlan.FileKey spelling = spellings.get(index);
			for (UpdatePlan.FileKey first : spellings.subList(0, index)) {
				if (sameFiles.containsKey(first)) continue;
				if (PathFold.sameFile(storage.root(first.root(), modpackId), first.relativePath(), spelling.relativePath())) {
					sameFiles.put(spelling, first);
					break;
				}
			}
		}
		return sameFiles;
	}

	private Path resolvedObject(ModpackJsons.ModpackContentFields.ModpackContentItem item, ClientProjectionView.Snapshot projection, FileCache cache) {
		long size = item.size;
		Path object = storage.objectFile(item.sha1);
		if (FileIntegrity.matchesNamed(object, size, item.sha1, cache)) return object;
		for (Path candidate : projection.sourceCandidates(item.file)) {
			if (FileIntegrity.matchesObject(candidate, object, size, item.sha1, cache)) return candidate;
		}
		return null;
	}

	private record ActiveModInspection(Set<String> forceCopyServices, List<UpdatePlan.ModInfo> targetMods, List<NestedConflicts.PackRoot> packRoots) {}

	private record ActiveModEntry(ModpackJsons.ModpackContentFields.ModpackContentItem item, String relative, Path source, FileInspection.Inspection cached) {}

	/** Single pass over active canonical mod jars: resolves each CAS object once and extracts force-copy services, mod metadata, and nested-conflict roots together. */
	private ActiveModInspection inspectActiveMods(ModpackJsons.ModpackContentFields target, ClientProjectionView.Snapshot projection, FileCache cache, ModFileCache modCache) {
		Set<String> requiredServices = modpackLoader.forceCopyServices();
		boolean checkServices = requiredServices != null && !requiredServices.isEmpty();
		boolean collectPackRoots = modpackLoader.discoversNestedConflicts();
		List<ActiveModEntry> entries = new ArrayList<>();
		int misses = 0;
		for (var item : target.list.stream().filter(value -> ModpackPathPolicy.isActiveCanonicalMod(LogicalPath.normalize(value.file)))
				.sorted(Comparator.comparing(value -> value.file)).toList()) {
			Path source = resolvedObject(item, projection, cache);
			if (source == null) continue;
			String relative = LogicalPath.normalize(item.file);
			FileInspection.Inspection cached = modCache.getCachedInspectionOrNull(item.sha1, source);
			if (cached == null) misses++;
			entries.add(new ActiveModEntry(item, relative, source, cached));
		}
		Map<String, FileInspection.Inspection> inspectedMisses = inspectMisses(entries, misses, cache, modCache);
		Set<String> forceCopyPaths = new TreeSet<>();
		List<UpdatePlan.ModInfo> mods = new ArrayList<>();
		List<NestedConflicts.PackRoot> packRoots = new ArrayList<>();
		for (ActiveModEntry entry : entries) {
			FileInspection.Inspection inspection = entry.cached() != null ? entry.cached() : inspectedMisses.get(entry.relative());
			if (inspection == null) continue;
			if (checkServices && inspection.providesAny(requiredServices)) forceCopyPaths.add(entry.relative());
			FileInspection.Mod mod = inspection.metadata();
			if (mod != null) {
				mods.add(new UpdatePlan.ModInfo(entry.relative(), entry.item().sha1, entry.item().size, mod.version(), mod.IDs(), mod.deps()));
				if (collectPackRoots && !ModpackPathPolicy.isSelfMod(mod.IDs())) packRoots.add(new NestedConflicts.PackRoot(entry.relative(), mod));
			}
		}
		return new ActiveModInspection(Set.copyOf(forceCopyPaths), mods, packRoots);
	}

	private static Map<String, FileInspection.Inspection> inspectMisses(List<ActiveModEntry> entries, int misses, FileCache cache, ModFileCache modCache) {
		if (misses == 0) return Map.of();
		Map<String, FileInspection.Inspection> results = new HashMap<>(misses * 2);
		int workers = Math.min(misses, Math.min(Runtime.getRuntime().availableProcessors(), 8));
		if (misses < 4 || workers < 2) {
			for (ActiveModEntry entry : entries) {
				if (entry.cached() != null) continue;
				try {
					results.put(entry.relative(), modCache.inspect(entry.source(), entry.item().sha1, cache));
				} catch (IOException e) {
					LOGGER.error("Failed to inspect mod metadata for path: {}", entry.source(), e);
				}
			}
			return results;
		}
		ExecutorService pool = Executors.newFixedThreadPool(workers, task -> {
			Thread thread = new Thread(task, "AutoModpackModInspect");
			thread.setDaemon(true);
			return thread;
		});
		List<Map.Entry<ActiveModEntry, Future<FileInspection.Inspection>>> futures = new ArrayList<>(misses);
		try {
			for (ActiveModEntry entry : entries) {
				if (entry.cached() != null) continue;
				futures.add(Map.entry(entry, pool.submit(() -> modCache.inspect(entry.source(), entry.item().sha1, cache))));
			}
			for (var pair : futures) {
				try {
					results.put(pair.getKey().relative(), pair.getValue().get());
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					break;
				} catch (ExecutionException e) {
					LOGGER.error("Failed to inspect mod metadata for path: {}", pair.getKey().source(), e.getCause());
				}
			}
		} finally {
			pool.shutdownNow();
		}
		return results;
	}

	/** The player's own jars directly in the mods folder, with the ids pinning and conflicts are judged by. */
	static List<NestedConflicts.StandardRoot> standardRoots(ClientStorage storage, FileCache cache, ModFileCache modCache) throws IOException {
		if (!Files.isDirectory(storage.modsDirectory())) return List.of();
		List<NestedConflicts.StandardRoot> roots = new ArrayList<>();
		try (Stream<Path> stream = Files.list(storage.modsDirectory())) {
			for (Path path : stream.filter(Files::isRegularFile).sorted().toList()) {
				FileInspection.Mod mod = modCache.getModOrNull(path, cache);
				if (mod == null) continue;
				String relativePath = LogicalPath.normalize(storage.gameDirectory().relativize(path.toAbsolutePath().normalize()).toString());
				// The managed bundle is a root jar with a manifest, so the scan would otherwise see it as a player mod.
				if (ModpackPathPolicy.isGeneratedBundlePath(relativePath)) continue;
				if (ModpackPathPolicy.isSelfMod(mod.IDs())) continue;
				roots.add(new NestedConflicts.StandardRoot(relativePath, mod));
			}
		}
		return roots;
	}

	/**
	 * Detects the jars the standard roots need from the pack and bundles them into the one reserved generated
	 * jar: selection stays per-jar (conflict winners, their dependency drags, dependency-driven providers), but
	 * the emission is a single deterministic bundle at {@link ModpackPathPolicy#GENERATED_BUNDLE_NAME}, hashed
	 * and acquired into the object store as one content object. Each candidate streams straight out of its pack
	 * root's jar by entry chain, and every source is read to the end as a zip first: the loader's boot scan reads
	 * every entry of a nested jar, so a jar that does not stream clean fails the plan here instead of crashing
	 * resolution there. The bundle never provisions its own contents' dependencies: when the previous state lists
	 * the reserved path it is passed to the detector as a previously generated copy.
	 */
	private List<UpdatePlanner.NestedCandidate> inspectNestedCopies(FileCache cache, List<UpdatePlan.ModInfo> targetMods, List<NestedConflicts.PackRoot> packRoots,
			List<NestedConflicts.StandardRoot> standardRoots, List<UpdatePlan.NestedCopy> previousCopies, Set<String> forceCopyPaths) throws IOException {
		if (!modpackLoader.discoversNestedConflicts()) return List.of();

		Set<String> packRootIds = new HashSet<>();
		targetMods.forEach(mod -> {
			if (!ModpackPathPolicy.isSelfMod(mod.ids())) packRootIds.addAll(mod.ids());
		});
		List<GeneratedBundle.Item> items = new ArrayList<>();
		Set<NestedConflicts.Collider> colliders = new LinkedHashSet<>();
		Set<String> previouslyCopiedPaths = previousCopies.stream().map(UpdatePlan.NestedCopy::relativePath).collect(Collectors.toSet());
		for (NestedConflicts.Candidate candidate : NestedConflicts.detect(packRoots, standardRoots, packRootIds, previouslyCopiedPaths, forceCopyPaths)) {
			JarUtils.validateStreamedJar(candidate.source().open());
			items.add(new GeneratedBundle.Item(candidate.entryName(), candidate.source()));
			colliders.addAll(candidate.colliders());
		}
		if (items.isEmpty()) return List.of();
		Path staging = Files.createTempFile(storage.stagingDirectory(), "bundle-", ".jar");
		String hash;
		long size;
		try {
			CountingDigestStream counting = new CountingDigestStream(Files.newOutputStream(staging));
			try (OutputStream out = counting) {
				GeneratedBundle.generate(items, out);
			}
			hash = HexFormat.of().formatHex(counting.digest());
			size = counting.size;
			Path storeFile = storage.objectFile(hash);
			if (!FileIntegrity.matchesNamed(storeFile, size, hash, cache)) VerifiedFileTransfer.copyAtomicImmutable(staging, storeFile, size, hash, cache);
		} finally {
			Files.deleteIfExists(staging);
		}
		String relativePath = ModpackPathPolicy.generatedBundlePath();
		Path liveBundle = storage.gameDirectory().resolve(relativePath);
		if (Files.exists(liveBundle, LinkOption.NOFOLLOW_LINKS) && !isGeneratedBundle(liveBundle, relativePath, hash, previousCopies, cache)) {
			LOGGER.warn("A foreign file occupies the reserved generated-bundle path {}; this plan installs no generated dependency copies", relativePath);
			return List.of();
		}
		return List.of(new UpdatePlanner.NestedCandidate(new UpdatePlan.NestedCopy(relativePath, hash, size), colliders));
	}

	/** Whether the file at the reserved bundle path is ours: the freshly generated bytes or a previous generation's bundle. */
	private static boolean isGeneratedBundle(Path liveBundle, String relativePath, String bundleHash, List<UpdatePlan.NestedCopy> previousCopies, FileCache cache) throws IOException {
		if (!Files.isRegularFile(liveBundle, LinkOption.NOFOLLOW_LINKS)) return false;
		String observed = cache.getOrComputeHash(liveBundle);
		if (observed.equalsIgnoreCase(bundleHash)) return true;
		for (UpdatePlan.NestedCopy previous : previousCopies)
			if (previous.relativePath().equalsIgnoreCase(relativePath) && previous.sha1().equalsIgnoreCase(observed)) return true;
		return false;
	}

	/** Hashes and counts the bundle bytes while they stream to the staging file, so its identity never needs a second pass. */
	private static final class CountingDigestStream extends DigestOutputStream {
		private long size;

		CountingDigestStream(OutputStream out) {
			super(out, HashUtils.newSha1Digest());
		}

		byte[] digest() {
			return getMessageDigest().digest();
		}

		@Override
		public void write(int b) throws IOException {
			super.write(b);
			size++;
		}

		@Override
		public void write(byte[] b, int off, int len) throws IOException {
			super.write(b, off, len);
			size += len;
		}
	}

}
