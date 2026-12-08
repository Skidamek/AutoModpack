package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.NotLinkException;
import java.nio.file.Path;
import java.nio.file.ReadOnlyFileSystemException;
import java.util.Locale;

import pl.skidam.automodpack_core.utils.PlatformUtils;

/** Storage conditions no waiting fixes; the failed path's store is asked before any localized message. */
final class StorageConditions {
	private StorageConditions() {}
	/** Free-space margin: filesystems keep reserves and allocate whole clusters, so a write fails before usable space reaches zero. */
	static final long MARGIN_BYTES = 1L << 20;

	static final class ConditionException extends IOException {
		private final String condition;
		ConditionException(String condition, IOException cause) {
			super("The update cannot continue because " + condition + ": " + cause.getMessage(), cause);
			this.condition = condition;
		}

		String condition() {
			return condition;
		}
	}

	static IOException classified(IOException failure, long requiredBytes) {
		if (failure instanceof ConditionException) return failure;
		String condition = condition(failure, requiredBytes);
		return condition == null ? failure : new ConditionException(condition, failure);
	}

	record Store(boolean readOnly, long usableSpace) {}
	@FunctionalInterface
	interface Stores {
		Stores DEFAULT = existing -> {
			FileStore store = Files.getFileStore(existing);
			return new Store(store.isReadOnly(), store.getUsableSpace());
		};
		Store query(Path existing) throws IOException;
	}
	static volatile Stores stores = Stores.DEFAULT;
	/** Exact C and English reasons for what the store cannot report. Hints only. */
	private static final String[][] HINTS = {{"disk quota exceeded", "the disk quota is exhausted"},
			{"operation not supported", "the filesystem does not support a required operation"},
			{"function not implemented", "the filesystem does not support a required operation"},
			{"the request is not supported", "the filesystem does not support a required operation"},
			{"input/output error", "the storage device reported an I/O error"},
			{"file too large", "the filesystem cannot hold a file this large"},
			{"no space left on device", "the disk is full"},
			{"there is not enough space on the disk", "the disk is full"},
			{"read-only file system", "the filesystem is read-only"},
			{"the media is write protected", "the filesystem is read-only"},};
	static String condition(Throwable failure, long requiredBytes) {
		for (Throwable current = failure; current != null; current = current.getCause()) {
			if (current instanceof ConditionException classified) return classified.condition();
			if (current instanceof UnsupportedOperationException) {
				return "the filesystem does not support a required operation";
			}
			if (current instanceof ReadOnlyFileSystemException) return "the filesystem is read-only";
			if (!(current instanceof FileSystemException fileSystem)) continue;
			String store = storeCondition(fileSystem.getFile(), Math.max(0, requiredBytes));
			if (store == null) store = storeCondition(fileSystem.getOtherFile(), Math.max(0, requiredBytes));
			if (store != null) return store;
			String reason = fileSystem.getReason();
			if (reason == null) continue;
			String lower = reason.toLowerCase(Locale.ROOT).strip();
			for (String[] hint : HINTS) {
				if (lower.contains(hint[0])) return hint[1];
			}
		}
		return null;
	}

	static boolean isLockFailure(IOException exception) {
		return isLockFailure(exception, 0);
	}

	static boolean isLockFailure(IOException exception, long requiredBytes) {
		return isLockFailure(
				exception, PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS, requiredBytes);
	}

	/**
	 * AccessDeniedException is a sharing violation only on Windows. A generic FileSystemException is a lock on every OS
	 * because the kernel reason is localized; named subtypes that cannot be a lock, and storage conditions, stay failures.
	 */
	static boolean isLockFailure(IOException exception, boolean windows) {
		return isLockFailure(exception, windows, 0);
	}

	static boolean isLockFailure(IOException exception, boolean windows, long requiredBytes) {
		if (condition(exception, requiredBytes) != null) return false;
		for (Throwable current = exception; current != null; current = current.getCause()) {
			if (current instanceof AccessDeniedException) return windows;
			if (current instanceof FileSystemException fileSystemException && !definiteNonLock(fileSystemException)) {
				return true;
			}
		}
		return false;
	}

	private static boolean definiteNonLock(FileSystemException exception) {
		return exception instanceof NoSuchFileException || exception instanceof DirectoryNotEmptyException
				|| exception instanceof FileAlreadyExistsException || exception instanceof NotDirectoryException
				|| exception instanceof AtomicMoveNotSupportedException || exception instanceof FileSystemLoopException
				|| exception instanceof NotLinkException;
	}

	private static String storeCondition(String file, long requiredBytes) {
		if (file == null || file.isBlank()) return null;
		try {
			Path path = Path.of(file).toAbsolutePath();
			while (path != null && !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) path = path.getParent();
			if (path == null) return null;
			Store store = stores.query(path);
			if (store.readOnly()) return "the filesystem is read-only";
			long usable = store.usableSpace();
			if (usable < requiredBytes + MARGIN_BYTES) {
				return "the disk is full (" + usable / 1024 + " KiB free, " + (requiredBytes + MARGIN_BYTES) / 1024
						+ " KiB needed)";
			}
			return null;
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}
}
