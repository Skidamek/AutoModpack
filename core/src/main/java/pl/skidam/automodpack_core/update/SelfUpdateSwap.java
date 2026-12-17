package pl.skidam.automodpack_core.update;

import static pl.skidam.automodpack_core.storage.StoragePaths.SELF_UPDATE_FILE;
import static pl.skidam.automodpack_core.storage.StoragePaths.SELF_UPDATE_LOCK_FILE;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileLocks;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.storage.StorageJsons;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The durable swap of AutoModpack's own jar in the instance's {@code mods/} directory. Instance-level state: both a
 * client and a dedicated server run their real jars from {@code mods/}, can crash mid-swap, and can hold the old jar
 * locked on Windows until exit; the record is recovered before any role machinery wakes up and applied idempotently.
 */
public final class SelfUpdateSwap {
	private static final Logger LOGGER = LogManager.getLogger(SelfUpdateSwap.class);
	private SelfUpdateSwap() {}

	/** APPLIED: the swap is done. DEFERRED: the record is durable and only a held file blocked finishing it. */
	public enum CommitResult {
		APPLIED, DEFERRED
	}

	@FunctionalInterface
	interface Retire {
		void retire(Path gameDirectory, StorageJsons.SelfUpdateFields swap) throws IOException;
	}

	public enum Recovery {
		COMPLETE, BUSY, RETIRE_LOCKED
	}

	/**
	 * Refuses before any download starts when a pending swap for a different plan already exists; commit repeats the
	 * check under its lock so two swaps can never stack.
	 */
	public static void requireNoConflictingPending(
			Path gameDirectory,
			String currentPath,
			String targetPath,
			String targetSha1,
			long targetSize,
			String currentSha1) throws IOException {
		StorageJsons.SelfUpdateFields swap = validated(currentPath, targetPath, targetSha1, targetSize, currentSha1);
		Path lockFile = gameDirectory.resolve(SELF_UPDATE_LOCK_FILE).normalize();
		FileLocks.withLock(lockFile, LinkOption.NOFOLLOW_LINKS, () -> {
			StorageJsons.SelfUpdateFields pending = record(gameDirectory).readUnlocked().orElse(null);
			requireCompatible(pending, swap);
			return null;
		});
	}

	private static void requireCompatible(StorageJsons.SelfUpdateFields pending, StorageJsons.SelfUpdateFields next)
			throws IOException {
		if (pending != null && !samePlan(pending, next)) {
			throw new IOException(
					"Another AutoModpack self-update is already pending for " + pending.targetPath
							+ "; restart to finish it before installing " + next.targetPath);
		}
	}

	/**
	 * Applies the swap strictly, or leaves a durable record when a held file blocks it. A target that changed after
	 * planning is a failed update, not a deferred one, and a different pending swap refuses a second one so two swaps
	 * never stack.
	 */
	public static CommitResult commit(
			Path gameDirectory,
			DataRootResolver.Location dataLocation,
			String currentPath,
			String targetPath,
			String targetSha1,
			long targetSize,
			String currentSha1) throws IOException {
		return commit(
				gameDirectory, dataLocation, currentPath, targetPath, targetSha1, targetSize, currentSha1,
				SelfUpdateSwap::retireSupersededJar);
	}

