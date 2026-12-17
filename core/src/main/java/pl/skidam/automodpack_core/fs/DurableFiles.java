package pl.skidam.automodpack_core.fs;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Filesystem publication primitives with defined power-loss contracts: durable writes force, volatile writes only promise atomic-while-running. */
public final class DurableFiles {
	private static final Logger LOGGER = LogManager.getLogger(DurableFiles.class);

	/** Suffix of every not-yet-published temporary this codebase writes; leftover sweepers match it instead of a crash ever failing on one. */
	public static final String TEMPORARY_SUFFIX = ".tmp";
	/** Infix of {@link #setAside} evidence names; the sweepers that must recognize set-aside state match this spelling. */
	public static final String CORRUPT_ASIDE_MARKER = ".corrupt-";
	private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");
	private static final Set<Path> UNIQUE_DOCUMENTS = ConcurrentHashMap.newKeySet();

	private static final AtomicBoolean NON_ATOMIC_RENAME_WARNED = new AtomicBoolean();

	/** Test seam: replaces the platform move to reproduce Windows' refusal to rename over a read-only target. */
	@FunctionalInterface
	interface MoveOperation {
		void move(Path source, Path target, CopyOption... options) throws IOException;
	}

	static volatile MoveOperation moveOperation;

	private DurableFiles() {}

	/** Marks {@code file} as backing a Durable.Unique document so {@link #setAside} refuses it and it can only fail in place. */
	public static void registerUnique(Path file) {
		UNIQUE_DOCUMENTS.add(Objects.requireNonNull(file, "file").toAbsolutePath().normalize());
	}

	/** Outcome of one hard-link attempt; callers handle {@link #EXISTS} and {@link #UNSUPPORTED} explicitly. */
	public enum LinkOutcome {
		LINKED, EXISTS, UNSUPPORTED
	}

	/** One hard-link attempt; an existing name or any filesystem refusal is returned so the caller owns its fallback. */
	public static LinkOutcome tryHardLink(Path link, Path target) throws IOException {
		try {
			Files.createLink(link, target);
			return LinkOutcome.LINKED;
		} catch (FileAlreadyExistsException exists) {
			return LinkOutcome.EXISTS;
		} catch (UnsupportedOperationException | FileSystemException unsupported) {
			return LinkOutcome.UNSUPPORTED;
		}
	}

	/**
	 * Replaces one file with a same-filesystem temporary. Atomic rename is the primary path; on a filesystem without
	 * it, the plain fallback publishes the caller-synced temporary with a normal move plus a parent directory force.
	 * A power cut in that degraded mode can lose the new file, but the old one stays whole.
	 */
	public static void replace(Path temporary, Path target) throws IOException {
		try {
			replaceAtomically(temporary, target);
		} catch (AtomicMoveNotSupportedException | UnsupportedOperationException e) {
			replaceWithoutAtomicRename(temporary, target, e);
		}
	}

	/**
	 * Moves {@code temporary} to {@code target} without replacing an existing entry. Atomic rename is the primary path;
	 * on a filesystem without it, falls back to a plain move and propagates {@link FileAlreadyExistsException}.
	 */
	public static void moveCreateOnly(Path temporary, Path target) throws IOException {
		try {
			move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException | UnsupportedOperationException atomicMoveFailure) {
			try {
				move(temporary, target);
			} catch (IOException e) {
				e.addSuppressed(atomicMoveFailure);
				throw e;
			}
		}
	}

	/** Atomic rename only; for callers such as cross-filesystem promotion that own a stronger verified fallback. */
	static void replaceAtomically(Path temporary, Path target) throws IOException {
		move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
	}

	private static void move(Path source, Path target, CopyOption... options) throws IOException {
		MoveOperation operation = moveOperation;
		if (operation != null) operation.move(source, target, options);
		else Files.move(source, target, options);
	}

	/** The caller must have forced the temporary to stable storage; this publishes it and forces the directory entry. */
	static void replaceWithoutAtomicRename(Path temporary, Path target, Exception cause) throws IOException {
		if (NON_ATOMIC_RENAME_WARNED.compareAndSet(false, true)) {
			LOGGER.warn(
					"The filesystem hosting {} lacks atomic rename; falling back to plain moves for durable replacement, where a power cut can lose the newest file but never corrupts the previous one",
					target.toAbsolutePath().normalize(), cause);
		}
		move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
		Path parent = target.toAbsolutePath().normalize().getParent();
		if (parent != null) FileTrees.forceDirectory(parent);
	}

