package pl.skidam.automodpack_core.host;

import java.nio.file.Path;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.Supplier;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.modpack.candidate.PackOwnedFiles;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;

/** The executor shapes tests build; production wires its executor through {@link ModpackExecutor#ModpackExecutor(Path, ModpackExecutor.OwnedFiles)}. */
public final class TestExecutors {
	private TestExecutors() {}

	public static ModpackExecutor at(Path serverRoot, Path groupRoot, Path generationRoot) {
		return new ModpackExecutor(
				serverRoot, groupRoot, generationRoot, ModpackExecutor.productionDeps(
						serverRoot, generationRoot, PlatformSourceLookup.none(), () -> PackOwnedFiles.NONE));
	}

	public static ModpackExecutor.Deps deps(
			GenerationStore generationStore,
			ModpackExecutor.CandidateScan candidateScan,
			ThreadPoolExecutor creationExecutor) {
		return deps(generationStore, candidateScan, creationExecutor, hosting -> {
			NettyServer runningHost = Hosting.serverOrNull();
			if (runningHost != null) runningHost.replacePaths(hosting);
		}, ServerConfigStore::installed, PlatformSourceLookup.none());
	}

	public static ModpackExecutor.Deps deps(
			GenerationStore generationStore,
			ModpackExecutor.CandidateScan candidateScan,
			ThreadPoolExecutor creationExecutor,
			ModpackExecutor.HostingBinder hostingBinder,
			Supplier<ServerConfigJsons.ServerConfigFieldsV3> config,
			PlatformSourceLookup platformSourceLookup) {
		return new ModpackExecutor.Deps(
				generationStore, candidateScan, creationExecutor, hostingBinder, config, platformSourceLookup,
				() -> PackOwnedFiles.NONE);
	}
}
