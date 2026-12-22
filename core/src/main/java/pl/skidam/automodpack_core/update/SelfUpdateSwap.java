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
import java.util.Set;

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
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.storage.StorageJsons;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The durable swap of AutoModpack's own jar in the instance's {@code mods/} directory. Instance-level state: both a
 * client and a dedicated server run their real jars from {@code mods/}, can crash mid-swap, and can hold the old jar
 * locked on Windows until exit; the record is recovered before any role machinery wakes up and applied idempotently.
 *
 * <p>
 * {@code mods/} holds exactly one AutoModpack jar at every moment. ModLauncher puts every early-service jar into one
 * module layer, so two versions side by side end the launch with a {@code ResolutionException} before any mod code
 * runs (seen on Forge 1.18.2, Forge 1.20.1 and NeoForge 1.21.1). The new bytes therefore replace the superseded jar in place, and
 * only then does the file take its new name.
 * </p>
 */
public final class SelfUpdateSwap {
	private static final Logger LOGGER = LogManager.getLogger(SelfUpdateSwap.class);

	/** The shared-CAS ownership component that keeps a pending swap's new bytes, which only the store holds until then. */
	private static final String OWNER = "selfupdate";

	private SelfUpdateSwap() {}

	/** APPLIED: the swap is done. DEFERRED: the record is durable and only a held jar blocked finishing it. */
	public enum CommitResult {
		APPLIED, DEFERRED
	}

	/** HELD: the jar to swap is in use, by this process or another, and the record waits for the helper. */
	public enum Recovery {
		COMPLETE, BUSY, HELD
	}

	/** Every change the swap makes in {@code mods/}, so a test can hold a jar or stop the process at each one. */
	interface JarFiles {
		JarFiles DISK = new JarFiles() {
			@Override
			public void overwrite(Path source, Path jar, long size, String sha1) throws IOException {
				VerifiedFileTransfer.publish(
						VerifiedFileTransfer.Request.of(
								source, jar, size, sha1, VerifiedFileTransfer.How.COPY,
								VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE));
			}

			@Override
			public void rename(Path jar, Path target) throws IOException {
				DurableFiles.moveCreateOnly(jar, target);
				FileTrees.forceDirectory(target.getParent());
			}

			@Override
			public void delete(Path jar) throws IOException {
				Files.delete(jar);
			}
		};

		void overwrite(Path source, Path jar, long size, String sha1) throws IOException;

		void rename(Path jar, Path target) throws IOException;

		void delete(Path jar) throws IOException;
	}

	/**
	 * Applies the swap strictly, or leaves a durable record when a held jar blocks it. A jar that changed after
	 * planning is a failed update, not a deferred one. A different pending swap gives way, because until it is applied {@code mods/}
	 * still holds the one jar the new plan starts from; only one that owes a delete refuses, or that jar would stay.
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
				JarFiles.DISK);
	}

	static CommitResult commit(
			Path gameDirectory,
			DataRootResolver.Location dataLocation,
			String currentPath,
			String targetPath,
			String targetSha1,
			long targetSize,
			String currentSha1,
			JarFiles files) throws IOException {
		StorageJsons.SelfUpdateFields swap = validated(currentPath, targetPath, targetSha1, targetSize, currentSha1);
		Path recordFile = gameDirectory.resolve(SELF_UPDATE_FILE).normalize();
		Path lockFile = gameDirectory.resolve(SELF_UPDATE_LOCK_FILE).normalize();
		return FileLocks.withLock(lockFile, LinkOption.NOFOLLOW_LINKS, () -> {
			Durable.Rebuildable<StorageJsons.SelfUpdateFields> record = record(gameDirectory);
			StorageJsons.SelfUpdateFields pending = record.readUnlocked().orElse(null);
			if (pending != null && !samePlan(pending, swap)
					&& Jars.of(gameDirectory, dataLocation, pending).owesDelete()) {
				throw new IOException(
						"Another AutoModpack self-update is already pending for " + pending.targetPath
								+ "; restart to finish it before installing " + swap.targetPath);
			}
			// Strict on purpose: a swap failing moments after it was planned means the plan is wrong now, so it fails
			// before a record exists instead of quietly staying on the old jar.
			Jars jars = Jars.of(gameDirectory, dataLocation, swap);
			jars.requirePlanHolds();
			SharedObjectOwnership.publish(dataLocation, OWNER, Set.of(swap.targetSha1));
			record.writeUnlocked(swap);
			try {
				jars.apply(files);
				release(dataLocation);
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
	 * Applies and clears a pending swap; a no-op when none is pending. An unreadable record, or a plan the disk no longer
	 * matches, is set aside and skipped, so a stale record never loops the boot, and a held jar keeps the record.
	 *
	 * @param runningJar the jar this process booted from, or null in the detached helper. The rest of the boot still
	 *            reads that file by name, so a swap that would move it waits for the helper instead.
	 */
	public static Recovery recover(Path gameDirectory, DataRootResolver.Location dataLocation, Path runningJar)
			throws IOException {
		return recover(gameDirectory, dataLocation, runningJar, JarFiles.DISK);
	}

