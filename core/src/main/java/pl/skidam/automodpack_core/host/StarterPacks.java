package pl.skidam.automodpack_core.host;

import static pl.skidam.automodpack_core.storage.StoragePaths.BOOTSTRAP_FILE;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.CurseForgeExporter;
import pl.skidam.automodpack_core.modpack.LauncherArchive;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.modpack.MrpackExporter;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Launcher packs that hold only AutoModpack and a bootstrap file. They name the server and never a pack version, so
 * whoever imports one gets what the server publishes at that moment.
 */
record StarterPacks(Path mrpack, Path curseForge) {

	/** {@code purpose} ends both file names, so a pack that holds a secret is told apart from one that does not. */
	static StarterPacks write(
			Path gameDirectory,
			String name,
			String purpose,
			ConnectionJsons.KnownHostsBootstrapFields bootstrapFields,
			MrpackExporter.Links links) throws IOException {
		Environment environment = Environment.current();
		// A server's mods folder may link to a shared jar; the exporters only read regular files.
		Path modJar = environment.thisModJar().toRealPath();
		if (!Files.isRegularFile(modJar)) throw new IOException("AutoModpack does not run from a jar here: " + modJar);
		ModpackContentItem mod = item("mods/automodpack-" + environment.modVersion() + ".jar", modJar);
		MrpackExporter.GameVersion game = new MrpackExporter.GameVersion(
				environment.mcVersion(), environment.loader(), environment.loaderVersion());
		Path exports = gameDirectory.resolve(StoragePaths.EXPORTS_DIR).toAbsolutePath().normalize();
		String fileName = LauncherArchive.fileName(name, Environment.MOD_ID) + "-" + purpose;
		Path mrpack = exports.resolve(fileName + MrpackExporter.EXTENSION);
		Path curseForge = exports.resolve(fileName + CurseForgeExporter.EXTENSION);

		Files.createDirectories(exports);
		Path bootstrapFile = Files.createTempFile(exports, ".bootstrap-", DurableFiles.TEMPORARY_SUFFIX);
		try {
			Files.writeString(bootstrapFile, ConfigTools.GSON.toJson(bootstrapFields), StandardCharsets.UTF_8);
			ModpackContentItem bootstrap = item(LogicalPath.normalize(BOOTSTRAP_FILE.toString()), bootstrapFile);
			Map<String, Path> objects = Map.of(mod.sha1, modJar, bootstrap.sha1, bootstrapFile);
			List<ModpackContentItem> items = List.of(mod, bootstrap);
			ModpackContentFields target = new ModpackContentFields(new LinkedHashSet<>(items));
			target.contentToken = environment.modVersion();
			MrpackExporter.export(target, name, game, objects::get, links, mrpack);
			CurseForgeExporter.export(items, name, environment.modVersion(), game, objects::get, curseForge);
		} finally {
			Files.deleteIfExists(bootstrapFile);
		}
		return new StarterPacks(mrpack, curseForge);
	}

	private static ModpackContentItem item(String path, Path file) throws IOException {
		return new ModpackContentItem(path, Files.size(file), false, HashUtils.hashFile(file), null);
	}
}
