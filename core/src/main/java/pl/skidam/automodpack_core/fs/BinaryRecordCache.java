package pl.skidam.automodpack_core.fs;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;
import java.util.zip.CheckedOutputStream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Shared single-file binary cache for rebuildable records ({@code file-cache.bin}, {@code mod-cache.bin},
 * {@code platform-cache.bin}). Loads once per process into a warm concurrent map, serves reads with zero disk I/O, and
 * flushes dirty mutations once on last-reference close under a short cross-process lock with read-merge-write. Instances
 * on different builds share one data root: a file in an older format is ignored and overwritten; a newer one is never
 * written over, and this build keeps its cache in memory only. Each entry carries the day it was last used, and
 * {@link #formatVersion()} covers that base layout too.
 */
public abstract class BinaryRecordCache<T> implements AutoCloseable {
	private static final Logger LOGGER = LogManager.getLogger(BinaryRecordCache.class);

	private static final int MAGIC = 0x414D5043; // "AMPC"
	/**
	 * Tripwire for a shared data root that keeps every instance's paths forever. Receipt: a Prism root holds 620
	 * file-cache entries at ~415 B each on disk, ~500 B in heap, so the cap bounds the warm map near 25 MB while one
	 * instance's working set is a few thousand entries. Trimming drops the least recently used days first.
	 */
	private static final int MAX_ENTRIES = 50_000;
	private static final int MAX_STRING_BYTES = 16 * 1024 * 1024;
	private static final int MAX_COLLECTION_SIZE = 100_000;

	private static final Map<Path, Store<?>> WARM_STORES = new ConcurrentHashMap<>();

	protected final Path cacheFile;
	private final String description;
	private final Store<T> store;
	/** Runs after reading the file and before its stamp is trusted, for a test that changes the file in that window. */
	private final Runnable afterRead;

	protected BinaryRecordCache(Path cacheFile, String description) {
		this(cacheFile, description, null);
	}

	@SuppressWarnings("unchecked")
	BinaryRecordCache(Path cacheFile, String description, Runnable afterRead) {
		this.cacheFile = cacheFile.toAbsolutePath().normalize();
		this.description = description;
		this.store = (Store<T>) WARM_STORES.computeIfAbsent(this.cacheFile, Store::new);
		this.afterRead = afterRead == null ? () -> {} : afterRead;
	}

	protected Object lock(String key) {
		return store.locks[Math.floorMod(key.hashCode(), store.locks.length)];
	}

	/** Loads or refreshes the warm in-memory store when the on-disk file changed externally. */
	protected void syncFromDisk() {
		synchronized (store.ioLock) {
			FileStamp current = currentStamp(cacheFile);
			if (current.equals(store.loadedStamp)) return;
			if (!current.exists()) {
				store.newerFormatOnDisk = false;
				replaceFromDisk(null);
				applyPendingLocked(store.records);
				store.loadedStamp = current;
				return;
			}
			FileStamp before = currentStamp(cacheFile);
			Loaded<T> loaded = readFile(cacheFile);
			afterRead.run();
			replaceFromDisk(loaded);
			applyPendingLocked(store.records);
			if (loaded != null) store.loadedStamp = before;
		}
	}

	protected T readRecord(String key) {
		T record = store.records.get(key);
		if (record == null) return null;
		if (!belongsTo(record, key) || !isCurrent(record)) {
			store.records.remove(key, record);
			return null;
		}
		touch(key);
		return record;
	}

	protected T hotRecord(String key) {
		T record = store.records.get(key);
		if (record != null) touch(key);
		return record;
	}

	protected void putHotOnly(String key, T record) {
		store.records.put(key, record);
		touch(key);
	}

	/** Remembers the day {@code key} was used; a new day makes the next flush persist it even with no other change. */
	private void touch(String key) {
		int today = today();
		Integer previous = store.usedDays.get(key);
		if (previous != null && previous == today) return;
		store.usedDays.put(key, today);
		store.touched = true;
	}

	private static int today() {
		return (int) Math.floorDiv(System.currentTimeMillis(), TimeUnit.DAYS.toMillis(1));
	}

	protected void writeRecord(String key, T record) {
		// The record and its dirty marker move under the IO lock: a concurrent flush snapshots and re-applies dirty puts,
		// so publishing to the reader map first would let that flush overwrite the newer value with the older snapshot.
		synchronized (store.ioLock) {
			store.records.put(key, record);
			store.dirtyPuts.put(key, record);
			store.dirtyRemoves.remove(key);
			store.dirty = true;
			touch(key);
		}
	}

	protected void writeRecords(Map<String, T> records) {
		if (records.isEmpty()) return;
		synchronized (store.ioLock) {
			store.records.putAll(records);
			store.dirtyPuts.putAll(records);
			store.dirtyRemoves.removeAll(records.keySet());
			store.dirty = true;
			for (String key : records.keySet()) touch(key);
		}
	}

	protected void removeRecord(String key) {
		synchronized (store.ioLock) {
			store.records.remove(key);
			store.usedDays.remove(key);
			store.dirtyPuts.remove(key);
			store.dirtyRemoves.add(key);
			store.dirty = true;
		}
	}

	/** Persists pending mutations with read-merge-write under a short lock. */
	public void flush() {
		Map<String, T> attemptedPuts = new HashMap<>();
		Set<String> attemptedRemoves = new HashSet<>();
		synchronized (store.ioLock) {
			if (!store.dirty && !store.touched) return;
			try {
				Path parent = cacheFile.getParent();
				if (parent != null) Files.createDirectories(parent);
				OsPaths.requirePublishableConfig(cacheFile);
				FileLocks.withLock(store.lockFile, () -> {
					FileStamp diskStamp = currentStamp(cacheFile);
					if (!diskStamp.exists()) store.newerFormatOnDisk = false;
					if (!diskStamp.equals(store.loadedStamp) && diskStamp.exists()) {
						Loaded<T> fromDisk = readFile(cacheFile);
						if (fromDisk != null) replaceFromDisk(fromDisk);
					}
					if (store.newerFormatOnDisk) return null;
					attemptedPuts.putAll(store.dirtyPuts);
					attemptedRemoves.addAll(store.dirtyRemoves);
					store.dirtyPuts.clear();
					store.dirtyRemoves.clear();
					store.dirty = false;
					store.touched = false;
					for (String removed : attemptedRemoves) {
						store.records.remove(removed);
						store.usedDays.remove(removed);
					}
					store.records.putAll(attemptedPuts);
					trimToCap(store.records);
					byte[] encoded = encodeFile(store.records);
					DurableFiles.writeVolatile(cacheFile, encoded);
					store.loadedStamp = currentStamp(cacheFile);
					return null;
				});
			} catch (IOException e) {
				attemptedRemoves.forEach(
						removed -> { if (!store.dirtyPuts.containsKey(removed)) store.dirtyRemoves.add(removed); });
				attemptedPuts.forEach(store.dirtyPuts::putIfAbsent);
				store.dirty = true;
				LOGGER.warn(
						"Could not persist the {} cache {}; this session's entries are rebuilt next launch",
						description, cacheFile, e);
			}
		}
	}

	private void applyPendingLocked(Map<String, T> target) {
		for (String removed : store.dirtyRemoves) target.remove(removed);
		target.putAll(store.dirtyPuts);
	}

	/**
	 * Swaps in what the disk holds, keeping the later of the two used days for every key. Readers access the map without
	 * the IO lock, so the new content is merged in and only genuinely vanished keys are retained away: a clear would show
	 * every concurrent reader an empty cache.
	 */
	private void replaceFromDisk(Loaded<T> loaded) {
		Map<String, T> fromDisk = loaded == null ? Map.of() : loaded.records();
		store.records.putAll(fromDisk);
		// A pending write is newer than what the disk holds; restoring it here keeps readers on the live value throughout.
		store.dirtyPuts.forEach(store.records::put);
		Set<String> keep = new HashSet<>(fromDisk.keySet());
		keep.addAll(store.dirtyPuts.keySet());
		keep.removeAll(store.dirtyRemoves);
		store.records.keySet().retainAll(keep);
		if (loaded != null) loaded.usedDays().forEach((key, day) -> store.usedDays.merge(key, day, Math::max));
		store.usedDays.keySet().retainAll(keep);
		int today = today();
		for (String pending : store.dirtyPuts.keySet()) store.usedDays.putIfAbsent(pending, today);
	}

	private void trimToCap(Map<String, T> map) {
		int excess = map.size() - MAX_ENTRIES;
		if (excess <= 0) return;
		store.usedDays.entrySet()
				.stream()
				.sorted(Map.Entry.comparingByValue())
				.limit(excess)
				.map(Map.Entry::getKey)
				.toList()
				.forEach(key -> {
					map.remove(key);
					store.usedDays.remove(key);
				});
		LOGGER.info("Trimmed the {} least recently used entries from the {} cache", excess, description);
	}

	private byte[] encodeFile(Map<String, T> records) throws IOException {
		ByteArrayOutputStream buffer = new ByteArrayOutputStream(Math.max(256, records.size() * 96));
		CRC32 crc = new CRC32();
		// The body streams through the checksum as it is serialized, and the trailer lands in the same buffer, so the
		// finished file costs one full-size copy instead of two.
		try (DataOutputStream out = new DataOutputStream(new CheckedOutputStream(buffer, crc))) {
			out.writeInt(MAGIC);
			out.writeInt(formatVersion());
			List<Map.Entry<String, T>> entries = records.entrySet()
					.stream()
					.filter(
							entry -> entry.getValue() != null && belongsTo(entry.getValue(), entry.getKey())
									&& isCurrent(entry.getValue()))
					.toList();
			out.writeInt(entries.size());
			for (Map.Entry<String, T> entry : entries) {
				writeString(out, entry.getKey());
				out.writeInt(store.usedDays.getOrDefault(entry.getKey(), 0));
				writeValue(out, entry.getValue());
			}
		}
		try (DataOutputStream trailer = new DataOutputStream(buffer)) {
			trailer.writeLong(crc.getValue());
		}
		return buffer.toByteArray();
	}

	private record Loaded<T>(Map<String, T> records, Map<String, Integer> usedDays) {}

	private Loaded<T> readFile(Path file) {
		byte[] bytes;
		try {
			bytes = Files.readAllBytes(file);
		} catch (IOException e) {
			LOGGER.debug("Could not read {} cache {}: {}", description, file, e.toString());
			return null;
		}
		if (bytes.length < 20) {
			discardCorrupt(file, "truncated file");
			return null;
		}
		int payloadLength = bytes.length - 8;
		CRC32 crc = new CRC32();
		crc.update(bytes, 0, payloadLength);
		try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
			int magic = in.readInt();
			if (magic != MAGIC) {
				discardCorrupt(file, "unexpected header magic");
				return null;
			}
			int version = in.readInt();
			store.newerFormatOnDisk = version > formatVersion();
			if (version != formatVersion()) {
				LOGGER.debug(
						"Ignoring {} cache {} in format {} (this build reads {}){}", description, file.getFileName(),
						version, formatVersion(),
						store.newerFormatOnDisk ? "; a newer build owns it, so this one keeps its cache in memory"
								: "");
				return null;
			}
			int count = in.readInt();
			if (count < 0 || count > MAX_ENTRIES * 2) {
				discardCorrupt(file, "invalid entry count " + count);
				return null;
			}
			Map<String, T> result = new HashMap<>(Math.min(count * 2, 16_384));
			Map<String, Integer> usedDays = new HashMap<>(Math.min(count * 2, 16_384));
			for (int i = 0; i < count; i++) {
				String key = readString(in);
				int usedDay = in.readInt();
				T value = readValue(in);
				if (key != null && value != null && belongsTo(value, key) && isCurrent(value)) {
					result.put(key, value);
					usedDays.put(key, usedDay);
				}
			}
			long expectedCrc = in.readLong();
			if (expectedCrc != crc.getValue() || in.available() != 0) {
				discardCorrupt(file, "checksum mismatch");
				return null;
			}
			return new Loaded<>(result, usedDays);
		} catch (IOException | RuntimeException e) {
			discardCorrupt(file, e.toString());
			return null;
		}
	}

	private void discardCorrupt(Path file, String reason) {
		LOGGER.warn("Discarding corrupt {} cache {} ({}); it will be rebuilt", description, file.getFileName(), reason);
		try {
			DurableFiles.discard(file);
		} catch (IOException e) {
			LOGGER.debug("Could not discard corrupt {} cache {}", description, file, e);
		}
	}

	private static FileStamp currentStamp(Path file) {
		try {
			BasicFileAttributes attrs = Files
					.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
			if (!attrs.isRegularFile() || attrs.isSymbolicLink()) return FileStamp.ABSENT;
			return new FileStamp(true, attrs.size(), attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS));
		} catch (IOException e) {
			return FileStamp.ABSENT;
		}
	}

	protected static void writeString(DataOutputStream out, String value) throws IOException {
		if (value == null) {
			out.writeInt(-1);
			return;
		}
		byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
		out.writeInt(bytes.length);
		out.write(bytes);
	}

	protected static String readString(DataInputStream in) throws IOException {
		int length = in.readInt();
		if (length == -1) return null;
		if (length < 0 || length > MAX_STRING_BYTES) throw new IOException("Invalid string length: " + length);
		byte[] bytes = new byte[length];
		in.readFully(bytes);
		return new String(bytes, StandardCharsets.UTF_8);
	}

	protected static void writeStringSet(DataOutputStream out, Set<String> values) throws IOException {
		if (values == null) {
			out.writeInt(-1);
			return;
		}
		out.writeInt(values.size());
		for (String value : values) writeString(out, value);
	}

	protected static Set<String> readStringSet(DataInputStream in) throws IOException {
		int size = in.readInt();
		if (size == -1) return null;
		if (size < 0 || size > MAX_COLLECTION_SIZE) throw new IOException("Invalid set size: " + size);
		Set<String> values = new LinkedHashSet<>(Math.max(4, size * 2));
		for (int i = 0; i < size; i++) {
			String value = readString(in);
			if (value != null) values.add(value);
		}
		return values;
	}

	protected abstract int formatVersion();

	protected abstract void writeValue(DataOutputStream out, T record) throws IOException;

	protected abstract T readValue(DataInputStream in) throws IOException;

	protected abstract boolean belongsTo(T record, String key);

	protected boolean isCurrent(T record) {
		return true;
	}

	@Override
	public void close() {
		flush();
	}

	private record FileStamp(boolean exists, long size, long mtimeNanos) {
		static final FileStamp ABSENT = new FileStamp(false, -1L, Long.MIN_VALUE);
	}

	private static final class Store<T> {
		final Path lockFile;
		final Object ioLock = new Object();
		final Object[] locks = new Object[64];
		final ConcurrentHashMap<String, T> records = new ConcurrentHashMap<>();
		final ConcurrentHashMap<String, Integer> usedDays = new ConcurrentHashMap<>();
		final Map<String, T> dirtyPuts = new HashMap<>();
		final Set<String> dirtyRemoves = new HashSet<>();
		volatile boolean dirty;
		volatile boolean touched;
		volatile boolean newerFormatOnDisk;
		volatile FileStamp loadedStamp = FileStamp.ABSENT;

		Store(Path cacheFile) {
			this.lockFile = cacheFile.resolveSibling(cacheFile.getFileName() + ".lock");
			for (int i = 0; i < locks.length; i++) locks[i] = new Object();
		}
	}

	/** Reads a bounded non-negative count from a binary stream, rejecting corrupt inputs early. */
	protected static int readCount(DataInputStream in) throws IOException {
		int count = in.readInt();
		if (count < -1 || count > MAX_COLLECTION_SIZE) throw new EOFException("Invalid collection count: " + count);
		return count;
	}
}
