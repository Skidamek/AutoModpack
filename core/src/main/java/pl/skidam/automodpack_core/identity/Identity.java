package pl.skidam.automodpack_core.identity;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.utils.cache.FileCache;

public final class Identity {
	private static final Logger LOGGER = LogManager.getLogger(Identity.class);
	private static final Map<Path, Identity> INSTANCES = new ConcurrentHashMap<>();
	private static final AtomicBoolean SHUTDOWN_HOOK = new AtomicBoolean();

	public final FileCache files;
	public final ModFileCache mods;
	public final PlatformCache platforms;

	private Identity(Path root) throws IOException {
		files = new FileCache(root.resolve("file-cache.bin"));
		mods = new ModFileCache(root.resolve("mod-cache.bin"));
		platforms = new PlatformCache(root.resolve("platform-cache.bin"));
		if (SHUTDOWN_HOOK.compareAndSet(false, true))
			Runtime.getRuntime().addShutdownHook(new Thread(Identity::checkpointAll, "automodpack-identity-checkpoint"));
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

	public String sha1(Path path, FileCache.Policy trust) throws IOException {
		return switch (trust) {
			case WORKTREE -> files.getOrComputeHash(path);
			case EDITABLE -> files.getOrComputeHashEditable(path);
			case IMMUTABLE -> files.getOrComputeHashImmutable(path);
		};
	}

	public JarFacts jarFacts(Path path, String sha1) throws IOException {
		return mods.inspect(path, sha1, files);
	}

	public void checkpoint() throws IOException {
		files.flush();
		mods.flush();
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
