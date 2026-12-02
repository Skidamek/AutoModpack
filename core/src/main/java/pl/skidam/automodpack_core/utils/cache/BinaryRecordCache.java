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
import java.util.zip.CRC32;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.FileLocks;
import pl.skidam.automodpack_core.utils.OsPaths;

/**
 * Shared single-file binary cache for rebuildable records ({@code file-cache.bin}, {@code mod-cache.bin},
 * {@code platform-cache.bin}). Loads once per process into a warm concurrent map, serves reads with zero disk I/O,
 * and flushes dirty mutations once on last-reference close under a short cross-process lock with read-merge-write.
 */
public abstract class BinaryRecordCache<T> implements AutoCloseable {
	private static final Logger LOGGER = LogManager.getLogger(BinaryRecordCache.class);

	private static final int MAGIC = 0x414D5043; // "AMPC"
	/** Generous cap so a shared data root used across dozens of modpacks never grows unbounded. */
	private static final int MAX_ENTRIES = 50_000;
	private static final int MAX_STRING_BYTES = 16 * 1024 * 1024;
	private static final int MAX_COLLECTION_SIZE = 100_000;

	private static final Map<Path, Store<?>> WARM_STORES = new ConcurrentHashMap<>();

	protected final Path cacheFile;
	private final String description;
	private final Store<T> store;
	private final Object[] locks = new Object[64];

	@SuppressWarnings("unchecked")
	protected BinaryRecordCache(Path cacheFile, String description) {
		this.cacheFile = cacheFile.toAbsolutePath().normalize();
		this.description = description;
		this.store = (Store<T>) WARM_STORES.computeIfAbsent(this.cacheFile, Store::new);
		for (int i = 0; i < locks.length; i++) locks[i] = new Object();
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
				store.records.clear();
				applyPendingLocked(store.records);
				store.loadedStamp = current;
				return;
			}
			Map<String, T> loaded = readFile(cacheFile);
			store.records.clear();
			if (loaded != null) store.records.putAll(loaded);
			applyPendingLocked(store.records);
			store.loadedStamp = currentStamp(cacheFile);
		}
	}

	protected T readRecord(String key) {
		T record = store.records.get(key);
		if (record == null) return null;
		if (!belongsTo(record, key) || !isCurrent(record)) {
			store.records.remove(key, record);
			return null;
		}
		return record;
	}

	protected T hotRecord(String key) {
		return store.records.get(key);
	}

	protected void putHotOnly(String key, T record) {
		store.records.put(key, record);
	}

	protected void writeRecord(String key, T record) {
		store.records.put(key, record);
		synchronized (store.ioLock) {
			store.dirtyPuts.put(key, record);
			store.dirtyRemoves.remove(key);
			store.dirty = true;
		}
	}

	protected void writeRecords(Map<String, T> records) {
		if (records.isEmpty()) return;
		store.records.putAll(records);
		synchronized (store.ioLock) {
			store.dirtyPuts.putAll(records);
			store.dirtyRemoves.removeAll(records.keySet());
			store.dirty = true;
		}
	}

	protected void removeRecord(String key) {
		store.records.remove(key);
		synchronized (store.ioLock) {
			store.dirtyPuts.remove(key);
			store.dirtyRemoves.add(key);
			store.dirty = true;
		}
	}

	/** Persists pending mutations with read-merge-write under a short lock. */
	public void flush() {
		synchronized (store.ioLock) {
			if (!store.dirty) return;
			Map<String, T> puts = new HashMap<>(store.dirtyPuts);
			Set<String> removes = new HashSet<>(store.dirtyRemoves);
			store.dirtyPuts.clear();
			store.dirtyRemoves.clear();
			store.dirty = false;
			try {
				Path parent = cacheFile.getParent();
				if (parent != null) Files.createDirectories(parent);
				OsPaths.requirePublishableConfig(cacheFile);
				FileLocks.withLock(store.lockFile, () -> {
					FileStamp diskStamp = currentStamp(cacheFile);
					if (!diskStamp.equals(store.loadedStamp) && diskStamp.exists()) {
						Map<String, T> fromDisk = readFile(cacheFile);
						if (fromDisk != null) {
							store.records.clear();
							store.records.putAll(fromDisk);
						}
					}
					for (String removed : removes) store.records.remove(removed);
					store.records.putAll(puts);
					trimToCap(store.records);
					byte[] encoded = encodeFile(store.records);
					DurableFiles.writeVolatile(cacheFile, encoded);
					store.loadedStamp = currentStamp(cacheFile);
					return null;
				});
			} catch (IOException e) {
				LOGGER.debug("Could not persist {} cache {}", description, cacheFile, e);
			}
		}
	}

	private void applyPendingLocked(Map<String, T> target) {
		for (String removed : store.dirtyRemoves) target.remove(removed);
		target.putAll(store.dirtyPuts);
	}

	private void trimToCap(Map<String, T> map) {
		if (map.size() <= MAX_ENTRIES) return;
		int excess = map.size() - MAX_ENTRIES;
		List<String> victims = new ArrayList<>(excess);
		for (String key : map.keySet()) {
			victims.add(key);
			if (victims.size() >= excess) break;
		}
		for (String victim : victims) map.remove(victim);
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

	private Map<String, T> readFile(Path file) {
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
			if (version != formatVersion()) {
				LOGGER.debug("Rebuilding {} cache {} after format version change ({} -> {})", description, file.getFileName(), version, formatVersion());
				Files.deleteIfExists(file);
				return null;
			}
			int count = in.readInt();
			if (count < 0 || count > MAX_ENTRIES * 2) {
				discardCorrupt(file, "invalid entry count " + count);
				return null;
			}
			Map<String, T> result = new HashMap<>(Math.min(count * 2, 16_384));
			for (int i = 0; i < count; i++) {
				String key = readString(in);
				T value = readValue(in);
				if (key != null && value != null && belongsTo(value, key) && isCurrent(value)) result.put(key, value);
			}
			long expectedCrc = in.readLong();
			if (expectedCrc != crc.getValue() || in.available() != 0) {
				discardCorrupt(file, "checksum mismatch");
				return null;
			}
			return result;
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

	protected abstract boolean releaseFromRegistry();

	@Override
	public void close() {
		if (releaseFromRegistry()) flush();
	}

	private record FileStamp(boolean exists, long size, long mtimeNanos) {
		static final FileStamp ABSENT = new FileStamp(false, -1L, Long.MIN_VALUE);
	}

	private static final class Store<T> {
		final Path lockFile;
		final Object ioLock = new Object();
		final ConcurrentHashMap<String, T> records = new ConcurrentHashMap<>();
		final Map<String, T> dirtyPuts = new HashMap<>();
		final Set<String> dirtyRemoves = new HashSet<>();
		volatile boolean dirty;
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
