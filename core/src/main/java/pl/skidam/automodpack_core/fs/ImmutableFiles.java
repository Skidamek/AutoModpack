package pl.skidam.automodpack_core.fs;

import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.DosFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Applies and verifies the filesystem's native read-only policy for immutable files. A filesystem that cannot enforce the
 * policy at all (Android FUSE ignores it silently) degrades to writable files with one loud log per filesystem instead of
 * failing every publication; hash verification stays the integrity authority either way.
 */
public final class ImmutableFiles {
	private static final Logger LOGGER = LogManager.getLogger(ImmutableFiles.class);

	private static final Set<PosixFilePermission> WRITE_PERMISSIONS = EnumSet
			.of(PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE);
	private static final ConcurrentHashMap<FileStore, Boolean> READ_ONLY_ENFORCEMENT = new ConcurrentHashMap<>();

	private ImmutableFiles() {}

	/** A durability barrier reported failure; reopening and forcing again cannot prove those bytes durable. */
	public static final class ForceFailedException extends IOException {
		private ForceFailedException(Path file, IOException cause) {
			super("Failed to force immutable file: " + file, cause);
		}
	}

	/** Keep pre-call interruptions distinguishable from errors reported by the force invocation itself. */
	static void force(FileChannel channel, Path file) throws IOException {
		if (Thread.currentThread().isInterrupted()) throw new ClosedByInterruptException();
		try {
			channel.force(true);
		} catch (IOException failure) {
			throw new ForceFailedException(file, failure);
		}
	}

	/** Close errors are also final, including when try-with-resources suppresses one behind a protection error. */
	private static final class ForceChannel implements AutoCloseable {
		private final Path file;
		private final FileChannel channel;
		ForceChannel(Path file) throws IOException {
			this.file = file;
			this.channel = openWritable(file);
		}

		void force() throws IOException {
			ImmutableFiles.force(channel, file);
		}

		@Override
		public void close() throws IOException {
			try {
				channel.close();
			} catch (IOException failure) {
				throw new ForceFailedException(file, failure);
			}
		}
	}

	public static void protect(Path file) throws IOException {
		Path normalized = file.toAbsolutePath().normalize();
		// The common case is an object this process already sealed. One POSIX or DOS stat answers
		// regular/symlink/read-only together; the slow path below re-validates and applies the policy only when needed.
		if (isSealedByAttributes(normalized)) return;
		requireRegular(normalized);
		if (!enforcementWorks(normalized)) return; // the probe already logged this filesystem's verdict once
		applyReadOnly(normalized);
	}

