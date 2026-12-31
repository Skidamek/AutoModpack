package pl.skidam.automodpack_core.platforms;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import pl.skidam.automodpack_core.fs.BinaryRecordCache;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Shared SHA-1 to Modrinth SHA-512 cache ({@code modrinth-sha512-cache.bin}). Kept separate from
 * {@code platform-cache.bin} so its format version stays at 5 for rc.12 clients sharing the same data root.
 */
public class ModrinthSha512Cache extends BinaryRecordCache<ModrinthSha512Cache.Entry> {
	private static final int FORMAT_VERSION = 1;

	public record Entry(String sha1, String sha512) {}

	public ModrinthSha512Cache(Path cacheFile) throws IOException {
		super(cacheFile, "modrinth-sha512");
		Path parent = this.cacheFile.getParent();
		if (parent != null) Files.createDirectories(parent);
		syncFromDisk();
	}

	public String get(String sha1) {
		if (!HashUtils.isSha1(sha1)) return null;
		String key = HashUtils.normalizeSha1(sha1);
		synchronized (lock(key)) {
			Entry entry = readRecord(key);
			return entry == null ? null : entry.sha512();
		}
	}

	public void put(String sha1, String sha512) {
		if (!HashUtils.isSha1(sha1) || !HashUtils.isSha512(sha512)) return;
		String key = HashUtils.normalizeSha1(sha1);
		String normalizedSha512 = HashUtils.normalizeSha512(sha512);
		synchronized (lock(key)) {
			Entry previous = hotRecord(key);
			if (previous != null && normalizedSha512.equals(previous.sha512())) return;
			writeRecord(key, new Entry(key, normalizedSha512));
		}
	}

	public void remove(String sha1) {
		if (!HashUtils.isSha1(sha1)) return;
		String key = HashUtils.normalizeSha1(sha1);
		synchronized (lock(key)) {
			removeRecord(key);
		}
	}

	@Override
	protected int formatVersion() {
		return FORMAT_VERSION;
	}

	@Override
	protected void writeValue(DataOutputStream out, Entry record) throws IOException {
		writeString(out, record.sha1());
		writeString(out, record.sha512());
	}

	@Override
	protected Entry readValue(DataInputStream in) throws IOException {
		return new Entry(readString(in), readString(in));
	}

	@Override
	protected boolean belongsTo(Entry record, String key) {
		return key.equals(record.sha1());
	}
}
