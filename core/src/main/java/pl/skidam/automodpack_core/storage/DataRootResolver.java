package pl.skidam.automodpack_core.storage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.CacheFileNames;
import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.PlatformUtils;

/** Resolves the one shared-or-local AutoModpack data root for an instance. */
public final class DataRootResolver {
	private static final Logger LOGGER = LogManager.getLogger(DataRootResolver.class);

	private static final AtomicReference<Path> loggedRoot = new AtomicReference<>();
	/**
	 * Tripwire against a process that resolves unbounded distinct instance roots (test harnesses). A real instance
	 * resolves one root, and a hand-edited config can add another, so 64 is far past healthy operation; passing it
	 * only forgets earlier answers.
	 */
	static final int MAX_MEMO_ENTRIES = 64;
	private static final Map<CacheKey, Location> RESOLVED = new ConcurrentHashMap<>();

	public record Layout(Path root) {
		public Layout {
			root = Objects.requireNonNull(root, "data root").toAbsolutePath().normalize();
		}

		public Path objectsDirectory() {
			return root.resolve("objects").normalize();
		}

		public Path objectFile(String sha1) {
			return DataRootResolver.objectFile(objectsDirectory(), sha1);
		}

		/** The base of the instance-owned download staging area; a process uses {@link Location#stagingDirectory()}. */
		public Path stagingDirectory() {
			return root.resolve("staging").normalize();
		}

		public Path fileCacheFile() {
			return root.resolve(CacheFileNames.FILE_CACHE).normalize();
		}

		public Path sha512CacheFile() {
			return root.resolve(CacheFileNames.SHA512_CACHE).normalize();
		}

		public Path modrinthSha512CacheFile() {
			return root.resolve(CacheFileNames.MODRINTH_SHA512_CACHE).normalize();
		}

		public Path modCacheFile() {
			return root.resolve(CacheFileNames.MOD_CACHE).normalize();
		}

		public Path hostValidatorsFile() {
			return root.resolve("host-validators.json").normalize();
		}

		public List<Path> legacyCacheDirectories() {
			return List.of(
					root.resolve("file-cache").normalize(), root.resolve("mod-cache").normalize(),
					root.resolve("platform-cache").normalize());
		}

		public Path packsDirectory() {
			return root.resolve("packs").normalize();
		}

		public Path knownHostsFile() {
			return root.resolve("known-hosts.json").normalize();
		}

		/** {@link pl.skidam.automodpack_core.utils.FetchCache}'s regenerable revocation data: the Mozilla OneCRL feed and CA CRLs. */
		public Path fetchCacheDirectory() {
			return root.resolve("fetch-cache").normalize();
		}

		public Path knownHostsLockFile() {
			return root.resolve("known-hosts.json.lock").normalize();
		}

		public Path knownSignersFile() {
			return root.resolve("known-signers.json").normalize();
		}

		public Path knownSignersLockFile() {
			return root.resolve("known-signers.json.lock").normalize();
		}

		public Path acceptedHeadsFile() {
			return root.resolve("accepted-heads.json").normalize();
		}

		public Path acceptedHeadsLockFile() {
			return root.resolve("accepted-heads.json.lock").normalize();
		}

		public Path objectOwnersDirectory() {
			return root.resolve("object-owners").normalize();
		}

		public Path objectOwnershipLockFile() {
			return root.resolve("object-owners.lock").normalize();
		}
	}

	public record Location(Path root, String ownerId, Path ownerPath) {
		public Location {
			root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
			ownerId = HashUtils.normalizeSha1(Objects.requireNonNull(ownerId, "owner ID"));
			ownerPath = Objects.requireNonNull(ownerPath, "owner path").toAbsolutePath().normalize();
		}

		public Layout layout() {
			return new Layout(root);
		}

		/** This instance's scratch area for in-flight downloads, inside the shared data root, so no other instance cleans it. */
		public Path stagingDirectory() {
			return layout().stagingDirectory().resolve(ownerId).normalize();
		}
	}

