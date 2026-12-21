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
import pl.skidam.automodpack_core.export.LauncherArchive;
import pl.skidam.automodpack_core.export.LauncherPacks;
import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Launcher packs that hold only AutoModpack and a bootstrap file. They name the server and never a pack version, so
 * whoever imports one gets what the server publishes at that moment.
 */
final class StarterPacks {
	private StarterPacks() {}

	/** {@code purpose} ends both file names, so a pack that holds a secret is told apart from one that does not. */
	static LauncherPacks write(
			Path gameDirectory,
			String name,
			String purpose,
			ConnectionJsons.KnownHostsBootstrapFields bootstrapFields,
			PlatformSourceLookup platforms) throws IOException {
		Environment environment = Environment.current();
		// A server's mods folder may link to a shared jar; the exporters only read regular files.
		Path modJar = environment.thisModJar().toRealPath();
		if (!Files.isRegularFile(modJar)) throw new IOException("AutoModpack does not run from a jar here: " + modJar);
		ModpackContentItem mod = item("mods/automodpack-" + environment.modVersion() + ".jar", modJar);
		Path exports = Files.createDirectories(gameDirectory.resolve(StoragePaths.EXPORTS_DIR));
		Path bootstrapFile = Files.createTempFile(exports, ".bootstrap-", DurableFiles.TEMPORARY_SUFFIX);
		try {
			Files.writeString(bootstrapFile, ConfigTools.GSON.toJson(bootstrapFields), StandardCharsets.UTF_8);
			ModpackContentItem bootstrap = item(LogicalPath.normalize(BOOTSTRAP_FILE.toString()), bootstrapFile);
			ModpackContentFields target = new ModpackContentFields(new LinkedHashSet<>(List.of(mod, bootstrap)));
			return LauncherPacks.write(
					gameDirectory, LauncherArchive.fileName(name, Environment.MOD_ID) + "-" + purpose, name, target,
					Map.of(mod.sha1, modJar, bootstrap.sha1, bootstrapFile)::get, platforms);
		} finally {
			Files.deleteIfExists(bootstrapFile);
		}
	}

	private static ModpackContentItem item(String path, Path file) throws IOException {
		return new ModpackContentItem(path, Files.size(file), false, HashUtils.hashFile(file), null);
	}
}
