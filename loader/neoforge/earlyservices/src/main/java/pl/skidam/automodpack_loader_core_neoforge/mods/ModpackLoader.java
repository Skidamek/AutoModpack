package pl.skidam.automodpack_loader_core_neoforge.mods;

import java.util.Set;

import pl.skidam.automodpack_core.loader.LoadPlan;
import pl.skidam.automodpack_core.loader.LoaderServicePaths;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.ModpackLoadRequest;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;

public class ModpackLoader implements ModpackLoaderService {

	@Override
	public Set<String> forceCopyServices() {
		// NeoForge picks the early-window provider and creates the window in the same call, before and
		// out of reach of anything we can do from the active projection - a mod needing it must be copied
		// to standard mods/, like the fml4 twin.
		return Set.of(LoaderServicePaths.NEOFORGE_IMMEDIATE_WINDOW_PROVIDER);
	}

	@Override
	public void loadModpack(ModpackLoadRequest request) {
		LoaderServices.publishLoadPlan(LoadPlan.select(request, request::isMod));
	}
}
