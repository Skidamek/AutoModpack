package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;

import pl.skidam.automodpack_core.auth.PlayerAccessSnapshot;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.auth.SecretsStore;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The hand-rolled HTTP/1.1 contract handler's routing, caching, ranges, compression and bearer gate. */
class HttpContractTest extends HttpContractFixtures {
	@Test
	void headAndJournalRoutesServeDocuments() throws Exception {
		Fixture fixture = fixture();
		String head = Files.readString(fixture.headPath(), StandardCharsets.UTF_8);
		byte[] headBytes = head.getBytes(StandardCharsets.UTF_8);
		EmbeddedChannel channel = channel();
		String response = exchange(channel, request("/head"));
		assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"), response);
		assertTrue(response.contains("Content-Length: " + headBytes.length + "\r\n"), response);
		assertTrue(response.contains("Content-Type: application/octet-stream\r\n"), response);
		assertTrue(response.contains("ETag: \"" + HashUtils.sha1(headBytes) + "\"\r\n"), response);
		assertEquals(head, bodyOf(response));
		String journal = exchange(channel, request("/journal"));
		assertTrue(journal.startsWith("HTTP/1.1 200 OK\r\n"), journal);
		assertEquals(Files.readString(fixture.journalPath(), StandardCharsets.UTF_8), bodyOf(journal));
		assertTrue(channel.isOpen());
	}

	@Test
	void objectRoutesNormalizeCaseAndRejectBadKeys() throws Exception {
		Fixture fixture = fixture();
		EmbeddedChannel channel = channel();
		String response = exchange(channel, request("/objects/" + fixture.objectHash().toUpperCase(Locale.ROOT)));
		assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"), response);
		assertTrue(response.contains("ETag: \"" + fixture.objectHash() + "\"\r\n"), response);
		assertEquals(fixture.objectContent(), bodyOf(response));
		for (String bad : List
				.of("/objects/zzzz", "/unknown", "/head/", "/head?v=2", "/waiting-music.ogg", "/headhttps://h")) {
			assertEquals("HTTP/1.1 404 Not Found", statusOf(exchange(channel, request(bad))), bad);
		}
		assertTrue(channel.isOpen());
	}

	@Test
	void nonGetPercentEncodingAndDeclaredBodiesAreRejected() throws Exception {
		fixture();
		EmbeddedChannel channel = channel();
		assertTrue(
				exchange(channel, "POST /head HTTP/1.1\r\nHost: contract.test\r\n\r\n")
						.startsWith("HTTP/1.1 405 Method Not Allowed\r\n"));
		assertTrue(channel.isOpen());
		assertTrue(exchange(channel, request("/head%2Fx")).startsWith("HTTP/1.1 400 Bad Request\r\n"));
		assertFalse(channel.isOpen());
		EmbeddedChannel smuggled = channel();
		String inner = request("/head");
		String body = "POST /head HTTP/1.1\r\nHost: contract.test\r\nContent-Length: " + inner.length() + "\r\n\r\n"
				+ inner;
		String response = exchange(smuggled, body);
		assertTrue(response.startsWith("HTTP/1.1 400 Bad Request\r\n"), response);
		assertEquals(
				1, response.split("HTTP/1.1 ", -1).length - 1, "exactly one response for the body-carrying request");
		assertFalse(smuggled.isOpen(), "the rejected request closes the connection");
	}

	@Test
	void ifNoneMatchReturnsNotModifiedOnMatchOnly() throws Exception {
		Fixture fixture = fixture();
		String etag = HashUtils.getHash(fixture.headPath());
		EmbeddedChannel channel = channel();
		for (String validator : List.of(
				"\"" + etag + "\"", etag, "W/\"" + etag + "\"", "\"" + "0".repeat(40) + "\", \"" + etag + "\"", "*")) {
			String response = exchange(channel, request("/head", "If-None-Match: " + validator));
			assertTrue(response.startsWith("HTTP/1.1 304 Not Modified\r\n"), validator + " -> " + response);
			assertEquals("", bodyOf(response));
		}
		String quoted = exchange(channel, request("/head", "If-None-Match: \"" + etag + "\""));
		assertTrue(quoted.contains("ETag: \"" + etag + "\"\r\n"), quoted);
		String mismatch = exchange(channel, request("/head", "If-None-Match: \"" + "0".repeat(40) + "\""));
		assertTrue(mismatch.startsWith("HTTP/1.1 200 OK\r\n"), mismatch);
		assertEquals(Files.readString(fixture.headPath(), StandardCharsets.UTF_8), bodyOf(mismatch));
	}

