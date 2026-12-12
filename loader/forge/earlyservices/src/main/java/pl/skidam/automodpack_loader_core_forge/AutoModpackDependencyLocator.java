package pl.skidam.automodpack_loader_core_forge;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import net.minecraftforge.fml.loading.moddiscovery.AbstractJarFileDependencyLocator;
import net.minecraftforge.forgespi.locating.IModFile;

import pl.skidam.automodpack_core.loader.ImplStore;

/**
 * Serves FML 1.19+'s dependency pass, contributing only the embedded impl mod file. Only ever
 * ServiceLoaded on Forge 1.19.2 and 1.20.1: 1.18.2's forgespi has no IDependencyLocator, and
 * NeoForge renamed the whole package.
 */
@SuppressWarnings("unused")
public class AutoModpackDependencyLocator extends AbstractJarFileDependencyLocator {
	@Override
	public String name() {
		return "automodpack";
	}

	@Override
	public void initArguments(Map<String, ?> arguments) {
		EarlyServiceLayer.captureLaunchArguments(arguments);
	}

	/** Only the embedded impl: EarlyServiceLayer#orderDependencyLocators pins this provider first so JarInJar expands its nested MixinExtras; hosted jars run from HostedDependencyLocator, last. */
	@Override
	public List<IModFile> scanMods(Iterable<IModFile> loadedMods) {
		List<IModFile> out = new ArrayList<>(1);
		try {
			MissingImpl.throwIfUncovered(AutoModpackDependencyLocator.class);
			out.add(createMod(ImplStore.select(AutoModpackDependencyLocator.class, "forge")).file());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return out;
	}
}
