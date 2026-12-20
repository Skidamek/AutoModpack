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
	 * RFC 9110 §14.4: validates that the parsed range belongs to an object of {@code expectedSize} (when known) and ends
	 * at {@code expectedEndInclusive} (when bounded).
	 */
	public void requireExactBounds(long expectedEndInclusive, long expectedSize, String label) throws IOException {
		if (expectedSize >= 0 && complete != expectedSize) {
			throw new ObjectSizeMismatchException(complete, expectedSize, label);
		}
		if (expectedEndInclusive >= 0 && last != expectedEndInclusive) {
			throw new IOException(
					"HTTP 206 for " + label + " ends at byte " + last + ", not the requested " + expectedEndInclusive);
		}
	}
}