	@Test
	void rangesServeSlicesAndDegradeToFullBodies() throws Exception {
		Fixture fixture = fixture();
		byte[] headBytes = Files.readAllBytes(fixture.headPath());
		EmbeddedChannel channel = channel();
		String openEnded = exchange(channel, request("/head", "Range: bytes=7-"));
		assertTrue(openEnded.startsWith("HTTP/1.1 206 Partial Content\r\n"), openEnded);
		assertTrue(
				openEnded
						.contains("Content-Range: bytes 7-" + (headBytes.length - 1) + "/" + headBytes.length + "\r\n"),
				openEnded);
		assertTrue(openEnded.contains("Content-Length: " + (headBytes.length - 7) + "\r\n"), openEnded);
		assertEquals(new String(headBytes, 7, headBytes.length - 7, StandardCharsets.UTF_8), bodyOf(openEnded));
		String bounded = exchange(channel, request("/head", "Range: bytes=2-9"));
		assertTrue(bounded.startsWith("HTTP/1.1 206 Partial Content\r\n"), bounded);
		assertTrue(bounded.contains("Content-Range: bytes 2-9/" + headBytes.length + "\r\n"), bounded);
		assertEquals(new String(headBytes, 2, 8, StandardCharsets.UTF_8), bodyOf(bounded));
		String clamped = exchange(channel, request("/head", "Range: bytes=2-999999"));
		assertTrue(clamped.startsWith("HTTP/1.1 206 Partial Content\r\n"), clamped);
		assertTrue(
				clamped.contains("Content-Range: bytes 2-" + (headBytes.length - 1) + "/" + headBytes.length + "\r\n"),
				clamped);
		String unsatisfiable = exchange(channel, request("/head", "Range: bytes=" + headBytes.length + "-"));
		assertTrue(unsatisfiable.startsWith("HTTP/1.1 416 Range Not Satisfiable\r\n"), unsatisfiable);
		assertTrue(unsatisfiable.contains("Content-Range: bytes */" + headBytes.length + "\r\n"), unsatisfiable);
		assertEquals("", bodyOf(unsatisfiable));
		String suffix = exchange(channel, request("/head", "Range: bytes=-5"));
		assertTrue(suffix.startsWith("HTTP/1.1 206 Partial Content\r\n"), suffix);
		assertTrue(
				suffix.contains(
						"Content-Range: bytes " + (headBytes.length - 5) + "-" + (headBytes.length - 1) + "/"
								+ headBytes.length + "\r\n"),
				suffix);
		assertEquals(new String(headBytes, headBytes.length - 5, 5, StandardCharsets.UTF_8), bodyOf(suffix));
		String emptySuffix = exchange(channel, request("/head", "Range: bytes=-0"));
		assertTrue(emptySuffix.startsWith("HTTP/1.1 416 Range Not Satisfiable\r\n"), emptySuffix);
		for (String malformed : List
				.of("bytes=abc-", "bytes=-", "bytes=+1-2", "bytes=0-1,5-9", "bytes=9-2", "chunks=0-1")) {
			String full = exchange(channel, request("/head", "Range: " + malformed));
			assertTrue(full.startsWith("HTTP/1.1 200 OK\r\n"), malformed + " -> " + full);
			assertEquals(new String(headBytes, StandardCharsets.UTF_8), bodyOf(full));
		}
		assertTrue(channel.isOpen());
	}

