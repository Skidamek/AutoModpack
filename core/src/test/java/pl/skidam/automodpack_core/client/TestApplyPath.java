package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.function.BiPredicate;

import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.PlannedAgainst;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePlanner;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/** The production plan path without a network: diff, reconcile, census verification, planner, and the same gates. */
final class TestApplyPath {
	private TestApplyPath() {}

	static ModpackApply.PreparedPlan plan(ClientStorage storage, SelectedModpackTarget target, ExistingMods mods, ModpackLoaderService loader, String loaderType, FileCache cache,
			ModFileCache modCache, boolean prepareObjects) throws IOException {
		return plan(storage, target, mods, loader, loaderType, cache, modCache, prepareObjects, (uid, version) -> true);
	}

	static ModpackApply.PreparedPlan plan(ClientStorage storage, SelectedModpackTarget target, ExistingMods mods, ModpackLoaderService loader, String loaderType, FileCache cache,
			ModFileCache modCache, boolean prepareObjects, BiPredicate<String, String> launcherVersionKnown) throws IOException {
		ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
				new ClientGenerationDiff.Request(target, storage.clientConfig().current(), ClientGenerationDiff.Scope.PLAN), cache, modCache, loader);
		observed = ClientGenerationDiff.reconcile(storage, observed, cache);
		observed = ClientGenerationDiff.afterAcquisition(storage, observed, cache, modCache, loader);
		UpdatePlan plan = UpdatePlanner.plan(observed.plannerInput(observed.plannedConfig(), mods));
		ModpackApply.requireFileSlots(storage, plan);
		plan = ModpackApply.withSwitchConsequences(storage, loaderType, plan, LauncherVersionSwapper.Versions.advertisedBy(target.flatTarget()), observed.pending(), observed.installed(),
				observed.logicalConfig().syncVersions, launcherVersionKnown);
		if (prepareObjects) ModpackApply.preparePlanObjects(storage, plan, target.flatTarget(), cache);
		return new ModpackApply.PreparedPlan(plan, observed.files(), UnownedLocalMods.of(storage, observed.installed(), observed.files(), plan, observed.mods().standardMods(),
				storage.clientConfig().current()), observed.overlay().digest(), new PlannedAgainst(observed.expectedConfig(), observed.installed() == null ? null : observed.installed().ownershipLedger));
	}

	static ModpackApply.RemovalPreparation removal(ClientStorage storage, ModpackLoaderService loader, String loaderType, FileCache cache) throws IOException {
		ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
				new ClientGenerationDiff.Request(null, storage.clientConfig().current(), ClientGenerationDiff.Scope.REMOVAL), cache, null, loader);
		ClientGenerationDiff.Result reconciled = ClientGenerationDiff.reconcile(storage, observed, cache);
		UpdatePlan plan = UpdatePlanner.planRemoval(reconciled.removalInput(reconciled.plannedConfig()));
		ModpackApply.requireFileSlots(storage, plan);
		plan = ModpackApply.withSwitchConsequences(storage, loaderType, plan, null, reconciled.pending(), reconciled.installed(), reconciled.logicalConfig().syncVersions);
		SelectionIntent expectedPrior = new ClientGenerationStore(storage).appliedSelection(reconciled.installed().modpackId).orElse(null);
		return new ModpackApply.RemovalPreparation(plan, reconciled.installed(), reconciled.baseline().priorGameDir(), expectedPrior, reconciled.logicalConfig(), reconciled.plannedConfig(),
				reconciled.files(), new PlannedAgainst(reconciled.expectedConfig(), reconciled.installed().ownershipLedger));
	}

	static UpdateTransaction updateTransaction(ClientStorage storage, SelectedModpackTarget target, ExistingMods mods, ModpackLoaderService loader, String loaderType, FileCache cache,
			ModFileCache modCache) throws IOException {
		ModpackApply.PreparedPlan prepared = plan(storage, target, mods, loader, loaderType, cache, modCache, false);
		return UpdateTransaction.create(prepared.plan(), target, prepared.overlayDigest(), prepared.plannedAgainst());
	}

	static UpdateTransaction removalTransaction(ClientStorage storage, ModpackLoaderService loader, String loaderType, FileCache cache, boolean removal) throws IOException {
		ModpackApply.RemovalPreparation prepared = removal(storage, loader, loaderType, cache);
		return removal
				? UpdateTransaction.createRemoval(prepared.plan(), ClientPlatform.current(), prepared.expectedPriorIntent(),
						storage.overlayDigest(prepared.installed().modpackId), prepared.plannedAgainst())
				: UpdateTransaction.createDeactivation(prepared.plan(), ClientPlatform.current(), prepared.expectedPriorIntent(),
						storage.overlayDigest(prepared.installed().modpackId), prepared.plannedAgainst());
	}
}
