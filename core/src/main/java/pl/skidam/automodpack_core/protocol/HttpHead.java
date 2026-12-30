package pl.skidam.automodpack_core.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** One HTTP/1.x response head; a line past 8 KiB or 128 lines fails. */
record HttpHead(int status, boolean http10, List<Header> headers) {
	private static final int MAX_LINE_BYTES = 8 * 1024;
	private static final int MAX_LINES = 128;

	/** The last value of the given lower-cased header name, or null when absent. */
	String headerValue(String lowerName) {
		String value = null;
		for (Header header : headers) {
			if (header.name().equals(lowerName)) value = header.value();
		}
		return value;
	}

	/** The values of a header that is a list by its definition, which a sender may split over several lines (RFC 9110 5.3). */
	String listValue(String lowerName) {
		String value = null;
		for (Header header : headers) {
			if (header.name().equals(lowerName)) value = value == null ? header.value() : value + ", " + header.value();
		}
		return value;
	}

	static HttpHead read(InputStream in) throws IOException {
		int budget = MAX_LINES;
		while (true) {
			String statusLine = readLine(in);
			if (--budget < 0) throw new IOException("Response head exceeded " + MAX_LINES + " lines");
			if (!statusLine.startsWith("HTTP/1.1 ") && !statusLine.startsWith("HTTP/1.0 ")) {
				throw new IOException("Not an HTTP/1.1 response: " + statusLine);
			}
			boolean http10 = statusLine.startsWith("HTTP/1.0 ");
			int status;
			try {
				status = Integer.parseInt(statusLine.split(" ", 3)[1]);
			} catch (NumberFormatException | ArrayIndexOutOfBoundsException e) {
				throw new IOException("Unparseable HTTP status line: " + statusLine);
			}
			if (status == 101) throw new IOException("HTTP 101 protocol upgrade is not this wire: " + statusLine);
			if (status >= 100 && status < 200) {
				// RFC 9110 15.2: an interim head is never the response; drain its block inside the shared budget.
				for (String line; !(line = readLine(in)).isEmpty();) {
					if (--budget < 0) throw new IOException("Response head exceeded " + MAX_LINES + " lines");
				}
				continue;
			}
			List<Header> headers = new ArrayList<>();
			for (String line; !(line = readLine(in)).isEmpty();) {
				if (--budget < 0) throw new IOException("Response head exceeded " + MAX_LINES + " lines");
				if (line.charAt(0) == ' ' || line.charAt(0) == '\t') {
					// RFC 9112 5.2: a folded line continues the value before it and never names a field of its own.
					if (headers.isEmpty()) throw new IOException("Response head starts with a folded line");
					Header folded = headers.remove(headers.size() - 1);
					headers.add(new Header(folded.name(), (folded.value() + " " + line.trim()).trim()));
					continue;
				}
				int colon = line.indexOf(':');
				if (colon > 0) {
					headers.add(
							new Header(
									line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
									line.substring(colon + 1).trim()));
				}
			}
			return new HttpHead(status, http10, headers);
		}
	}

	/** One CRLF-terminated line; TLS already framed the records, so only a hostile peer can stretch one. */
	static String readLine(InputStream in) throws IOException {
		StringBuilder line = new StringBuilder(64);
		int previous = -1;
		while (true) {
			int read = in.read();
			if (read < 0) throw new IOException("Connection ended inside a response header");
			if (previous == '\r' && read == '\n') return line.substring(0, line.length() - 1);
			line.append((char) read);
			if (line.length() > MAX_LINE_BYTES) {
				throw new IOException("Response header line exceeded " + MAX_LINE_BYTES + " bytes");
			}
			previous = read;
		}
	}

	record Header(String name, String value) {}
}
