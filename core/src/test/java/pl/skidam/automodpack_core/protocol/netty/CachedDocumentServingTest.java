package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.netty.channel.embedded.EmbeddedChannel;

import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.protocol.ContractRoutes;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The reserved documents are served from the generation snapshot, not the filesystem. */
class CachedDocumentServingTest extends HttpContractFixtures {
	@Test
	void reservedDocumentsServeEveryFormAfterTheirFilesDisappear() throws Exception {
		Fixture fixture = fixture();
		byte[] head = Files.readAllBytes(fixture.headPath());
		byte[] journal = Files.readAllBytes(fixture.journalPath());
		Files.delete(fixture.headPath());
		Files.delete(fixture.journalPath());

		EmbeddedChannel channel = channel();
		for (int repeat = 0; repeat < 3; repeat++) {
			assertDocument(channel, "/head", head);
			assertDocument(channel, "/journal", journal);
		}
		assertTrue(channel.isOpen());
	}

	@Test
	void aGenerationSwapReplacesTheCachedDocumentBytes() throws Exception {
		GenerationStore store = store();
		GenerationStore.Publication first = publish(store, "first");
		server = hosted(store, first);
		Path headPath = server.getPath(GenerationHosting.HEAD_DOCUMENT_KEY).orElseThrow();
		Path journalPath = server.getPath(GenerationHosting.JOURNAL_KEY).orElseThrow();
		byte[] firstHead = Files.readAllBytes(headPath);
		byte[] firstJournal = Files.readAllBytes(journalPath);

		EmbeddedChannel channel = channel();
		assertArrayEquals(firstHead, bodyOf(exchangeBytes(channel, request("/head"))));
		assertArrayEquals(firstJournal, bodyOf(exchangeBytes(channel, request("/journal"))));

		GenerationStore.Publication second = publish(store, "second");
		server.replacePaths(second.hostingPaths());
		byte[] secondHead = Files.readAllBytes(headPath);
		byte[] secondJournal = Files.readAllBytes(journalPath);
		assertFalse(Arrays.equals(firstHead, secondHead), "a publish changes the projection");
		assertFalse(Arrays.equals(firstJournal, secondJournal), "a publish appends the journal");
		assertArrayEquals(secondHead, bodyOf(exchangeBytes(channel, request("/head"))));
		assertArrayEquals(secondJournal, bodyOf(exchangeBytes(channel, request("/journal"))));

		byte[] stale = exchangeBytes(channel, request("/head", "If-None-Match: \"" + HashUtils.sha1(firstHead) + "\""));
		assertTrue(headOf(stale).startsWith("HTTP/1.1 200 OK\r\n"), headOf(stale));
		assertArrayEquals(secondHead, bodyOf(stale));
		String fresh = exchange(channel, request("/head", "If-None-Match: \"" + HashUtils.sha1(secondHead) + "\""));
		assertTrue(fresh.startsWith("HTTP/1.1 304 Not Modified\r\n"), fresh);

		Files.delete(headPath);
		Files.delete(journalPath);
		assertArrayEquals(secondHead, bodyOf(exchangeBytes(channel, request("/head"))));
		assertArrayEquals(secondJournal, bodyOf(exchangeBytes(channel, request("/journal"))));
	}

	@Test
	void anUnreadableHostedDocumentFailsTheSwapAndKeepsThePreviousGeneration() throws Exception {
		Fixture fixture = fixture();
		byte[] head = Files.readAllBytes(fixture.headPath());
		byte[] journal = Files.readAllBytes(fixture.journalPath());
		GenerationHosting broken = new GenerationHosting(
				Map.of(
						GenerationHosting.HEAD_DOCUMENT_KEY, fixture.headPath(), GenerationHosting.JOURNAL_KEY,
						fixture.journalPath()));
		Files.delete(fixture.journalPath());

		IllegalStateException failure = assertThrows(IllegalStateException.class, () -> server.replacePaths(broken));
		assertTrue(failure.getMessage().contains("journal"), failure.getMessage());

		EmbeddedChannel channel = channel();
		assertArrayEquals(
				head, bodyOf(exchangeBytes(channel, request("/head"))),
				"the previous generation still serves its head");
		assertArrayEquals(
				journal, bodyOf(exchangeBytes(channel, request("/journal"))),
				"the previous generation still serves its journal");
	}

