package pl.skidam.automodpack_loader_core_neoforge_4;

import java.io.IOException;

import net.neoforged.fml.ModLoadingIssue;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;

import pl.skidam.automodpack_core.client.UnsupportedGame;
import pl.skidam.automodpack_core.loader.EarlyLaunchEnvironment;
import pl.skidam.automodpack_core.loader.ImplStore;

/**
 * NeoForge's loading error screen for a launch the jar carries no impl for, showing our line.
 */
final class MissingImpl {
	private MissingImpl() {}

	/** Reports the issue and returns true when this launch has no impl to mount. */
	static boolean reportIfUncovered(Class<?> outerClass, IDiscoveryPipeline pipeline) throws IOException {
		String mcVersion = EarlyLaunchEnvironment.MC_VERSION;
		if (mcVersion == null) {
			throw new IllegalStateException(
					"AutoModpack cannot tell the Minecraft version before mounting the impl jar");
		}
		if (ImplStore.covers(outerClass, "neoforge", mcVersion)) return false;
		// "{0}" is no FML key, so FML uses it as the pattern and prints our line verbatim, as Forge does for its "{3}".
		pipeline.addIssue(ModLoadingIssue.error("{0}", UnsupportedGame.reason(mcVersion)));
		return true;
	}
}
