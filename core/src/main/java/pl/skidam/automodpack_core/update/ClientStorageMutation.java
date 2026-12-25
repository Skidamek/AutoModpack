package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** Serializes every durable mutation of one game directory across threads and processes. */
public final class ClientStorageMutation {
	private static final ConcurrentHashMap<Path, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();
	/** Values read under the outermost hold; the lock keeps every other writer out until it ends, so they stay current until then. */
	private static final ConcurrentHashMap<Path, Map<Class<?>, Object>> HELD_VALUES = new ConcurrentHashMap<>();
	private ClientStorageMutation() {}

	public static <T> T run(ClientStorage storage, Operation<T> operation) throws IOException {
		return run(storage.mutationLockFile(), operation);
	}

	public static void run(ClientStorage storage, Action action) throws IOException {
		run(storage.mutationLockFile(), action);
	}

	static void run(Path lockFile, Action action) throws IOException {
		run(lockFile, () -> {
			action.run();
			return null;
		});
	}

	static <T> T run(Path lockFile, Operation<T> operation) throws IOException {
		// One key per physical file: a second key for the same file would make this JVM's own FileLock overlap.
		Path path = lockFile.toAbsolutePath().normalize();
		ReentrantLock jvmLock = JVM_LOCKS.computeIfAbsent(path, ignored -> new ReentrantLock());
		jvmLock.lock();
		try {
			if (jvmLock.getHoldCount() > 1) return operation.run();
			Path parent = path.getParent();
			if (parent != null) Files.createDirectories(parent);
			try (FileChannel channel = FileChannel
					.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
					FileLock ignored = channel.lock()) {
				return operation.run();
			} finally {
				HELD_VALUES.remove(path);
			}
		} finally {
			jvmLock.unlock();
		}
	}

	static boolean holdsLock(Path lockFile) {
		ReentrantLock jvmLock = JVM_LOCKS.get(lockFile.toAbsolutePath().normalize());
		return jvmLock != null && jvmLock.isHeldByCurrentThread();
	}

	static boolean holdsMutationLock(ClientStorage storage) {
		return holdsLock(storage.mutationLockFile());
	}

	static <V> V held(ClientStorage storage, Class<V> type) {
		Path path = heldPath(storage);
		Map<Class<?>, Object> values = path == null ? null : HELD_VALUES.get(path);
		return values == null ? null : type.cast(values.get(type));
	}

	static <V> void keep(ClientStorage storage, Class<V> type, V value) {
		Path path = heldPath(storage);
		if (path == null) return;
		Map<Class<?>, Object> values = HELD_VALUES.computeIfAbsent(path, ignored -> new HashMap<>());
		if (value == null) values.remove(type);
		else values.put(type, value);
	}

	private static Path heldPath(ClientStorage storage) {
		Path path = storage.mutationLockFile().toAbsolutePath().normalize();
		ReentrantLock jvmLock = JVM_LOCKS.get(path);
		return jvmLock != null && jvmLock.isHeldByCurrentThread() ? path : null;
	}
	@FunctionalInterface
	public interface Action {
		void run() throws IOException;
	}

	@FunctionalInterface
	public interface Operation<T> {
		T run() throws IOException;
	}
}
