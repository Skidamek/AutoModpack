package pl.skidam.automodpack_loader_core_neoforge;

import net.neoforged.fml.loading.ProgramArgs;
import net.neoforged.neoforgespi.EarlyBootstrapper;

/**
 * FML 12.0.10+ early hook (every env, including headless). Hosts the projection's early-service jars
 * and runs their EarlyBootstrappers; FML's later graphics pass runs their GraphicsBootstrappers natively.
 */
public class EarlyBootstrap implements EarlyBootstrapper {

	@Override
	public String name() {
		return "automodpack";
	}

	@Override
	public void bootstrap(ProgramArgs arguments) {
		// FML materialized its EarlyBootstrapper list before this call, so hosted ones run here with the same ProgramArgs object it passes to natives.
		// Its graphics pass is still ahead and finds the hosted GraphicsBootstrappers itself, so they are not replayed.
		EarlyServiceBootstrapper.run(
				jars -> EarlyModLocator.invokeHosted(
						jars, EarlyModLocator.host(jars), EarlyServiceLayer.EARLY_BOOTSTRAPPER_SERVICE,
						EarlyBootstrapper.class, hosted -> hosted.bootstrap(arguments)));
	}
}
