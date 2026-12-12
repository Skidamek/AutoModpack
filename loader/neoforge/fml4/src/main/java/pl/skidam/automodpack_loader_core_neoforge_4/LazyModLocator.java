package pl.skidam.automodpack_loader_core_neoforge_4;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import net.neoforged.neoforgespi.locating.IDependencyLocator;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFile;
import net.neoforged.neoforgespi.locating.IModFileCandidateLocator;

import pl.skidam.automodpack_core.loader.GenerationProbes;
import pl.skidam.automodpack_core.loader.ImplStore;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_loader_core_neoforge_4.mods.ImplMount;

/**
 * Generation guard and linkage: see {@link GenerationProbes}. The securejarhandler types live in {@link ImplMount},
 * which only the fml4 generation ever links, so this class's bytecode stays verifiable on every generation.
 */
@SuppressWarnings("unused")
public class LazyModLocator implements IDependencyLocator {

	@Override
	public void scanMods(List<IModFile> loadedMods, IDiscoveryPipeline pipeline) {
		// Coexists with the 21.10+ locators in the universal outer jar; only the ModLauncher-era generation may act.
		if (!GenerationProbes.NEOFORGE_FML4) return;

		try {
			if (MissingImpl.reportIfUncovered(LazyModLocator.class, pipeline)) return;
			// The outer jar's nested impl carries no jarjar metadata anymore, so surface it explicitly:
			// extract it where a real file is needed anyway and mount it as this launch's impl mod.
			pipeline.addModFile(ImplMount.createModFile(ImplStore.select(LazyModLocator.class, "neoforge")));
		} catch (Exception e) {
			throw new RuntimeException(e);
		}

		// Replay the dependency locators of early-service jars (e.g. Ixeris) so their real
		// (inner) mod loads in place, from the active projection, without being copied to the
		// standard mods directory.
		List<Path> earlyServiceJars = new ArrayList<>();
		for (Path path : LoaderServices.loadPlan().mods()) {
			if (EarlyServiceLayer.isEarlyServiceJar(path)) earlyServiceJars.add(path);
		}
		EarlyServiceLayer.runDependencyLocators(earlyServiceJars, loadedMods, pipeline);
	}

	@Override
	public int getPriority() {
		return IModFileCandidateLocator.LOWEST_SYSTEM_PRIORITY;
	}
}
