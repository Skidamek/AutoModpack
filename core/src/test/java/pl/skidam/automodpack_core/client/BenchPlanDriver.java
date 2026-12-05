package pl.skidam.automodpack_core.client;

import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoadRequest;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.cache.FileCache;

public final class BenchPlanDriver {
	private static final ModpackLoaderService LOADER = new ModpackLoaderService() {
		@Override
		public void loadModpack(ModpackLoadRequest request) {}
	};

	private BenchPlanDriver() {}

	public static UpdateTransaction plan(ClientStorage storage, SelectedModpackTarget target) throws Exception {
		storage.selections().put(target.manifest().modpackId(), target.selection().intent());
		try (FileCache cache = FileCache.open(storage.fileCacheFile()); ModFileCache mods = ModFileCache.open(storage.modCacheFile())) {
			return TestApplyPath.updateTransaction(storage, target, ExistingMods.NONE, LOADER, "fabric", cache, mods);
		}
	}
}