	@Test
	void ifRangeHonorsTheRangeOnlyForTheCurrentStrongTag() throws Exception {
		Fixture fixture = fixture();
		byte[] headBytes = Files.readAllBytes(fixture.headPath());
		String etag = HashUtils.getHash(fixture.headPath());
		EmbeddedChannel channel = channel();
		String current = exchange(channel, request("/head", "Range: bytes=2-9", "If-Range: \"" + etag + "\""));
		assertTrue(current.startsWith("HTTP/1.1 206 Partial Content\r\n"), current);
		assertEquals(new String(headBytes, 2, 8, StandardCharsets.UTF_8), bodyOf(current));
		// A stale tag, a weak tag (If-Range compares strongly) and a date (no Last-Modified is sent) all mean the
		// client's partial may be of another version: the full body replaces it.
		for (String validator : List
				.of("\"" + "0".repeat(40) + "\"", "W/\"" + etag + "\"", "Sat, 29 Oct 1994 19:43:31 GMT")) {
			String full = exchange(channel, request("/head", "Range: bytes=2-9", "If-Range: " + validator));
			assertTrue(full.startsWith("HTTP/1.1 200 OK\r\n"), validator + " -> " + full);
			assertEquals(new String(headBytes, StandardCharsets.UTF_8), bodyOf(full));
		}
		String object = exchange(
				channel,
				request(
						"/objects/" + fixture.objectHash(), "Range: bytes=0-4",
						"If-Range: \"" + fixture.objectHash() + "\""));
		assertTrue(object.startsWith("HTTP/1.1 206 Partial Content\r\n"), object);
	}

	@Test
	void everySingleRangeSelectsExactlyTheBytesRfc9110Names() {
		// Exhaustive over small files: the parser must agree with the RFC's set definition of the selected bytes, and
		// a range is unsatisfiable exactly when that set is empty.
		for (int total = 0; total <= 6; total++) {
			for (int first = 0; first <= 8; first++) {
				for (int last = -1; last <= 8; last++) {
					String spec = first + "-" + (last < 0 ? "" : String.valueOf(last));
					if (last >= 0 && last < first) {
						assertNull(HttpContractHandler.parseRange("bytes=" + spec, total), spec);
						continue;
					}
					int selectedEnd = last < 0 ? total - 1 : Math.min(last, total - 1);
					assertSelects(spec, total, first, selectedEnd);
				}
			}
			for (int suffix = 0; suffix <= 8; suffix++) {
				assertSelects("-" + suffix, total, Math.max(0, total - suffix), suffix == 0 ? -1 : total - 1);
			}
		}
	}

	private static void assertSelects(String spec, int total, int start, int endInclusive) {
		HttpContractHandler.ByteRange range = HttpContractHandler.parseRange("bytes=" + spec, total);
		assertNotNull(range, spec);
		boolean empty = start > endInclusive;
		assertEquals(!empty, range.satisfiable(), spec + " of " + total);
		if (!empty) {
			assertEquals(start, range.start(), spec + " of " + total);
			assertEquals(endInclusive, range.endInclusive(), spec + " of " + total);
		}
	}

