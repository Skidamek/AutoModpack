package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.launchers.LauncherAdapter;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.launchers.PrismMeta;
import pl.skidam.automodpack_core.loader.ImplStore;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupSelection;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientGenerationMods;
import pl.skidam.automodpack_core.update.ClientGenerationReconcile;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientMergeResolver;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.PlannedAgainst;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.RestartReason;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.update.UpdatePlanner;
import pl.skidam.automodpack_core.update.UpdateReplanRequiredException;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.WorkStatus;

/** The one observation-to-plan pipeline and transaction build shared by update, switch, rollback, removal, and replan. */
final class ApplyPlan {
	/** The engine's acquisition seam. */
	interface Acquisition {
		void acquire(ClientGenerationDiff.ObjectCensus objects, FileCache cache, boolean playerFacing) throws Exception;

		void awaitSourceLookup() throws InterruptedException;
	}

	/**
	 * The built plan plus the observed state and ownership proofs the commit needs; {@code installed} is the review's
	 * input. A plan that leaves the active pack has no {@code target}: {@code removed} is the selection it lets go of, and
	 * its overlay digest is read as it commits.
	 */
	record PreparedPlan(
			SelectedModpackTarget target,
			UpdatePlan plan,
			Map<FileKey, FileState> originalFiles,
			Map<String, FileState> unownedLocalMods,
			String overlayDigest,
			PlannedAgainst plannedAgainst,
			ModpackContentFields installed,
			SelectionIntent expectedPriorIntent,
			GroupSelection removed,
			ClientMergeResolver.Resolution mergeResolution) {
		PreparedPlan {
			originalFiles = Map.copyOf(originalFiles);
			unownedLocalMods = Map.copyOf(unownedLocalMods);
		}
	}

	private final ClientStorage storage;
	final ModpackLoaderService loader;
	private final String loaderType;
	private final Acquisition acquisition;