	private DataRootResolver() {}

	/** Resolves with the running process's role; detached helpers and tests without a loader default to the client selection. */
	public static Location resolve(Path gameDirectory) {
		return resolve(gameDirectory, Environment.installed() != null && Environment.current().isServer());
	}

	/**
	 * Resolves the one AutoModpack data root for an instance: the content-addressed bytes, their coordination state,
	 * and the host trust. Dedicated servers own their cache at {@code automodpack/server/data}; every other process
	 * shares the platform data root when it sits on the instance's own volume, so instances on one machine reuse
	 * downloaded bytes at hard-link speed, while an instance on another volume gets its own instance-local root,
	 * because nothing can be hard-linked across volumes anyway. An explicit {@code AUTOMODPACK_DATA_ROOT} always
	 * wins. The instance's own answer to "what is installed here" never lives here.
	 * <p>
	 * A boot asks the same instance several times in a row, and every uncached answer costs write probes and a link
	 * probe, so an answer is memoized per resolution key and handed back while its root and game installation still
	 * exist under the same identity. Anything that can change the selection (the property, the environment, the
	 * platform data root) is part of the key, so a test or an operator that changes one re-resolves instead of
	 * trusting a stale answer.
	 */
	public static Location resolve(Path gameDirectory, boolean server) {
		Path requestedRoot = Objects.requireNonNull(gameDirectory, "game directory").toAbsolutePath().normalize();
		CacheKey key = new CacheKey(
				requestedRoot, server, System.getProperty(StoragePaths.DATA_ROOT_PROPERTY),
				System.getenv(StoragePaths.DATA_ROOT_ENV), platformDataRoot());
		if (RESOLVED.size() >= MAX_MEMO_ENTRIES && !RESOLVED.containsKey(key)) RESOLVED.clear();
		return RESOLVED.compute(
				key, (ignored, cached) -> cached != null && stillValid(cached) ? cached
						: resolveUncached(requestedRoot, server));
	}

	private static Location resolveUncached(Path requestedRoot, boolean server) {
		try {
			Path gameRoot = canonicalGameRoot(requestedRoot);
			Path automodpackDirectory = gameRoot.resolve(StoragePaths.AUTOMODPACK_DIR).normalize();
			createLocalDataDirectory(gameRoot, automodpackDirectory);
			Path root = selectRoot(gameRoot, automodpackDirectory, server);
			sweepLegacyCacheDirectories(new Layout(root));
			return new Location(root, establishOwnerIdentity(gameRoot), gameRoot);
		} catch (IOException e) {
			throw new IllegalStateException("Cannot resolve AutoModpack data storage for " + requestedRoot, e);
		}
	}

	/** Everything that can change the selection, plus the instance asking for it. */
	private record CacheKey(
			Path requestedRoot,
			boolean server,
			String dataRootProperty,
			String dataRootEnv,
			Path platformDataRoot) {}

	/**
	 * A cached answer survives only while the instance's local data directory is still a regular directory inside its
	 * game root, the resolved root still exists, and the game root still names the same owner. A deleted, redirected or
	 * recreated directory therefore re-resolves instead of trusting a stale answer.
	 */
	private static boolean stillValid(Location location) {
		try {
			Path gameRoot = location.ownerPath();
			createLocalDataDirectory(gameRoot, gameRoot.resolve(StoragePaths.AUTOMODPACK_DIR).normalize());
			if (!Files.isDirectory(location.root(), LinkOption.NOFOLLOW_LINKS)) return false;
			return location.ownerId().equals(ownerIdentity(gameRoot));
		} catch (IOException | RuntimeException e) {
			return false;
		}
	}

