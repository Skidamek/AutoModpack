package pl.skidam.automodpack_core.client;

import pl.skidam.automodpack_core.loader.ModpackLoadRequest;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.UpdateTransaction;

public final class BenchPlanDriver {
	private static final ModpackLoaderService LOADER = new ModpackLoaderService() {
		@Override
		public void loadModpack(ModpackLoadRequest request) {}
	};

	private BenchPlanDriver() {}

	public static UpdateTransaction plan(ClientStorage storage, SelectedModpackTarget target) throws Exception {
		storage.selections().put(target.manifest().modpackId(), target.selection().intent());
		return TestApplyPath.updateTransaction(storage, target, ExistingMods.NONE, LOADER, "fabric");
	}
}
