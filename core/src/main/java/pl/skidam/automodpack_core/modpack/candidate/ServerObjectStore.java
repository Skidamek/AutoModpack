package pl.skidam.automodpack_core.modpack.candidate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.fs.Sha512Cache;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;

/** Promotes verified candidate snapshots into the immutable server object directory. */
public final class ServerObjectStore {
	private static final Logger LOGGER = LogManager.getLogger(ServerObjectStore.class);

	private final Path objectsDirectory;
	private final Path stagingDirectory;
	private final Supplier<Sha512Cache> sha512Cache;

	public ServerObjectStore(Path objectsDirectory, Path stagingDirectory) {
		this(objectsDirectory, stagingDirectory, () -> null);
	}

	public ServerObjectStore(Path objectsDirectory, Path stagingDirectory, Supplier<Sha512Cache> sha512Cache) {
		this.objectsDirectory = Objects.requireNonNull(objectsDirectory).toAbsolutePath().normalize();
		this.stagingDirectory = Objects.requireNonNull(stagingDirectory).toAbsolutePath().normalize();
		this.sha512Cache = Objects.requireNonNull(sha512Cache);
		if (this.objectsDirectory.startsWith(this.stagingDirectory)
				|| this.stagingDirectory.startsWith(this.objectsDirectory)) {
			throw new IllegalArgumentException("Managed object and staging directories must be separate");
		}
	}

	/** Copies one source file through the full publish discipline; never links the target to a source inode callers may still edit. */
	public Path promoteCopy(Path source, String sha1) throws IOException {
		FileTrees.createManagedDirectory(stagingDirectory, "staging directory");
		Path staged = Files.createTempFile(stagingDirectory, ".staged-", null);
		HashUtils.CopiedContent copied = HashUtils.copyAndDigest(source, staged);
		StagedObject object = new StagedObject(sha1, copied.size(), staged, copied.sha512());
		try {
			FileTrees.forceFile(staged);
			TreeMap<String, StagedObject> single = new TreeMap<>();
			single.put(object.sha1(), object);
			return promoteAll(single, null).get(object.sha1());
		} finally {
			object.delete();
		}
	}

	public NavigableMap<String, Path> promoteAll(NavigableMap<String, StagedObject> objects, FileCache cache)
			throws IOException {
		FileTrees.createManagedDirectory(objectsDirectory, "immutable object directory");
		FileTrees.createManagedDirectory(stagingDirectory, "staging directory");
		TreeMap<String, Path> promoted = new TreeMap<>();
		Set<Path> touchedDirectories = new LinkedHashSet<>();
		Sha512Cache sha512 = resolveSha512Cache(cache);
		for (StagedObject object : objects.values()) {
			validateStaged(object);
			Path destination = destination(object.sha1());
			promote(object, destination, cache, sha512, touchedDirectories);
			promoted.put(object.sha1(), destination);
		}
		for (Path directory : touchedDirectories) FileTrees.forceDirectory(directory);
		return Collections.unmodifiableNavigableMap(promoted);
	}

	private Sha512Cache resolveSha512Cache(FileCache cache) {
		if (cache != null && cache.sha512Cache() != null) return cache.sha512Cache();
		return sha512Cache.get();
	}

	private void promote(
			StagedObject object,
			Path destination,
			FileCache cache,
			Sha512Cache sha512,
			Set<Path> touchedDirectories) throws IOException {
		String incomingSha512 = object.sha512();
		if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
			ImmutableFiles.protect(destination);
			if (cache == null ? FileIntegrity.matchesSize(destination, object.size())
					: FileIntegrity.matchesNamed(destination, object.size(), object.sha1(), cache)) {
				String actualSha512 = sha512 != null ? sha512.getOrComputeSha512Immutable(destination)
						: HashUtils.sha512File(destination);
				String expectedSha512 = incomingSha512 != null ? incomingSha512
						: HashUtils.sha512File(object.stagedPath());
				if (!actualSha512.equalsIgnoreCase(expectedSha512)) {
					throw new Sha1CollisionException(
							"Refusing to pair existing object " + object.sha1()
									+ " with a different file sharing the same SHA-1",
							object.sha1(), expectedSha512, actualSha512, object.stagedPath().getFileName().toString(),
							destination);
				}
				object.delete();
				if (cache != null) cache.overwriteCache(destination, object.sha1());
				return;
			}
			LOGGER.warn(
					"Immutable object {} no longer matches its Git-stat tripwire; replacing from a fresh source snapshot",
					destination);
			ImmutableFiles.deleteIfExists(destination);
		}
		requireSize(object.stagedPath(), object);
		if (incomingSha512 == null) incomingSha512 = HashUtils.sha512File(object.stagedPath());
		VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request
						.of(
								object.stagedPath(), destination, object.size(), object.sha1(),
								VerifiedFileTransfer.How.LINK, VerifiedFileTransfer.Collision.KEEP_EXISTING,
								VerifiedFileTransfer.Protection.IMMUTABLE)
						.cache(cache)
						.callerSha1(object.sha1())
						.deferred());
		touchedDirectories.add(destination.getParent());
		object.delete();
		ImmutableFiles.protect(destination);
		if (cache != null) cache.overwriteCache(destination, object.sha1());
		if (sha512 != null) sha512.recordImmutable(destination, object.sha1(), incomingSha512);
	}

	private Path destination(String sha1) throws IOException {
		try {
			return DataRootResolver.objectFile(objectsDirectory, sha1);
		} catch (IllegalArgumentException e) {
			throw new IOException("Object path escapes immutable store: " + sha1, e);
		}
	}

	private void validateStaged(StagedObject object) throws IOException {
		Path staged = object.stagedPath();
		if (!staged.startsWith(stagingDirectory) || staged.equals(stagingDirectory)) {
			throw new IOException("Staged object is outside the managed staging directory: " + staged);
		}
		if (Files.isSymbolicLink(staged) || !Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Staged object is not a regular non-symlink file: " + staged);
		}
		Path stagingReal = stagingDirectory.toRealPath();
		Path stagedReal = staged.toRealPath();
		if (!stagedReal.startsWith(stagingReal) || stagedReal.equals(stagingReal)) {
			throw new IOException("Staged object resolves outside the managed staging directory: " + staged);
		}
	}

	private static void requireSize(Path path, StagedObject object) throws IOException {
		if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != object.size()) {
			throw new IOException("Staged object failed size verification: " + path);
		}
	}
}
