package pl.skidam.automodpack_core.client;

import static pl.skidam.automodpack_core.storage.StoragePaths.HELPER_DIR;
import static pl.skidam.automodpack_core.storage.StoragePaths.LEGACY_HELPER_STATUS_FILE;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.GameDirectory;

/**
 * The copy of the loaded AutoModpack jar that detached processes run from. The game may delete the jar in
 * {@code mods/} during a self-update, so every helper and restart window uses this copy instead. Boot deletes every
 * other helper copy; a delete that fails because the file is still open is retried on the next boot.
 */
public final class RuntimeJar {
	private static final Logger LOGGER = LogManager.getLogger(RuntimeJar.class);
	private static final String PREFIX = "automodpack-update-helper-";
	private static final String SUPERSEDED_PREFIX = "automodpack-runtime-";
	private static volatile Path current;

	private RuntimeJar() {}

	/** Materializes this process's runtime jar and cleans up old copies. Called once at boot, before anything spawns. */
	public static void prepareForBoot() {
		Path directory = defaultDirectory();
		try {
			Path jar = ensure(sourceJar(), directory);
			current = jar;
			cleanup(directory, jar);
		} catch (IOException e) {
			LOGGER.error("Could not prepare the AutoModpack runtime jar; detached processes will retry when needed", e);
		}
	}

	/** The runtime jar for this process, copying it again if a previous copy disappeared. */
	public static Path current() throws IOException {
		Path jar = current;
		if (jar != null && Files.isRegularFile(jar)) return jar;
		synchronized (RuntimeJar.class) {
			if (current != null && Files.isRegularFile(current)) return current;
			current = ensure(sourceJar(), defaultDirectory());
			return current;
		}
	}

	/** Locates a runtime dependency for a detached process classpath. */
	public static Path dependency(Class<?> type) throws IOException {
		Path path;
		try {
			path = JarUtils.getJarPath(type).toAbsolutePath().normalize();
		} catch (RuntimeException e) {
			throw new IOException("Cannot locate runtime dependency " + type.getName(), e);
		}
		if (!Files.isRegularFile(path) && !Files.isDirectory(path)) {
			throw new IOException("Runtime dependency is unavailable: " + path);
		}
		return path;
	}

	static Path ensure(Path source, Path directory) throws IOException {
		Path sourceJar = source.toAbsolutePath().normalize();
		if (!Files.isRegularFile(sourceJar)) throw new IOException("Runnable AutoModpack JAR is missing: " + sourceJar);
		long size = Files.size(sourceJar);
		FileCache cache = openBootFileCache();
		String hash = FileIntegrity.identityHash(sourceJar, cache);
		if (hash == null) throw new IOException("Cannot hash the runnable AutoModpack JAR");
		Path absoluteDirectory = directory.toAbsolutePath().normalize();
		Files.createDirectories(absoluteDirectory);
		Path runtimeJar = absoluteDirectory.resolve(PREFIX + hash + ".jar");
		if (!FileIntegrity.matches(runtimeJar, size, hash, cache)) {
			VerifiedFileTransfer.publish(
					VerifiedFileTransfer.Request
							.of(
									sourceJar, runtimeJar, size, hash, VerifiedFileTransfer.How.COPY,
									VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE)
							.cache(cache));
		}
		return runtimeJar;
	}

	private static FileCache openBootFileCache() {
		try {
			return Identity.of(DataRootResolver.resolve(GameDirectory.current()).root()).files;
		} catch (RuntimeException e) {
			return null;
		}
	}

	static void cleanup(Path directory, Path currentJar) {
		Path absoluteDirectory = directory.toAbsolutePath().normalize();
		Path keep = currentJar.toAbsolutePath().normalize();
		if (!Files.isDirectory(absoluteDirectory)) return;
		deleteMatching(absoluteDirectory, PREFIX + "*.jar", keep);
		deleteMatching(absoluteDirectory, SUPERSEDED_PREFIX + "*", null);
		try {
			Files.deleteIfExists(absoluteDirectory.resolve(LEGACY_HELPER_STATUS_FILE.getFileName()));
		} catch (IOException e) {
			LOGGER.debug("Could not remove the retired helper status file", e);
		}
	}

	private static void deleteMatching(Path directory, String glob, Path keep) {
		try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, glob)) {
			for (Path candidate : files) {
				if (keep != null && candidate.toAbsolutePath().normalize().equals(keep)) continue;
				try {
					Files.deleteIfExists(candidate);
				} catch (IOException e) {
					LOGGER.debug("Could not clean up the runtime jar {}", candidate, e);
				}
			}
		} catch (IOException e) {
			LOGGER.debug("Could not clean up runtime jars in {}", directory, e);
		}
	}

	/** The game records its own jar on the environment during preload; a detached child finds its own jar. */
	private static Path sourceJar() {
		Path installedJar = Environment.installed() == null ? null : Environment.installed().thisModJar();
		return (installedJar != null ? installedJar : JarUtils.getJarPath(RuntimeJar.class)).toAbsolutePath()
				.normalize();
	}

	private static Path defaultDirectory() {
		return GameDirectory.current().resolve(HELPER_DIR).toAbsolutePath().normalize();
	}
}
