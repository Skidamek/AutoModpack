package pl.skidam.automodpack_core.client;

import java.util.function.BiPredicate;

import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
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
			boolean prepareObjects) throws Exception {
		return plan(storage, target, mods, loader, loaderType, prepareObjects, (uid, version) -> true);
	}

	static ApplyPlan.PreparedPlan plan(
			ClientStorage storage,
			SelectedModpackTarget target,
			ExistingMods mods,
			ModpackLoaderService loader,
			String loaderType,
			boolean prepareObjects,
			BiPredicate<String, String> launcherVersionKnown) throws Exception {
		ApplyPlan plans = new ApplyPlan(storage, loader, loaderType);
		ApplyPlan.PreparedPlan observed = plans
				.plan(target, mods, ClientGenerationDiff.plan(storage, target), false, launcherVersionKnown);
		if (prepareObjects) {
			plans.requireObjects(observed);
		}
		return observed;
	}

	static ApplyPlan.PreparedPlan removal(ClientStorage storage, ModpackLoaderService loader, String loaderType)
			throws Exception {
		return new ApplyPlan(storage, loader, loaderType).prepareRemoval();
	}

	static UpdateTransaction updateTransaction(
			ClientStorage storage,
			SelectedModpackTarget target,
			ExistingMods mods,
			ModpackLoaderService loader,
			String loaderType) throws Exception {
		ApplyPlan.PreparedPlan prepared = plan(storage, target, mods, loader, loaderType, false);
		return new ApplyPlan(storage, loader, loaderType).transaction(prepared, false, null).transaction();
	}

	static UpdateTransaction removalTransaction(
			ClientStorage storage,
			ModpackLoaderService loader,
			String loaderType,
			boolean removal) throws Exception {
		ApplyPlan plans = new ApplyPlan(storage, loader, loaderType);
		return plans.transaction(plans.prepareRemoval(), removal, null).transaction();
	}
}
