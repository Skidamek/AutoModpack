package pl.skidam.automodpack_core.identity;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.CacheFileNames;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.Sha512Cache;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.platforms.ModrinthSha512Cache;
import pl.skidam.automodpack_core.platforms.PlatformCache;

public final class Identity {
	private static final Logger LOGGER = LogManager.getLogger(Identity.class);
	private static final Map<Path, Identity> INSTANCES = new ConcurrentHashMap<>();
	private static final AtomicBoolean SHUTDOWN_HOOK = new AtomicBoolean();

	public final FileCache files;
	public final Sha512Cache sha512;
	public final ModFileCache mods;
	public final ModrinthSha512Cache modrinthSha512;
	public final PlatformCache platforms;

	private Identity(Path root) throws IOException {
		sha512 = new Sha512Cache(root.resolve(CacheFileNames.SHA512_CACHE));
		files = new FileCache(root.resolve(CacheFileNames.FILE_CACHE), sha512);
		mods = new ModFileCache(root.resolve(CacheFileNames.MOD_CACHE));
		modrinthSha512 = new ModrinthSha512Cache(root.resolve(CacheFileNames.MODRINTH_SHA512_CACHE));
		platforms = new PlatformCache(root.resolve(CacheFileNames.PLATFORM_CACHE), modrinthSha512);
		if (SHUTDOWN_HOOK.compareAndSet(false, true)) {
			Runtime.getRuntime()
					.addShutdownHook(new Thread(Identity::checkpointAll, "automodpack-identity-checkpoint"));
		}
	}

	public static Identity of(Path dataRoot) {
		Path root = dataRoot.toAbsolutePath().normalize();
		return INSTANCES.computeIfAbsent(root, path -> {
			try {
				return new Identity(path);
			} catch (IOException e) {
				throw new IllegalStateException("Cannot open the AutoModpack identity caches under " + path, e);
			}
		});
	}

	public void checkpoint() throws IOException {
		files.flush();
		sha512.flush();
		mods.flush();
		modrinthSha512.flush();
		platforms.flush();
	}

	private static void checkpointAll() {
		for (Identity identity : INSTANCES.values()) {
			try {
				identity.checkpoint();
			} catch (IOException e) {
				LOGGER.warn("Failed to flush identity caches during shutdown", e);
			}
		}
	}
}
