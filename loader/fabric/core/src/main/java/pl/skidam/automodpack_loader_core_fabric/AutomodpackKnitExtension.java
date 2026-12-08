package pl.skidam.automodpack_loader_core_fabric;

import java.nio.file.Path;

import net.fabricmc.loader.api.FabricLoader;
import xyz.bluspring.knit.loader.api.KnitModScanSetupApi;
import xyz.bluspring.knit.loader.api.KnitNativeModCompatExtension;

import pl.skidam.automodpack_core.update.ProjectionAvailability;

/**
 * Hands the active projection's mods directory to Kilt's mod scan, so (Neo)Forge mods
 * synced into the projection are discovered and loaded by Kilt like mods in the standard
 * mods directory. Fabric-side mods of the projection are injected into the loader by
 * AutoModpack itself and are skipped by the scan as natively present.
 *
 * The directory is handed over when AutoModpack's own gate says the projection would
 * load: the mods folder exists, and selected does not disagree with active-state. A
 * missing pointer with jars on disk still loads. A half pointer (one of selected /
 * active-state missing, or the ids differ) is not exposed. Kilt sees exactly the
 * directory AutoModpack would load from.
 *
 * The handover is the raw directory, and dedup against the standard mods directory is
 * Kilt's own (mods already discovered natively are skipped) - that is also what lets a
 * mod the player pinned there keep shadowing the projection's copy.
 *
 * Discovered through META-INF/services; runs inside Kilt's scan setup, before any
 * directory is walked. Without Kilt this class is never loaded.
 */
public class AutomodpackKnitExtension implements KnitNativeModCompatExtension {
	@Override
	public void setupModScanning(KnitModScanSetupApi api) {
		FabricLoader loader = FabricLoader.getInstance();
		String mcVersion = loader.getModContainer("minecraft")
				.map(container -> container.getMetadata().getVersion().getFriendlyString())
				.orElse(null);
		Path modsDir = ProjectionAvailability.loadableModsDirectory(loader.getGameDir(), mcVersion, "fabric");
		if (modsDir != null) api.addModDirectory(modsDir);
	}
}
