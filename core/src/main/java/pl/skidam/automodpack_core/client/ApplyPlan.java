package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.stream.Collectors;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.Sha512Cache;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.launchers.PrismMeta;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupSelection;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientGenerationMods;
import pl.skidam.automodpack_core.update.ClientGenerationReconcile;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientMergeResolver;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.PlannedAgainst;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.update.UpdatePlanner;
import pl.skidam.automodpack_core.update.UpdateReplanRequiredException;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.update.VersionSwitches;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;

/** The one observation-to-plan pipeline and transaction build shared by update, switch, rollback, removal, and replan. */
final class ApplyPlan {
	/** A planned move to {@code target}, with the observed state and ownership proofs its commit needs. */
	record PlannedUpdate(
			SelectedModpackTarget target,
			UpdatePlan plan,
			Map<FileKey, FileState> originalFiles,
			Map<String, FileState> unownedLocalMods,
			String overlayDigest,
			PlannedAgainst plannedAgainst,
			ModpackContentFields installed,
			ClientMergeResolver.Resolution mergeResolution) {
		PlannedUpdate {
			originalFiles = Map.copyOf(originalFiles);
			unownedLocalMods = Map.copyOf(unownedLocalMods);
		}
	}

	/** A planned way out of the {@code installed} pack; {@code removed} is the selection it lets go of. */
	record PlannedLeave(
			UpdatePlan plan,
			PlannedAgainst plannedAgainst,
			ModpackContentFields installed,
			SelectionIntent expectedPriorIntent,
			GroupSelection removed,
			ClientMergeResolver.Resolution mergeResolution) {}

	private final ClientStorage storage;
	private final ModpackLoaderService loader;
	private final String loaderType;

