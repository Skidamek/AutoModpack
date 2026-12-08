package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.launchers.PrismMeta;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupSelection;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientGenerationInventory;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.PendingUpdateView;
import pl.skidam.automodpack_core.update.PlannedAgainst;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlanner;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.WorkStatus;

/** The one observation-to-plan pipeline and transaction build shared by update, switch, rollback, replan, and boot recovery. */
final class ApplyPlan {
	/** The engine's acquisition seam; boot recovery plans without one because it never acquires. */
	interface Acquisition {
		void acquire(ClientGenerationDiff.ObjectCensus objects, FileCache cache, boolean playerFacing) throws Exception;

		void awaitSourceLookup() throws InterruptedException;
	}

	/** The built plan plus the observed state and ownership proofs the commit needs; {@code installed}/{@code logicalConfig} are the review's inputs. */
	record PreparedPlan(
			UpdatePlan plan,
			Map<FileKey, FileState> originalFiles,
			Map<String, FileState> unownedLocalMods,
			String overlayDigest,
			PlannedAgainst plannedAgainst,
			ModpackJsons.ModpackContentFields installed,
			ClientConfigJsons.ClientConfigFieldsV3 logicalConfig) {
		PreparedPlan {
			originalFiles = Map.copyOf(originalFiles);
			unownedLocalMods = Map.copyOf(unownedLocalMods);
			if (!HashUtils.isCanonicalSha1(overlayDigest)) {
				throw new IllegalArgumentException("Prepared overlay digest is invalid");
			}
			plannedAgainst = Objects.requireNonNull(plannedAgainst, "plannedAgainst");
		}
	}

