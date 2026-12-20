package pl.skidam.automodpack_core.client;

import java.util.function.BiPredicate;

import pl.skidam.automodpack_core.fs.FileCache;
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
		return plan(storage, target, mods, loader, loaderType, cache, modCache, prepareObjects, (uid, version) -> true);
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
			BiPredicate<String, String> launcherVersionKnown) throws Exception {
		ApplyPlan plans = new ApplyPlan(storage, loader, loaderType, null);
		ApplyPlan.PreparedPlan observed = plans.observe(target, mods, false, false, launcherVersionKnown);
		if (prepareObjects) {
			plans.preparePlanObjects(observed.plan(), target.flatTarget(), observed.mergeResolution());
		}
		return observed;
	}

	static ApplyPlan.Removal removal(
			ClientStorage storage,
			ModpackLoaderService loader,
			String loaderType,
			FileCache cache) throws Exception {
		return new ApplyPlan(storage, loader, loaderType, null).prepareRemoval();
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
		ApplyPlan plans = new ApplyPlan(storage, loader, loaderType, null);
		ApplyPlan.Removal prepared = plans.prepareRemoval();
		return plans.transactionOf(prepared, removal, storage.overlayDigest(prepared.installed().modpackId));
	}
}