	@Test
	void documentsCompressForZstdClientsAndDecodeToIdentity() throws Exception {
		Fixture fixture = fixture();
		byte[] headBytes = Files.readAllBytes(fixture.headPath());
		EmbeddedChannel channel = channel();
		byte[] response = exchangeBytes(channel, request("/head", "Accept-Encoding: zstd"));
		String head = headOf(response);
		byte[] body = deframe(response);
		assertTrue(head.startsWith("HTTP/1.1 200 OK\r\n"), head);
		assertTrue(head.contains("Content-Encoding: zstd\r\n"), head);
		assertTrue(head.contains("Vary: Accept-Encoding\r\n"), head);
		assertTrue(head.contains("Transfer-Encoding: chunked\r\n"), head);
		assertFalse(head.contains("Content-Length"), head);
		assertArrayEquals(headBytes, zstdDecode(body));
		byte[] listed = exchangeBytes(channel, request("/head", "Accept-Encoding: gzip;q=1.0, identity;q=0.5, zstd"));
		assertTrue(headOf(listed).contains("Content-Encoding: zstd\r\n"), headOf(listed));
		byte[] gzipped = exchangeBytes(channel, request("/head", "Accept-Encoding: gzip"));
		assertTrue(headOf(gzipped).contains("Content-Encoding: gzip\r\n"), headOf(gzipped));
		assertArrayEquals(headBytes, gunzip(deframe(gzipped)));
		byte[] both = exchangeBytes(channel, request("/head", "Accept-Encoding: gzip, zstd"));
		assertTrue(headOf(both).contains("Content-Encoding: zstd\r\n"), headOf(both));
		byte[] object = exchangeBytes(channel, request("/objects/" + fixture.objectHash(), "Accept-Encoding: zstd"));
		assertTrue(headOf(object).contains("Content-Encoding: zstd\r\n"), headOf(object));
		assertArrayEquals(fixture.objectContent().getBytes(StandardCharsets.UTF_8), zstdDecode(deframe(object)));
		byte[] expectedRange = new byte[5];
		System.arraycopy(fixture.objectContent().getBytes(StandardCharsets.UTF_8), 0, expectedRange, 0, 5);
		// RFC 9110 counts Content-Range in the coded representation, so a range is only ever of the identity bytes: a
		// content-coding offer alone gets them plain, and only a TE offer compresses them, hop by hop.
		byte[] contentOffer = exchangeBytes(
				channel, request("/objects/" + fixture.objectHash(), "Accept-Encoding: zstd", "Range: bytes=0-4"));
		assertTrue(headOf(contentOffer).startsWith("HTTP/1.1 206 Partial Content\r\n"), headOf(contentOffer));
		assertFalse(headOf(contentOffer).contains("-Encoding: zstd"), headOf(contentOffer));
		assertArrayEquals(expectedRange, bodyOf(contentOffer));
		byte[] ranged = exchangeBytes(
				channel,
				request(
						"/objects/" + fixture.objectHash(), "Accept-Encoding: zstd", "TE: zstd", "Connection: TE",
						"Range: bytes=0-4"));
		assertTrue(headOf(ranged).startsWith("HTTP/1.1 206 Partial Content\r\n"), headOf(ranged));
		assertFalse(headOf(ranged).contains("Content-Encoding"), headOf(ranged));
		assertTrue(headOf(ranged).contains("Transfer-Encoding: zstd, chunked\r\n"), headOf(ranged));
		assertTrue(
				headOf(ranged).contains("Content-Range: bytes 0-4/" + fixture.objectContent().length() + "\r\n"),
				headOf(ranged));
		assertArrayEquals(expectedRange, zstdDecode(deframe(ranged)));
		// A TE offer wins on a whole body too, so the client learns whether its TE arrived.
		byte[] wholeOffer = exchangeBytes(
				channel, request("/head", "Accept-Encoding: zstd", "TE: zstd", "Connection: TE"));
		assertFalse(headOf(wholeOffer).contains("Content-Encoding"), headOf(wholeOffer));
		assertTrue(headOf(wholeOffer).contains("Transfer-Encoding: zstd, chunked\r\n"), headOf(wholeOffer));
		assertArrayEquals(headBytes, zstdDecode(deframe(wholeOffer)));
		byte[] plain = exchangeBytes(channel, request("/objects/" + fixture.objectHash()));
		assertFalse(headOf(plain).contains("Content-Encoding"), headOf(plain));
		assertArrayEquals(fixture.objectContent().getBytes(StandardCharsets.UTF_8), bodyOf(plain));
		assertTrue(channel.isOpen());
	}

