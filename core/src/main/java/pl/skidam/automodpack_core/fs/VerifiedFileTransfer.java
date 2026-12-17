package pl.skidam.automodpack_core.fs;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Durable file installation. One {@link #publish(Request)} verb owns the ordering every publication shares: content
 * forced, read-only policy applied, name renamed or linked, target directory forced, then the cache record seeded. A
 * cache record never outlives bytes that failed a barrier.
 *
 * <p>
 * Ingress (untrusted bytes) hashes while copying. A source that already passes {@link FileIntegrity#matchesNamed} is
 * copied or linked without a second SHA-1; the destination cache record is seeded from the advertised hash. A
 * promotion is the single-flight verification point for downloaded bytes: the private temporary is read and hashed
 * exactly once, published on match, and the resulting hash is recorded.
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

	/** Where the published bytes come from. */
	public enum How {
		/** Copies the source to a same-directory temporary and renames it over the target. */
		COPY,
		/** Hard-links the source, falling back to a verified copy when the filesystem refuses a link. */
		LINK,
		/** Consumes a private, verified temporary by renaming it over the target. */
		MOVE
	}

	/** What a publication does with a target that is already there. */
	public enum Collision {
		/** Keeps a target that already holds the expected bytes, otherwise replaces it. */
		REPLACE,
		/** Keeps a matching target, refuses to replace a different one. */
		KEEP_EXISTING,
		/** Replaces the target even when it already holds the expected bytes. */
		ALWAYS_REPLACE
	}

	/** Whether the published name carries the filesystem's read-only policy. */
	public enum Protection {
		MUTABLE, IMMUTABLE
	}

	/**
	 * Who owns the last two durability steps. {@link #INLINE} forces the target directory and seeds the cache record
	 * here; {@link #DEFER} leaves both to the caller, which owes one directory force and one cache flush per batch.
	 */
	public enum Durability {
		INLINE, DEFER
	}

	/**
	 * What the caller already proved about a source. {@link #VERIFY} reads the bytes, {@link #caller(String)} carries
	 * a SHA-1 the caller took over exactly those bytes, and {@link #SEALED} means the caller already forced and
	 * protected a private temporary with {@link ImmutableFiles#protectAndForce}.
	 */
	public record SourceProof(String sha1, boolean sealed, boolean hashed) {
		public static final SourceProof VERIFY = new SourceProof(null, false, false);
		public static final SourceProof SEALED = new SourceProof(null, true, false);

		public static SourceProof caller(String sha1) {
			return new SourceProof(sha1, false, true);
		}

		public SourceProof {
			if (sealed && hashed) throw new IllegalArgumentException("A sealed source proof carries no hash");
			if (sealed && sha1 != null) {
				throw new IllegalArgumentException("A sealed source proof carries no hash: " + sha1);
			}
		}
	}

	/**
	 * One publication. {@link #of} names the dimensions every caller must decide; the helper methods add the
	 * transaction records and proofs that only some callers hold. {@code sources} is the calling transaction's
	 * already-validated source record, {@code proof} is what the caller proved about a {@code MOVE} source, and
	 * {@code targetKnownAbsent} lets a caller that observed an absent destination skip one stat. A link defers the
	 * directory force and cache record by default because a link carries no new bytes and its journal replays it.
	 */
	public record Request(
			Path source,
			Path target,
			long expectedSize,
			String expectedSha1,
			How how,
			Collision collision,
			Protection protection,
			FileCache cache,
			ValidatedSources sources,
			Durability durability,
			boolean targetKnownAbsent,
			SourceProof proof,
			Function<String, Path> objectPath) {

		public static Request of(
				Path source,
				Path target,
				long expectedSize,
				String expectedSha1,
				How how,
				Collision collision,
				Protection protection) {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, null, null,
					how == How.LINK ? Durability.DEFER : Durability.INLINE, false, SourceProof.VERIFY, null);
		}

		public Request {
			Objects.requireNonNull(source, "source");
			Objects.requireNonNull(target, "target");
			Objects.requireNonNull(how, "how");
			Objects.requireNonNull(collision, "collision");
			Objects.requireNonNull(protection, "protection");
			Objects.requireNonNull(durability, "durability");
			if (proof == null) proof = SourceProof.VERIFY;
			if (expectedSize < 0) throw new IllegalArgumentException("Expected size is negative: " + expectedSize);
		}

		public Request cache(FileCache value) {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, value, sources, durability,
					targetKnownAbsent, proof, objectPath);
		}

		public Request sources(ValidatedSources value) {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, cache, value, durability,
					targetKnownAbsent, proof, objectPath);
		}

		public Request deferred() {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, cache, sources,
					Durability.DEFER, targetKnownAbsent, proof, objectPath);
		}

		public Request targetKnownAbsent(boolean value) {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, cache, sources, durability,
					value, proof, objectPath);
		}

		public Request proof(SourceProof value) {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, cache, sources, durability,
					targetKnownAbsent, value == null ? SourceProof.VERIFY : value, objectPath);
		}

		public Request callerSha1(String value) {
			return proof(SourceProof.caller(value));
		}

		public Request sealedSource() {
			return proof(SourceProof.SEALED);
		}

		/** Resolves a CAS hash to its canonical store path, so a replaced read-only target's shared inode can be sealed again. */
		public Request objectPath(Function<String, Path> value) {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, cache, sources, durability,
					targetKnownAbsent, proof, value);
		}
	}

	/**
	 * What one publication did. {@code fingerprint} is the published name's immutable identity when the publication was
	 * a hard link to a validated source: {@code link()} changes only ctime on the shared inode, and the immutable cache
	 * tripwire compares size, mtime and file key by design. It is null when the path already matched or a copy fallback
	 * produced a distinct inode, so the caller measures that name itself. {@code directory} is the forced (or to be
	 * forced, under {@link Durability#DEFER}) target parent.
	 */
	public record Publication(boolean changed, FileCache.FileFingerprint fingerprint, Path directory) {}

	/** Publishes one source to one target with the ordering every durable install shares. */
	public static Publication publish(Request request) throws IOException {
		Objects.requireNonNull(request, "request");
		return switch (request.how()) {
			case COPY -> publishCopy(request);
			case LINK -> publishLink(request);
			case MOVE -> publishMove(request);
		};
	}

	/**
	 * The size and caller-taken hash check of a hashed promotion, for a caller that forces and publishes later. This is
	 * a read-only question: nothing is published and no cache record is written.
	 */
	public static void requireHashed(Path temporary, long expectedSize, String expectedSha1, String actualSha1)
			throws IOException {
		if (Files.size(temporary) != expectedSize || actualSha1 == null || !expectedSha1.equalsIgnoreCase(actualSha1)) {
			throw new VerificationMismatchException("Downloaded file failed size/SHA-1 verification: " + temporary);
		}
	}

	private static Publication publishCopy(Request request) throws IOException {
		Path source = request.source();
		Path target = request.target();
		long expectedSize = request.expectedSize();
		String expectedSha1 = request.expectedSha1();
		boolean immutable = request.protection() == Protection.IMMUTABLE;
		Path parent = OsPaths.requirePublishableParent(target, "Target path");
		if (request.collision() != Collision.ALWAYS_REPLACE
				&& targetMatches(request, target, expectedSize, expectedSha1, immutable)) {
			if (immutable) ImmutableFiles.protect(target);
			recordIfInline(request, target, expectedSha1);
			return new Publication(false, null, parent);
		}
		if (request.collision() == Collision.KEEP_EXISTING && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Refusing to overwrite a different file at " + target);
		}

		boolean sourceProven = sourceProven(request, source, expectedSize, expectedSha1);
		Path temporary = copyToTemporary(source, target, expectedSize, expectedSha1, request.cache(), sourceProven);
		try {
			if (request.collision() == Collision.KEEP_EXISTING) {
				if (!publishCreateOnly(temporary, target, parent, expectedSize, expectedSha1, request.cache())) {
					recordIfInline(request, target, expectedSha1);
					return new Publication(false, null, parent);
				}
			} else {
				if (immutable) ImmutableFiles.protect(temporary);
				replaceTarget(request, temporary, target, source, DurableFiles::replace);
			}
			if (immutable) ImmutableFiles.protect(target);
			finish(request, target, parent, expectedSha1);
			return new Publication(true, null, parent);
		} finally {
			ImmutableFiles.deleteIfExists(temporary);
		}
	}

	private static Publication publishLink(Request request) throws IOException {
		Path source = request.source();
		Path target = request.target();
		long expectedSize = request.expectedSize();
		String expectedSha1 = request.expectedSha1();
		boolean immutable = request.protection() == Protection.IMMUTABLE;
		Path parent = OsPaths.requirePublishableParent(target, "Target path");
		if (!request.targetKnownAbsent() && request.collision() != Collision.ALWAYS_REPLACE
				&& FileIntegrity.matchesObject(target, source, expectedSize, expectedSha1, request.cache())) {
			if (immutable) ImmutableFiles.protect(target);
			return new Publication(false, null, parent);
		}
		if (request.collision() == Collision.KEEP_EXISTING && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Refusing to overwrite a different file at " + target);
		}
		FileCache.FileFingerprint proven = proveLinkedSource(request, source, expectedSize, expectedSha1);

		if (request.collision() == Collision.KEEP_EXISTING) {
			LinkOutcome direct = tryLink(target, source);
			if (direct == LinkOutcome.LINKED) {
				if (immutable) ImmutableFiles.protect(target);
				finish(request, target, parent, expectedSha1);
				return new Publication(true, proven, parent);
			}
			if (direct == LinkOutcome.EXISTS) {
				if (!targetMatches(request, target, expectedSize, expectedSha1, immutable)) {
					throw new IOException("Refusing to overwrite a different file at " + target);
				}
				if (immutable) ImmutableFiles.protect(target);
				return new Publication(false, null, parent);
			}
			return publishCreateOnlyCopy(source, target, parent, expectedSize, expectedSha1, request, immutable);
		}

		if (tryLink(target, source) == LinkOutcome.LINKED) {
			if (immutable) ImmutableFiles.protect(target);
			finish(request, target, parent, expectedSha1);
			return new Publication(true, proven, parent);
		}

		Path temporary = parent
				.resolve("." + target.getFileName() + "." + UUID.randomUUID() + DurableFiles.TEMPORARY_SUFFIX);
		boolean published = false;
		try {
			boolean linked = tryLink(temporary, source) == LinkOutcome.LINKED;
			if (!linked) {
				copyNamedOrHashed(source, temporary, expectedSize, expectedSha1, request.cache(), true);
				FileTrees.forceFile(temporary);
				if (immutable) ImmutableFiles.protect(temporary);
			}
			// A hard link is the verified source inode, whose size the source check already proved; a post-link size
			// stat would only tell the same inode about itself.
			replaceTarget(request, temporary, target, source, DurableFiles::replace);
			published = true;
			if (immutable) ImmutableFiles.protect(target);
			finish(request, target, parent, expectedSha1);
			return new Publication(true, linked ? proven : null, parent);
		} finally {
			// The rename already moved the temporary on success; probing for it would be one wasted unlink syscall.
			if (!published) deleteProtectedTemp(temporary, source);
		}
	}

	private static Publication publishCreateOnlyCopy(
			Path source,
			Path target,
			Path parent,
			long expectedSize,
			String expectedSha1,
			Request request,
			boolean immutable) throws IOException {
		Path temporary = Files.createTempFile(parent, ".immutable-", DurableFiles.TEMPORARY_SUFFIX);
		try {
			Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
			ImmutableFiles.allowOwnerWrite(temporary);
			FileTrees.forceFile(temporary);
			if (Files.size(temporary) != expectedSize) {
				throw new IOException("Immutable copy has different size: " + temporary);
			}
			if (!publishCreateOnly(temporary, target, parent, expectedSize, expectedSha1, request.cache())) {
				return new Publication(false, null, parent);
			}
			// Protection lands on the published target only after the temporary's link is gone: read-only is a property
			// of the shared inode, so protecting earlier would make the consumed temporary undeletable on Windows.
			if (immutable) ImmutableFiles.protect(target);
			finish(request, target, parent, expectedSha1);
			return new Publication(true, null, parent);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	private static Publication publishMove(Request request) throws IOException {
		Path source = request.source();
		Path target = request.target();
		long expectedSize = request.expectedSize();
		String expectedSha1 = request.expectedSha1();
		boolean immutable = request.protection() == Protection.IMMUTABLE;
		Path parent = OsPaths.requirePublishableParent(target, "Target path");
		if (request.collision() == Collision.KEEP_EXISTING && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
			if (!targetMatches(request, target, expectedSize, expectedSha1, immutable)) {
				throw new IOException("Refusing to overwrite a different file at " + target);
			}
			if (immutable) ImmutableFiles.protect(target);
			recordIfInline(request, target, expectedSha1);
			return new Publication(false, null, parent);
		}

		SourceProof proof = request.proof();
		if (proof.sealed()) {
			if (immutable && !ImmutableFiles.isSealed(source)) {
				throw new IOException("Source is not sealed before publication: " + source);
			}
		} else {
			FileTrees.forceFile(source);
			if (proof.hashed()) {
				requireHashed(source, expectedSize, expectedSha1, proof.sha1());
			} else if (!FileIntegrity.matches(source, expectedSize, expectedSha1)) {
				throw new VerificationMismatchException("Downloaded file failed size/SHA-1 verification: " + source);
			}
			if (immutable) ImmutableFiles.protect(source);
		}

		publishMoved(request, source, target, parent, expectedSize, expectedSha1);
		finish(request, target, parent, expectedSha1);
		return new Publication(true, null, parent);
	}

	/**
	 * Publishes bytes that are private and verified as a target. A same-filesystem rename keeps the sealed inode's
	 * policy; the cross-filesystem fallback copies, forces, verifies and seals its own temporary before replacing, so
	 * the target never needs a second protection pass.
	 */
	private static void publishMoved(
			Request request,
			Path source,
			Path target,
			Path parent,
			long expectedSize,
			String expectedSha1) throws IOException {
		try {
			replaceTarget(request, source, target, source, DurableFiles::replaceAtomically);
		} catch (AtomicMoveNotSupportedException crossFileSystemFailure) {
			promoteAcrossFileSystems(
					request, source, target, parent, expectedSize, expectedSha1, crossFileSystemFailure);
			ImmutableFiles.deleteIfExists(source);
		}
	}

	private static void promoteAcrossFileSystems(
			Request request,
			Path temporary,
			Path target,
			Path parent,
			long expectedSize,
			String expectedSha1,
			AtomicMoveNotSupportedException crossFileSystem) throws IOException {
		Path targetTemporary = Files
				.createTempFile(parent, "." + target.getFileName() + ".", DurableFiles.TEMPORARY_SUFFIX);
		try {
			Files.copy(temporary, targetTemporary, StandardCopyOption.REPLACE_EXISTING);
			ImmutableFiles.allowOwnerWrite(targetTemporary);
			FileTrees.forceFile(targetTemporary);
			if (!FileIntegrity.matches(targetTemporary, expectedSize, expectedSha1)) {
				throw new VerificationMismatchException(
						"Cross-filesystem promotion failed size/SHA-1 verification: " + targetTemporary,
						crossFileSystem);
			}
			if (request.protection() == Protection.IMMUTABLE) ImmutableFiles.protect(targetTemporary);
			replaceTarget(request, targetTemporary, target, temporary, DurableFiles::replace);
		} finally {
			ImmutableFiles.deleteIfExists(targetTemporary);
		}
	}

	private static boolean sourceProven(Request request, Path source, long expectedSize, String expectedSha1)
			throws IOException {
		SourceProof proof = request.proof();
		if (proof.sealed()) throw new IOException("A sealed source proof applies only to a move: " + source);
		if (proof.hashed()) {
			requireHashed(source, expectedSize, expectedSha1, proof.sha1());
			return true;
		}
		if (request.sources() != null && request.sources().matches(source, expectedSize, expectedSha1)) return true;
		requireValidSource(source, expectedSize, expectedSha1, request.cache());
		return false;
	}

	private static FileCache.FileFingerprint proveLinkedSource(
			Request request,
			Path source,
			long expectedSize,
			String expectedSha1) throws IOException {
		SourceProof proof = request.proof();
		if (proof.sealed()) throw new IOException("A sealed source proof applies only to a move: " + source);
		if (request.sources() != null) {
			return request.sources().require(source, expectedSize, expectedSha1).fingerprint();
		}
		if (proof.hashed()) requireHashed(source, expectedSize, expectedSha1, proof.sha1());
		else requireValidSource(source, expectedSize, expectedSha1, request.cache());
		if (request.protection() == Protection.IMMUTABLE) ImmutableFiles.protect(source);
		return null;
	}

	private static boolean targetMatches(
			Request request,
			Path target,
			long expectedSize,
			String expectedSha1,
			boolean immutable) {
		if (immutable && request.cache() != null) {
			return FileIntegrity.matchesNamed(target, expectedSize, expectedSha1, request.cache());
		}
		return FileIntegrity.matches(target, expectedSize, expectedSha1, request.cache());
	}

	private static void finish(Request request, Path target, Path parent, String expectedSha1) throws IOException {
		if (request.durability() != Durability.INLINE) return;
		FileTrees.forceDirectory(parent);
		record(request.cache(), target, expectedSha1);
	}

	private static void recordIfInline(Request request, Path target, String expectedSha1) throws IOException {
		if (request.durability() == Durability.INLINE) record(request.cache(), target, expectedSha1);
	}

	/** One hard-link attempt; an existing name and any filesystem refusal are reported to the caller's fallback. */
	private static LinkOutcome tryLink(Path link, Path source) throws IOException {
		try {
			Files.createLink(link, source);
			return LinkOutcome.LINKED;
		} catch (FileAlreadyExistsException exists) {
			return LinkOutcome.EXISTS;
		} catch (UnsupportedOperationException | FileSystemException unsupportedLink) {
			return LinkOutcome.UNSUPPORTED;
		}
	}

	private enum LinkOutcome {
		LINKED, EXISTS, UNSUPPORTED
	}

	/**
	 * Publishes a private temporary without replacing an existing target. A link creates the name atomically; where the
	 * filesystem refuses links, one publication lock serializes the atomic move so two writers cannot both win.
	 */
	private static boolean publishCreateOnly(
			Path temporary,
			Path target,
			Path parent,
			long expectedSize,
			String expectedSha1,
			FileCache cache) throws IOException {
		LinkOutcome outcome = tryLink(target, temporary);
		if (outcome == LinkOutcome.LINKED) {
			// The link owns the inode now; drop this directory entry while the inode is still unprotected.
			Files.deleteIfExists(temporary);
			return true;
		}
		if (outcome == LinkOutcome.EXISTS) {
			if (!matchesExpected(target, expectedSize, expectedSha1, cache)) {
				throw new IOException("Refusing to overwrite a different file at " + target);
			}
			return false;
		}
		return moveCreateOnly(temporary, target, parent, expectedSize, expectedSha1, cache);
	}

	private static boolean moveCreateOnly(
			Path temporary,
			Path target,
			Path parent,
			long expectedSize,
			String expectedSha1,
			FileCache cache) throws IOException {
		Path lockFile = publicationLockPath(parent);
		return FileLocks.withLock(lockFile, LinkOption.NOFOLLOW_LINKS, () -> {
			if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
				if (!matchesExpected(target, expectedSize, expectedSha1, cache)) {
					throw new IOException("Refusing to overwrite a different file at " + target);
				}
				return false;
			}
			try {
				Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
				return true;
			} catch (FileAlreadyExistsException exists) {
				if (!matchesExpected(target, expectedSize, expectedSha1, cache)) {
					throw new IOException("Refusing to overwrite a different file at " + target);
				}
				return false;
			}
		});
	}

	private static boolean matchesExpected(Path file, long expectedSize, String expectedSha1, FileCache cache) {
		return cache == null ? FileIntegrity.matches(file, expectedSize, expectedSha1)
				: FileIntegrity.matchesNamed(file, expectedSize, expectedSha1, cache);
	}

	private static Path publicationLockPath(Path parent) throws IOException {
		Path name = parent.getFileName();
		Path ancestor = parent.getParent();
		if (name == null || ancestor == null) {
			throw new IOException("Immutable target directory cannot host a publication lock: " + parent);
		}
		return ancestor.resolve("." + name + ".publication.lock").normalize();
	}

	@FunctionalInterface
	private interface Replacement {
		void replace(Path temporary, Path target) throws IOException;
	}

	/**
	 * Replaces a destination that may be read-only or share the source inode with a private copy. Every publication
	 * mode routes its final replacement through here. Protection is per-inode, so unprotecting a hard-linked projection
	 * would otherwise make the content-addressed object writable; the target's shared object, the old target inode and
	 * the source's policy are restored after the retry.
	 */
	private static void replaceTarget(
			Request request,
			Path temporary,
			Path target,
			Path source,
			Replacement replacement) throws IOException {
		try {
			replacement.replace(temporary, target);
		} catch (AccessDeniedException denied) {
			if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw denied;
			// The target is usually another generation's sealed hard link. Resolve the object it shares before the
			// target name disappears, because after the replace no path to that inode remains besides the store's own.
			Path targetObject = sharedObjectPath(request, target);
			boolean targetProtected = ImmutableFiles.isProtected(target);
			FileCache.StatSnapshot targetBefore = targetSnapshot(target);
			boolean sourceProtected = ImmutableFiles.isProtected(source);
			boolean targetSharedSource = FileIntegrity.sameInode(target, source);
			ImmutableFiles.unprotect(target);
			try {
				replacement.replace(temporary, target);
			} finally {
				if (targetObject != null) {
					ImmutableFiles.protect(targetObject);
				} else if (targetProtected && stillSameInode(target, targetBefore)) {
					ImmutableFiles.protect(target);
				} else if (sourceProtected && targetSharedSource && Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
					ImmutableFiles.protect(source);
				}
			}
		}
	}

	private static FileCache.StatSnapshot targetSnapshot(Path target) {
		try {
			return FileCache.statSnapshot(target);
		} catch (IOException unreadable) {
			return null;
		}
	}

	private static boolean stillSameInode(Path target, FileCache.StatSnapshot before) {
		if (before == null || !before.isTrackedRegularFile() || before.fileKey() == null) return false;
		try {
			FileCache.StatSnapshot after = FileCache.statSnapshot(target);
			return after.isTrackedRegularFile() && before.fileKey().equals(after.fileKey());
		} catch (IOException gone) {
			return false;
		}
	}

	/**
	 * The sealed store object a target shares its inode with, or null when this publication names no store or the target
	 * is not an immutable link. The path-keyed immutable record answers from a stat; the rare missing record falls back
	 * to one hashing read of the one file being replaced.
	 */
	private static Path sharedObjectPath(Request request, Path target) {
		Function<String, Path> locator = request.objectPath();
		if (locator == null) return null;
		try {
			if (!ImmutableFiles.isProtected(target)) return null;
			FileCache.StatSnapshot snapshot = FileCache.statSnapshot(target);
			if (!snapshot.isTrackedRegularFile()) return null;
			String hash = request.cache() == null ? null : request.cache().getImmutableHashCachedOnly(target, snapshot);
			if (hash == null) hash = HashUtils.hashFile(target);
			if (!HashUtils.isSha1(hash)) return null;
			Path object = locator.apply(HashUtils.normalizeSha1(hash));
			return object != null && !object.equals(target) && FileIntegrity.sameInode(target, object) ? object : null;
		} catch (IOException e) {
			return null;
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
				if (sourceFile != null && Files.exists(sourceFile, LinkOption.NOFOLLOW_LINKS)) {
					ImmutableFiles.protect(sourceFile);
				}
			}
		}
	}

	private static void requireValidSource(Path sourceFile, long expectedSize, String expectedSha1, FileCache cache)
			throws IOException {
		if (namedSource(sourceFile, expectedSize, expectedSha1, cache)) return;
		if (!FileIntegrity.matches(sourceFile, expectedSize, expectedSha1, cache)) {
			throw new IOException("Source file failed size/SHA-1 verification: " + sourceFile);
		}
	}

	private static boolean namedSource(Path sourceFile, long expectedSize, String expectedSha1, FileCache cache) {
		return cache != null && FileIntegrity.matchesNamed(sourceFile, expectedSize, expectedSha1, cache);
	}

	private static void record(FileCache cache, Path file, String sha1) throws IOException {
		if (cache == null) return;
		cache.overwriteCache(file, sha1);
	}

	private static Path copyToTemporary(
			Path sourceFile,
			Path targetFile,
			long expectedSize,
			String expectedSha1,
			FileCache cache,
			boolean sourceProven) throws IOException {
		Path parent = OsPaths.requirePublishableParent(targetFile, "Target path");
		Path temporary = Files
				.createTempFile(parent, "." + targetFile.getFileName() + ".", DurableFiles.TEMPORARY_SUFFIX);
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
	private static void copyNamedOrHashed(
			Path sourceFile,
			Path temporary,
			long expectedSize,
			String expectedSha1,
			FileCache cache,
			boolean sourceProven) throws IOException {
		if (sourceProven || namedSource(sourceFile, expectedSize, expectedSha1, cache)) {
			Files.copy(sourceFile, temporary, StandardCopyOption.REPLACE_EXISTING);
			if (Files.size(temporary) != expectedSize) {
				throw new IOException("Copied file failed size verification: " + temporary);
			}
		} else {
			String copied = HashUtils.copyAndSha1(sourceFile, temporary);
			if (Files.size(temporary) != expectedSize || !expectedSha1.equalsIgnoreCase(copied)) {
				throw new IOException("Copied file failed size/SHA-1 verification: " + temporary);
			}
		}
		ImmutableFiles.allowOwnerWrite(temporary);
	}
}
