package pl.skidam.automodpack_core.fs;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Shared, path-keyed SHA-512 cache for immutable objects ({@code sha512-cache.bin}). Lives beside
 * {@code file-cache.bin} so its format version stays untouched for older builds sharing the same data root. Uses the
 * named-object tripwire (size, mtime, inode) and the same persistent {@code .clock} racy guard as {@link FileCache}.
 */
public class Sha512Cache extends BinaryRecordCache<Sha512Cache.CachedSha512> {
	private static final Logger LOGGER = LogManager.getLogger(Sha512Cache.class);
	private static final int FORMAT_VERSION = 1;

	private static final AtomicLong COMPUTED_HASHES = new AtomicLong();

	private volatile long clockStamp = Long.MIN_VALUE;

	public record CachedSha512(
			String path,
			String sha1,
			String sha512,
			long lastModifiedNanos,
			long size,
			String fileKey,
			long validatedAtNanos) {}

	public Sha512Cache(Path cacheFile) throws IOException {
		super(cacheFile, "sha512");
		Path parent = this.cacheFile.getParent();
		if (parent != null) Files.createDirectories(parent);
		syncFromDisk();
	}

	public static long computedHashCount() {
		return COMPUTED_HASHES.get();
	}

	public static void resetComputedHashCount() {
		COMPUTED_HASHES.set(0);
	}

	/** Returns the cached SHA-1 and SHA-512 for an immutable file, computing both in one pass on a miss. */
	public HashUtils.ContentDigests getOrComputeDigestsImmutable(Path file) throws IOException {
		Path absPath = file.toAbsolutePath().normalize();
		FileCache.StatSnapshot snapshot = FileCache.statSnapshot(absPath);
		if (!snapshot.isTrackedRegularFile()) {
			throw new IOException("Cannot hash a non-regular file without following links: " + absPath);
		}
		return getOrComputeDigestsImmutable(absPath, snapshot);
	}