	static CommitResult commit(
			Path gameDirectory,
			DataRootResolver.Location dataLocation,
			String currentPath,
			String targetPath,
			String targetSha1,
			long targetSize,
			String currentSha1,
			Retire retire) throws IOException {
		StorageJsons.SelfUpdateFields swap = validated(currentPath, targetPath, targetSha1, targetSize, currentSha1);
		Path recordFile = gameDirectory.resolve(SELF_UPDATE_FILE).normalize();
		Path lockFile = gameDirectory.resolve(SELF_UPDATE_LOCK_FILE).normalize();
		return FileLocks.withLock(lockFile, LinkOption.NOFOLLOW_LINKS, () -> {
			Durable.Rebuildable<StorageJsons.SelfUpdateFields> record = record(gameDirectory);
			StorageJsons.SelfUpdateFields pending = record.readUnlocked().orElse(null);
			requireCompatible(pending, swap);
			// Strict on purpose: a swap failing moments after it was planned means the plan is wrong now, so it fails
			// before a record exists instead of quietly staying on the old jar.
			installTargetPreflight(gameDirectory, dataLocation, swap);
			record.writeUnlocked(swap);
			try {
				installTarget(gameDirectory, dataLocation, swap);
				retire.retire(gameDirectory, swap);
				Files.deleteIfExists(recordFile);
				return CommitResult.APPLIED;
			} catch (IOException e) {
				if (StorageConditions.isLockFailure(e)) return CommitResult.DEFERRED;
				throw e;
			}
		});
	}

	private static boolean samePlan(StorageJsons.SelfUpdateFields pending, StorageJsons.SelfUpdateFields next) {
		return pending.currentPath.equals(next.currentPath) && pending.targetPath.equals(next.targetPath)
				&& pending.targetSha1.equals(next.targetSha1) && pending.targetSize == next.targetSize
				&& pending.currentSha1.equals(next.currentSha1);
	}

	/**
	 * Applies and clears a pending swap; a no-op when none is pending. An unreadable record or missing target bytes is
	 * set aside and skipped, so a stale record never loops the boot, and a retire lock keeps the record for the next boot.
	 */
	public static Recovery recover(Path gameDirectory, DataRootResolver.Location dataLocation) throws IOException {
		return recover(gameDirectory, dataLocation, SelfUpdateSwap::retireSupersededJar);
	}

	static Recovery recover(Path gameDirectory, DataRootResolver.Location dataLocation, Retire retire)
			throws IOException {
		Path recordFile = gameDirectory.resolve(SELF_UPDATE_FILE).normalize();
		if (!Files.exists(recordFile, LinkOption.NOFOLLOW_LINKS)) return Recovery.COMPLETE;
		Path lockFile = gameDirectory.resolve(SELF_UPDATE_LOCK_FILE).normalize();
		Files.createDirectories(lockFile.getParent());
		try (FileChannel channel = FileChannel
				.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
			FileLock lock;
			try {
				lock = channel.tryLock();
			} catch (OverlappingFileLockException e) {
				return Recovery.BUSY;
			}
			if (lock == null) return Recovery.BUSY;
			try (lock) {
				StorageJsons.SelfUpdateFields swap = record(gameDirectory).readUnlocked().orElse(null);
				if (swap == null) return Recovery.COMPLETE;
				try {
					installTarget(gameDirectory, dataLocation, swap);
				} catch (IOException | RuntimeException e) {
					DurableFiles.setAside(recordFile, "Pending self-update record", e);
					LOGGER.error(
							"The pending self-update of {} could not be applied, so AutoModpack stays on its current jar; re-run the update to retry",
							swap.targetPath, e);
					return Recovery.COMPLETE;
				}
				try {
					retire.retire(gameDirectory, swap);
				} catch (IOException e) {
					if (StorageConditions.isLockFailure(e)) return Recovery.RETIRE_LOCKED;
					throw e;
				}
				Files.deleteIfExists(recordFile);
				return Recovery.COMPLETE;
			}
		}
	}

	/** The pending swap record: regenerable only by re-planning, so unusable bytes are set aside and the boot carries on. */
	private static Durable.Rebuildable<StorageJsons.SelfUpdateFields> record(Path gameDirectory) {
		return Durable.rebuildable(
				gameDirectory.resolve(SELF_UPDATE_FILE).normalize(), StorageJsons.SelfUpdateFields.class,
				"Pending self-update record", fields -> {
					try {
						return validated(
								fields.currentPath, fields.targetPath, fields.targetSha1, fields.targetSize,
								fields.currentSha1);
					} catch (IOException e) {
						throw new IllegalArgumentException("Pending self-update record is invalid", e);
					}
				}, Durable.Options.defaults().withLockPath(gameDirectory.resolve(SELF_UPDATE_LOCK_FILE).normalize()));
	}