	/** Git-style content-addressed path {@code objects/<aa>/<rest-of-sha1>}. */
	public static Path objectFile(Path objectsDirectory, String sha1) {
		String hash = HashUtils.normalizeSha1(sha1);
		Path root = Objects.requireNonNull(objectsDirectory, "objects directory").toAbsolutePath().normalize();
		Path file = root.resolve(hash.substring(0, 2)).resolve(hash.substring(2)).normalize();
		if (!file.startsWith(root) || !root.equals(file.getParent().getParent())) {
			throw new IllegalArgumentException("Object path escaped the object store: " + sha1);
		}
		return file;
	}

	public static boolean isObjectFile(Path objectsDirectory, Path file) {
		return objectHash(objectsDirectory, file) != null;
	}

	/** Reconstructs the SHA-1 from a Git-style object path, or {@code null} if the path is not an object file. */
	public static String objectHash(Path objectsDirectory, Path file) {
		if (file == null) return null;
		Path root = Objects.requireNonNull(objectsDirectory, "objects directory").toAbsolutePath().normalize();
		Path normalized = file.toAbsolutePath().normalize();
		Path shard = normalized.getParent();
		if (shard == null || !root.equals(shard.getParent())) return null;
		String prefix = shard.getFileName().toString();
		String rest = normalized.getFileName().toString();
		if (prefix.length() != 2 || rest.length() != HashUtils.SHA1_HEX_LENGTH - 2) return null;
		String hash = prefix + rest;
		if (!HashUtils.isCanonicalSha1(hash)) return null;
		return objectFile(root, hash).equals(normalized) ? hash : null;
	}

	private static Path canonicalGameRoot(Path requestedRoot) throws IOException {
		Files.createDirectories(requestedRoot);
		Path realRoot = requestedRoot.toRealPath();
		if (!Files.isDirectory(realRoot, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Game directory is not a directory: " + requestedRoot);
		}
		return realRoot;
	}

	private static void createLocalDataDirectory(Path gameRoot, Path directory) throws IOException {
		Files.createDirectories(directory);
		if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("AutoModpack data directory is not a regular directory: " + directory);
		}
		Path realDirectory = directory.toRealPath();
		if (!gameRoot.equals(realDirectory.getParent())) {
			throw new IOException("AutoModpack data directory resolves outside the game directory: " + directory);
		}
	}

	/** Returns the root selected for this run, already proven writable, so callers probe no directory twice. */
	private static Path selectRoot(Path gameRoot, Path automodpackDirectory, boolean server) throws IOException {
		Path configured = configuredRoot(gameRoot);
		if (configured != null) {
			String failure = probe(configured);
			if (failure != null) throw new IOException("Configured AutoModpack data root is unusable: " + failure);
			logRootOnce("Using the configured AutoModpack data root: {}", configured);
			return configured;
		}
		if (server) {
			Path serverRoot = gameRoot.resolve(StoragePaths.SERVER_DATA_DIR).normalize();
			requireWritableRoot(serverRoot);
			logRootOnce("AutoModpack server data root: {}", serverRoot);
			return serverRoot;
		}
		Path sharedRoot = platformDataRoot();
		String sharedFailure = probe(sharedRoot);
		if (sharedFailure == null && FileTrees.hardLinkSupported(sharedRoot, automodpackDirectory)) {
			logRootOnce("AutoModpack shared data root: {}", sharedRoot);
			return sharedRoot;
		}
		Path clientRoot = gameRoot.resolve(StoragePaths.CLIENT_DATA_DIR).normalize();
		if (sharedFailure != null) {
			LOGGER.warn(
					"Shared AutoModpack data root {} is unusable ({}); falling back to instance-local {}", sharedRoot,
					sharedFailure, clientRoot);
		} else {
			logRootOnce(
					"Shared AutoModpack data root " + sharedRoot
							+ " is on another volume than the instance; using the instance-local data root {} so installs can hard-link",
					clientRoot);
		}
		requireWritableRoot(clientRoot);
		return clientRoot;
	}

	private static void requireWritableRoot(Path root) throws IOException {
		String failure = probe(root);
		if (failure != null) throw new IOException("AutoModpack data storage is not writable: " + failure);
	}

