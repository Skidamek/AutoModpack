package pl.skidam.automodpack_loader_core_forge.loader;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLLoader;
import net.minecraftforge.fml.loading.VersionInfo;
import net.minecraftforge.fml.loading.moddiscovery.ModInfo;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.loader.EarlyLaunchEnvironment;
import pl.skidam.automodpack_core.loader.LoaderManagerService;

@SuppressWarnings("unused")
public class LoaderManager implements LoaderManagerService {

	@Override
	public ModPlatform getPlatformType() {
		return ModPlatform.FORGE;
	}

	@Override
	public String getLoaderVersion() {
		// versionInfo() is still null when Preload runs from onLoad() (see AutoModpackTransformationService).
		if (Environment.isPrelaunching() && EarlyLaunchEnvironment.LOADER_VERSION != null) {
			return EarlyLaunchEnvironment.LOADER_VERSION;
		}
		VersionInfo versionInfo = FMLLoader.versionInfo();
		if (versionInfo != null) return versionInfo.forgeVersion();
		throw new IllegalStateException("Forge version is not available yet");
	}

	@Override
	public EnvironmentType getEnvironmentType() {
		// At mod-construction time the loader-native dist is authoritative: the --launchTarget heuristic exists only
		// for preload, where FMLLoader's dist is not populated yet. Trusting it past preload let a stale or misparsed
		// launchTarget report CLIENT on a real dedicated server and crash mod construction.
		if (Environment.isPrelaunching() && EarlyLaunchEnvironment.IS_CLIENT != null) {
			return EarlyLaunchEnvironment.IS_CLIENT ? EnvironmentType.CLIENT : EnvironmentType.SERVER;
		}
		return FMLLoader.getDist() == Dist.CLIENT ? EnvironmentType.CLIENT : EnvironmentType.SERVER;
	}

	@Override
	public String getModVersion(String modId) {
		if (Environment.isPrelaunching()) {
			if (!"minecraft".equals(modId)) return null;
			if (EarlyLaunchEnvironment.MC_VERSION != null) return EarlyLaunchEnvironment.MC_VERSION;
			VersionInfo versionInfo = FMLLoader.versionInfo();
			if (versionInfo != null) return versionInfo.mcVersion();
			throw new IllegalStateException("Minecraft version is not available yet");
		}
		ModInfo modInfo = FMLLoader.getLoadingModList()
				.getMods()
				.stream()
				.filter(mod -> mod.getModId().equals(modId))
				.findFirst()
				.orElse(null);
		return modInfo == null ? null : modInfo.getVersion().toString();
	}

	@Override
	public boolean isDevelopmentEnvironment() {
		// FMLLoader reports every launch as development until its launch handler is set, which happens after preload.
		if (Environment.isPrelaunching() && EarlyLaunchEnvironment.IS_DEVELOPMENT != null) {
			return EarlyLaunchEnvironment.IS_DEVELOPMENT;
		}
		return !FMLLoader.isProduction();
	}
}