	@Test
	void aNotModifiedAnswerStaysBodylessAndPlainDocumentsStayIdentity() throws Exception {
		Fixture fixture = fixture();
		String etag = HashUtils.getHash(fixture.headPath());
		EmbeddedChannel channel = channel();
		String response = exchange(
				channel, request("/head", "If-None-Match: \"" + etag + "\"", "Accept-Encoding: zstd"));
		assertTrue(response.startsWith("HTTP/1.1 304 Not Modified\r\n"), response);
		assertFalse(response.contains("Content-Encoding"), response);
		assertEquals("", bodyOf(response));
		String plain = exchange(channel, request("/head"));
		assertTrue(plain.startsWith("HTTP/1.1 200 OK\r\n"), plain);
		assertFalse(plain.contains("Content-Encoding"), plain);
		assertTrue(plain.contains("Vary: Accept-Encoding\r\n"), "a cache must not hand this to a coding client");
	}

	@Test
	void keepAliveServesSequentialRequestsAndCloseIsAnnounced() throws Exception {
		Fixture fixture = fixture();
		EmbeddedChannel channel = channel();
		String first = exchange(channel, request("/head", "Connection: keep-alive"));
		assertTrue(first.startsWith("HTTP/1.1 200 OK\r\n"), first);
		String second = exchange(channel, request("/objects/" + fixture.objectHash()));
		assertTrue(second.startsWith("HTTP/1.1 200 OK\r\n"), second);
		assertEquals(fixture.objectContent(), bodyOf(second));
		assertTrue(channel.isOpen());
		String closing = exchange(channel, request("/head", "Connection: close"));
		assertTrue(closing.startsWith("HTTP/1.1 200 OK\r\n"), closing);
		assertTrue(closing.contains("Connection: close\r\n"), closing);
		assertFalse(channel.isOpen());
		EmbeddedChannel negotiated = channel();
		byte[] compressedClose = exchangeBytes(
				negotiated, request("/head", "Accept-Encoding: zstd", "Connection: close"));
		assertTrue(headOf(compressedClose).contains("Transfer-Encoding: chunked\r\n"), headOf(compressedClose));
		assertTrue(headOf(compressedClose).contains("Connection: close\r\n"), headOf(compressedClose));
		assertFalse(negotiated.isOpen(), "a close-announced body ends the connection");
	}

	@Test
	void malformedHeaderLinesMissingHostAndDuplicatesAreBadRequests() throws Exception {
		fixture();
		for (String bad : List.of(
				"GET /head HTTP/1.1\r\nHost: contract.test\r\n X-Folded: continued\r\n\r\n",
				"GET /head HTTP/1.1\r\nHost : contract.test\r\n\r\n", "GET /head HTTP/1.1\r\nAccept: nothing\r\n\r\n",
				"GET /head HTTP/1.1\r\nHost: contract.test\r\nHost: contract.test\r\n\r\n",
				request("/head", "Range: bytes=0-1", "Range: bytes=2-3"), request("/head", "no field"),
				request("/head", "X-Bare: a\rb"), "GET /head HTTP/1.1\r\nHost: a/b\r\n\r\n", "NOT-HTTP AT ALL\r\n\r\n",
				request("/head").replace("HTTP/1.1", "HTTP/1.1  "))) {
			EmbeddedChannel channel = channel();
			assertTrue(exchange(channel, bad).startsWith("HTTP/1.1 400 Bad Request\r\n"), bad);
			assertFalse(channel.isOpen());
		}
		EmbeddedChannel http10NoHost = channel();
		assertTrue(exchange(http10NoHost, "GET /head HTTP/1.0\r\n\r\n").startsWith("HTTP/1.1 200 OK\r\n"));
		assertFalse(http10NoHost.isOpen());
	}

	@Test
	void http10GetsIdentityContentLengthWithoutTransferEncoding() throws Exception {
		Fixture fixture = fixture();
		EmbeddedChannel channel = channel();
		String response = exchange(
				channel, "GET /head HTTP/1.0\r\nHost: contract.test\r\nAccept-Encoding: zstd\r\n\r\n");
		assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"), response);
		assertTrue(response.contains("Content-Length: " + Files.size(fixture.headPath()) + "\r\n"), response);
		assertFalse(response.contains("Transfer-Encoding"), response);
		assertFalse(response.contains("Content-Encoding"), response);
		assertEquals(Files.readString(fixture.headPath(), StandardCharsets.UTF_8), bodyOf(response));
		assertFalse(channel.isOpen());
	}