	record Removal(
			UpdatePlan plan,
			ModpackJsons.ModpackContentFields installed,
			SelectionIntent expectedPriorIntent,
			ClientConfigJsons.ClientConfigFieldsV3 plannedConfig,
			PlannedAgainst plannedAgainst,
			GroupSelection selection) {
		Removal {
			Objects.requireNonNull(plan, "plan");
			Objects.requireNonNull(installed, "installed");
			Objects.requireNonNull(plannedConfig, "plannedConfig");
			plannedAgainst = Objects.requireNonNull(plannedAgainst, "plannedAgainst");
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
		ClientGenerationDiff.Result observed = ClientGenerationInventory
				.plan(storage, target, storage.clientConfig().current());
		if (acquire) {
			Objects.requireNonNull(acquisition, "acquisition").acquire(observed.objects(), cache, playerFacing);
			// A review presented to the player must not have its unverified verdict flipped by a late platform lookup; the preload path never waits on platform APIs.
			if (playerFacing) acquisition.awaitSourceLookup();
		}
		observed = ClientGenerationDiff.reconcile(storage, observed);
		observed = ClientGenerationDiff.afterAcquisition(storage, observed, loader);
		WorkStatus.phase(WorkStatus.Phase.PREPARING);
		return planFrom(target, localMods, observed, launcherVersionKnown);
	}

	PreparedPlan planFrom(
			SelectedModpackTarget target,
			ExistingMods localMods,
			ClientGenerationDiff.Result observed,
			BiPredicate<String, String> launcherVersionKnown) throws IOException {
		UpdatePlan plan = UpdatePlanner.plan(observed.plannerInput(observed.plannedConfig(), localMods));
		requireFileSlots(plan);
		plan = withSwitchConsequences(
				plan, LauncherVersionSwapper.Versions.advertisedBy(target.flatTarget()), observed.pending(),
				observed.installed(), observed.logicalConfig().syncVersions, launcherVersionKnown);
		return new PreparedPlan(
				plan, observed.files(),
				UnownedLocalMods.of(
						storage, observed.installed(), observed.files(), plan, observed.mods().standardMods(),
						storage.clientConfig().current()),
				observed.overlay().digest(),
				new PlannedAgainst(
						observed.expectedConfig(),
						observed.installed() == null ? null : observed.installed().ownershipLedger,
						observed.pending().transactionId()),
				observed.installed(), observed.logicalConfig());
	}

	Removal prepareRemoval() throws Exception {
		ClientGenerationDiff.Result observed = ClientGenerationInventory
				.removal(storage, storage.clientConfig().current());
		if (observed.active() == null || observed.installed() == null) {
			throw new IOException("Active modpack generation state is missing");
		}
		ClientGenerationDiff.Result reconciled = ClientGenerationDiff.reconcile(storage, observed);
		UpdatePlan plan = UpdatePlanner.planRemoval(reconciled.removalInput(reconciled.plannedConfig()));
		requireFileSlots(plan);
		plan = withSwitchConsequences(
				plan, null, reconciled.pending(), reconciled.installed(), reconciled.logicalConfig().syncVersions,
				PrismMeta::isVersionResolvable);
		SelectionIntent prior = new ClientGenerationStore(storage).appliedSelection(reconciled.installed().modpackId)
				.orElse(null);
		return new Removal(
				plan, reconciled.installed(), prior, reconciled.plannedConfig(),
				new PlannedAgainst(
						reconciled.expectedConfig(), reconciled.installed().ownershipLedger,
						reconciled.pending().transactionId()),
				removalSelection(reconciled.installed(), prior));
	}

	/**
	 * Refuses a pack this client cannot run, plans the launcher-metadata switch (with its restart demand) when it can, and
	 * marks the manual switches. Every action plans on top of the result of the ones before it: each version the pack
	 * leaves blank is the one an owed switch still lands, and a switch that ends up the owed one is carried on as it was
	 * planned, so a removal, a deactivation, or a pack advertising no versions needs no launcher or network check.
	 */
	UpdatePlan withSwitchConsequences(
			UpdatePlan plan,
			LauncherVersionSwapper.Versions advertised,
			PendingUpdateView pending,
			ModpackJsons.ModpackContentFields installed,
			boolean syncVersions,
			BiPredicate<String, String> launcherVersionKnown) throws IOException {
		LauncherVersionSwapper.Switch owed = pending.owedLauncherSwitch(installed);
		LauncherVersionSwapper.Versions target = LauncherVersionSwapper.Versions
				.merge(advertised, owed == null ? null : owed.versions());
		if (target == null) return plan;
		if (owed != null && target.equals(owed.versions())) return plan.withLauncherSwitch(owed);
		BiPredicate<String, String> versionKnown = (uid, version) -> owed != null && owed.vouchesFor(uid, version)
				|| launcherVersionKnown.test(uid, version);
		LauncherVersionSwapper.SwitchPlan switchPlan = LauncherVersionSwapper.planSwitch(
				target.loader(), target.loaderVersion(), target.mcVersion(), syncVersions, loaderType,
				Environment.current().mcVersion(), LauncherVersionSwapper.detect(storage.gameDirectory()),
				versionKnown);
		if (switchPlan.refused()) throw new IOException(switchPlan.refusedReason());
		if (!switchPlan.required()) return plan;
		if (switchPlan.manual()) return plan.withRestartReason(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH);
		return plan.withLauncherSwitch(new LauncherVersionSwapper.Switch(switchPlan.axes(), target));
	}

	/**
	 * Every game-directory path the plan names must hold a file or nothing, reached without a symbolic link, exactly as the
	 * commit will require: anything else refuses the plan before a single byte moves.
	 */
	void requireFileSlots(UpdatePlan plan) throws IOException {
		FileTrees.Confinement confinement = FileTrees.Confinement
				.under(storage.gameDirectory(), FileTrees.RootTrust.PLAYER_CONFIGURED, storage.playerRedirects());
		for (UpdatePlan.FileEdit file : plan.files()) {
			if (file.root() != UpdatePlan.Root.GAME_DIR) continue;
			Path path = confinement.resolve(file.relativePath(), "Pack path");
			if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)
					&& !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException(
						"Pack path is taken by a directory or another non-file, move it away to sync: " + path);
			}
		}
	}

	/** The switch/timeline prebuild: every planned destination's object must already be in CAS, its overlay, or a verified live source. */
	void preparePlanObjects(UpdatePlan plan, ModpackJsons.ModpackContentFields targetManifest) throws IOException {
		FileCache cache = storage.identity().files;
		PendingUpdateView pending = PendingUpdateView.observe(storage);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> itemsByHash = null;
		for (UpdatePlan.FileEdit operation : plan.files()) {
			if (!operation.hasWork() || operation.landed() || operation.after() == null) continue;
			Path storeFile = storage.objectFile(operation.expectedHash());
			if (FileIntegrity.matchesNamed(storeFile, operation.expectedSize(), operation.expectedHash(), cache)) {
				continue;
			}
			if (operation.root() == UpdatePlan.Root.OVERLAY) {
				throw new IOException("Required editable overlay object is unavailable: " + operation.expectedHash());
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
			List<Path> candidates = new ArrayList<>(
					List.of(storage.activePath(item.file), storage.gamePath(item.file)));
			UpdateTransaction transaction = pending.pending();
			if (transaction != null && transaction.plan().files() != null) {
				String relative = LogicalPath.normalize(item.file);
				for (UpdatePlan.FileEdit projected : transaction.plan().files()) {
					if (projected != null && projected.root() == UpdatePlan.Root.PROJECTION && projected.after() != null
							&& HashUtils.isSha1(projected.expectedHash())
							&& relative.equals(LogicalPath.normalize(projected.relativePath()))) {
						candidates.add(storage.objectFile(projected.expectedHash()));
					}
				}
			}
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

	UpdateCommit.Built transaction(PreparedPlan update, SelectedModpackTarget target, String stateKind) {
		UpdateTransaction transaction = UpdateTransaction
				.create(update.plan(), target, update.overlayDigest(), update.plannedAgainst());
		transaction.stateKind = stateKind == null ? "" : stateKind;
		return new UpdateCommit.Built(transaction, target);
	}

	/** Early-service jars in {@code mods/} are already loaded on the service layer before {@code Preload} runs, so mutating one still requires a restart. */
	boolean touchesStandardEarlyServiceMod(UpdatePlan update) {
		FileCache cache = storage.identity().files;
		ModFileCache modCache = storage.identity().mods;
		for (UpdatePlan.FileEdit op : update.operations()) {
			if (op.root() != UpdatePlan.Root.GAME_DIR || !ModpackPathPolicy.isModPath(op.relativePath())) continue;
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

	private static GroupSelection removalSelection(
			ModpackJsons.ModpackContentFields installed,
			SelectionIntent intent) {
		if (intent == null) return null;
		Set<String> selected = installed.selectedGroups == null ? Set.of() : installed.selectedGroups;
		Set<String> stale = new TreeSet<>(intent.enabled());
		stale.removeAll(selected);
		return GroupSelection.removal(intent, new TreeSet<>(selected), new TreeSet<>(stale));
	}

	static UpdateTransaction transactionOf(Removal preparation, boolean removal, String overlayDigest) {
		if (removal) {
			return UpdateTransaction.createRemoval(
					preparation.plan(), ClientPlatform.current(), preparation.expectedPriorIntent(), overlayDigest,
					preparation.plannedAgainst());
		}
		return UpdateTransaction.createDeactivation(
				preparation.plan(), ClientPlatform.current(), preparation.expectedPriorIntent(), overlayDigest,
				preparation.plannedAgainst());
	}
}