	private static void logRootOnce(String message, Path root) {
		Path previous = loggedRoot.getAndSet(root);
		if (!root.equals(previous)) LOGGER.info(message, root);
	}

	private static Path configuredRoot(Path gameRoot) {
		String property = System.getProperty(StoragePaths.DATA_ROOT_PROPERTY);
		String env = System.getenv(StoragePaths.DATA_ROOT_ENV);
		String value = null;
		if (property != null && !property.isBlank()) {
			value = property;
		} else if (env != null && !env.isBlank()) {
			value = env;
		}
		if (value == null) return null;
		Path configured = Path.of(value);
		return (configured.isAbsolute() ? configured : gameRoot.resolve(configured)).toAbsolutePath().normalize();
	}

	/**
	 * Identifies the instance in this folder by a random ID it keeps and by its real path, or null when it never started.
	 * The path tells a copied instance from its original, and the random ID tells an instance from another one that was in
	 * this folder before or that another container calls by the same path. Nothing comes from the disk: btrfs changes its
	 * device number after a reboot (59 to 67 seen on one machine), and mounted disks share the inode of their root folder.
	 */
	static String ownerIdentity(Path gameRoot) throws IOException {
		UUID instance = readInstanceId(gameRoot.resolve(StoragePaths.INSTANCE_ID_FILE));
		return instance == null ? null : HashUtils.sha1("instance\n" + instance + "\n" + gameRoot);
	}

	/** {@link #ownerIdentity}, for the instance that is starting. */
	private static synchronized String establishOwnerIdentity(Path gameRoot) throws IOException {
		String known = ownerIdentity(gameRoot);
		if (known != null) return known;
		Path file = gameRoot.resolve(StoragePaths.INSTANCE_ID_FILE);
		if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
			DurableFiles.setAside(file, "Instance ID", new IOException("not a UUID"));
		}
		DurableFiles.writeAtomic(file, UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
		return ownerIdentity(gameRoot);
	}

	/** Null when the file is missing or unusable; trouble reading it throws, or the instance would change its ID over it. */
	private static UUID readInstanceId(Path file) throws IOException {
		try {
			return UUID.fromString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8).strip());
		} catch (NoSuchFileException | IllegalArgumentException unusable) {
			return null;
		}
	}

	/** The ID builds up to rc.10 gave this folder during this boot, or null when it is gone. */
	static String legacyOwnerIdentity(Path gameRoot) throws IOException {
		if (!Files.isDirectory(gameRoot, LinkOption.NOFOLLOW_LINKS)) return null;
		Object fileKey = Files.readAttributes(gameRoot, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
		return HashUtils.sha1(fileKey == null ? "real-path\n" + gameRoot : "file-key\n" + fileKey);
	}

	/** Returns null when the root is usable, otherwise a one-line reason it is not. */
	private static String probe(Path root) {
		Path normalized = root.toAbsolutePath().normalize();
		if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(normalized)) {
			return "symbolic link";
		}
		try {
			Files.createDirectories(normalized);
			if (!Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) return "not a directory";
			Path probe = Files.createTempFile(normalized, ".write-probe-", DurableFiles.TEMPORARY_SUFFIX);
			Files.writeString(probe, "AutoModpack\n", StandardCharsets.UTF_8);
			Files.deleteIfExists(probe);
			return null;
		} catch (IOException | RuntimeException e) {
			return e.toString();
		}
	}

	private static Path platformDataRoot() {
		return PlatformUtils.userDataDirectory().resolve("automodpack").resolve("data").toAbsolutePath().normalize();
	}

	private static void sweepLegacyCacheDirectories(Layout layout) {
		for (Path legacy : layout.legacyCacheDirectories()) {
			if (!Files.isDirectory(legacy, LinkOption.NOFOLLOW_LINKS)) continue;
			try {
				FileTrees.delete(legacy);
			} catch (IOException e) {
				LOGGER.debug("Could not remove legacy loose cache directory {}", legacy, e);
			}
		}
	}
}
