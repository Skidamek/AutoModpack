package pl.skidam.automodpack_core.client;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.launchers.LauncherVersionDirectory;
import pl.skidam.automodpack_core.launchers.PrismMetaDirectory;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.UpdateTransaction;

/** Test seam over the production plan pipeline; the production observe/plan/transaction path stays the only copy. */
final class TestApplyPath {
	private TestApplyPath() {}

	static ApplyPlan.PreparedPlan plan(
			ClientStorage storage,
			SelectedModpackTarget target,
			ExistingMods mods,
			ModpackLoaderService loader,
			String loaderType,
			FileCache cache,
			ModFileCache modCache,
			boolean prepareObjects) throws Exception {
		return plan(
				storage, target, mods, loader, loaderType, cache, modCache, prepareObjects,
				(uid, version) -> LauncherVersionDirectory.KNOWN);
	}

	static ApplyPlan.PreparedPlan plan(
			ClientStorage storage,
			SelectedModpackTarget target,
			ExistingMods mods,
			ModpackLoaderService loader,
			String loaderType,
			FileCache cache,
			ModFileCache modCache,
			boolean prepareObjects,
			LauncherVersionDirectory launcherVersions) throws Exception {
		ApplyPlan plans = new ApplyPlan(storage, loader, loaderType, null, launcherVersions);
		ApplyPlan.PreparedPlan observed = plans.observe(target, mods, false, false);
		if (prepareObjects) plans.preparePlanObjects(observed.plan(), target.flatTarget());
		return observed;
	}

	static ApplyPlan.Removal removal(
			ClientStorage storage,
			ModpackLoaderService loader,
			String loaderType,
			FileCache cache) throws Exception {
		return new ApplyPlan(storage, loader, loaderType, null, new PrismMetaDirectory()).prepareRemoval();
	}

	static UpdateTransaction updateTransaction(
			ClientStorage storage,
			SelectedModpackTarget target,
			ExistingMods mods,
			ModpackLoaderService loader,
			String loaderType,
			FileCache cache,
			ModFileCache modCache) throws Exception {
		ApplyPlan.PreparedPlan prepared = plan(storage, target, mods, loader, loaderType, cache, modCache, false);
		return UpdateTransaction.create(prepared.plan(), target, prepared.overlayDigest(), prepared.plannedAgainst());
	}

	static UpdateTransaction removalTransaction(
			ClientStorage storage,
			ModpackLoaderService loader,
			String loaderType,
			FileCache cache,
			boolean removal) throws Exception {
		ApplyPlan.Removal prepared = removal(storage, loader, loaderType, cache);
		return ApplyPlan.transactionOf(prepared, removal, storage.overlayDigest(prepared.installed().modpackId));
	}
}
