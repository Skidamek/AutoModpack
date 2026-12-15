package pl.skidam.automodpack_core.protocol.netty;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.protocol.WireCodec;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * One reserved document in every form a request can serve: raw bytes, both negotiated codings, and its validator.
 * Built once when a generation is hosted, so a request never opens a file or runs a compressor.
 */
final class CachedDocument {
	private final byte[] raw;
	private final byte[] zstd;
	private final byte[] gzip;
	private final String etag;
	private final Path sourcePath;
	private final FileCache.FileFingerprint sourceFingerprint;

	private CachedDocument(byte[] raw, byte[] zstd, byte[] gzip, String etag, Path sourcePath,
			FileCache.FileFingerprint sourceFingerprint) {
		this.raw = raw;
		this.zstd = zstd;
		this.gzip = gzip;
		this.etag = etag;
		this.sourcePath = sourcePath;
		this.sourceFingerprint = sourceFingerprint;
	}

	static CachedDocument read(Path file) throws IOException {
		Path source = file.toAbsolutePath().normalize();
		FileCache.FileFingerprint before = FileCache.fingerprint(source);
		byte[] bytes = Files.readAllBytes(source);
		FileCache.FileFingerprint after = FileCache.fingerprint(source);
		// Every writer replaces these documents by atomic rename, so a new file identity proves new bytes without a clock.
		FileCache.FileFingerprint stable = before.equals(after) && before.fileKey() != null ? before : null;
		return of(bytes, source, stable);
	}

	static CachedDocument of(byte[] raw) throws IOException {
		return of(raw, null, null);
	}

	static CachedDocument of(byte[] raw, Path sourcePath, FileCache.FileFingerprint sourceFingerprint)
			throws IOException {
		return new CachedDocument(
				raw, compress(WireCodec.ZSTD, raw), compress(WireCodec.GZIP, raw), HashUtils.sha1(raw), sourcePath,
				sourceFingerprint);
	}

	/** Whether the source file still has the exact fingerprint, file identity included, the cached bytes were read from. */
	boolean matchesSource(Path file) {
		if (sourcePath == null || sourceFingerprint == null) return false;
		Path normalized = file.toAbsolutePath().normalize();
		if (!sourcePath.equals(normalized)) return false;
		try {
			FileCache.FileFingerprint current = FileCache.fingerprint(normalized);
			return sourceFingerprint.equals(current);
		} catch (IOException unreadable) {
			return false;
		}
	}

	byte[] raw() {
		return raw;
	}

	/** The full document in the negotiated coding; the raw bytes are identity. */
	byte[] encoded(WireCodec codec) {
		if (codec == WireCodec.ZSTD) return zstd;
		if (codec == WireCodec.GZIP) return gzip;
		return raw;
	}

	int length() {
		return raw.length;
	}

	String etag() {
		return etag;
	}

	private static byte[] compress(WireCodec codec, byte[] raw) throws IOException {
		ByteArrayOutputStream sink = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
		try (OutputStream encoder = codec.wrap(sink)) {
			encoder.write(raw);
		}
		return sink.toByteArray();
	}
}
