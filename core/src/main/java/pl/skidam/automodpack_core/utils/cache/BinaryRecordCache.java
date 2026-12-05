package pl.skidam.automodpack_core.utils.cache;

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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.zip.CRC32;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.FileLocks;
import pl.skidam.automodpack_core.utils.OsPaths;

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
	private final Object[] locks = new Object[64];
	private boolean closed;

	@SuppressWarnings("unchecked")
	protected BinaryRecordCache(Path cacheFile, String description) {
		this.cacheFile = cacheFile.toAbsolutePath().normalize();
		this.description = description;
		this.store = (Store<T>) WARM_STORES.computeIfAbsent(this.cacheFile, Store::new);
		synchronized (store.ioLock) {
			store.references++;
		}
		for (int i = 0; i < locks.length; i++) locks[i] = new Object();
	}

	/** Opens a cache at {@code path}, creating its directory and loading the warm store from disk. */
	protected static <C extends BinaryRecordCache<?>> C open(Path path, Function<Path, C> factory, Consumer<C> initializer) throws IOException {
		Path normalized = path.toAbsolutePath().normalize();
		Path parent = normalized.getParent();
		if (parent != null) Files.createDirectories(parent);
		C instance = factory.apply(normalized);
		initializer.accept(instance);
		return instance;
	}

	protected Object lock(String key) {
		return locks[Math.floorMod(key.hashCode(), locks.length)];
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
			afterReadFile();
			replaceFromDisk(loaded);
			applyPendingLocked(store.records);
			if (loaded != null) store.loadedStamp = before;
		}
	}

	/** Test seam for the window between reading the file and trusting its stamp. */
	void afterReadFile() {}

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
		Integer previous = store.usedDays.put(key, today);
		if (previous == null || previous != today) store.touched = true;
	}

	private static int today() {
		return (int) Math.floorDiv(System.currentTimeMillis(), TimeUnit.DAYS.toMillis(1));
	}

	protected void writeRecord(String key, T record) {
		store.records.put(key, record);
		touch(key);
		synchronized (store.ioLock) {
			store.dirtyPuts.put(key, record);
			store.dirtyRemoves.remove(key);
			store.dirty = true;
		}
	}

	protected void writeRecords(Map<String, T> records) {
		if (records.isEmpty()) return;
		store.records.putAll(records);
		for (String key : records.keySet()) touch(key);
		synchronized (store.ioLock) {
			store.dirtyPuts.putAll(records);
			store.dirtyRemoves.removeAll(records.keySet());
			store.dirty = true;
		}
	}

	protected void removeRecord(String key) {
		store.records.remove(key);
		store.usedDays.remove(key);
		synchronized (store.ioLock) {
			store.dirtyPuts.remove(key);
			store.dirtyRemoves.add(key);
			store.dirty = true;
		}
	}

	/** Persists pending mutations with read-merge-write under a short lock. */
	public void flush() {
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
					Map<String, T> puts = new HashMap<>(store.dirtyPuts);
					Set<String> removes = new HashSet<>(store.dirtyRemoves);
					store.dirtyPuts.clear();
					store.dirtyRemoves.clear();
					store.dirty = false;
					store.touched = false;
					for (String removed : removes) {
						store.records.remove(removed);
						store.usedDays.remove(removed);
					}
					store.records.putAll(puts);
					trimToCap(store.records);
					byte[] encoded = encodeFile(store.records);
					DurableFiles.writeVolatile(cacheFile, encoded);
					store.loadedStamp = currentStamp(cacheFile);
					return null;
				});
			} catch (IOException e) {
				LOGGER.warn("Could not persist the {} cache {}; this session's entries are rebuilt next launch", description, cacheFile, e);
			}
		}
	}

	private void applyPendingLocked(Map<String, T> target) {
		for (String removed : store.dirtyRemoves) target.remove(removed);
		target.putAll(store.dirtyPuts);
	}

	/** Swaps in what the disk holds, keeping the later of the two used days for every key. */
	private void replaceFromDisk(Loaded<T> loaded) {
		store.records.clear();
		if (loaded != null) {
			store.records.putAll(loaded.records());
			loaded.usedDays().forEach((key, day) -> store.usedDays.merge(key, day, Math::max));
		}
		Set<String> keep = new HashSet<>(store.records.keySet());
		keep.addAll(store.dirtyPuts.keySet());
		keep.removeAll(store.dirtyRemoves);
		store.usedDays.keySet().retainAll(keep);
		int today = today();
		for (String pending : store.dirtyPuts.keySet()) store.usedDays.putIfAbsent(pending, today);
	}

	private void trimToCap(Map<String, T> map) {
		if (map.size() <= MAX_ENTRIES) return;
		int excess = map.size() - MAX_ENTRIES;
		List<String> victims = store.usedDays.entrySet().stream().sorted(Map.Entry.comparingByValue()).limit(excess).map(Map.Entry::getKey).toList();
		for (String victim : victims) {
			map.remove(victim);
			store.usedDays.remove(victim);
		}
		LOGGER.info("Trimmed the {} least recently used entries from the {} cache", excess, description);
	}

	private byte[] encodeFile(Map<String, T> records) throws IOException {
		ByteArrayOutputStream payloadBuffer = new ByteArrayOutputStream(Math.max(256, records.size() * 96));
		try (DataOutputStream out = new DataOutputStream(payloadBuffer)) {
			out.writeInt(MAGIC);
			out.writeInt(formatVersion());
			List<Map.Entry<String, T>> entries = new ArrayList<>(records.size());
			for (Map.Entry<String, T> entry : records.entrySet()) {
				T value = entry.getValue();
				if (value != null && belongsTo(value, entry.getKey()) && isCurrent(value)) entries.add(entry);
			}
			out.writeInt(entries.size());
			for (Map.Entry<String, T> entry : entries) {
				writeString(out, entry.getKey());
				out.writeInt(store.usedDays.getOrDefault(entry.getKey(), 0));
				writeValue(out, entry.getValue());
			}
		}
		byte[] payload = payloadBuffer.toByteArray();
		CRC32 crc = new CRC32();
		crc.update(payload);
		ByteArrayOutputStream full = new ByteArrayOutputStream(payload.length + 8);
		try (DataOutputStream out = new DataOutputStream(full)) {
			out.write(payload);
			out.writeLong(crc.getValue());
		}
		return full.toByteArray();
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
				LOGGER.debug("Ignoring {} cache {} in format {} (this build reads {}){}", description, file.getFileName(), version, formatVersion(),
						store.newerFormatOnDisk ? "; a newer build owns it, so this one keeps its cache in memory" : "");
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
			BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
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
		synchronized (store.ioLock) {
			if (closed) return;
			closed = true;
			if (--store.references > 0) return;
			flush();
		}
	}

	private record FileStamp(boolean exists, long size, long mtimeNanos) {
		static final FileStamp ABSENT = new FileStamp(false, -1L, Long.MIN_VALUE);
	}

	private static final class Store<T> {
		final Path lockFile;
		final Object ioLock = new Object();
		final ConcurrentHashMap<String, T> records = new ConcurrentHashMap<>();
		final ConcurrentHashMap<String, Integer> usedDays = new ConcurrentHashMap<>();
		final Map<String, T> dirtyPuts = new HashMap<>();
		final Set<String> dirtyRemoves = new HashSet<>();
		int references;
		volatile boolean dirty;
		volatile boolean touched;
		volatile boolean newerFormatOnDisk;
		volatile FileStamp loadedStamp = FileStamp.ABSENT;

		Store(Path cacheFile) {
			this.lockFile = cacheFile.resolveSibling(cacheFile.getFileName() + ".lock");
		}
	}

	/** Reads a bounded non-negative count from a binary stream, rejecting corrupt inputs early. */
	protected static int readCount(DataInputStream in) throws IOException {
		int count = in.readInt();
		if (count < -1 || count > MAX_COLLECTION_SIZE) throw new EOFException("Invalid collection count: " + count);
		return count;
	}
}
