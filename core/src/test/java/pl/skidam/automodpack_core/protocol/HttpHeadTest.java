package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.Test;

/** The status-line rules of the shared head reader: a 1.0 host parses, interim heads skip, an upgrade and strangers fail. */
class HttpHeadTest {

	@Test
	void anHttp10StatusLineParsesAndIsExposedAsHttp10() throws Exception {
		HttpHead head = HttpHead.read(
				new ByteArrayInputStream(
						"HTTP/1.0 200 OK\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.UTF_8)));
		assertEquals(200, head.status());
		assertTrue(head.http10());
	}

	@Test
	void anHttp11StatusLineIsNotExposedAsHttp10() throws Exception {
		HttpHead head = HttpHead.read(
				new ByteArrayInputStream(
						"HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.UTF_8)));
		assertEquals(200, head.status());
		assertFalse(head.http10());
	}

	@Test
	void anInterimHeadIsSkippedAndTheRealHeadIsRead() throws Exception {
		String wire = "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n";
		HttpHead head = HttpHead.read(new ByteArrayInputStream(wire.getBytes(StandardCharsets.UTF_8)));
		assertEquals(200, head.status());
		assertFalse(head.http10());
		assertEquals("2", head.headerValue("content-length"));
	}

	@Test
	void aListHeaderSplitOverLinesKeepsEveryValue() throws Exception {
		String wire = "HTTP/1.1 200 OK\r\nConnection: close\r\nTransfer-Encoding: gzip\r\nConnection: TE\r\n"
				+ "Transfer-Encoding: chunked\r\n\r\n";
		HttpHead head = HttpHead.read(new ByteArrayInputStream(wire.getBytes(StandardCharsets.UTF_8)));
		assertEquals("close, TE", head.listValue("connection"));
		assertEquals("gzip, chunked", head.listValue("transfer-encoding"));
	}

	@Test
	void aProtocolUpgradeFailsLoudly() {
		assertThrows(
				IOException.class,
				() -> HttpHead.read(
						new ByteArrayInputStream(
								"HTTP/1.1 101 Switching Protocols\r\n\r\n".getBytes(StandardCharsets.UTF_8))));
	}

	@Test
	void aForeignStatusLineFailsLoudly() {
		assertThrows(
				IOException.class, () -> HttpHead
						.read(new ByteArrayInputStream("HTTP/2 200 OK\r\n\r\n".getBytes(StandardCharsets.UTF_8))));
	}

	@Test
	void loopedInterimHeadsExhaustTheLineBudget() {
		StringBuilder wire = new StringBuilder();
		for (int i = 0; i < 500; i++) wire.append("HTTP/1.1 103 Early Hints\r\n\r\n");
		assertThrows(
				IOException.class,
				() -> HttpHead.read(new ByteArrayInputStream(wire.toString().getBytes(StandardCharsets.UTF_8))));
	}

	@Test
	void aFoldedLineContinuesItsValueAndNamesNoField() throws Exception {
		HttpHead head = read("HTTP/1.1 200 OK\r\nX-Note: a\r\n Content-Length: 5\r\nETag: \"e\"\r\n\r\n");
		assertNull(head.headerValue("content-length"));
		assertEquals("a Content-Length: 5", head.headerValue("x-note"));
		assertEquals("\"e\"", head.headerValue("etag"));
		assertThrows(IOException.class, () -> read("HTTP/1.1 200 OK\r\n folded: 1\r\n\r\n"));
	}

	@Test
	void retryAfterTakesSecondsAndEveryHttpDateForm() {
		assertEquals(2000, NetworkTimings.parseRetryAfterMillis("2"));
		assertEquals(15_000, NetworkTimings.parseRetryAfterMillis("3600"));
		assertEquals(-1, NetworkTimings.parseRetryAfterMillis("-1"));
		assertEquals(-1, NetworkTimings.parseRetryAfterMillis("soon"));
		// The three examples of RFC 9110 §5.6.7 name one past instant.
		for (String past : List
				.of("Sun, 06 Nov 1994 08:49:37 GMT", "Sunday, 06-Nov-94 08:49:37 GMT", "Sun Nov  6 08:49:37 1994")) {
			assertEquals(0, NetworkTimings.parseRetryAfterMillis(past), past);
		}
		String soon = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.ENGLISH)
				.format(ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(8));
		long wait = NetworkTimings.parseRetryAfterMillis(soon);
		assertTrue(wait >= 5000 && wait <= 8000, soon + " -> " + wait);
	}

	private static HttpHead read(String head) throws IOException {
		return HttpHead.read(new ByteArrayInputStream(head.getBytes(StandardCharsets.US_ASCII)));
	}
}
