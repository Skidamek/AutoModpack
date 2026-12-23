package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.loader.NestedConflicts;
import pl.skidam.automodpack_core.loader.PinnedMods;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientGenerationInventory;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.OfflineRepair;

/** Loader-aware entry point for the strictly offline active-pack repair workflow. */
public final class ClientOfflineRepair {
	private final ClientStorage storage;
	private final ModpackLoaderService loader;
	private final Path protectedModPath;
	private final OfflineRepair repair;

	public ClientOfflineRepair(ClientStorage storage, ModpackLoaderService loader) {
		this(storage, loader, Environment.current().thisModJar());
	}

	ClientOfflineRepair(ClientStorage storage, ModpackLoaderService loader, Path protectedModPath) {
		this.storage = Objects.requireNonNull(storage, "client storage");
		this.loader = Objects.requireNonNull(loader, "modpack loader");
		this.protectedModPath = Objects.requireNonNull(protectedModPath, "loaded AutoModpack path")
				.toAbsolutePath()
				.normalize();
		this.repair = new OfflineRepair(storage);
	}

	public OfflineRepair.Prepared inspect() throws IOException {
		return repair.inspect(request());
	}

	public OfflineRepair.Receipt apply(OfflineRepair.Prepared prepared) throws IOException {
		return apply(prepared, Set.of(), Set.of());
	}

	public OfflineRepair.Receipt apply(
			OfflineRepair.Prepared prepared,
			Set<String> editableResetPaths,
			Set<String> unownedModPaths) throws IOException {
		OfflineRepair.Receipt receipt = repair.apply(prepared, editableResetPaths, unownedModPaths);
		if (receipt.waiting()) UpdateRecovery.handoffToHelper();
		return receipt;
	}

	private OfflineRepair.Request request() throws IOException {
		SelectedModpackTarget target = new ClientGenerationStore(storage).readActiveTarget()
				.orElseThrow(() -> new IOException("Repair is available only for the active installed modpack"));
		Set<String> pins = PinnedMods.index(
				TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
						.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new).pinnedModIds);
		FileCache cache = storage.identity().files;
		ModFileCache mods = storage.identity().mods;
		Set<String> forceCopyPaths = ForceCopyPaths.ofActiveMods(
				target.flatTarget().list, loader.forceCopyServices(),
				item -> verifiedSource(item.file, item.size, item.sha1, cache), mods, cache);
		Set<String> pinnedModPaths = new TreeSet<>();
		if (!pins.isEmpty()) {
			for (NestedConflicts.StandardRoot root : ClientGenerationInventory.standardRoots(storage)) {
				if (PinnedMods.matches(pins, root.mod().ids())) pinnedModPaths.add(root.logicalPath());
			}
		}
		return new OfflineRepair.Request(target, forceCopyPaths, protectedModPath, pinnedModPaths);
	}

	private Path verifiedSource(String logicalPath, long size, String hash, FileCache cache) {
		Path object = storage.objectFile(hash);
		if (FileIntegrity.matchesNamed(object, size, hash, cache)) return object;
		Path active = storage.activePath(logicalPath);
		if (FileIntegrity.matchesObject(active, object, size, hash, cache)) return active;
		Path live = storage.gamePath(logicalPath);
		if (FileIntegrity.matches(live, size, hash, cache)) return live;
		return null;
	}

}