	@Test
	void anUnchangedSourceFingerprintReusesTheCachedDocumentsAndSignatureAcrossSwaps() throws Exception {
		Fixture fixture = fixture();
		CachedDocument head = server.document(GenerationHosting.HEAD_DOCUMENT_KEY);
		CachedDocument journal = server.document(GenerationHosting.JOURNAL_KEY);
		CachedDocument signature = server.document(ContractRoutes.HEAD_SIGNATURE_KEY);
		assertNotNull(head);
		assertNotNull(journal);
		assertNotNull(signature);

		Map<String, Path> paths = new HashMap<>();
		paths.put(GenerationHosting.HEAD_DOCUMENT_KEY, fixture.headPath());
		paths.put(GenerationHosting.JOURNAL_KEY, fixture.journalPath());
		paths.put(fixture.objectHash(), server.hosted(fixture.objectHash()).orElseThrow().file());
		server.replacePaths(new GenerationHosting(paths));
		assertSame(head, server.document(GenerationHosting.HEAD_DOCUMENT_KEY));
		assertSame(journal, server.document(GenerationHosting.JOURNAL_KEY));
		assertSame(signature, server.document(ContractRoutes.HEAD_SIGNATURE_KEY));

		byte[] changed = "{\"changed\":true}\n".getBytes(StandardCharsets.UTF_8);
		Files.write(fixture.headPath(), changed);
		server.replacePaths(new GenerationHosting(paths));
		assertNotSame(head, server.document(GenerationHosting.HEAD_DOCUMENT_KEY));
		assertSame(journal, server.document(GenerationHosting.JOURNAL_KEY));
		assertArrayEquals(changed, bodyOf(exchangeBytes(channel(), request("/head"))));
	}

	@Test
	void aSameSizeRewriteWithTheSameTimestampReplacesTheCachedHeadDocument() throws Exception {
		Fixture fixture = fixture();
		Path headPath = fixture.headPath();
		byte[] original = Files.readAllBytes(headPath);
		byte[] first = original.clone();
		first[0] = (byte) (first[0] ^ 1);
		FileTime sharedStamp = FileTime.from(Instant.now().plusSeconds(3600));
		Files.write(headPath, first);
		Files.setLastModifiedTime(headPath, sharedStamp);

		Map<String, Path> paths = new HashMap<>();
		paths.put(GenerationHosting.HEAD_DOCUMENT_KEY, headPath);
		paths.put(GenerationHosting.JOURNAL_KEY, fixture.journalPath());
		paths.put(fixture.objectHash(), server.hosted(fixture.objectHash()).orElseThrow().file());
		server.replacePaths(new GenerationHosting(paths));
		assertArrayEquals(first, bodyOf(exchangeBytes(channel(), request("/head"))));

		byte[] second = first.clone();
		second[second.length - 1] ^= 1;
		Files.write(headPath, second);
		Files.setLastModifiedTime(headPath, sharedStamp);
		server.replacePaths(new GenerationHosting(paths));
		assertArrayEquals(second, bodyOf(exchangeBytes(channel(), request("/head"))));
	}