	ApplyPlan(ClientStorage storage, ModpackLoaderService loader, String loaderType, Acquisition acquisition) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.loader = Objects.requireNonNull(loader, "loader");
		this.loaderType = Objects.requireNonNull(loaderType, "loaderType");
		this.acquisition = acquisition;
	}

	PreparedPlan observe(
			SelectedModpackTarget target,
			ExistingMods localMods,
			boolean acquire,
			boolean playerFacing,
			BiPredicate<String, String> launcherVersionKnown) throws Exception {
		FileCache cache = storage.identity().files;
		ClientGenerationDiff.Result observed = ClientGenerationDiff.plan(storage, target);
		if (acquire) {
			Objects.requireNonNull(acquisition, "acquisition").acquire(observed.objects(), cache, playerFacing);
			// A review presented to the player must not have its unverified verdict flipped by a late platform lookup; the preload path never waits on platform APIs.
			if (playerFacing) acquisition.awaitSourceLookup();
		} else if (playerFacing && acquisition != null) {
			acquisition.awaitSourceLookup();
		}
		observed = ClientGenerationReconcile.reconcile(storage, observed);
		if (acquire) {
			observed = ClientGenerationMods.afterAcquisition(storage, observed, loader);
			if (playerFacing) WorkStatus.phase(WorkStatus.Phase.PREPARING);
		}
		return planFrom(target, localMods, observed, launcherVersionKnown);
	}

	PreparedPlan planFrom(
			SelectedModpackTarget target,
			ExistingMods localMods,
			ClientGenerationDiff.Result observed,
			BiPredicate<String, String> launcherVersionKnown) throws IOException {
		ClientMergeResolver.Resolution mergeResolution = ClientMergeResolver.resolve(storage, target.flatTarget());
		UpdatePlan plan = finish(
				UpdatePlanner.plan(observed.plannerInput(localMods, mergeResolution.edits())),
				LauncherVersionSwapper.Versions.advertisedBy(target.flatTarget()), observed, launcherVersionKnown);
		return new PreparedPlan(
				target, plan, observed.files(),
				UnownedLocalMods.of(
						storage, observed.installed(), observed.files(), plan, observed.mods().standardMods(),
						storage.clientConfig().current()),
				observed.overlay().digest(), plannedAgainst(observed), observed.installed(),
				target.expectedPriorIntent(), null, mergeResolution);
	}

	PreparedPlan prepareRemoval() throws Exception {
		ClientGenerationDiff.Result observed = ClientGenerationDiff.removal(storage);
		if (observed.active() == null || observed.installed() == null) {
			throw new IOException("Active modpack generation state is missing");
		}
		observed = ClientGenerationReconcile.reconcile(storage, observed);
		ClientMergeResolver.Resolution mergeResolution = ClientMergeResolver.resolve(storage, null);
		UpdatePlan plan = finish(
				UpdatePlanner.planRemoval(observed.plannerInput(ExistingMods.NONE, mergeResolution.edits())), null,
				observed, PrismMeta::isVersionResolvable);
		ModpackContentFields installed = observed.installed();
		SelectionIntent prior = new ClientGenerationStore(storage).appliedSelection(installed.modpackId).orElse(null);
		return new PreparedPlan(
				null, plan, observed.files(), Map.of(), "", plannedAgainst(observed), installed, prior,
				removalSelection(installed, prior), mergeResolution);
	}

	private UpdatePlan finish(
			UpdatePlan plan,
			LauncherVersionSwapper.Versions advertised,
			ClientGenerationDiff.Result observed,
			BiPredicate<String, String> launcherVersionKnown) throws IOException {
		UpdatePlan finished = observed.owed()
				.rebased(
						withSwitchConsequences(
								plan, advertised, observed.owed().launcherSwitch(), observed.planInputs().syncVersions,
								launcherVersionKnown));
		requireFileSlots(finished);
		return finished;
	}

	private static PlannedAgainst plannedAgainst(ClientGenerationDiff.Result observed) {
		return new PlannedAgainst(
				observed.planInputs(), observed.installed() == null ? null : observed.installed().ownershipLedger,
				observed.owed().transactionId());
	}

	/**
	 * Refuses a pack this client cannot run, plans the launcher-metadata switch (with its restart demand) when it can, and
	 * marks the manual switches. A switch an earlier change still owes counts as made: this one is planned on top of the
	 * versions it leads to, and whatever this one does not switch stays with it.
	 */
	UpdatePlan withSwitchConsequences(
			UpdatePlan plan,
			LauncherVersionSwapper.Versions advertised,
			LauncherVersionSwapper.Switch owed,
			boolean syncVersions,
			BiPredicate<String, String> launcherVersionKnown) throws IOException {
		if (advertised == null) return plan.withLauncherSwitch(owed);
		LauncherAdapter adapter = LauncherVersionSwapper.detect(storage.gameDirectory());
		LauncherVersionSwapper.Versions current = adapter == null ? null : adapter.currentVersions();
		LauncherVersionSwapper.Versions switched = current == null || owed == null ? current : owed.over(current);
		LauncherVersionSwapper.Versions target = LauncherVersionSwapper.Versions.merge(advertised, switched);
		LauncherVersionSwapper.SwitchTarget instance = switched == current ? adapter
				: (loader, loaderVersion, mcVersion) -> switched
						.axesTo(new LauncherVersionSwapper.Versions(loader, loaderVersion, mcVersion));
		LauncherVersionSwapper.SwitchPlan switchPlan = LauncherVersionSwapper.planSwitch(
				target.loader(), target.loaderVersion(), target.mcVersion(), syncVersions, loaderType,
				Environment.current().mcVersion(), instance, launcherVersionKnown, ImplStore::runningJarCovers);
		if (switchPlan.refused()) throw new IOException(switchPlan.refusedReason());
		if (!switchPlan.required()) return plan.withLauncherSwitch(owed);
		if (switchPlan.manual()) {
			return plan.withLauncherSwitch(owed).withRestartReason(RestartReason.MANUAL_VERSION_SWITCH);
		}
		EnumSet<LauncherVersionSwapper.Axis> axes = switchPlan.axes();
		LauncherVersionSwapper.Versions last = new LauncherVersionSwapper.Switch(axes, target).over(switched);
		if (last.equals(current)) return plan;
		if (owed != null) axes.addAll(owed.axes());
		return plan.withLauncherSwitch(
				new LauncherVersionSwapper.Switch(axes, LauncherVersionSwapper.Versions.merge(last, target)));
	}

	/**
	 * Every game-directory path the plan names must hold a file or nothing, reached without a symbolic link, exactly as the
	 * commit will require: anything else refuses the plan before a single byte moves.
	 */
	void requireFileSlots(UpdatePlan plan) throws IOException {
		FileTrees.Confinement confinement = storage.confinement(Root.GAME_DIR);
		for (FileEdit file : plan.files()) {
			if (file.root() != Root.GAME_DIR) continue;
			Path path = confinement.resolve(file.relativePath(), "Pack path");
			if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)
					&& !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException(
						"Pack path is taken by a directory or another non-file, move it away to sync: " + path);
			}
		}
	}

	/** The switch/timeline prebuild: every planned destination's object must already be in CAS or a verified live source. */
	void preparePlanObjects(
			UpdatePlan plan,
			ModpackContentFields targetManifest,
			ClientMergeResolver.Resolution mergeResolution) throws IOException {
		FileCache cache = storage.identity().files;
		Map<String, ModpackContentItem> itemsByHash = null;
		for (FileEdit operation : plan.files()) {
			if (!operation.hasWork() || operation.landed() || operation.after() == null) continue;
			if (mergeResolution != null && mergeResolution.hasDerivedObject(operation.expectedHash())) {
				continue;
			}
			Path storeFile = storage.objectFile(operation.expectedHash());
			if (FileIntegrity.matchesNamed(storeFile, operation.expectedSize(), operation.expectedHash(), cache)) {
				continue;
			}
			if (itemsByHash == null) {
				itemsByHash = targetManifest.list.stream()
						.collect(
								Collectors.toMap(
										item -> item.sha1.toLowerCase(Locale.ROOT), item -> item,
										(first, second) -> first));
			}
			var item = itemsByHash.get(operation.expectedHash().toLowerCase(Locale.ROOT));
			if (item == null) throw new IOException("Planned CAS object is unavailable: " + operation.expectedHash());
			List<Path> candidates = ClientGenerationDiff.candidatePaths(storage, item);
			if (ClientObjectStore
					.acquireVerified(
							storeFile, operation.expectedHash(), operation.expectedSize(), candidates, cache,
							ClientObjectStore.CorruptObjectPolicy.KEEP)
					.missing()) {
				throw new IOException(
						"Required object is absent from CAS and verified live locations: " + operation.expectedHash());
			}
		}
	}

	/** Plans the same move again from what is on disk now; it must come out as the player approved it. */
	PreparedPlan replan(PreparedPlan approved, ExistingMods localMods, Path blockedPath) throws IOException {
		PreparedPlan rebuilt;
		try {
			rebuilt = approved.target() == null ? prepareRemoval()
					: observe(approved.target(), localMods, false, false, PrismMeta::isVersionResolvable);
		} catch (IOException e) {
			throw e;
		} catch (Exception e) {
			throw new IOException("Pending modpack change could not be replanned", e);
		}
		if (!approved.plan().sameOutcome(rebuilt.plan())) {
			throw new UpdateReplanRequiredException(
					blockedPath, "Mutable input changed the reviewed "
							+ (approved.target() == null ? "removal" : "update") + " consequences");
		}
		return rebuilt;
	}

	/** The transaction that commits {@code prepared}; {@code forget} says whether leaving a pack also drops its selection. */
	UpdateCommit.Built transaction(PreparedPlan prepared, boolean forget, String stateKind) throws IOException {
		ClientMergeResolver.Resolution merges = prepared.mergeResolution();
		ClientMergeResolver.materializeToCas(storage, merges);
		SelectedModpackTarget target = prepared.target();
		UpdateTransaction.Purpose leaving = forget ? UpdateTransaction.Purpose.MODPACK_REMOVAL
				: UpdateTransaction.Purpose.MODPACK_DEACTIVATION;
		UpdateTransaction transaction = target != null
				? UpdateTransaction.create(prepared.plan(), target, prepared.overlayDigest(), prepared.plannedAgainst())
				: UpdateTransaction.createLeave(
						leaving, prepared.plan(), prepared.expectedPriorIntent(),
						storage.overlayDigest(prepared.installed().modpackId), prepared.plannedAgainst());
		if (stateKind != null) transaction.stateKind = stateKind;
		transaction.setMergeReceiptChanges(merges.receiptPuts(), merges.receiptRemovals());
		return new UpdateCommit.Built(transaction, target);
	}

	/** Early-service jars in {@code mods/} are already loaded on the service layer before {@code Preload} runs, so mutating one still requires a restart. */
	boolean touchesStandardEarlyServiceMod(UpdatePlan update) {
		FileCache cache = storage.identity().files;
		ModFileCache modCache = storage.identity().mods;
		for (FileEdit op : update.operations()) {
			if (op.root() != Root.GAME_DIR || !ModpackPathPolicy.isModPath(op.relativePath())) continue;
			if (op.operation() == UpdatePlan.OperationType.INSTALL_OBJECT
					&& hasEarlyService(storage.objectFile(op.expectedHash()), op.expectedHash(), cache, modCache)) {
				return true;
			}
			if (op.expectedExistingHash() != null && hasEarlyService(
					storage.gamePath(op.relativePath()), op.expectedExistingHash(), cache, modCache)) {
				return true;
			}
		}
		return false;
	}

	private static boolean hasEarlyService(Path file, String knownSha1, FileCache cache, ModFileCache modCache) {
		if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return true;
		JarFacts cached = modCache.getCachedFactsOrNull(knownSha1, file);
		if (cached != null) return !cached.services().isEmpty();
		try {
			return !modCache.inspect(file, knownSha1, cache).services().isEmpty();
		} catch (IOException | RuntimeException e) {
			return true;
		}
	}

	private static GroupSelection removalSelection(ModpackContentFields installed, SelectionIntent intent) {
		if (intent == null) return null;
		Set<String> selected = installed.selectedGroups == null ? Set.of() : installed.selectedGroups;
		Set<String> stale = new TreeSet<>(intent.enabled());
		stale.removeAll(selected);
		return GroupSelection.removal(intent, new TreeSet<>(selected), new TreeSet<>(stale));
	}
}