	/** Refuses a target changed after planning and a missing source object before the swap record exists. */
	private static void installTargetPreflight(
			Path gameDirectory,
			DataRootResolver.Location dataLocation,
			StorageJsons.SelfUpdateFields swap) throws IOException {
		Path target = LogicalPath.resolve(gameDirectory, swap.targetPath);
		if (FileIntegrity.matches(target, swap.targetSize, swap.targetSha1)) return;
		if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Self-update target changed after planning: " + target);
		}
		Path source = dataLocation.layout().objectFile(swap.targetSha1);
		if (!FileIntegrity.matches(source, swap.targetSize, swap.targetSha1)) {
			throw new IOException("Self-update CAS object is missing or corrupt: " + source);
		}
	}

	private static void installTarget(
			Path gameDirectory,
			DataRootResolver.Location dataLocation,
			StorageJsons.SelfUpdateFields swap) throws IOException {
		Path target = LogicalPath.resolve(gameDirectory, swap.targetPath);
		if (FileIntegrity.matches(target, swap.targetSize, swap.targetSha1)) return;
		installTargetPreflight(gameDirectory, dataLocation, swap);
		Path source = dataLocation.layout().objectFile(swap.targetSha1);
		Files.createDirectories(target.getParent());
		VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request.of(
						source, target, swap.targetSize, swap.targetSha1, VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE));
	}

	private static void retireSupersededJar(Path gameDirectory, StorageJsons.SelfUpdateFields swap) throws IOException {
		if (swap.currentPath.equals(swap.targetPath)) return;
		Path current = LogicalPath.resolve(gameDirectory, swap.currentPath);
		if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) return;
		String liveHash = FileIntegrity.identityHash(current, null);
		if (liveHash == null || !liveHash.equalsIgnoreCase(swap.currentSha1)) {
			throw new IOException("Superseded AutoModpack jar changed after planning: " + current);
		}
		Files.delete(current);
		FileTrees.pruneEmptyAncestors(current, gameDirectory);
	}

	private static StorageJsons.SelfUpdateFields validated(
			String currentPath,
			String targetPath,
			String targetSha1,
			long targetSize,
			String currentSha1) throws IOException {
		StorageJsons.SelfUpdateFields record = new StorageJsons.SelfUpdateFields();
		record.currentPath = requireModsJar(currentPath, "current");
		record.targetPath = requireModsJar(targetPath, "target");
		if (!HashUtils.isSha1(targetSha1)) throw new IOException("Invalid self-update target SHA-1");
		record.targetSha1 = HashUtils.normalizeSha1(targetSha1);
		if (targetSize <= 0) throw new IOException("Invalid self-update target size");
		record.targetSize = targetSize;
		if (!HashUtils.isSha1(currentSha1)) throw new IOException("Invalid self-update current SHA-1");
		record.currentSha1 = HashUtils.normalizeSha1(currentSha1);
		return record;
	}

	private static String requireModsJar(String path, String role) throws IOException {
		String normalized;
		try {
			normalized = LogicalPath.requireCanonical(path);
		} catch (RuntimeException e) {
			throw new IOException("Invalid self-update " + role + " path: " + path, e);
		}
		Path relative = Path.of(normalized);
		if (relative.getNameCount() != 2
				|| !relative.getName(0).toString().equalsIgnoreCase(ModpackPathPolicy.MODS_ROOT)
				|| !JarUtils.hasJarExtension(relative)) {
			throw new IOException("Self-update " + role + " must be a direct jar child of the mods directory: " + path);
		}
		return normalized;
	}
}