	@Test
	void aZeroQualityEncodingIsNotNegotiated() throws Exception {
		Fixture fixture = fixture();
		EmbeddedChannel channel = channel();
		String response = exchange(channel, request("/objects/" + fixture.objectHash(), "Accept-Encoding: gzip;q=0"));
		assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"), response);
		assertFalse(response.contains("Content-Encoding"), response);
		assertTrue(response.contains("Content-Length: " + fixture.objectContent().length() + "\r\n"), response);
		assertEquals(fixture.objectContent(), bodyOf(response));
		assertTrue(channel.isOpen());
	}

	@Test
	void errorAndNotModifiedHeadsCarryTheRequiredFields() throws Exception {
		Fixture fixture = fixture();
		String etag = HashUtils.getHash(fixture.headPath());
		EmbeddedChannel channel = channel();
		String notAllowed = exchange(channel, "POST /head HTTP/1.1\r\nHost: contract.test\r\n\r\n");
		assertTrue(notAllowed.startsWith("HTTP/1.1 405 Method Not Allowed\r\n"), notAllowed);
		assertTrue(notAllowed.contains("Allow: GET, HEAD\r\n"), notAllowed);
		assertTrue(notAllowed.contains("Date: "), notAllowed);
		String notModified = exchange(channel, request("/head", "If-None-Match: \"" + etag + "\""));
		assertTrue(notModified.startsWith("HTTP/1.1 304 Not Modified\r\n"), notModified);
		assertFalse(notModified.contains("Content-Length"), notModified);
		assertEquals("", bodyOf(notModified));
	}

	@Test
	void aContentCodedAnswerNeverSharesTheStrongTagOfThePlainBytes() throws Exception {
		Fixture fixture = fixture();
		String strong = "ETag: \"" + fixture.objectHash() + "\"\r\n";
		String weak = "ETag: W/\"" + fixture.objectHash() + "\"\r\n";
		String object = "/objects/" + fixture.objectHash();
		EmbeddedChannel channel = channel();
		assertTrue(exchange(channel, request(object)).contains(strong));
		assertTrue(exchange(channel, request(object, "TE: zstd", "Connection: TE")).contains(strong));
		String coded = exchange(channel, request(object, "Accept-Encoding: gzip"));
		assertTrue(coded.contains(weak), coded);
		String revalidated = exchange(
				channel, request(object, "Accept-Encoding: gzip", "If-None-Match: W/\"" + fixture.objectHash() + "\""));
		assertTrue(revalidated.startsWith("HTTP/1.1 304 Not Modified\r\n") && revalidated.contains(weak), revalidated);
	}

	@Test
	void aTeWithoutItsConnectionOptionBelongsToAnotherHop() throws Exception {
		Fixture fixture = fixture();
		String response = exchange(channel(), request("/objects/" + fixture.objectHash(), "TE: zstd"));
		assertFalse(response.contains("Transfer-Encoding"), response);
		assertEquals(fixture.objectContent(), bodyOf(response));
	}

	@Test
	void requestsRfc9112AllowsAreServed() throws Exception {
		fixture();
		EmbeddedChannel channel = channel();
		for (String allowed : List.of(
				"\r\n" + request("/head"), "GET https://contract.test/head HTTP/1.1\r\nHost: contract.test\r\n\r\n",
				request("/head", "Content-Length: 0"), request("/head").replace("HTTP/1.1", "HTTP/1.2"),
				request("/head", "Range: bytes=0-99999999999999999999").replace("GET", "HEAD"))) {
			assertEquals("HTTP/1.1 200 OK", statusOf(exchange(channel, allowed)), allowed);
		}
		String clamped = exchange(channel, request("/head", "Range: bytes=0-99999999999999999999"));
		assertEquals("HTTP/1.1 206 Partial Content", statusOf(clamped));
		assertEquals(
				"HTTP/1.1 501 Not Implemented", statusOf(exchange(channel, request("/head").replace("GET", "BREW"))));
		assertTrue(channel.isOpen());
		assertEquals(
				"HTTP/1.1 505 HTTP Version Not Supported",
				statusOf(exchange(channel(), request("/head").replace("HTTP/1.1", "HTTP/2.0"))));
	}

