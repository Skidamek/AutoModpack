package pl.skidam.automodpack_loader_core_neoforge;

import java.nio.file.Path;
import java.util.List;

import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.neoforgespi.locating.IDependencyLocator;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFile;
import net.neoforged.neoforgespi.locating.IModFileCandidateLocator;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;

import pl.skidam.automodpack_core.loader.GenerationProbes;
import pl.skidam.automodpack_core.loader.ImplStore;

/**
 * Generation guard and linkage: see {@link GenerationProbes}. The fml.jarcontents types in the body sit behind
 * the {@link GenerationProbes#NEOFORGE_EARLYSERVICES} guard.
 */
@SuppressWarnings("unused")
public class LazyModLocator implements IDependencyLocator {

	@Override
	public void scanMods(List<IModFile> loadedMods, IDiscoveryPipeline pipeline) {
		// Coexists with the fml4 locators in the universal outer jar; only 21.10+ may act.
		if (!GenerationProbes.NEOFORGE_EARLYSERVICES) return;

		try {
			if (MissingImpl.reportIfUncovered(LazyModLocator.class, pipeline)) return;
			Path implJar = ImplStore.select(LazyModLocator.class, "neoforge");
			IModFile modFile = pipeline.readModFile(JarContents.ofPath(implJar), ModFileDiscoveryAttributes.DEFAULT);
			if (modFile != null) pipeline.addModFile(modFile);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public int getPriority() {
		return IModFileCandidateLocator.LOWEST_SYSTEM_PRIORITY;
	}

}
