package pl.skidam.automodpack_core.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import io.airlift.compress.zstd.ZstdOutputStream;

/**
 * The content codings the wire speaks, in preference order: zstd first, gzip for middleboxes and older peers. The order
 * is the negotiation preference.
 */
public enum WireCodec {
	ZSTD("zstd") {
		@Override
		public OutputStream wrap(OutputStream sink) throws IOException {
			return new ZstdOutputStream(sink);
		}

		@Override
		public InputStream unwrap(InputStream source) throws IOException {
			// a pooled decoder: one stream per downloaded file would otherwise allocate a fresh ~400 KB decoder each time
			return ZstdDecoderPool.open(source);
		}
	},
	GZIP("gzip") {
		@Override
		public OutputStream wrap(OutputStream sink) throws IOException {
			return new GZIPOutputStream(sink);
		}

		@Override
		public InputStream unwrap(InputStream source) throws IOException {
			return new GZIPInputStream(source);
		}
	};

	private final String wireName;

	WireCodec(String wireName) {
		this.wireName = wireName;
	}

	public String wireName() {
		return wireName;
	}

	public abstract OutputStream wrap(OutputStream sink) throws IOException;

	public abstract InputStream unwrap(InputStream source) throws IOException;

	/** The names this end offers in Accept-Encoding, most preferred first. */
	public static String offeredEncodings() {
		return Arrays.stream(values()).map(WireCodec::wireName).collect(Collectors.joining(", "));
	}

	/**
	 * The Accept-Encoding value of a request. A range is cut from the coded representation (RFC 9110 §14.1.2) and cannot
	 * be written at its offset, so a ranged request accepts only identity; leaving the header out would accept any coding.
	 */
	public static String acceptEncoding(boolean ranged) {
		return ranged ? "identity" : offeredEncodings();
	}

	/**
	 * The single coding a response's {@code Content-Encoding} names; null means identity. An unknown coding or a
	 * chain is rejected instead of silently decoding only its first member.
	 */
	public static WireCodec responseCoding(String contentEncoding) throws IOException {
		if (isIdentity(contentEncoding)) return null;
		String value = contentEncoding.trim();
		if (value.indexOf(',') >= 0) throw new IOException("Unsupported Content-Encoding chain: " + value);
		String name = value.toLowerCase(Locale.ROOT);
		WireCodec codec = named(name);
		if (codec == null) throw new IOException("Unsupported Content-Encoding: " + value);
		return codec;
	}

	/** Whether a {@code Content-Encoding} value (null when absent) leaves the body uncoded. */
	public static boolean isIdentity(String contentEncoding) {
		return contentEncoding == null || contentEncoding.isBlank()
				|| "identity".equalsIgnoreCase(contentEncoding.trim());
	}

	/** The codec with this lower-case wire name, or null; {@code x-gzip} is gzip (RFC 9110 §8.4.1.3). */
	public static WireCodec named(String wireName) {
		if (wireName.equals("x-gzip")) return GZIP;
		for (WireCodec codec : values()) {
			if (codec.wireName.equals(wireName)) return codec;
		}
		return null;
	}

	/**
	 * The codec the header weighs highest, ours first among equals; null means identity, which wins only where the header
	 * weighs it above every codec. A {@code q} of zero, or one RFC 9110 §12.4.2 does not allow, excludes the coding.
	 */
	public static WireCodec negotiate(String acceptEncoding) {
		if (acceptEncoding == null) return null;
		WireCodec best = null;
		double bestQ = 0;
		double identityQ = 0;
		for (String token : acceptEncoding.split(",")) {
			String[] parameters = token.split(";");
			String name = parameters[0].trim().toLowerCase(Locale.ROOT);
			double q = quality(parameters);
			if (name.equals("identity")) identityQ = q;
			WireCodec codec = named(name);
			if (codec == null) continue;
			if (q > bestQ || q == bestQ && best != null && codec.ordinal() < best.ordinal()) {
				best = codec;
				bestQ = q;
			}
		}
		return identityQ > bestQ ? null : best;
	}

	private static double quality(String[] parameters) {
		for (int i = 1; i < parameters.length; i++) {
			String parameter = parameters[i].trim();
			if (!parameter.regionMatches(true, 0, "q=", 0, 2)) continue;
			try {
				double q = Double.parseDouble(parameter.substring(2));
				return q >= 0 && q <= 1 ? q : 0;
			} catch (NumberFormatException unparseable) {
				return 0;
			}
		}
		return 1;
	}
}