	ApplyPlan(ClientStorage storage, ModpackLoaderService loader, String loaderType) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.loader = Objects.requireNonNull(loader, "loader");
		this.loaderType = Objects.requireNonNull(loaderType, "loaderType");
	}

	/**
	 * Plans the move to {@code target} from what {@code observed} found on disk. {@code acquired} says every object the
	 * target needs is in the store, so its jars can be read.
	 */
	PlannedUpdate plan(
			SelectedModpackTarget target,
			ExistingMods localMods,
			ClientGenerationDiff.Result observed,
			boolean acquired,
			BiPredicate<String, String> launcherVersionKnown) throws Exception {
		ClientGenerationDiff.Result reconciled = ClientGenerationReconcile.reconcile(storage, observed);
		return planFrom(
				target, localMods,
				acquired ? ClientGenerationMods.afterAcquisition(storage, reconciled, loader) : reconciled,
				launcherVersionKnown);
	}

	private PlannedUpdate planFrom(
			SelectedModpackTarget target,
			ExistingMods localMods,
			ClientGenerationDiff.Result observed,
			BiPredicate<String, String> launcherVersionKnown) throws IOException {
		ClientMergeResolver.Resolution mergeResolution = ClientMergeResolver.resolve(storage, target.flatTarget());
		UpdatePlan plan = finish(
				UpdatePlanner.plan(observed.plannerInput(localMods, mergeResolution.edits())),
				LauncherVersionSwapper.Versions.advertisedBy(target.flatTarget()), observed, launcherVersionKnown);
		return new PlannedUpdate(
				target, plan, observed.files(),
				UnownedLocalMods.of(
						storage, observed.installed(), observed.files(), plan, observed.mods().standardMods(),
						storage.clientConfig().current()),
				observed.overlay().digest(), plannedAgainst(observed), observed.installed(), mergeResolution);
	}

	PlannedLeave planLeave() throws Exception {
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
		return new PlannedLeave(
				plan, plannedAgainst(observed), installed, prior, removalSelection(installed, prior), mergeResolution);
	}

	private UpdatePlan finish(
			UpdatePlan plan,
			LauncherVersionSwapper.Versions advertised,
			ClientGenerationDiff.Result observed,
			BiPredicate<String, String> launcherVersionKnown) throws IOException {
		UpdatePlan finished = observed.owed()
				.rebased(
						VersionSwitches.plan(
								storage, plan, advertised, observed.owed().launcherSwitch(),
								observed.planInputs().syncVersions, loaderType, launcherVersionKnown));
		requireFileSlots(finished);
		return finished;
	}

	private static PlannedAgainst plannedAgainst(ClientGenerationDiff.Result observed) {
		return new PlannedAgainst(
				observed.planInputs(), observed.installed() == null ? null : observed.installed().ownershipLedger,
				observed.owed().transactionId());
	}

	/**
	 * Every game-directory path the plan names must hold a file or nothing, reached without a symbolic link, exactly as the
	 * commit will require: anything else refuses the plan before a single byte moves.
	 */
	private void requireFileSlots(UpdatePlan plan) throws IOException {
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

	/** Refuses a plan whose objects are not all at hand; one that is only in a verified live file enters the store here. */
	void requireObjects(PlannedUpdate prepared) throws IOException {
		UpdatePlan plan = prepared.plan();
		ClientMergeResolver.Resolution mergeResolution = prepared.mergeResolution();
		FileCache cache = storage.identity().files;
		Sha512Cache sha512Cache = storage.identity().sha512;
		Map<String, ModpackContentItem> itemsByHash = null;
		for (FileEdit operation : plan.files()) {
			if (!operation.hasWork() || operation.landed() || operation.after() == null) continue;
			if (mergeResolution != null && mergeResolution.hasDerivedObject(operation.expectedHash())) {
				continue;
			}
			Path storeFile = storage.objectFile(operation.expectedHash());
			String expectedSha512 = prepared.target().document().expectedSha512(operation.expectedHash());
			if (FileIntegrity.matchesNamed(storeFile, operation.expectedSize(), operation.expectedHash(), cache)) {
				if (expectedSha512 != null) {
					String actualSha512 = sha512Cache.getOrComputeSha512Immutable(storeFile);
					if (!expectedSha512.equalsIgnoreCase(actualSha512)) {
						throw SharedObjectOwnership.withOwners(
								storage.dataLocation(),
								new Sha1CollisionException(
										"Stored object for " + operation.relativePath() + " matches SHA-1 "
												+ operation.expectedHash() + " but has a different SHA-512",
										HashUtils.normalizeSha1(operation.expectedHash()), expectedSha512, actualSha512,
										operation.relativePath(), storeFile));
					}
				}
				continue;
			}
			if (itemsByHash == null) {
				itemsByHash = prepared.target().flatTarget().list.stream()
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
							storeFile, operation.expectedHash(), expectedSha512, operation.expectedSize(), candidates,
							cache, sha512Cache, operation.relativePath(), ClientObjectStore.CorruptObjectPolicy.KEEP)
					.missing()) {
				throw new IOException(
						"Required object is absent from CAS and verified live locations: " + operation.expectedHash());
			}
		}
	}

	/** Plans the same update again from what is on disk now, its objects still in the store; it must come out as the player approved it. */
	PlannedUpdate replan(PlannedUpdate approved, ExistingMods localMods, Path blockedPath) throws IOException {
		return replan(
				approved, PlannedUpdate::plan,
				() -> plan(
						approved.target(), localMods, ClientGenerationDiff.plan(storage, approved.target()), true,
						PrismMeta::isVersionResolvable),
				blockedPath, "update");
	}

	/** Plans leaving the pack again from what is on disk now; it must come out as the player approved it. */
	PlannedLeave replan(PlannedLeave approved, Path blockedPath) throws IOException {
		return replan(approved, PlannedLeave::plan, this::planLeave, blockedPath, "removal");
	}

	private static <T> T replan(
			T approved,
			Function<T, UpdatePlan> planOf,
			Callable<T> planner,
			Path blockedPath,
			String move) throws IOException {
		T rebuilt;
		try {
			rebuilt = planner.call();
		} catch (IOException e) {
			throw e;
		} catch (Exception e) {
			throw new IOException("Pending modpack change could not be replanned", e);
		}
		if (!planOf.apply(approved).sameOutcome(planOf.apply(rebuilt))) {
			throw new UpdateReplanRequiredException(
					blockedPath, "Mutable input changed the reviewed " + move + " consequences");
		}
		return rebuilt;
	}

	/** The transaction that commits an update; a rollback is recorded as one on the timeline. */
	UpdateCommit.Built transaction(PlannedUpdate planned, boolean rollback) throws IOException {
		ClientMergeResolver.materializeToCas(storage, planned.mergeResolution());
		UpdateTransaction transaction = UpdateTransaction
				.create(planned.plan(), planned.target(), planned.overlayDigest(), planned.plannedAgainst());
		if (rollback) transaction.stateKind = ClientStateJournal.Kind.ROLLBACK.name();
		return built(transaction, planned.mergeResolution(), planned.target());
	}

	/** The transaction that leaves the pack; {@code forget} says whether that also drops its selection. */
	UpdateCommit.Built transaction(PlannedLeave planned, boolean forget) throws IOException {
		ClientMergeResolver.materializeToCas(storage, planned.mergeResolution());
		UpdateTransaction transaction = UpdateTransaction.createLeave(
				forget ? UpdateTransaction.Purpose.MODPACK_REMOVAL : UpdateTransaction.Purpose.MODPACK_DEACTIVATION,
				planned.plan(), planned.expectedPriorIntent(), storage.overlayDigest(planned.installed().modpackId),
				planned.plannedAgainst());
		return built(transaction, planned.mergeResolution(), null);
	}

	private static UpdateCommit.Built built(
			UpdateTransaction transaction,
			ClientMergeResolver.Resolution merges,
			SelectedModpackTarget target) {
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
