package pl.skidam.automodpack_core.fs;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The one way to hold a cross-process lock: a lock file opened CREATE+WRITE and locked for the whole operation.
 * The file lock belongs to the whole JVM, so callers in this process must also take a JVM lock first or a second
 * thread would get an OverlappingFileLockException instead of waiting.
 */
public final class FileLocks {
	/** Never pruned: the set of lock files is small and fixed. */
	private static final ConcurrentHashMap<Path, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();

	private FileLocks() {}

	@FunctionalInterface
	public interface LockedOperation<T> {
		T run() throws IOException;
	}

	public static <T> T withLock(Path lockPath, LockedOperation<T> operation) throws IOException {
		return withLockInternal(lockPath, null, operation);
	}

	/** Same, with one extra open option for lock files that must not follow symbolic links. */
	public static <T> T withLock(Path lockPath, OpenOption option, LockedOperation<T> operation) throws IOException {
		return withLockInternal(lockPath, option, operation);
	}

	private static <T> T withLockInternal(Path lockPath, OpenOption option, LockedOperation<T> operation)
			throws IOException {
		ReentrantLock jvmLock = JVM_LOCKS
				.computeIfAbsent(lockPath.toAbsolutePath().normalize(), ignored -> new ReentrantLock());
		jvmLock.lock();
		try {
			// A nested call already owns this file's lock for the whole JVM; a second channel.lock() would overlap it.
			if (jvmLock.getHoldCount() > 1) return operation.run();
			Files.createDirectories(lockPath.getParent());
			OpenOption[] openOptions = option == null
					? new OpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.WRITE}
					: new OpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.WRITE, option};
			try (FileChannel channel = FileChannel.open(lockPath, openOptions); FileLock ignored = channel.lock()) {
				return operation.run();
			}
		} finally {
			jvmLock.unlock();
		}
	}
}
