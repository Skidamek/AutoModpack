package pl.skidam.automodpack_loader_core_neoforge_4;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import cpw.mods.modlauncher.api.IEnvironment;
import cpw.mods.modlauncher.api.ITransformationService;
import cpw.mods.modlauncher.api.ITransformer;

import pl.skidam.automodpack_core.loader.GenerationProbes;
import pl.skidam.automodpack_loader_core_modlauncher.GenerationTransformationService;
import pl.skidam.automodpack_loader_core_modlauncher.ModLauncherEarlyServiceBridge;

/**
 * NeoForge fml4's real, {@code META-INF/services}-shipped {@link ITransformationService}: the base forwards every
 * ordinary lifecycle call to the in-place services at ModLauncher's own native time. Its own name differs from
 * legacy Forge's so the name-keyed service map never sees a duplicate when one universal jar carries both.
 */
public class AutoModpackTransformationService extends GenerationTransformationService {

	static final String NAME = Fml4EarlyServiceGeneration.ARGUMENT_PREFIX;

	@Override
	public String name() {
		return NAME;
	}

	@Override
	protected boolean active() {
		return GenerationProbes.NEOFORGE_FML4;
	}

	@Override
	public void onLoad(IEnvironment env, Set<String> otherServices) {
		if (active()) ModLauncherEarlyServiceBridge.onLoad(env, otherServices);
	}

	@Override
	public List<? extends ITransformer<?>> transformers() {
		return active()
				? ModLauncherEarlyServiceBridge.collectFromTransformationServices(
						"transformers", service -> new ArrayList<>(service.transformers()))
				: List.of();
	}
}
