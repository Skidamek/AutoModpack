package pl.skidam.automodpack_core.client;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientProjectionView;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.cache.FileCache;

public final class BenchPlanDriver {
	private BenchPlanDriver() {}

	public static UpdateTransaction plan(ClientStorage storage, SelectedModpackTarget target) throws Exception {
		storage.selections().put(target.manifest().modpackId(), target.selection().intent());
		ClientUpdatePlanBuilder builder = new ClientUpdatePlanBuilder(storage, request -> {}, "fabric", (uid, version) -> true);
		try (FileCache cache = FileCache.open(storage.fileCacheFile()); ModFileCache mods = ModFileCache.open(storage.modCacheFile())) {
			ClientProjectionView view = ClientProjectionView.observe(storage);
			builder.reconcileEditableState(cache, view, target.flatTarget());
			ClientUpdatePlanBuilder.PreparedPlan prepared = builder.buildPlan(new ClientUpdatePlanBuilder.Input(target, null, new ClientConfigJsons.ClientConfigFieldsV3()), view, cache, mods);
			builder.preparePlanObjects(prepared.plan(), target.flatTarget(), ClientProjectionView.observe(storage), cache);
			return UpdateTransaction.create(prepared.plan(), target, prepared.overlayDigest(), prepared.plannedAgainst());
		}
	}
}