	/**
	 * Removes rebuildable cache content that cannot be understood. Callers treat the path as absent; a failed delete
	 * is IO trouble and propagates so the poison is not read as empty while still live.
	 */
	public static void discard(Path path) throws IOException {
		if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
		if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path)) {
			FileTrees.delete(path);
			return;
		}
		ImmutableFiles.deleteIfExists(path);
	}

	/**
	 * Moves a persisted state file that cannot be understood aside as evidence, renamed in place next to where it
	 * lived, so callers can treat it as absent instead of crashing. A path registered by a Durable.Unique document is
	 * refused with an {@link IllegalStateException}: unique state must fail in place and never be moved aside. A failed
	 * move is IO trouble and propagates: the poison is still at the live path, so continuing as empty would re-log
	 * every boot. The evidence stays until a human removes it.
	 */
	public static void setAside(Path file, String description, Exception cause) throws IOException {
		if (UNIQUE_DOCUMENTS.contains(file.toAbsolutePath().normalize())) {
			throw new IllegalStateException(
					"Refusing to set aside " + description + " at " + file
							+ ": it is a Durable.Unique document and must fail in place");
		}
		if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return;
		Path aside = file.resolveSibling(file.getFileName() + CORRUPT_ASIDE_MARKER + UUID.randomUUID());
		try {
			Files.move(file, aside);
			LOGGER.error("{} is unusable and was set aside as {}: {}", description, aside.getFileName(), cause, cause);
		} catch (IOException moveFailure) {
			moveFailure.addSuppressed(cause);
			throw new IOException(description + " is unusable and could not be set aside: " + file, moveFailure);
		}
	}

	/**
	 * Writes bytes to a fresh same-filesystem temporary, forces it to stable storage, then publishes it with {@link #replace}
	 * and forces the parent directory entry. The temporary is always removed, even on failure.
	 */
	public static void writeAtomic(Path target, byte[] bytes) throws IOException {
		writeAtomic(target, bytes, false);
	}

	/** Copies one file to a durable target: content forced before publication, then the parent directory entry. */
	public static void copy(Path source, Path target) throws IOException {
		Path parent = target.toAbsolutePath().normalize().getParent();
		if (parent == null) throw new IOException("Path has no parent: " + target);
		Files.createDirectories(parent);
		Path temporary = parent.resolve("." + target.getFileName() + "." + UUID.randomUUID() + TEMPORARY_SUFFIX);
		try {
			Files.copy(source, temporary);
			FileTrees.forceFile(temporary);
			replace(temporary, target);
			FileTrees.forceDirectory(parent);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	/**
	 * Same contract as {@link #writeAtomic}, but the temporary is owner-only before any bytes land, so the secret never
	 * exists under a group- or world-readable name: POSIX creates it {@code rw-------}, and Windows replaces its DACL
	 * with one owner-allow entry. A rename keeps both, so the published file stays owner-only.
	 */
	public static void writeAtomicPrivate(Path target, byte[] bytes) throws IOException {
		writeAtomic(target, bytes, true);
	}

	private static void writeAtomic(Path target, byte[] bytes, boolean ownerOnly) throws IOException {
		Path parent = target.toAbsolutePath().normalize().getParent();
		if (parent == null) throw new IOException("Path has no parent: " + target);
		Files.createDirectories(parent);

		Path temporary = parent.resolve("." + target.getFileName() + "." + UUID.randomUUID() + TEMPORARY_SUFFIX);
		boolean posix = Files.getFileAttributeView(parent, PosixFileAttributeView.class) != null;
		FileAttribute<?>[] attributes = ownerOnly && posix
				? new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(OWNER_ONLY)}
				: new FileAttribute<?>[0];
		try {
			try (FileChannel channel = FileChannel
					.open(temporary, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), attributes)) {
				if (ownerOnly && !posix) restrictAclToOwner(temporary);
				ByteBuffer buffer = ByteBuffer.wrap(bytes);
				while (buffer.hasRemaining()) channel.write(buffer);
				channel.force(true);
			}
			replace(temporary, target);
			FileTrees.forceDirectory(parent);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	/** Windows: a single owner-allow DACL. Where the filesystem has no ACL view or the ACL APIs fail, the file keeps what the filesystem gave it. */
	private static void restrictAclToOwner(Path file) {
		AclFileAttributeView acl = Files
				.getFileAttributeView(file, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
		if (acl == null) return;
		try {
			AclEntry ownerAllow = AclEntry.newBuilder()
					.setType(AclEntryType.ALLOW)
					.setPrincipal(Files.getOwner(file, LinkOption.NOFOLLOW_LINKS))
					.setPermissions(EnumSet.allOf(AclEntryPermission.class))
					.build();
			acl.setAcl(List.of(ownerAllow));
		} catch (UnsupportedOperationException | SecurityException | IOException e) {
			LOGGER.warn("Could not restrict {} to the owner: {}", file, e.toString());
		}
	}

	/**
	 * Writes bytes to a fresh same-filesystem temporary and publishes it with {@link #replace}, skipping every
	 * force. The publication is atomic while the system runs, so a reader never sees torn content, but a power
	 * cut may lose the newest file or keep the old one; for rebuildable data such as cache records that only
	 * costs a recompute.
	 */
	public static void writeVolatile(Path target, byte[] bytes) throws IOException {
		Path parent = target.toAbsolutePath().normalize().getParent();
		if (parent == null) throw new IOException("Path has no parent: " + target);
		Files.createDirectories(parent);

		Path temporary = parent.resolve("." + target.getFileName() + "." + UUID.randomUUID() + TEMPORARY_SUFFIX);
		try {
			Files.write(temporary, bytes);
			replace(temporary, target);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}
}
