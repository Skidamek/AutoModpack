package pl.skidam.automodpack_core.fs;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;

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
			Function<String, Path> objectPath,
			String expectedSha512,
			Sha512Cache sha512Cache,
			String fileName) {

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
					how == How.LINK ? Durability.DEFER : Durability.INLINE, false, SourceProof.VERIFY, null, null, null,
					null);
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
			if (expectedSha512 != null && !HashUtils.isSha512(expectedSha512)) {
				throw new IllegalArgumentException("Invalid expected SHA-512 digest");
			}
			expectedSha512 = expectedSha512 == null ? null : HashUtils.normalizeSha512(expectedSha512);
		}

		private boolean immutable() {
			return protection == Protection.IMMUTABLE;
		}

		private boolean matches(Path file) {
			return FileIntegrity.matches(file, expectedSize, expectedSha1);
		}

		public Request cache(FileCache value) {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, value, sources, durability,
					targetKnownAbsent, proof, objectPath, expectedSha512, sha512Cache, fileName);
		}

		public Request sources(ValidatedSources value) {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, cache, value, durability,
					targetKnownAbsent, proof, objectPath, expectedSha512, sha512Cache, fileName);
		}

		public Request deferred() {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, cache, sources,
					Durability.DEFER, targetKnownAbsent, proof, objectPath, expectedSha512, sha512Cache, fileName);
		}

		public Request targetKnownAbsent(boolean value) {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, cache, sources, durability,
					value, proof, objectPath, expectedSha512, sha512Cache, fileName);
		}

		public Request proof(SourceProof value) {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, cache, sources, durability,
					targetKnownAbsent, value == null ? SourceProof.VERIFY : value, objectPath, expectedSha512,
					sha512Cache, fileName);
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
					targetKnownAbsent, proof, value, expectedSha512, sha512Cache, fileName);
		}

		public Request expectedSha512(String value) {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, cache, sources, durability,
					targetKnownAbsent, proof, objectPath, value, sha512Cache, fileName);
		}

		public Request sha512Cache(Sha512Cache value) {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, cache, sources, durability,
					targetKnownAbsent, proof, objectPath, expectedSha512, value, fileName);
		}

		public Request fileName(String value) {
			return new Request(
					source, target, expectedSize, expectedSha1, how, collision, protection, cache, sources, durability,
					targetKnownAbsent, proof, objectPath, expectedSha512, sha512Cache, value);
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
		requireHashed(temporary, expectedSize, expectedSha1, actualSha1, null, null, null);
	}

	/**
	 * Same check with SHA-512. When SHA-1 matches while SHA-512 differs, throws {@link Sha1CollisionException}
	 * instead of a generic mismatch so callers can tell a proven collision from a bad download.
	 */
	public static void requireHashed(
			Path temporary,
			long expectedSize,
			String expectedSha1,
			String actualSha1,
			String expectedSha512,
			String actualSha512,
			String fileName) throws IOException {
		if (Files.size(temporary) != expectedSize || actualSha1 == null || !expectedSha1.equalsIgnoreCase(actualSha1)) {
			throw new VerificationMismatchException("Downloaded file failed size/SHA-1 verification: " + temporary);
		}
		if (expectedSha512 != null) {
			String actual = actualSha512 != null ? actualSha512 : HashUtils.sha512File(temporary);
			if (!expectedSha512.equalsIgnoreCase(actual)) {
				String label = fileName == null ? String.valueOf(temporary.getFileName()) : fileName;
				throw new Sha1CollisionException(
						"File " + label + " matches SHA-1 " + expectedSha1 + " but failed SHA-512 verification",
						HashUtils.normalizeSha1(expectedSha1), HashUtils.normalizeSha512(expectedSha512),
						HashUtils.normalizeSha512(actual), label, temporary);
			}
		}
	}

	/**
	 * Enforces the single CAS invariant: never replace a stored immutable object with another byte sequence that has
	 * the same SHA-1 and a different SHA-512, even when the caller asked for {@link Collision#ALWAYS_REPLACE}.
	 */
	private static void refuseCollisionOverwrite(Request request) throws IOException {
		if (!request.immutable() || request.targetKnownAbsent() || !HashUtils.isSha1(request.expectedSha1())) return;
		Path target = request.target();
		if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) return;
		// Only a target that actually holds the same SHA-1 can be a collision; corrupt bit-flips may still be repaired.
		if (!matchesSha1(request, target)) return;
		Sha512Cache sha512Cache = resolveSha512Cache(request);
		String existingSha512 = sha512Cache != null ? sha512Cache.getOrComputeSha512Immutable(target)
				: HashUtils.sha512File(target);
		String incomingSha512 = request.expectedSha512();
		if (incomingSha512 == null) {
			Path source = request.source();
			if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
				incomingSha512 = sha512Cache != null ? sha512Cache.getOrComputeSha512Immutable(source)
						: HashUtils.sha512File(source);
			}
		}
		if (incomingSha512 != null && !existingSha512.equalsIgnoreCase(incomingSha512)) {
			String label = request.fileName() != null ? request.fileName() : String.valueOf(target.getFileName());
			throw new Sha1CollisionException(
					"Refusing to replace stored object " + request.expectedSha1()
							+ " with a different file sharing the same SHA-1 (" + label + ")",
					HashUtils.normalizeSha1(request.expectedSha1()), HashUtils.normalizeSha512(incomingSha512),
					HashUtils.normalizeSha512(existingSha512), label, target);
		}
	}

	private static boolean matchesSha1(Request request, Path file) {
		try {
			if (Files.size(file) != request.expectedSize()) return false;
			if (request.cache() != null) {
				return FileIntegrity
						.matchesNamed(file, request.expectedSize(), request.expectedSha1(), request.cache());
			}
			return HashUtils.hashFile(file).equalsIgnoreCase(request.expectedSha1());
		} catch (IOException unreadable) {
			return false;
		}
	}

	private static Publication publishCopy(Request request) throws IOException {
		Path target = request.target();
		Path parent = OsPaths.requirePublishableParent(target, "Target path");
		refuseCollisionOverwrite(request);
		if (request.collision() != Collision.ALWAYS_REPLACE && targetMatches(request)) {
			protect(request, target);
			recordIfInline(request);
			return new Publication(false, null, parent);
		}
		if (request.collision() == Collision.KEEP_EXISTING) requireAbsent(target);

		boolean sourceProven = sourceProven(request);
		Path temporary = Files.createTempFile(parent, "." + target.getFileName() + ".", DurableFiles.TEMPORARY_SUFFIX);
		try {
			copyNamedOrHashed(request, temporary, sourceProven);
			FileTrees.forceFile(temporary);
			if (request.collision() == Collision.KEEP_EXISTING) {
				if (!publishCreateOnly(request, temporary, parent)) {
					recordIfInline(request);
					return new Publication(false, null, parent);
				}
			} else {
				protect(request, temporary);
				replaceTarget(request, temporary, request.source(), DurableFiles::replace);
			}
			return finished(request, parent, null);
		} finally {
			ImmutableFiles.deleteIfExists(temporary);
		}
	}

	private static Publication publishLink(Request request) throws IOException {
		Path source = request.source();
		Path target = request.target();
		Path parent = OsPaths.requirePublishableParent(target, "Target path");
		refuseCollisionOverwrite(request);
		if (!request.targetKnownAbsent() && request.collision() != Collision.ALWAYS_REPLACE && FileIntegrity
				.matchesObject(target, source, request.expectedSize(), request.expectedSha1(), request.cache())) {
			protect(request, target);
			return new Publication(false, null, parent);
		}
		if (request.collision() == Collision.KEEP_EXISTING) requireAbsent(target);
		FileCache.FileFingerprint proven = proveLinkedSource(request);

		DurableFiles.LinkOutcome direct = DurableFiles.tryHardLink(target, source);
		if (direct == DurableFiles.LinkOutcome.LINKED) return finished(request, parent, proven);
		if (request.collision() == Collision.KEEP_EXISTING) {
			if (direct != DurableFiles.LinkOutcome.EXISTS) return publishCreateOnlyCopy(request, parent);
			if (!targetMatches(request)) throw differentFile(target);
			protect(request, target);
			return new Publication(false, null, parent);
		}

		Path temporary = parent
				.resolve("." + target.getFileName() + "." + UUID.randomUUID() + DurableFiles.TEMPORARY_SUFFIX);
		boolean published = false;
		try {
			boolean linked = DurableFiles.tryHardLink(temporary, source) == DurableFiles.LinkOutcome.LINKED;
			if (!linked) {
				copyNamedOrHashed(request, temporary, true);
				FileTrees.forceFile(temporary);
				protect(request, temporary);
			}
			// A hard link is the verified source inode, whose size the source check already proved; a post-link size
			// stat would only tell the same inode about itself.
			replaceTarget(request, temporary, source, DurableFiles::replace);
			published = true;
			return finished(request, parent, linked ? proven : null);
		} finally {
			// The rename already moved the temporary on success; probing for it would be one wasted unlink syscall.
			if (!published) deleteProtectedTemp(temporary, source);
		}
	}

	private static Publication publishCreateOnlyCopy(Request request, Path parent) throws IOException {
		Path temporary = Files.createTempFile(parent, ".immutable-", DurableFiles.TEMPORARY_SUFFIX);
		try {
			Files.copy(request.source(), temporary, StandardCopyOption.REPLACE_EXISTING);
			ImmutableFiles.allowOwnerWrite(temporary);
			FileTrees.forceFile(temporary);
			if (Files.size(temporary) != request.expectedSize()) {
				throw new IOException("Immutable copy has different size: " + temporary);
			}
			// Protection lands on the published target only after the temporary's link is gone: read-only is a property
			// of the shared inode, so protecting earlier would make the consumed temporary undeletable on Windows.
			return publishCreateOnly(request, temporary, parent) ? finished(request, parent, null)
					: new Publication(false, null, parent);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	private static Publication publishMove(Request request) throws IOException {
		Path source = request.source();
		Path target = request.target();
		Path parent = OsPaths.requirePublishableParent(target, "Target path");
		refuseCollisionOverwrite(request);
		if (request.collision() == Collision.KEEP_EXISTING && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
			if (!targetMatches(request)) throw differentFile(target);
			protect(request, target);
			recordIfInline(request);
			return new Publication(false, null, parent);
		}

		SourceProof proof = request.proof();
		if (proof.sealed()) {
			if (request.immutable() && !ImmutableFiles.isSealed(source)) {
				throw new IOException("Source is not sealed before publication: " + source);
			}
		} else {
			FileTrees.forceFile(source);
			if (proof.hashed()) {
				requireHashed(source, request.expectedSize(), request.expectedSha1(), proof.sha1());
			} else if (!request.matches(source)) {
				throw new VerificationMismatchException("Downloaded file failed size/SHA-1 verification: " + source);
			}
			protect(request, source);
		}

		// A same-filesystem rename keeps the sealed inode's policy, and the fallback seals its own temporary, so the
		// target never needs a second protection pass.
		try {
			replaceTarget(request, source, source, DurableFiles::replaceAtomically);
		} catch (AtomicMoveNotSupportedException crossFileSystemFailure) {
			promoteAcrossFileSystems(request, parent, crossFileSystemFailure);
			ImmutableFiles.deleteIfExists(source);
		}
		finish(request, parent);
		return new Publication(true, null, parent);
	}

	/** Copies, forces, verifies and seals a temporary on the target's filesystem before it replaces the target. */
	private static void promoteAcrossFileSystems(
			Request request,
			Path parent,
			AtomicMoveNotSupportedException crossFileSystem) throws IOException {
		Path targetTemporary = Files
				.createTempFile(parent, "." + request.target().getFileName() + ".", DurableFiles.TEMPORARY_SUFFIX);
		try {
			Files.copy(request.source(), targetTemporary, StandardCopyOption.REPLACE_EXISTING);
			ImmutableFiles.allowOwnerWrite(targetTemporary);
			FileTrees.forceFile(targetTemporary);
			if (!request.matches(targetTemporary)) {
				throw new VerificationMismatchException(
						"Cross-filesystem promotion failed size/SHA-1 verification: " + targetTemporary,
						crossFileSystem);
			}
			protect(request, targetTemporary);
			replaceTarget(request, targetTemporary, request.source(), DurableFiles::replace);
		} finally {
			ImmutableFiles.deleteIfExists(targetTemporary);
		}
	}

	private static boolean sourceProven(Request request) throws IOException {
		Path source = request.source();
		SourceProof proof = request.proof();
		if (proof.sealed()) throw new IOException("A sealed source proof applies only to a move: " + source);
		if (proof.hashed()) {
			requireHashed(source, request.expectedSize(), request.expectedSha1(), proof.sha1());
			return true;
		}
		if (request.sources() != null
				&& request.sources().matches(source, request.expectedSize(), request.expectedSha1())) {
			return true;
		}
		requireValidSource(request);
		return false;
	}

	private static FileCache.FileFingerprint proveLinkedSource(Request request) throws IOException {
		Path source = request.source();
		SourceProof proof = request.proof();
		if (proof.sealed()) throw new IOException("A sealed source proof applies only to a move: " + source);
		if (request.sources() != null) {
			return request.sources().require(source, request.expectedSize(), request.expectedSha1()).fingerprint();
		}
		if (proof.hashed()) {
			requireHashed(source, request.expectedSize(), request.expectedSha1(), proof.sha1());
		} else {
			requireValidSource(request);
		}
		protect(request, source);
		return null;
	}

	private static void protect(Request request, Path file) throws IOException {
		if (request.immutable()) ImmutableFiles.protect(file);
	}

	private static void requireAbsent(Path target) throws IOException {
		if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw differentFile(target);
	}

	private static IOException differentFile(Path target) {
		return new IOException("Refusing to overwrite a different file at " + target);
	}

	private static boolean targetMatches(Request request) {
		return request.immutable() ? matchesExpected(request)
				: FileIntegrity
						.matches(request.target(), request.expectedSize(), request.expectedSha1(), request.cache());
	}

	private static Publication finished(Request request, Path parent, FileCache.FileFingerprint fingerprint)
			throws IOException {
		protect(request, request.target());
		finish(request, parent);
		return new Publication(true, fingerprint, parent);
	}

	private static void finish(Request request, Path parent) throws IOException {
		if (request.durability() == Durability.INLINE) FileTrees.forceDirectory(parent);
		recordIfInline(request);
	}

	private static Sha512Cache resolveSha512Cache(Request request) {
		if (request.sha512Cache() != null) return request.sha512Cache();
		return request.cache() == null ? null : request.cache().sha512Cache();
	}

	private static void recordIfInline(Request request) throws IOException {
		if (request.durability() != Durability.INLINE) return;
		if (request.cache() != null) {
			request.cache().overwriteCache(request.target(), request.expectedSha1());
		}
		Sha512Cache sha512Cache = resolveSha512Cache(request);
		if (sha512Cache != null && request.immutable() && request.expectedSha512() != null) {
			sha512Cache.recordImmutable(request.target(), request.expectedSha1(), request.expectedSha512());
		}
	}

	/**
	 * Publishes a private temporary without replacing an existing target; false when a matching one is already there. A
	 * link creates the name atomically; where the filesystem refuses links, one publication lock serializes the move so
	 * two writers cannot both win.
	 */
	private static boolean publishCreateOnly(Request request, Path temporary, Path parent) throws IOException {
		Path target = request.target();
		return switch (DurableFiles.tryHardLink(target, temporary)) {
			case LINKED -> {
				// The link owns the inode now; drop this directory entry while the inode is still unprotected.
				Files.deleteIfExists(temporary);
				yield true;
			}
			case EXISTS -> keepMatching(request);
			default -> FileLocks.withLock(publicationLockPath(parent), LinkOption.NOFOLLOW_LINKS, () -> {
				if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return keepMatching(request);
				try {
					DurableFiles.moveCreateOnly(temporary, target);
					return true;
				} catch (FileAlreadyExistsException exists) {
					return keepMatching(request);
				}
			});
		};
	}

	private static boolean keepMatching(Request request) throws IOException {
		if (!matchesExpected(request)) throw differentFile(request.target());
		return false;
	}

	private static boolean matchesExpected(Request request) {
		return request.cache() == null ? request.matches(request.target()) : named(request, request.target());
	}

	private static boolean named(Request request, Path file) {
		return request.cache() != null
				&& FileIntegrity.matchesNamed(file, request.expectedSize(), request.expectedSha1(), request.cache());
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
	private static void replaceTarget(Request request, Path temporary, Path source, Replacement replacement)
			throws IOException {
		Path target = request.target();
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

	private static void requireValidSource(Request request) throws IOException {
		Path source = request.source();
		if (!named(request, source)
				&& !FileIntegrity.matches(source, request.expectedSize(), request.expectedSha1(), request.cache())) {
			throw new IOException("Source file failed size/SHA-1 verification: " + source);
		}
	}

	/**
	 * Copies a verified source into the caller's private temporary. The result is always owner-writable whatever the
	 * source's mode: a copied store object inherits the source's mode, and the caller force-syncs what it receives.
	 */
	private static void copyNamedOrHashed(Request request, Path temporary, boolean sourceProven) throws IOException {
		Path source = request.source();
		if (sourceProven || named(request, source)) {
			Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
			if (Files.size(temporary) != request.expectedSize()) {
				throw new IOException("Copied file failed size verification: " + temporary);
			}
		} else {
			String copied = HashUtils.copyAndSha1(source, temporary);
			if (Files.size(temporary) != request.expectedSize() || !request.expectedSha1().equalsIgnoreCase(copied)) {
				throw new IOException("Copied file failed size/SHA-1 verification: " + temporary);
			}
		}
		ImmutableFiles.allowOwnerWrite(temporary);
	}
}
