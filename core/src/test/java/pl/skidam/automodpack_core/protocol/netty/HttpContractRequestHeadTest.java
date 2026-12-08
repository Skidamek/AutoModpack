package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import org.junit.jupiter.api.Test;

/** The request head parser's field rules. */
class HttpContractRequestHeadTest extends HttpContractFixtures {
	@Test
	void theRequestHeadParseRejectsTheFieldRulesAndKeepsTheHonestHeads() {
		HttpContractHandler.RequestHead full = parse(
				"GET /head HTTP/1.1\r\nhost: h\r\nif-none-match: \"a\"\r\nrange: bytes=1-2\r\nauthorization: Bearer s\r\naccept-encoding: zstd\r\n");
		assertEquals("GET", full.method());
		assertEquals("/head", full.target());
		assertTrue(full.http11() && full.keepAlive(), "keep-alive defaults on for HTTP/1.1");
		assertEquals("\"a\"", full.ifNoneMatch());
		assertEquals("bytes=1-2", full.range());
		assertEquals("Bearer s", full.authorization());
		assertEquals("zstd", full.acceptEncoding());
		HttpContractHandler.RequestHead http10 = parse("GET /head HTTP/1.0\r\n");
		assertFalse(http10.http11(), "HTTP/1.0 predates the Host requirement");
		assertFalse(http10.keepAlive(), "keep-alive defaults off for HTTP/1.0");
		HttpContractHandler.RequestHead closed = parse("GET /head HTTP/1.1\r\nHost: h\r\nConnection: close\r\n");
		assertTrue(closed.http11() && !closed.keepAlive(), "the close token turns keep-alive off");
		for (String rejected : List.of(
				"GET /head HTTP/1.1\r\nHost: h\r\n continued\r\n", "GET /head HTTP/1.1\r\nHost : h\r\n",
				"GET /head HTTP/1.1\r\nHost: a\r\nHost: b\r\n", "GET /head HTTP/1.1\r\n")) {
			assertNull(parse(rejected), rejected);
		}
	}
}