	static Recovery recover(Path gameDirectory, DataRootResolver.Location dataLocation, Path runningJar, JarFiles files)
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
				if (swap == null) {
					release(dataLocation);
					return Recovery.COMPLETE;
				}
				Jars jars;
				try {
					jars = Jars.of(gameDirectory, dataLocation, swap);
					jars.requirePlanHolds();
				} catch (IOException | RuntimeException e) {
					release(dataLocation);
					DurableFiles.setAside(recordFile, "Pending self-update record", e);
					LOGGER.error(
							"The pending self-update of {} could not be applied, so AutoModpack stays on its current jar; re-run the update to retry",
							swap.targetPath, e);
					return Recovery.COMPLETE;
				}
				if (jars.isOwed()) {
					if (runningJar != null && jars.current.equals(runningJar.toAbsolutePath().normalize())) {
						return Recovery.HELD;
					}
					try {
						jars.apply(files);
					} catch (IOException e) {
						if (StorageConditions.isLockFailure(e)) return Recovery.HELD;
						throw e;
					}
				}
				release(dataLocation);
				Files.deleteIfExists(recordFile);
				return Recovery.COMPLETE;
			}
		}
	}

	/** Before the record goes, so a stop in between releases again on the next boot. */
	private static void release(DataRootResolver.Location dataLocation) {
		try {
			SharedObjectOwnership.publish(dataLocation, OWNER, Set.of());
		} catch (IOException e) {
			LOGGER.warn("Could not release the self-update jar from the shared store; the next self-update will", e);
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

	/**
	 * One swap against what is on disk now, so a run stopped at any point is picked up from there: the superseded jar,
	 * then the new bytes under its name, then the new name. Releases up to rc.10 added the new jar first; a record they
	 * left behind may still find both, and only the superseded one is owed its delete then.
	 */
	private record Jars(Path current, Path target, Path source, StorageJsons.SelfUpdateFields swap) {
		static Jars of(Path gameDirectory, DataRootResolver.Location dataLocation, StorageJsons.SelfUpdateFields swap) {
			Path root = gameDirectory.toAbsolutePath().normalize();
			return new Jars(
					LogicalPath.resolve(root, swap.currentPath), LogicalPath.resolve(root, swap.targetPath),
					dataLocation.layout().objectFile(swap.targetSha1), swap);
		}

		/** Refuses a jar that changed after planning and missing new bytes while nothing has been touched. */
		void requirePlanHolds() throws IOException {
			if (isNew(target)) return;
			if (renames() && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException("Self-update target changed after planning: " + target);
			}
			if (isNew(current)) return;
			if (!isSuperseded(current)) {
				throw new IOException("Superseded AutoModpack jar changed after planning: " + current);
			}
			if (!isNew(source)) throw new IOException("Self-update CAS object is missing or corrupt: " + source);
		}

		boolean isOwed() {
			return !isNew(target) || owesDelete();
		}

		boolean owesDelete() {
			return renames() && isNew(target) && (isSuperseded(current) || isNew(current));
		}

		void apply(JarFiles files) throws IOException {
			if (isNew(target)) {
				if (owesDelete()) files.delete(current);
				return;
			}
			if (!isNew(current)) files.overwrite(source, current, swap.targetSize, swap.targetSha1);
			if (renames()) files.rename(current, target);
		}

		private boolean renames() {
			return !current.equals(target);
		}

		private boolean isNew(Path jar) {
			return FileIntegrity.matches(jar, swap.targetSize, swap.targetSha1);
		}

		private boolean isSuperseded(Path jar) {
			return swap.currentSha1.equalsIgnoreCase(FileIntegrity.identityHash(jar, null));
		}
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
