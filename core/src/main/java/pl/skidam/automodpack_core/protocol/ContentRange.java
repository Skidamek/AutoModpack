package pl.skidam.automodpack_core.protocol;

import java.io.IOException;

/**
 * One parsed {@code Content-Range: bytes <first>-<last>/<complete>} (RFC 9110 §14.4), the only reader of that header for
 * both download engines. {@code complete} is -1 when the server sent {@code *}.
 */
public record ContentRange(long first, long last, long complete) {
	private static final String UNIT = "bytes ";

	/** The parsed header; anything that is not one well-formed byte range is a broken peer. */
	public static ContentRange parse(String header) throws IOException {
		String spec = header.trim();
		int dash = spec.indexOf('-');
		int slash = spec.indexOf('/');
		try {
			if (!spec.regionMatches(true, 0, UNIT, 0, UNIT.length()) || dash < 0 || slash < dash) {
				throw new NumberFormatException();
			}
			long first = Long.parseLong(spec.substring(UNIT.length(), dash).trim());
			long last = Long.parseLong(spec.substring(dash + 1, slash).trim());
			String completeText = spec.substring(slash + 1).trim();
			long complete = "*".equals(completeText) ? -1 : Long.parseLong(completeText);
			if (first < 0 || last < first || complete < -1 || (complete >= 0 && last >= complete)) {
				throw new NumberFormatException();
			}
			return new ContentRange(first, last, complete);
		} catch (NumberFormatException e) {
			throw new IOException("Unparseable Content-Range: " + header);
		}
	}

	/**
	 * Judges a 206 by its headers, the one rule for both download engines: identity bytes from exactly {@code offset} to
	 * {@code endInclusive} of an object of {@code size} bytes. A negative end or size is unknown and not judged, and so
	 * is a {@code *} total, which RFC 9110 §14.4 allows. {@code declaredLength} is null when no Content-Length counts the
	 * range's own bytes. The coding is judged first, because it changes what every number in the header counts.
	 */
	public static void requirePartial(
			String contentRange,
			String contentEncoding,
			Long declaredLength,
			long offset,
			long endInclusive,
			long size,
			String label) throws IOException {
		if (!WireCodec.isIdentity(contentEncoding)) {
			throw RangeUnusableException.coded(label, contentEncoding.trim());
		}
		if (contentRange == null) throw HttpStatusException.staleResume(206);
		ContentRange range = parse(contentRange);
		if (range.first != offset) throw HttpStatusException.staleResume(206);
		if (size >= 0 && range.complete >= 0 && range.complete != size) {
			throw new ObjectSizeMismatchException(range.complete, size, label);
		}
		if (endInclusive >= 0 && range.last != endInclusive) {
			throw new IOException(
					"HTTP 206 for " + label + " ends at byte " + range.last + ", not the requested " + endInclusive);
		}
		long length = range.last - range.first + 1;
		if (declaredLength != null && declaredLength != length) {
			throw new IOException(
					"HTTP 206 for " + label + " declares " + declaredLength + " bytes for a " + length + "-byte range");
		}
	}
}
