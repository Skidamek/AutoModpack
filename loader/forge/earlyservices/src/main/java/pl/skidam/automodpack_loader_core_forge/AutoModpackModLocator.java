package pl.skidam.automodpack_loader_core_forge;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import net.minecraftforge.fml.loading.moddiscovery.AbstractJarFileModLocator;
import net.minecraftforge.forgespi.locating.IModFile;
import net.minecraftforge.forgespi.locating.IModLocator;

import pl.skidam.automodpack_core.loader.GenerationProbes;
import pl.skidam.automodpack_core.loader.ImplStore;
import pl.skidam.automodpack_core.loader.LoaderServices;

/**
 * Serves FML's candidate discovery pass on every legacy Forge generation, plus the dependency pass on
 * 1.18.2, whose forgespi routes both through one IModLocator list. The only {@code IModLocator}
 * provider in the universal outer jar, so ServiceLoader loads it on every Forge generation.
 */
@SuppressWarnings("unused")
public class AutoModpackModLocator extends AbstractJarFileModLocator {
	// 1.18.2 only: its dependency pass runs on this same instance, and createMod's return type there is Optional.
	private static final Function<Path, IModFile> LEGACY_IMPL_MOUNT = GenerationProbes.FORGE_FML40 ? legacyImplMount()
			: null;

	@Override
	public String name() {
		return "automodpack";
	}

	@Override
	public void initArguments(Map<String, ?> arguments) {
		EarlyServiceLayer.captureLaunchArguments(arguments);
	}

	@Override
	public Stream<Path> scanCandidates() {
		// Preload and the early-service bootstrap ran in AutoModpackTransformationService#onLoad. Early-service jars
		// must not load as mods here: native Forge excludes them too, and their real mod comes from their own locator.
		return LoaderServices.loadPlan().mods().stream().filter(path -> !EarlyServiceLayer.isEarlyServiceJar(path));
	}

	/** Erases to ()List on every generation; elements are IModFile on 1.18.2 and ModFileOrException on 1.19+, built by super and by the hosted locators of the running generation. */
	@Override
	public List<IModLocator.ModFileOrException> scanMods() {
		if (GenerationProbes.FORGE_FML40) EarlyServiceLayer.pinLegacyModLocatorFirst();
		List<Object> results = new ArrayList<>(super.scanMods());
		for (Path jar : EarlyServiceLayer.registeredJars()) EarlyServiceLayer.runCandidateLocators(jar, results);
		if (GenerationProbes.FORGE_FML47) EarlyServiceLayer.orderDependencyLocators();
		@SuppressWarnings("unchecked")
		List<IModLocator.ModFileOrException> typed = (List<IModLocator.ModFileOrException>) (List<?>) results;
		return typed;
	}

	/** 1.18.2's dependency pass (no IDependencyLocator there); unreachable on 1.19+, whose IModLocator has no such method. */
	public List<IModFile> scanMods(Iterable<IModFile> loadedMods) {
		if (LEGACY_IMPL_MOUNT == null) return List.of();
		List<IModFile> out = new ArrayList<>();
		try {
			MissingImpl.throwIfUncovered(AutoModpackModLocator.class);
			out.add(LEGACY_IMPL_MOUNT.apply(ImplStore.select(AutoModpackModLocator.class, "forge")));
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		EarlyServiceLayer.runLegacyHostedDependencyLocators(loadedMods, out);
		return out;
	}

	@SuppressWarnings("unchecked")
	private static Function<Path, IModFile> legacyImplMount() {
		try {
			return (Function<Path, IModFile>) Class
					.forName(
							"pl.skidam.automodpack_loader_core_forge_40.LegacyImplMount", true,
							AutoModpackModLocator.class.getClassLoader())
					.getDeclaredConstructor()
					.newInstance();
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Failed to instantiate Forge 1.18.2's impl mount", e);
		}
	}
}