	private static void assertDocument(EmbeddedChannel channel, String target, byte[] raw) throws Exception {
		byte[] identity = exchangeBytes(channel, request(target));
		String identityHead = headOf(identity);
		assertTrue(identityHead.startsWith("HTTP/1.1 200 OK\r\n"), identityHead);
		assertTrue(identityHead.contains("Content-Length: " + raw.length + "\r\n"), identityHead);
		assertFalse(identityHead.contains("Content-Encoding"), identityHead);
		assertTrue(identityHead.contains("Vary: Accept-Encoding\r\n"), identityHead);
		assertArrayEquals(raw, bodyOf(identity));

		byte[] zstd = exchangeBytes(channel, request(target, "Accept-Encoding: zstd"));
		String zstdHead = headOf(zstd);
		assertTrue(zstdHead.contains("Content-Encoding: zstd\r\n"), zstdHead);
		assertTrue(zstdHead.contains("Vary: Accept-Encoding\r\n"), zstdHead);
		assertTrue(zstdHead.contains("Transfer-Encoding: chunked\r\n"), zstdHead);
		assertFalse(zstdHead.contains("Content-Length"), zstdHead);
		assertArrayEquals(raw, zstdDecode(deframe(zstd)));

		byte[] gzip = exchangeBytes(channel, request(target, "Accept-Encoding: gzip"));
		String gzipHead = headOf(gzip);
		assertTrue(gzipHead.contains("Content-Encoding: gzip\r\n"), gzipHead);
		assertTrue(gzipHead.contains("Vary: Accept-Encoding\r\n"), gzipHead);
		assertArrayEquals(raw, gunzip(deframe(gzip)));

		String etag = HashUtils.sha1(raw);
		String notModified = exchange(channel, request(target, "If-None-Match: \"" + etag + "\""));
		assertTrue(notModified.startsWith("HTTP/1.1 304 Not Modified\r\n"), notModified);
		assertTrue(notModified.contains("ETag: \"" + etag + "\"\r\n"), notModified);
		assertFalse(notModified.contains("Content-Length"), notModified);
		assertEquals("", bodyOf(notModified));

		byte[] ranged = exchangeBytes(channel, request(target, "Range: bytes=2-9"));
		String rangeHead = headOf(ranged);
		assertTrue(rangeHead.startsWith("HTTP/1.1 206 Partial Content\r\n"), rangeHead);
		assertTrue(rangeHead.contains("Content-Range: bytes 2-9/" + raw.length + "\r\n"), rangeHead);
		assertTrue(rangeHead.contains("Content-Length: 8\r\n"), rangeHead);
		assertArrayEquals(Arrays.copyOfRange(raw, 2, 10), bodyOf(ranged));

		String unsatisfiable = exchange(channel, request(target, "Range: bytes=" + raw.length + "-"));
		assertTrue(unsatisfiable.startsWith("HTTP/1.1 416 Range Not Satisfiable\r\n"), unsatisfiable);
		assertTrue(unsatisfiable.contains("Content-Range: bytes */" + raw.length + "\r\n"), unsatisfiable);
		assertEquals("", bodyOf(unsatisfiable));

		String head = exchange(channel, "HEAD " + target + " HTTP/1.1\r\nHost: contract.test\r\n\r\n");
		assertTrue(head.startsWith("HTTP/1.1 200 OK\r\n"), head);
		assertTrue(head.contains("Content-Length: " + raw.length + "\r\n"), head);
		assertEquals("", bodyOf(head));

		byte[] compressedHead = exchangeBytes(
				channel, "HEAD " + target + " HTTP/1.1\r\nHost: contract.test\r\nAccept-Encoding: zstd\r\n\r\n");
		String compressedHeadText = headOf(compressedHead);
		assertTrue(compressedHeadText.contains("Content-Encoding: zstd\r\n"), compressedHeadText);
		assertTrue(compressedHeadText.contains("Transfer-Encoding: chunked\r\n"), compressedHeadText);
		assertEquals(0, bodyOf(compressedHead).length);

		String rangedHead = exchange(
				channel, "HEAD " + target + " HTTP/1.1\r\nHost: contract.test\r\nRange: bytes=2-9\r\n\r\n");
		assertTrue(rangedHead.startsWith("HTTP/1.1 200 OK\r\n"), "Range is defined for GET alone: " + rangedHead);
		assertTrue(rangedHead.contains("Content-Length: " + raw.length + "\r\n"), rangedHead);
		assertEquals("", bodyOf(rangedHead));
	}
}