	/** Snapshot-carrying variant of {@link #getOrComputeDigestsImmutable(Path)}. */
	public HashUtils.ContentDigests getOrComputeDigestsImmutable(Path file, FileCache.StatSnapshot snapshot)
			throws IOException {
		if (!snapshot.isTrackedRegularFile()) {
			throw new IOException("Cannot hash a non-regular file without following links: " + file);
		}
		Path absPath = file.toAbsolutePath().normalize();
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			FileCache.FileFingerprint fingerprint = snapshot.fingerprint();
			CachedSha512 cached = validRecord(pathKey, fingerprint);
			if (cached != null) return new HashUtils.ContentDigests(cached.sha1(), cached.sha512());
			ComputedDigests computed = computeStableDigests(absPath, fingerprint);
			if (computed == null) {
				throw new IOException("Cannot obtain a stable SHA-512 hash for file: " + absPath);
			}
			recordLocked(pathKey, computed.digests().sha1(), computed.digests().sha512(), computed.fingerprint());
			return computed.digests();
		}
	}

	/** Returns the cached SHA-512 for an immutable file, computing SHA-1 and SHA-512 in one pass on a miss. */
	public String getOrComputeSha512Immutable(Path file) throws IOException {
		return getOrComputeDigestsImmutable(file).sha512();
	}

	/** Zero-IO lookup against the named-object tripwire; null on a miss or racy stamp. */
	public CachedSha512 getCachedImmutable(Path file, FileCache.StatSnapshot snapshot) {
		if (snapshot == null || !snapshot.isTrackedRegularFile()) return null;
		String pathKey = file.toAbsolutePath().normalize().toString();
		synchronized (lock(pathKey)) {
			return validRecord(pathKey, snapshot.fingerprint());
		}
	}

	/** Zero-IO lookup returning the cached SHA-512 only when the named tripwire and SHA-1 both match. */
	public String getSha512ImmutableCachedOnly(Path file, String expectedSha1) {
		if (!HashUtils.isSha1(expectedSha1)) return null;
		try {
			CachedSha512 cached = getCachedImmutable(file, FileCache.statSnapshot(file));
			return cached != null && expectedSha1.equalsIgnoreCase(cached.sha1()) ? cached.sha512() : null;
		} catch (IOException e) {
			return null;
		}
	}

	/** Records digests the caller already computed over {@code file} without re-reading the bytes. */
	public void recordImmutable(Path file, String sha1, String sha512) throws IOException {
		if (!HashUtils.isSha1(sha1) || !HashUtils.isSha512(sha512)) {
			throw new IllegalArgumentException("Invalid SHA-1/SHA-512 digest pair");
		}
		Path absPath = file.toAbsolutePath().normalize();
		FileCache.StatSnapshot snapshot = FileCache.statSnapshot(absPath);
		recordImmutable(absPath, snapshot, sha1, sha512);
	}

	/** Snapshot-carrying variant of {@link #recordImmutable(Path, String, String)}. */
	public void recordImmutable(Path file, FileCache.StatSnapshot snapshot, String sha1, String sha512) {
		if (snapshot == null || !snapshot.isTrackedRegularFile()) return;
		recordImmutable(file, snapshot.fingerprint(), sha1, sha512);
	}

	/** Fingerprint-carrying variant of {@link #recordImmutable(Path, String, String)}. */
	public void recordImmutable(Path file, FileCache.FileFingerprint fingerprint, String sha1, String sha512) {
		if (!HashUtils.isSha1(sha1) || !HashUtils.isSha512(sha512) || fingerprint == null) return;
		Path absPath = file.toAbsolutePath().normalize();
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			recordLocked(pathKey, HashUtils.normalizeSha1(sha1), HashUtils.normalizeSha512(sha512), fingerprint);
		}
	}

	private void recordLocked(String pathKey, String sha1, String sha512, FileCache.FileFingerprint fingerprint) {
		CachedSha512 previous = hotRecord(pathKey);
		boolean same = previous != null && Objects.equals(previous.sha1(), sha1)
				&& Objects.equals(previous.sha512(), sha512);
		CachedSha512 record = new CachedSha512(
				pathKey, sha1, sha512, fingerprint.lastModifiedNanos(), fingerprint.size(), fingerprint.fileKey(),
				validatedAt(fingerprint.lastModifiedNanos()));
		if (same && statsMatch(previous, fingerprint)
				&& (!isRacy(previous, fingerprint) || isRacy(record, fingerprint))) {
			putHotOnly(pathKey, record);
		} else {
			writeRecord(pathKey, record);
		}
	}

	private CachedSha512 validRecord(String pathKey, FileCache.FileFingerprint fingerprint) {
		CachedSha512 cached = readRecord(pathKey);
		return statsMatch(cached, fingerprint) && !isRacy(cached, fingerprint) ? cached : null;
	}

	private static boolean statsMatch(CachedSha512 cached, FileCache.FileFingerprint fingerprint) {
		return cached != null && cached.sha1() != null && cached.sha512() != null && cached.size() == fingerprint.size()
				&& cached.lastModifiedNanos() == fingerprint.lastModifiedNanos()
				&& Objects.equals(cached.fileKey(), fingerprint.fileKey());
	}

	private static boolean isRacy(CachedSha512 cached, FileCache.FileFingerprint fingerprint) {
		return fingerprint.lastModifiedNanos() >= cached.validatedAtNanos();
	}

	private long validatedAt(long lastModifiedNanos) {
		long stamp = clockStamp;
		if (lastModifiedNanos < stamp) return stamp;
		stamp = FileCache.clockStamp(cacheFile);
		clockStamp = stamp;
		return stamp;
	}

	private record ComputedDigests(HashUtils.ContentDigests digests, FileCache.FileFingerprint fingerprint) {}

	private ComputedDigests computeStableDigests(Path file, FileCache.FileFingerprint initialFingerprint) {
		COMPUTED_HASHES.incrementAndGet();
		FileCache.FileFingerprint beforeFingerprint = initialFingerprint;
		for (int attempt = 0; attempt < 3; attempt++) {
			HashUtils.ContentDigests digests;
			try {
				digests = HashUtils.digestBoth(file);
			} catch (IOException ignored) {
				// Missing or unreadable files report null, matching FileCache.
				return null;
			} catch (Exception e) {
				LOGGER.error("Failed to compute SHA-512 for path: {}", file, e);
				return null;
			}
			try {
				FileCache.StatSnapshot after = FileCache.statSnapshot(file);
				if (!after.isTrackedRegularFile()) return null;
				FileCache.FileFingerprint afterFingerprint = after.fingerprint();
				if (beforeFingerprint.equals(afterFingerprint)) {
					return new ComputedDigests(digests, afterFingerprint);
				}
				beforeFingerprint = afterFingerprint;
			} catch (IOException e) {
				return null;
			}
		}
		LOGGER.warn("File changed while hashing; refusing to cache an unstable SHA-512: {}", file);
		return null;
	}

	@Override
	protected int formatVersion() {
		return FORMAT_VERSION;
	}

	@Override
	protected void writeValue(DataOutputStream out, CachedSha512 record) throws IOException {
		writeString(out, record.path());
		writeString(out, record.sha1());
		writeString(out, record.sha512());
		out.writeLong(record.lastModifiedNanos());
		out.writeLong(record.size());
		writeString(out, record.fileKey());
		out.writeLong(record.validatedAtNanos());
	}

	@Override
	protected CachedSha512 readValue(DataInputStream in) throws IOException {
		String path = readString(in);
		String sha1 = readString(in);
		String sha512 = readString(in);
		long lastModifiedNanos = in.readLong();
		long size = in.readLong();
		String fileKey = readString(in);
		long validatedAtNanos = in.readLong();
		return new CachedSha512(path, sha1, sha512, lastModifiedNanos, size, fileKey, validatedAtNanos);
	}

	@Override
	protected boolean belongsTo(CachedSha512 record, String key) {
		return key.equals(record.path());
	}
}
