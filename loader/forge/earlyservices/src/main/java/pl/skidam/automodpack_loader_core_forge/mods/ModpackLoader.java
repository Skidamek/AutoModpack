package pl.skidam.automodpack_loader_core_forge.mods;

import java.util.Set;

import pl.skidam.automodpack_core.loader.ConnectorFallback;
import pl.skidam.automodpack_core.loader.LoadPlan;
import pl.skidam.automodpack_core.loader.LoaderServicePaths;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.ModpackLoadRequest;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;

public class ModpackLoader implements ModpackLoaderService {

	@Override
	public Set<String> forceCopyServices() {
		// Forge discovers this provider from standard mods/ before AutoModpack's in-place hook.
		return Set.of(LoaderServicePaths.FORGE_IMMEDIATE_WINDOW_PROVIDER);
	}

	@Override
	public void loadModpack(ModpackLoadRequest request) {
		LoaderServices.publishLoadPlan(LoadPlan.select(request, jar -> request.isModCompatible(jar, "forge")));
		// The plan keeps only Forge-compatible jars, so a plain Fabric jar never reaches discovery: Connector is offered the
		// whole pack list here, unlike the NeoForge families, which offer only the paths native discovery could not claim.
		ConnectorFallback.offer(request.modpackMods());
	}
}