	@Test
	void nothingAfterTheClosingResponseIsServed() throws Exception {
		fixture();
		EmbeddedChannel channel = channel();
		String response = exchange(channel, request("/head", "Connection: close") + request("/head"));
		assertEquals(1, response.split("HTTP/1.1 200", -1).length - 1, response);
		assertFalse(channel.isOpen());
	}

	@Test
	void notModifiedResponsesDoNotCountAsServedBytes() throws Exception {
		Fixture fixture = fixture();
		EmbeddedChannel channel = channel();
		String response = exchange(
				channel,
				request("/objects/" + fixture.objectHash(), "If-None-Match: \"" + fixture.objectHash() + "\""));
		assertTrue(response.startsWith("HTTP/1.1 304 Not Modified\r\n"), response);
		assertFalse(response.contains("Content-Length"), response);
		assertEquals("", bodyOf(response));
		ActivityTracker.Snapshot snapshot = server.activityTracker().snapshot(Map.of());
		assertEquals(1, snapshot.totalRequests());
		assertEquals(0, snapshot.totalBytes(), "a 304 sends no body, so it must not count as served bytes");
	}

	@Test
	void oversizedHeaderBlocksAndGarbageCloseTheConnection() throws Exception {
		fixture();
		EmbeddedChannel channel = channel();
		String oversized = exchange(channel, "GET /head HTTP/1.1\r\nX-Pad: " + "a".repeat(9000) + "\r\n");
		assertEquals("HTTP/1.1 431 Request Header Fields Too Large", statusOf(oversized));
		assertFalse(channel.isOpen());
		EmbeddedChannel garbage = channel();
		garbage.writeInbound(Unpooled.wrappedBuffer("NOT-HTTP AT ALL\r\n\r\n".getBytes(StandardCharsets.UTF_8)));
		garbage.runPendingTasks();
		assertFalse(garbage.isOpen());
	}

	@Test
	void bearerValidationIsOffByDefaultAndRejectsMissingMalformedAndUnknownSecrets() throws Exception {
		fixture();
		EmbeddedChannel open = channel();
		assertTrue(
				exchange(open, request("/head", "Authorization: Bearer not-a-secret"))
						.startsWith("HTTP/1.1 200 OK\r\n"));
		assertTrue(open.isOpen());
		ServerConfigStore.current().validateSecrets = true;
		List<String> rejected = List.of(
				request("/head"), request("/head", "Authorization: Basic dXNlcjpwYXNz"),
				request("/head", "Authorization: Bearer "),
				request("/head", "Authorization: Bearer " + Secrets.generateSecret().secret()));
		for (String bad : rejected) {
			EmbeddedChannel channel = channel();
			String response = exchange(channel, bad);
			assertTrue(response.startsWith("HTTP/1.1 401 Unauthorized\r\n"), response);
			assertTrue(response.contains("WWW-Authenticate: Bearer\r\n"), response);
			assertEquals("", bodyOf(response));
			assertFalse(channel.isOpen());
		}
		PlayerAccessSnapshot previousAccess = server.authorizationGate().accessSnapshot();
		server.publishPlayerAccess(new PlayerAccessSnapshot(true, Set.of(), Set.of()));
		String playerId = UUID.randomUUID().toString();
		var secret = SecretsStore.keepOrIssueHostSecret(playerId, null, "Test Player");
		try {
			EmbeddedChannel channel = channel();
			assertTrue(
					exchange(channel, request("/head", "Authorization: Bearer " + secret.secret()))
							.startsWith("HTTP/1.1 200 OK\r\n"));
			assertTrue(channel.isOpen());
		} finally {
			server.publishPlayerAccess(previousAccess);
			SecretsStore.removeHostSecret(playerId);
		}
	}
}
