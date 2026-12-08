package pl.skidam.automodpack_loader_core_modlauncher;

import java.util.List;
import java.util.function.BiFunction;

import cpw.mods.modlauncher.api.IEnvironment;
import cpw.mods.modlauncher.api.IModuleLayerManager;
import cpw.mods.modlauncher.api.ITransformationService;
import joptsimple.OptionSpecBuilder;

/**
 * The ModLauncher lifecycle a loader generation's real {@code ITransformationService} forwards to the in-place
 * services: the universal outer jar carries both generations' providers, and ServiceLoader instantiates the other
 * generation's service on this loader too, so {@link #active()} gates every call. Every type in these signatures is
 * erasure-identical across modlauncher 9/10/11; generation-specific work stays in the subclass's {@code onLoad}.
 *
 * <p>
 * Every lifecycle call below therefore fires at ModLauncher's own native time, batched with every other real
 * transformation service: all {@code onLoad}, then all {@code initialize}, then scanning. That ordering is what
 * modpack-folder services need, for example Sinytra Connector's {@code initialize()} must run after NeoForge assigns
 * the window provider.
 */
public abstract class GenerationTransformationService implements ITransformationService {
	protected abstract boolean active();

	@Override
	public void arguments(BiFunction<String, String, OptionSpecBuilder> argumentBuilder) {
		if (active()) ModLauncherEarlyServiceBridge.arguments(argumentBuilder);
	}

	@Override
	public void argumentValues(OptionResult option) {
		if (active()) ModLauncherEarlyServiceBridge.argumentValues(option);
	}

	@Override
	public void initialize(IEnvironment environment) {
		if (active()) {
			ModLauncherEarlyServiceBridge
					.forEachTransformationService("initialize", service -> service.initialize(environment));
		}
	}

	@Override
	public List<Resource> beginScanning(IEnvironment environment) {
		return active()
				? ModLauncherEarlyServiceBridge.collectFromTransformationServices(
						"beginScanning", service -> service.beginScanning(environment))
				: List.of();
	}

	@Override
	public List<ITransformationService.Resource> completeScan(IModuleLayerManager layerManager) {
		return active()
				? ModLauncherEarlyServiceBridge.collectFromTransformationServices(
						"completeScan", service -> service.completeScan(layerManager))
				: List.of();
	}

	// transformers() stays with each generation: ModLauncher 9/10 and 11 declare incompatible wildcard return types.
}
