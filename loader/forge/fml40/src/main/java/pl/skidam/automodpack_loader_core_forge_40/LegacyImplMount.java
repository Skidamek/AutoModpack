package pl.skidam.automodpack_loader_core_forge_40;

import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;

import net.minecraftforge.fml.loading.moddiscovery.AbstractJarFileDependencyLocator;
import net.minecraftforge.forgespi.locating.IModFile;

/** Forge 1.18.2's createMod returns Optional; the only call AutoModpack compiles against that generation's forgespi. Never ServiceLoaded. */
public final class LegacyImplMount extends AbstractJarFileDependencyLocator implements Function<Path, IModFile> {
	@Override
	public IModFile apply(Path jar) {
		// securejarhandler 1.0.8+, so Forge 40.2.3+
		return createMod(jar).orElseThrow();
	}

	@Override
	public String name() {
		return "automodpack_legacy_impl";
	}

	@Override
	public void initArguments(Map<String, ?> arguments) {}
}
