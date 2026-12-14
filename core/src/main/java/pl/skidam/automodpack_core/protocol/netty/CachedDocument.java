package pl.skidam.automodpack_core.protocol.netty;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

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

	private CachedDocument(byte[] raw, byte[] zstd, byte[] gzip, String etag) {
		this.raw = raw;
		this.zstd = zstd;
		this.gzip = gzip;
		this.etag = etag;
	}

	static CachedDocument read(Path file) throws IOException {
		return of(Files.readAllBytes(file));
	}

	static CachedDocument of(byte[] raw) throws IOException {
		return new CachedDocument(
				raw, compress(WireCodec.ZSTD, raw), compress(WireCodec.GZIP, raw), HashUtils.sha1(raw));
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