	/** One-stat sealed check for a regular file; false whenever a slower path must decide or report the failure. */
	private static boolean isSealedByAttributes(Path normalized) {
		PosixFileAttributeView posix = Files
				.getFileAttributeView(normalized, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
		if (posix != null) {
			try {
				PosixFileAttributes attributes = posix.readAttributes();
				return attributes.isRegularFile() && !attributes.isSymbolicLink()
						&& disjoint(attributes.permissions(), WRITE_PERMISSIONS);
			} catch (UnsupportedOperationException | IllegalArgumentException | IOException e) {
				return false; // let the slow path surface the real error (missing file, sharing violation)
			}
		}
		DosFileAttributeView dos = Files
				.getFileAttributeView(normalized, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
		if (dos != null) {
			try {
				DosFileAttributes attributes = dos.readAttributes();
				return attributes.isRegularFile() && !attributes.isSymbolicLink() && attributes.isReadOnly();
			} catch (UnsupportedOperationException | IllegalArgumentException | IOException e) {
				return false;
			}
		}
		return false;
	}

	/**
	 * Forces private, verified bytes and their read-only policy before publication in one barrier: a single writable
	 * channel stays open while the read-only policy is applied, then forces data and metadata together. No file is
	 * published, nor any hash record seeded, until this method returns.
	 *
	 * <p>
	 * A file sealed by an earlier run is reopened and resealed here: the caller still owns it until publication, so
	 * its old read-only policy never blocks the force.
	 */
	public static void protectAndForce(Path file) throws IOException {
		Path normalized = requireRegular(file);
		protectAndForceNormalized(normalized, enforcementWorks(normalized));
	}

	/** The batch variant of {@link #protectAndForce(Path)} with the store's verdict resolved once by the caller. */
	public static void protectAndForce(Path file, boolean enforcementWorks) throws IOException {
		protectAndForceNormalized(requireRegular(file), enforcementWorks);
	}

	private static void protectAndForceNormalized(Path normalized, boolean enforcementWorks) throws IOException {
		try (ForceChannel channel = new ForceChannel(normalized)) {
			if (enforcementWorks) applyReadOnly(normalized);
			channel.force();
		}
	}

	private static Path requireRegular(Path file) throws IOException {
		Path normalized = file.toAbsolutePath().normalize();
		if (!Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(normalized)) {
			throw new IOException("Immutable path is not a regular file: " + normalized);
		}
		return normalized;
	}

	/**
	 * Opens a private file for the force. A file sealed by an earlier run is still owned by this process: clear the
	 * read-only policy it applied, then reopen it for the normal force-and-seal path.
	 */
	private static FileChannel openWritable(Path normalized) throws IOException {
		try {
			return FileChannel.open(normalized, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
		} catch (AccessDeniedException denied) {
			clearReadOnlyAttribute(normalized);
			try {
				return FileChannel.open(normalized, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
			} catch (AccessDeniedException stillDenied) {
				if (!clearDenyAcls(normalized)) throw stillDenied;
				return FileChannel.open(normalized, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
			}
		}
	}

	/** Whether {@code file} carries the read-only policy, or its filesystem cannot enforce one at all. */
	static boolean isSealed(Path file) throws IOException {
		return isProtected(file) || !enforcementWorks(file);
	}

	/**
	 * Resolves the filesystem's read-only enforcement verdict once for a batch of files on the same store.
	 *
	 * <p>
	 * Probes once per JVM on a throwaway file with the same enforcement path, so a filesystem that only pretends to
	 * be read-only is told apart from a file that failed protection for its own reasons - those still throw.
	 */
	public static boolean enforcementWorks(Path file) {
		FileStore store;
		Path probe;
		try {
			store = Files.getFileStore(file);
			Boolean known = READ_ONLY_ENFORCEMENT.get(store);
			if (known != null) return known;
			probe = Files.createTempFile(file.getParent(), ".read-only-probe-", DurableFiles.TEMPORARY_SUFFIX);
		} catch (IOException | RuntimeException e) {
			// Nothing to probe with, so the per-file enforcement below stays the judge.
			return true;
		}
		try {
			applyReadOnly(probe);
			READ_ONLY_ENFORCEMENT.put(store, true);
			return true;
		} catch (UnenforceableReadOnlyException e) {
			LOGGER.warn(
					"The filesystem holding {} does not enforce read-only files; immutable files on it stay writable",
					file, e);
			READ_ONLY_ENFORCEMENT.put(store, false);
			return false;
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Read-only probe of {} failed; per-file enforcement stays the judge", file, e);
			return true;
		} finally {
			removeProbe(probe);
		}
	}

	private static void removeProbe(Path probe) {
		if (probe == null) return;
		try {
			deleteIfExists(probe);
		} catch (IOException cleanupFailure) {
			// The probe is disposable and carries the swept temporary suffix; a failed cleanup must not turn a
			// capability answer into a storage failure.
		}
	}

	/**
	 * Applies the read-only attribute without opening a write handle or forcing content. Callers that also need a
	 * durability barrier use {@link #protectAndForce(Path)}, which holds one writable channel across this call.
	 */
	private static void applyReadOnly(Path normalized) throws IOException {
		PosixFileAttributeView posix = Files
				.getFileAttributeView(normalized, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
		if (posix != null) {
			Set<PosixFilePermission> current = posix.readAttributes().permissions();
			if (disjoint(current, WRITE_PERMISSIONS)) return;
			Set<PosixFilePermission> permissions = EnumSet.noneOf(PosixFilePermission.class);
			permissions.addAll(current);
			permissions.removeAll(WRITE_PERMISSIONS);
			posix.setPermissions(permissions);
			if (!disjoint(posix.readAttributes().permissions(), WRITE_PERMISSIONS)) {
				throw new UnenforceableReadOnlyException(
						"Filesystem did not make immutable file read-only: " + normalized);
			}
			return;
		}
		DosFileAttributeView dos = Files
				.getFileAttributeView(normalized, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
		if (dos != null) {
			if (dos.readAttributes().isReadOnly()) return;
			dos.setReadOnly(true);
			if (!dos.readAttributes().isReadOnly()) {
				throw new UnenforceableReadOnlyException(
						"Filesystem did not make immutable file read-only: " + normalized);
			}
			return;
		}
		try {
			if (!normalized.toFile().setReadOnly()) {
				throw new UnenforceableReadOnlyException(
						"Filesystem has no enforceable read-only policy for immutable file: " + normalized);
			}
			if (!blocksWrites(normalized)) {
				throw new UnenforceableReadOnlyException(
						"Filesystem did not enforce its read-only policy for immutable file: " + normalized);
			}
		} catch (UnsupportedOperationException | IllegalArgumentException e) {
			throw new UnenforceableReadOnlyException(
					"Filesystem has no enforceable read-only policy for immutable file: " + normalized, e);
		}
	}

	/** Clears the read-only policy so a sovereign owner can edit or delete the file. */
	public static void unprotect(Path file) throws IOException {
		Path normalized = file.toAbsolutePath().normalize();
		if (!clearReadOnlyAttribute(normalized)) return;
		// Clear legacy DENY ACL entries left behind by rc.1-rc.7 only if writes are still blocked.
		if (blocksWrites(normalized)) clearDenyAcls(normalized);
	}

	/**
	 * Clears the POSIX write-bit denial or Windows DOS read-only attribute without opening a write handle. Returns
	 * whether the caller may still need to inspect Windows DENY ACLs (false for non-regular files and POSIX views).
	 */
	private static boolean clearReadOnlyAttribute(Path normalized) throws IOException {
		if (!Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(normalized)) {
			return false;
		}
		PosixFileAttributeView posix = Files
				.getFileAttributeView(normalized, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
		if (posix != null) {
			if (!disjoint(posix.readAttributes().permissions(), WRITE_PERMISSIONS)) return false;
			grantOwnerWrite(posix);
			return false;
		}
		DosFileAttributeView dos = Files
				.getFileAttributeView(normalized, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
		if (dos != null && dos.readAttributes().isReadOnly()) dos.setReadOnly(false);
		return true;
	}

	/** Strips legacy rc.1-rc.7 DENY ACL entries when present; returns whether any entry was removed. */
	private static boolean clearDenyAcls(Path normalized) throws IOException {
		AclFileAttributeView acl = Files
				.getFileAttributeView(normalized, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
		if (acl == null) return false;
		List<AclEntry> entries = new ArrayList<>(acl.getAcl());
		if (!entries.removeIf(entry -> entry.type() == AclEntryType.DENY)) return false;
		acl.setAcl(entries);
		return true;
	}

	public static boolean isProtected(Path file) throws IOException {
		Path normalized = file.toAbsolutePath().normalize();
		PosixFileAttributeView posix = Files
				.getFileAttributeView(normalized, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
		if (posix != null) return disjoint(posix.readAttributes().permissions(), WRITE_PERMISSIONS);
		DosFileAttributeView dos = Files
				.getFileAttributeView(normalized, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
		if (dos != null) return dos.readAttributes().isReadOnly();
		return blocksWrites(normalized);
	}

	/**
	 * Deletes an immutable name, dropping the read-only attribute only when the filesystem refuses the delete, and
	 * touching legacy DENY ACLs only if clearing the attribute still leaves the delete denied. Avoids opening a write
	 * handle on every deleted file (which triggers Windows AV real-time scans).
	 */
	public static boolean deleteIfExists(Path file) throws IOException {
		try {
			return Files.deleteIfExists(file);
		} catch (AccessDeniedException denied) {
			if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return false;
			Path normalized = file.toAbsolutePath().normalize();
			boolean mayHaveLegacyAcl = clearReadOnlyAttribute(normalized);
			try {
				return Files.deleteIfExists(file);
			} catch (AccessDeniedException stillDenied) {
				if (!mayHaveLegacyAcl || !clearDenyAcls(normalized)) throw stillDenied;
				return Files.deleteIfExists(file);
			}
		}
	}

	/** Makes a newly copied private temporary writable before it is forced and published. */
	static void allowOwnerWrite(Path file) throws IOException {
		Path normalized = file.toAbsolutePath().normalize();
		PosixFileAttributeView posix = Files
				.getFileAttributeView(normalized, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
		if (posix != null) {
			grantOwnerWrite(posix);
			return;
		}
		DosFileAttributeView dos = Files
				.getFileAttributeView(normalized, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
		if (dos != null) {
			if (dos.readAttributes().isReadOnly()) dos.setReadOnly(false);
			return;
		}
		if (!normalized.toFile().setWritable(true, true)) {
			throw new IOException("Cannot make publication temporary writable: " + normalized);
		}
	}

	private static void grantOwnerWrite(PosixFileAttributeView posix) throws IOException {
		Set<PosixFilePermission> permissions = EnumSet.noneOf(PosixFilePermission.class);
		permissions.addAll(posix.readAttributes().permissions());
		permissions.add(PosixFilePermission.OWNER_WRITE);
		posix.setPermissions(permissions);
	}

	private static boolean disjoint(Set<PosixFilePermission> left, Set<PosixFilePermission> right) {
		for (PosixFilePermission permission : right) {
			if (left.contains(permission)) return false;
		}
		return true;
	}

	private static boolean blocksWrites(Path file) throws IOException {
		try (FileChannel ignored = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
			return false;
		} catch (AccessDeniedException e) {
			return true;
		}
	}

	/** The filesystem accepted the call and then failed to actually make the file read-only. */
	static final class UnenforceableReadOnlyException extends IOException {
		UnenforceableReadOnlyException(String message) {
			super(message);
		}

		UnenforceableReadOnlyException(String message, Throwable cause) {
			super(message, cause);
		}
	}
}
