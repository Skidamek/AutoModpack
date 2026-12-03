package pl.skidam.automodpack_core.utils;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * Durable file installation. Ingress (untrusted bytes) hashes while copying. A source that already
 * passes {@link FileIntegrity#matchesNamed} is copied or linked without a second SHA-1; the destination
 * cache record is seeded from the advertised hash. Promotion is the single-flight verification point for
 * downloaded bytes: the temporary is read and hashed exactly once, published on match, and the resulting
 * hash is recorded.
 */
public final class VerifiedFileTransfer {
	private VerifiedFileTransfer() {}

	/**
	 * The bytes did not match the expected size or SHA-1. Promotion throws this instead of a generic
	 * {@link IOException} so callers can tell a bad source from a broken destination; the target is left
	 * untouched.
	 */
	public static final class VerificationMismatchException extends IOException {
		public VerificationMismatchException(String message) {
			super(message);
		}

		public VerificationMismatchException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	public static boolean copyAtomic(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1) throws IOException {
		return copyAtomic(sourceFile, targetFile, expectedSize, expectedSha1, false, null);
	}

	public static boolean copyAtomic(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1, FileCache cache) throws IOException {
		return copyAtomic(sourceFile, targetFile, expectedSize, expectedSha1, false, true, true, cache, null);
	}

	/**
	 * Copies a verified file atomically without forcing its parent directory or writing the cache record per file.
	 * The caller must flush {@code cache} and call {@link FileTrees#forceDirectory} once per touched parent directory.
	 */
	public static boolean copyAtomicBatched(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1, FileCache cache, ValidatedSources sources) throws IOException {
		return copyAtomic(sourceFile, targetFile, expectedSize, expectedSha1, false, false, false, cache, sources);
	}

	private static boolean copyAtomic(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1, boolean immutable, FileCache cache) throws IOException {
		return copyAtomic(sourceFile, targetFile, expectedSize, expectedSha1, immutable, true, true, cache, null);
	}

	private static boolean copyAtomic(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1, boolean immutable, boolean forceDirectory, boolean recordCache, FileCache cache,
			ValidatedSources sources) throws IOException {
		if (targetMatches(targetFile, expectedSize, expectedSha1, immutable, cache)) {
			if (immutable) ImmutableFiles.protect(targetFile);
			if (recordCache) record(cache, targetFile, expectedSha1);
			return false;
		}
		boolean sourceProven = sources != null && sources.matches(sourceFile, expectedSize, expectedSha1);
		if (!sourceProven) requireValidSource(sourceFile, expectedSize, expectedSha1, cache);

		Path temporary = copyToTemporary(sourceFile, targetFile, expectedSize, expectedSha1, cache, sourceProven);
		try {
			if (immutable) ImmutableFiles.protect(temporary);
			DurableFiles.replace(temporary, targetFile);
			if (forceDirectory) FileTrees.forceDirectory(temporary.getParent());
			// A normal rename keeps the sealed inode, but the non-atomic replace fallback may copy; re-protect so that
			// path cannot publish a writable target. The fast path makes this a single attribute read for a sealed file.
			if (immutable) ImmutableFiles.protect(targetFile);
			if (recordCache) record(cache, targetFile, expectedSha1);
			return true;
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	/** Replaces an immutable object and enforces its read-only policy before returning. */
	public static boolean copyAtomicImmutable(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1) throws IOException {
		return copyAtomic(sourceFile, targetFile, expectedSize, expectedSha1, true, null);
	}

	public static boolean copyAtomicImmutable(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1, FileCache cache) throws IOException {
		return copyAtomic(sourceFile, targetFile, expectedSize, expectedSha1, true, cache);
	}

	/** Copies a verified file without replacing a destination created by another operation. */
	public static boolean copyCreateOnly(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1) throws IOException {
		return copyCreateOnly(sourceFile, targetFile, expectedSize, expectedSha1, null);
	}

	public static boolean copyCreateOnly(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1, FileCache cache) throws IOException {
		requireValidSource(sourceFile, expectedSize, expectedSha1, cache);
		boolean published = ImmutableFilePublisher.publishCreateOnlyCopy(sourceFile, targetFile, path -> {
			if (Files.size(path) != expectedSize) throw new IOException("Immutable copy has different size: " + path);
		});
		record(cache, targetFile, expectedSha1);
		return published;
	}

	/**
	 * Installs an immutable object as a hard link, with verified-copy fallback when linking is unavailable. Protection is
	 * per-inode and the source is protected once here, so the created link needs no policy work of its own; a link carries
	 * no new bytes and any journal replay rebuilds it, so the caller's phase markers - not this method - carry durability.
	 * The cache record is the caller's business: a tree that a rename will republish would only invalidate it.
	 */
	public static boolean linkAtomic(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1) throws IOException {
		return linkAtomic(sourceFile, targetFile, expectedSize, expectedSha1, null);
	}

	public static boolean linkAtomic(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1, FileCache cache) throws IOException {
		return linkAtomic(sourceFile, targetFile, expectedSize, expectedSha1, cache, null);
	}

	/**
	 * {@link #linkAtomic} with the calling transaction's already-validated source record. The record is answered from one
	 * stat while its fingerprint agrees, so the validator, the destination check and the link itself prove the same CAS
	 * object once instead of three times; a changed fingerprint re-validates and re-protects before any link.
	 */
	public static boolean linkAtomic(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1, FileCache cache, ValidatedSources sources) throws IOException {
		return linkAtomicResult(sourceFile, targetFile, expectedSize, expectedSha1, cache, sources, false).changed();
	}

	/**
	 * What one {@link #linkAtomicResult} publication did. {@code fingerprint} is the published name's immutable identity
	 * when the publication was a hard link to the validated source: {@code link()} changes only ctime on the shared inode,
	 * and the immutable cache tripwire compares size, mtime and file key by design. It is null when the path already
	 * matched or a copy fallback produced a distinct inode, so the caller measures that name itself.
	 */
	public record Publication(boolean changed, FileCache.FileFingerprint fingerprint) {}

	/**
	 * {@link #linkAtomic} that also reports the published name's fingerprint, and lets a caller that observed the target
	 * absent skip the destination read. Skipping it never weakens the publication: an existing name still makes the direct
	 * link fail and takes the replace path, so the target ends at the same verified inode either way.
	 */
	public static Publication linkAtomicResult(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1, FileCache cache, ValidatedSources sources,
			boolean targetKnownAbsent) throws IOException {
		if (!targetKnownAbsent && FileIntegrity.matchesObject(targetFile, sourceFile, expectedSize, expectedSha1, cache)) return new Publication(false, null);
		FileCache.FileFingerprint proven = null;
		if (sources != null) {
			proven = sources.require(sourceFile, expectedSize, expectedSha1).fingerprint();
		} else {
			requireValidSource(sourceFile, expectedSize, expectedSha1, cache);
			ImmutableFiles.protect(sourceFile);
		}
		Path parent = targetFile.toAbsolutePath().normalize().getParent();
		if (parent == null) throw new IOException("Target path has no parent: " + targetFile);
		OsPaths.requirePublishableFile(targetFile);
		// The projection-install case leaves the target absent, and linking straight to its final name is the whole
		// publication: one link syscall with no temporary, no post-link size stat and no rename. The name is still
		// published atomically (it either points at the verified, sealed inode or does not exist) and a concurrent
		// writer that wins the race is converged through the replace path below.
		if (tryLink(targetFile, sourceFile)) return new Publication(true, proven);
		Files.createDirectories(parent);
		Path temporary = parent.resolve("." + targetFile.getFileName() + DurableFiles.TEMPORARY_SUFFIX);
		deleteProtectedTemp(temporary, sourceFile);
		boolean published = false;
		try {
			boolean linked = tryLink(temporary, sourceFile);
			if (!linked) {
				copyNamedOrHashed(sourceFile, temporary, expectedSize, expectedSha1, cache);
				FileTrees.forceFile(temporary);
				ImmutableFiles.protect(temporary);
			}
			// A hard link is the verified source inode, whose size the caller's source check already proved; a
			// post-link size stat would only tell the same inode about itself.
			DurableFiles.replace(temporary, targetFile);
			published = true;
			return new Publication(true, linked ? proven : null);
		} finally {
			// The rename already moved the temporary on success; probing for it would be one wasted unlink syscall.
			if (!published) deleteProtectedTemp(temporary, sourceFile);
		}
	}

	/** Removes a temporary that may share a DOS read-only hardlink with {@code sourceFile}, restoring protection on the source. */
	private static void deleteProtectedTemp(Path temporary, Path sourceFile) throws IOException {
		try {
			Files.deleteIfExists(temporary);
		} catch (AccessDeniedException denied) {
			if (!Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) return;
			ImmutableFiles.unprotect(temporary);
			try {
				Files.deleteIfExists(temporary);
			} finally {
				if (sourceFile != null && Files.exists(sourceFile, LinkOption.NOFOLLOW_LINKS)) ImmutableFiles.protect(sourceFile);
			}
		}
	}

	/** One hard-link attempt; any filesystem refusal, including an existing target, takes the caller's fallback. */
	private static boolean tryLink(Path link, Path source) throws IOException {
		try {
			Files.createLink(link, source);
			return true;
		} catch (UnsupportedOperationException | FileSystemException unsupportedLink) {
			return false;
		}
	}

	/**
	 * Replaces a destination that shares the source inode with a private copy. Protection is per-inode, so unprotecting
	 * a hard-linked projection would otherwise make the content-addressed object writable.
	 */
	public static void copyBreak(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1, FileCache cache) throws IOException {
		requireValidSource(sourceFile, expectedSize, expectedSha1, cache);
		Path temporary = copyToTemporary(sourceFile, targetFile, expectedSize, expectedSha1, cache);
		try {
			try {
				DurableFiles.replace(temporary, targetFile);
			} catch (AccessDeniedException denied) {
				ImmutableFiles.unprotect(targetFile);
				DurableFiles.replace(temporary, targetFile);
				ImmutableFiles.protect(sourceFile);
			}
			record(cache, targetFile, expectedSha1);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	/** Verifies the temporary once, publishes it as the target, and seeds the cache with the advertised hash. */
	public static void promoteAtomic(Path temporary, Path targetFile, long expectedSize, String expectedSha1) throws IOException {
		promoteAtomic(temporary, targetFile, expectedSize, expectedSha1, null);
	}

	public static void promoteAtomic(Path temporary, Path targetFile, long expectedSize, String expectedSha1, FileCache cache) throws IOException {
		FileTrees.forceFile(temporary);
		if (!FileIntegrity.matches(temporary, expectedSize, expectedSha1)) throw new VerificationMismatchException("Downloaded file failed size/SHA-1 verification: " + temporary);
		publishVerified(temporary, targetFile, expectedSize, expectedSha1, cache);
	}

	/**
	 * {@link #promoteAtomic} for a private temporary whose SHA-1 the caller already took over exactly the bytes it holds,
	 * as it wrote or moved them into place: the size and that hash are checked here, and the bytes are not read again.
	 */
	public static void promoteHashed(Path temporary, Path targetFile, long expectedSize, String expectedSha1, String actualSha1, FileCache cache) throws IOException {
		FileTrees.forceFile(temporary);
		requireHashed(temporary, expectedSize, expectedSha1, actualSha1);
		publishVerified(temporary, targetFile, expectedSize, expectedSha1, cache);
	}

	/** The size and caller-taken hash check of {@link #promoteHashed}, for a caller that forces and publishes later. */
	public static void requireHashed(Path temporary, long expectedSize, String expectedSha1, String actualSha1) throws IOException {
		if (Files.size(temporary) != expectedSize || actualSha1 == null || !expectedSha1.equalsIgnoreCase(actualSha1))
			throw new VerificationMismatchException("Downloaded file failed size/SHA-1 verification: " + temporary);
	}

	private static void publishVerified(Path temporary, Path targetFile, long expectedSize, String expectedSha1, FileCache cache) throws IOException {
		Path targetParent = publishForced(temporary, targetFile, expectedSize, expectedSha1);
		FileTrees.forceDirectory(targetParent);
		record(cache, targetFile, expectedSha1);
	}

	/**
	 * Swaps a verified temporary the caller already forced to stable storage into place and returns the directory whose
	 * entry still has to be forced. The caller forces it before recording the target in any cache, so a record never
	 * outlives a power cut that loses the object it names.
	 */
	public static Path publishForced(Path temporary, Path targetFile, long expectedSize, String expectedSha1) throws IOException {
		ImmutableFiles.protect(temporary);
		return publishSealed(temporary, targetFile, expectedSize, expectedSha1);
	}

	/**
	 * Publishes private, verified bytes whose content and read-only policy the caller already forced together with
	 * {@link ImmutableFiles#protectAndForce}. The source remains exclusively owned until this call; repeating its
	 * protection here would add filesystem probes and stats without changing it. A source that lost its sealing, or
	 * was never sealed on a filesystem that can enforce it, is rejected rather than published without that barrier.
	 * A same-filesystem rename keeps the sealed inode's policy, and the cross-filesystem fallback seals its temporary
	 * before replacing, so the target never needs a second protection pass. The caller forces the returned directory
	 * before seeding a cache record, exactly as for {@link #publishForced}.
	 */
	public static Path publishSealed(Path temporary, Path targetFile, long expectedSize, String expectedSha1) throws IOException {
		if (!ImmutableFiles.isSealed(temporary)) throw new IOException("Source is not sealed before publication: " + temporary);
		Path targetParent = OsPaths.requirePublishableParent(targetFile, "Target path");
		boolean crossFileSystem = false;
		try {
			DurableFiles.replaceAtomically(temporary, targetFile);
		} catch (AtomicMoveNotSupportedException crossFileSystemFailure) {
			promoteAcrossFileSystems(temporary, targetFile, targetParent, expectedSize, expectedSha1, crossFileSystemFailure);
			crossFileSystem = true;
		}
		if (crossFileSystem) ImmutableFiles.deleteIfExists(temporary);
		return targetParent;
	}

	private static void promoteAcrossFileSystems(Path temporary, Path targetFile, Path targetParent, long expectedSize, String expectedSha1,
			AtomicMoveNotSupportedException crossFileSystem) throws IOException {
		Path targetTemporary = Files.createTempFile(targetParent, "." + targetFile.getFileName() + ".", DurableFiles.TEMPORARY_SUFFIX);
		try {
			Files.copy(temporary, targetTemporary, StandardCopyOption.REPLACE_EXISTING);
			ImmutableFiles.allowOwnerWrite(targetTemporary);
			FileTrees.forceFile(targetTemporary);
			if (!FileIntegrity.matches(targetTemporary, expectedSize, expectedSha1))
				throw new VerificationMismatchException("Cross-filesystem promotion failed size/SHA-1 verification: " + targetTemporary, crossFileSystem);
			ImmutableFiles.protect(targetTemporary);
			DurableFiles.replace(targetTemporary, targetFile);
		} finally {
			Files.deleteIfExists(targetTemporary);
		}
	}

	private static boolean targetMatches(Path targetFile, long expectedSize, String expectedSha1, boolean immutable, FileCache cache) {
		if (cache != null && immutable) return FileIntegrity.matchesNamed(targetFile, expectedSize, expectedSha1, cache);
		return FileIntegrity.matches(targetFile, expectedSize, expectedSha1, cache);
	}

	private static void requireValidSource(Path sourceFile, long expectedSize, String expectedSha1, FileCache cache) throws IOException {
		if (namedSource(sourceFile, expectedSize, expectedSha1, cache)) return;
		if (!FileIntegrity.matches(sourceFile, expectedSize, expectedSha1, cache))
			throw new IOException("Source file failed size/SHA-1 verification: " + sourceFile);
	}

	private static boolean namedSource(Path sourceFile, long expectedSize, String expectedSha1, FileCache cache) {
		return cache != null && FileIntegrity.matchesNamed(sourceFile, expectedSize, expectedSha1, cache);
	}

	private static void record(FileCache cache, Path file, String sha1) throws IOException {
		if (cache == null) return;
		cache.overwriteCache(file, sha1);
	}

	private static Path copyToTemporary(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1, FileCache cache) throws IOException {
		return copyToTemporary(sourceFile, targetFile, expectedSize, expectedSha1, cache, false);
	}

	private static Path copyToTemporary(Path sourceFile, Path targetFile, long expectedSize, String expectedSha1, FileCache cache, boolean sourceProven) throws IOException {
		Path parent = OsPaths.requirePublishableParent(targetFile, "Target path");
		Path temporary = Files.createTempFile(parent, "." + targetFile.getFileName() + ".", DurableFiles.TEMPORARY_SUFFIX);
		boolean valid = false;
		try {
			copyNamedOrHashed(sourceFile, temporary, expectedSize, expectedSha1, cache, sourceProven);
			FileTrees.forceFile(temporary);
			valid = true;
			return temporary;
		} finally {
			if (!valid) Files.deleteIfExists(temporary);
		}
	}

	/**
	 * Copies a verified source into the caller's private temporary. The result is always owner-writable whatever the source's mode: a copied store object inherits the source's mode, and the caller force-syncs what it
	 * receives.
	 */
	static void copyNamedOrHashed(Path sourceFile, Path temporary, long expectedSize, String expectedSha1, FileCache cache) throws IOException {
		copyNamedOrHashed(sourceFile, temporary, expectedSize, expectedSha1, cache, false);
	}

	private static void copyNamedOrHashed(Path sourceFile, Path temporary, long expectedSize, String expectedSha1, FileCache cache, boolean sourceProven) throws IOException {
		if (sourceProven || namedSource(sourceFile, expectedSize, expectedSha1, cache)) {
			Files.copy(sourceFile, temporary, StandardCopyOption.REPLACE_EXISTING);
			if (Files.size(temporary) != expectedSize) throw new IOException("Copied file failed size verification: " + temporary);
		} else {
			String copied = HashUtils.copyAndSha1(sourceFile, temporary);
			if (Files.size(temporary) != expectedSize || !expectedSha1.equalsIgnoreCase(copied)) throw new IOException("Copied file failed size/SHA-1 verification: " + temporary);
		}
		ImmutableFiles.allowOwnerWrite(temporary);
	}
}
