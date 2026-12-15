package pl.skidam.automodpack_core.fs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Whether a regular file is the expected bytes. Callers name the question; this module owns cache vs
 * full-read. {@link HashUtils#getHash(Path)} is the digest primitive, not a public identity seam.
 *
 * <p>
 * Two questions, never mixed:
 * <ul>
 * <li>{@link #matches} is Git worktree identity (size, mtime, ctime/ChangeTime, inode, racy mtime). Use it for
 * overlay, editable live files, and user mods that are not a CAS inode.</li>
 * <li>{@link #matchesNamed} is the named-object tripwire (size, mtime, inode). Use it for the canonical CAS
 * path. ctime/ChangeTime is ignored because {@code link()} and {@code chmod()} bump it on the shared inode.</li>
 * <li>{@link #matchesObject} is published pack bytes: {@code file} is the canonical object's inode, or a
 * distinct named copy answering to the same named tripwire. Projection hardlinks and directory renames stay a
 * stat; worktree identity is a different question and is never asked here.</li>
 * </ul>
 * SHA-1 runs at ingress, when a tripwire is missing or disturbed, and during explicit fsck. A hot-path CAS hit
 * never hashes.
 */
public final class FileIntegrity {
	private FileIntegrity() {}

	public static boolean matches(Path file, long expectedSize, String expectedSha1) {
		return matches(file, expectedSize, expectedSha1, null);
	}

	public static boolean matches(Path file, long expectedSize, String expectedSha1, FileCache cache) {
		try {
			return matches(file, expectedSize, expectedSha1, cache, FileCache.statSnapshot(file));
		} catch (IOException e) {
			return false;
		}
	}

	static boolean matches(
			Path file,
			long expectedSize,
			String expectedSha1,
			FileCache cache,
			FileCache.StatSnapshot snapshot) {
		if (!snapshot.isTrackedRegularFile() || snapshot.size() != expectedSize) return false;
		String hash = identityHash(file, cache, snapshot);
		return hash != null && expectedSha1.equalsIgnoreCase(hash);
	}

	/**
	 * Path-keyed identity hash of an existing file. When {@code cache} is present this is a Git-stat
	 * lookup; when it is {@code null} the current bytes are hashed.
	 */
	public static String identityHash(Path file, FileCache cache) {
		if (cache != null) return cache.getHashOrNull(file);
		return HashUtils.getHash(file);
	}

	private static String identityHash(Path file, FileCache cache, FileCache.StatSnapshot snapshot) {
		if (cache != null) return cache.getHashOrNull(file, snapshot);
		return HashUtils.getHash(file);
	}

	/**
	 * Hash of {@code file} for observation. If the named tripwire still agrees with the advertised
	 * identity, that hash is returned and the bytes are not read. Otherwise this is {@link #identityHash}.
	 */
	public static String observedHash(Path file, long expectedSize, String expectedSha1, FileCache cache) {
		try {
			return observedHash(file, expectedSize, expectedSha1, cache, FileCache.statSnapshot(file));
		} catch (IOException e) {
			return identityHash(file, cache);
		}
	}

	/** Snapshot-carrying variant of {@link #observedHash(Path, long, String, FileCache)} so callers avoid re-statting. */
	public static String observedHash(
			Path file,
			long expectedSize,
			String expectedSha1,
			FileCache cache,
			FileCache.StatSnapshot snapshot) {
		if (matchesNamed(file, expectedSize, expectedSha1, cache, snapshot)) {
			return HashUtils.normalizeSha1(expectedSha1);
		}
		return identityHash(file, cache, snapshot);
	}

	public static boolean matchesSize(Path path, long size) {
		try {
			FileCache.StatSnapshot snapshot = FileCache.statSnapshot(path);
			return snapshot.isTrackedRegularFile() && snapshot.size() == size;
		} catch (IOException e) {
			return false;
		}
	}

	/**
	 * Whether a named immutable object is still the advertised bytes. With a cache this is the named
	 * tripwire (size, mtime, inode), rehashing only when that fingerprint is disturbed. Use
	 * {@link #matchesSize} when no cache is available.
	 */
	public static boolean matchesNamed(Path file, long expectedSize, String expectedSha1, FileCache cache) {
		Objects.requireNonNull(cache, "cache");
		if (!HashUtils.isSha1(expectedSha1)) return false;
		try {
			return matchesNamed(file, expectedSize, expectedSha1, cache, FileCache.statSnapshot(file));
		} catch (IOException e) {
			return false;
		}
	}

	/** Worktree identity for apply: a sharing violation on a regular file is IO. A directory or other non-file at the path is a mismatch. */
	public static boolean observe(Path file, long expectedSize, String expectedSha1, FileCache cache)
			throws IOException {
		FileCache.StatSnapshot snapshot = regularFileSnapshot(file);
		if (snapshot == null) return false;
		try (var ignored = Files.newByteChannel(file, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
			return matches(file, expectedSize, expectedSha1, cache, snapshot);
		}
	}

	/** Named-object identity for apply: a sharing violation on a regular file is IO. A directory or other non-file at the path is a mismatch. */
	public static boolean observeNamed(Path file, long expectedSize, String expectedSha1, FileCache cache)
			throws IOException {
		if (!HashUtils.isSha1(expectedSha1)) return false;
		FileCache.StatSnapshot snapshot = regularFileSnapshot(file);
		if (snapshot == null) return false;
		try (var ignored = Files.newByteChannel(file, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
			if (matchesNamed(file, expectedSize, expectedSha1, cache, snapshot)) return true;
			if (snapshot.size() != expectedSize) return false;
			// The named tripwire just read the bytes and published their hash; asking the immutable cache again serves
			// that proof instead of hashing the same unchanged file a second time.
			String hashed = cache != null ? cache.getOrComputeHashImmutable(file) : HashUtils.hashFile(file);
			return expectedSha1.equalsIgnoreCase(hashed);
		}
	}

	private static FileCache.StatSnapshot regularFileSnapshot(Path file) throws IOException {
		try {
			FileCache.StatSnapshot snapshot = FileCache.statSnapshot(file);
			return snapshot.isTrackedRegularFile() ? snapshot : null;
		} catch (NoSuchFileException e) {
			return null;
		}
	}

	/** Snapshot-carrying variant of {@link #matchesNamed(Path, long, String, FileCache)} so callers avoid re-statting. */
	public static boolean matchesNamed(
			Path file,
			long expectedSize,
			String expectedSha1,
			FileCache cache,
			FileCache.StatSnapshot snapshot) {
		if (!HashUtils.isSha1(expectedSha1)) return false;
		if (!snapshot.isTrackedRegularFile() || snapshot.size() != expectedSize) return false;
		if (cache == null) return true;
		return cache.matchesImmutable(file, expectedSize, expectedSha1, snapshot);
	}

	/**
	 * Whether {@code file} is the advertised CAS bytes. A hardlink of a still-valid canonical object is
	 * those bytes regardless of path, so a projection rename stays a stat. A distinct copy answers to the
	 * named tripwire, which rehashes only when that tripwire is disturbed; worktree identity would rehash
	 * on the ctime our own {@code link()} and {@code chmod()} bump at every publication.
	 */
	public static boolean matchesObject(
			Path file,
			Path canonicalObject,
			long expectedSize,
			String expectedSha1,
			FileCache cache) {
		if (!HashUtils.isSha1(expectedSha1)) return false;
		try {
			return matchesObject(
					file, FileCache.statSnapshot(file), canonicalObject, expectedSize, expectedSha1, cache);
		} catch (IOException e) {
			return false;
		}
	}

	/**
	 * Snapshot-carrying variant of {@link #matchesObject(Path, Path, long, String, FileCache)} so bulk directory
	 * walkers answer from the in-memory immutable cache first without opening either {@code file} or {@code canonicalObject}.
	 */
	public static boolean matchesObject(
			Path file,
			FileCache.StatSnapshot fileSnapshot,
			Path canonicalObject,
			long expectedSize,
			String expectedSha1,
			FileCache cache) {
		if (!HashUtils.isSha1(expectedSha1)) return false;
		if (fileSnapshot == null || !fileSnapshot.isTrackedRegularFile() || fileSnapshot.size() != expectedSize) {
			return false;
		}
		if (cache != null && cache.matchesImmutableCachedOnly(file, expectedSize, expectedSha1, fileSnapshot)) {
			return true;
		}
		try {
			FileCache.StatSnapshot canonical = FileCache.statSnapshot(canonicalObject);
			if (matchesNamed(canonicalObject, expectedSize, expectedSha1, cache, canonical)
					&& sameInode(file, canonicalObject, fileSnapshot, canonical)) {
				if (cache != null) cache.seedImmutable(file, fileSnapshot, expectedSha1);
				return true;
			}
		} catch (IOException e) {
			// A stat failure answers false on the disturbed side; the file snapshot already paid for decides below.
		}
		return matchesNamed(file, expectedSize, expectedSha1, cache, fileSnapshot);
	}

	/**
	 * The CAS object a projection file still shares an inode with, resolved through the named immutable tripwire rather
	 * than worktree identity: {@code link()} and {@code chmod()} move ctime on the shared inode, so ctime would force a
	 * full SHA-1 read at every detach of an unchanged sealed file.
	 */
	public static Optional<Path> sharedObject(Path file, FileCache cache, Function<String, Path> objectLookup)
			throws IOException {
		Objects.requireNonNull(cache, "cache");
		Objects.requireNonNull(objectLookup, "objectLookup");
		FileCache.StatSnapshot snapshot = FileCache.statSnapshot(file);
		if (!snapshot.isTrackedRegularFile()) return Optional.empty();
		String hash = cache.getOrComputeHashImmutable(file);
		if (!HashUtils.isSha1(hash)) {
			throw new IOException("Cannot resolve a shared object for " + file + ": invalid hash " + hash);
		}
		Path object = objectLookup.apply(HashUtils.normalizeSha1(hash));
		if (object == null) return Optional.empty();
		FileCache.StatSnapshot objectSnapshot;
		try {
			objectSnapshot = FileCache.statSnapshot(object);
		} catch (NoSuchFileException missing) {
			return Optional.empty();
		}
		if (!objectSnapshot.isTrackedRegularFile()) return Optional.empty();
		return sameInode(file, object, snapshot, objectSnapshot) ? Optional.of(object) : Optional.empty();
	}

	/** Whether two regular non-symlink paths share an inode (Unix file key / NTFS file index). */
	public static boolean sameInode(Path left, Path right) {
		try {
			return sameInode(left, right, FileCache.statSnapshot(left), FileCache.statSnapshot(right));
		} catch (IOException e) {
			return false;
		}
	}

	/** Snapshot-carrying variant of {@link #sameInode(Path, Path)} so bulk directory walkers avoid re-statting {@code left}. */
	public static boolean sameInode(Path left, FileCache.StatSnapshot leftSnapshot, Path right) {
		if (leftSnapshot == null || !leftSnapshot.isTrackedRegularFile()) return false;
		try {
			return sameInode(left, right, leftSnapshot, FileCache.statSnapshot(right));
		} catch (IOException e) {
			return false;
		}
	}

	private static boolean sameInode(
			Path left,
			Path right,
			FileCache.StatSnapshot leftSnapshot,
			FileCache.StatSnapshot rightSnapshot) throws IOException {
		if (!leftSnapshot.isTrackedRegularFile() || !rightSnapshot.isTrackedRegularFile()) return false;
		if (leftSnapshot.fileKey() != null && rightSnapshot.fileKey() != null) {
			return leftSnapshot.fileKey().equals(rightSnapshot.fileKey());
		}
		return Files.isSameFile(left, right);
	}
}
