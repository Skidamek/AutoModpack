package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.client.ManifestFetcher;
import pl.skidam.automodpack_core.client.ModpackSync;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ActivePointer;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The conditional and ranged client behavior over a real TLS server speaking the HTTP contract. */
class ContractFetchTest {
	private static final String MODPACK_ID = "abc1234";

	@TempDir
	Path temporaryDirectory;

	private TlsPeer server;

	@AfterEach
	void tearDown() throws Exception {
		if (server != null) server.close();
	}

	@Test
	void nullSecretSendsNoAuthorizationHeader(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.store.put("head", "head-document".getBytes(StandardCharsets.UTF_8));
			try (DownloadClient client = peer.client(null)) {
				TlsPeer.downloadDocument(client, "head", directory.resolve("head"));
			}
			assertNull(peer.firstAuthorization.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
		}
	}

	@Test
	void heldSecretAuthenticatesEveryRequest(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.requireAuth = true;
			peer.bearerSecret = "a-bearer-secret";
			peer.store.put("head", "head-document".getBytes(StandardCharsets.UTF_8));
			try (DownloadClient client = peer.client(peer.bearerSecret)) {
				TlsPeer.downloadDocument(client, "head", directory.resolve("head"));
			}
			assertEquals(
					"Bearer a-bearer-secret", peer.firstAuthorization.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
		}
	}

	@Test
	void missingSecretIsRejectedWith401WithoutARetry(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.requireAuth = true;
			peer.bearerSecret = "a-bearer-secret";
			peer.store.put("head", "head-document".getBytes(StandardCharsets.UTF_8));
			try (DownloadClient client = peer.client(null)) {
				var future = client.downloadDocument(
						"head".getBytes(StandardCharsets.UTF_8), directory.resolve("head"), null, (IntConsumer) null);
				var thrown = assertThrows(
						ExecutionException.class, () -> future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				Throwable cause = TlsPeer.rootCause(thrown);
				assertInstanceOf(HttpStatusException.class, cause);
				assertEquals(HttpStatusException.Verdict.UNAUTHORIZED, ((HttpStatusException) cause).verdict());
			}
			assertEquals(1, peer.requests.size());
		}
	}

	@Test
	void documentTapReceivesServedBody(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] payload = "{\"v\":1}".getBytes(StandardCharsets.UTF_8);
			peer.store.put("head", payload);
			ByteArrayOutputStream unconditionalTap = new ByteArrayOutputStream();
			ByteArrayOutputStream conditionalTap = new ByteArrayOutputStream();
			try (DownloadClient client = peer.client(null)) {
				client.downloadDocument("head".getBytes(StandardCharsets.UTF_8), null, null, unconditionalTap)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				client.downloadDocument(
						"head".getBytes(StandardCharsets.UTF_8), directory.resolve("head"),
						new PackTransport.DocumentConditional("0".repeat(40), null), conditionalTap)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
			}
			assertArrayEquals(payload, unconditionalTap.toByteArray());
			assertArrayEquals(payload, conditionalTap.toByteArray());
			assertArrayEquals(payload, Files.readAllBytes(directory.resolve("head")));
		}
	}

	@Test
	void cooperatingServerAnswersUnchangedForMatchingHeadAndJournal(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] head = "head-document".getBytes(StandardCharsets.UTF_8);
			byte[] journal = "journal-line\n".getBytes(StandardCharsets.UTF_8);
			peer.store.put("head", head);
			peer.store.put("journal", journal);
			try (DownloadClient client = peer.client("test-secret")) {
				var unchangedHead = client
						.downloadDocument(
								"head".getBytes(StandardCharsets.UTF_8), directory.resolve("head"),
								new PackTransport.DocumentConditional(HashUtils.sha1(head), null), (IntConsumer) null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertNull(unchangedHead.path());
				assertTrue(unchangedHead.unchanged());

				var unchangedJournal = client.downloadDocument(
						"journal".getBytes(StandardCharsets.UTF_8), directory.resolve("journal"),
						new PackTransport.DocumentConditional(HashUtils.sha1(journal), null), (IntConsumer) null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertNull(unchangedJournal.path());
				assertTrue(unchangedJournal.unchanged());
				assertFalse(Files.exists(directory.resolve("head")));
				assertFalse(Files.exists(directory.resolve("journal")));
			}
		}
	}

	@Test
	void staleDocumentStreamsAndStaysFetched(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] oldHead = "old-head-document".getBytes(StandardCharsets.UTF_8);
			byte[] newHead = "new-and-longer-head-document".getBytes(StandardCharsets.UTF_8);
			peer.store.put("head", oldHead);
			try (DownloadClient client = peer.client("test-secret")) {
				Path destination = directory.resolve("head");
				var first = client.downloadDocument(
						"head".getBytes(StandardCharsets.UTF_8), destination,
						new PackTransport.DocumentConditional(HashUtils.sha1(oldHead), null), (IntConsumer) null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertTrue(first.unchanged());

				peer.store.put("head", newHead);
				var second = client.downloadDocument(
						"head".getBytes(StandardCharsets.UTF_8), destination,
						new PackTransport.DocumentConditional(HashUtils.sha1(oldHead), null), (IntConsumer) null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertFalse(second.unchanged());
				assertEquals(destination, second.path());
				assertArrayEquals(newHead, Files.readAllBytes(destination));
			}
		}
	}

	@ParameterizedTest(name = "zstd={0}")
	@ValueSource(booleans = {false, true})
	void aHostIgnoringTheConditionIsReadThroughTheBodyHash(boolean compressed, @TempDir Path directory)
			throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.cooperate = false;
			peer.compressDocuments = compressed;
			byte[] head = "head-document-that-the-server-streams-anyway\n".repeat(8).getBytes(StandardCharsets.UTF_8);
			peer.store.put("head", head);
			try (DownloadClient client = peer.client("test-secret")) {
				Path destination = directory.resolve("head");
				var fetch = client
						.downloadDocument(
								"head".getBytes(StandardCharsets.UTF_8), destination,
								new PackTransport.DocumentConditional(HashUtils.sha1(head), null), (IntConsumer) null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertEquals(destination, fetch.path());
				assertTrue(fetch.unchanged(), "the decoded body hash still reads as unchanged");
				assertArrayEquals(head, Files.readAllBytes(destination));
			}
		}
	}

	private record EncodingCase(
			String name,
			boolean zstd,
			boolean gzip,
			boolean chunked,
			boolean delayFinal,
			boolean secondDocument) {}

	static Stream<EncodingCase> encodings() {
		return Stream.of(
				new EncodingCase("zstd", true, false, false, false, false),
				new EncodingCase("chunked zstd", true, false, true, false, true),
				new EncodingCase("gzip with a late terminator", false, true, true, true, true),
				new EncodingCase("identity host", false, false, false, false, false));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("encodings")
	void encodedDocumentsDecodeAndKeepTheConnectionAligned(EncodingCase encoding, @TempDir Path directory)
			throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.compressDocuments = encoding.zstd();
			peer.gzipDocuments = encoding.gzip();
			peer.chunkedDocuments = encoding.chunked();
			peer.delayFinalChunk = encoding.delayFinal();
			byte[] head = "a-repetitive-head-document-streamed-in-chunks\n".repeat(8).getBytes(StandardCharsets.UTF_8);
			byte[] journal = "a-repetitive-journal-document-streamed-in-chunks\n".repeat(8)
					.getBytes(StandardCharsets.UTF_8);
			peer.store.put("head", head);
			peer.store.put("journal", journal);
			try (DownloadClient client = peer.client("test-secret")) {
				Path headDestination = directory.resolve("head");
				TlsPeer.downloadDocument(client, "head", headDestination);
				assertArrayEquals(head, Files.readAllBytes(headDestination));
				assertTrue(peer.sawAcceptEncoding.get(), "the client offered what it could decode");
				assertEquals(encoding.zstd(), peer.lastResponseZstd.get());
				if (encoding.secondDocument()) {
					// The late terminator was proven on the head; the journal only proves the lane stays aligned, so it
					// need not pay the artificial delay a second time.
					peer.delayFinalChunk = false;
					// The second body rides the same connection: exact framing left the pipeline aligned behind it.
					Path journalDestination = directory.resolve("journal");
					TlsPeer.downloadDocument(client, "journal", journalDestination);
					assertArrayEquals(journal, Files.readAllBytes(journalDestination));
					assertEquals(1, peer.connections.get(), "both responses rode one connection");
				}
			}
		}
	}

	@Test
	void aDecodedDocumentBombPastTheTripwireIsRejected(@TempDir Path directory) throws Exception {
		for (String key : List.of("head", "journal")) {
			for (boolean zstd : new boolean[]{false, true}) {
				try (TlsPeer peer = new TlsPeer()) {
					peer.compressDocuments = zstd;
					peer.gzipDocuments = !zstd;
					byte[] bomb = new byte[HttpClientPool.MAX_BODY_BYTES + 1];
					peer.store.put(key, bomb);
					try (DownloadClient client = peer.client("test-secret")) {
						Path destination = directory.resolve(key + (zstd ? "-zstd" : "-gzip"));
						var future = client.downloadDocument(
								key.getBytes(StandardCharsets.UTF_8), destination, null, (IntConsumer) null);
						ExecutionException thrown = assertThrows(
								ExecutionException.class, () -> future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
						String message = TlsPeer.rootCause(thrown).getMessage();
						assertTrue(message.contains("document limit"), message);
						assertTrue(message.contains(String.valueOf(HttpClientPool.MAX_BODY_BYTES)), message);
					}
				}
			}
		}
	}

	@Test
	void objectRequestsAreNeverCompressed(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.compressDocuments = true;
			byte[] object = "object-bytes-that-would-compress-but-must-not".getBytes(StandardCharsets.UTF_8);
			String sha1 = HashUtils.sha1(object);
			peer.store.put(sha1, object);
			try (DownloadClient client = peer.client("test-secret")) {
				Path destination = directory.resolve("object");
				client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, object.length, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertArrayEquals(object, TlsPeer.assembledBytes(destination, object.length));
				assertFalse(peer.lastResponseZstd.get(), "objects stay identity so Range and resume stay trivial");
			}
		}
	}

	@Test
	void rangedRequestAppendsBehindTheStoredPartialAndPromotionVerifies(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[256 * 1024];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store.put(sha1, object);
			Path partial = directory.resolve("partial");
			Files.createDirectories(partial);
			Files.write(PartialResume.dataFile(partial), Arrays.copyOf(object, 100_000));
			try (DownloadClient client = peer.client("test-secret")) {
				client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), partial, object.length, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
			}
			Path assembled = directory.resolve("assembled.bin");
			PartialResume.assembleHashing(partial, assembled, object.length);
			assertArrayEquals(object, Files.readAllBytes(assembled));
			assertTrue(FileIntegrity.matches(assembled, object.length, sha1));
			Path storeFile = directory.resolve("object.bin");
			VerifiedFileTransfer.publish(
					VerifiedFileTransfer.Request.of(
							assembled, storeFile, object.length, sha1, VerifiedFileTransfer.How.MOVE,
							VerifiedFileTransfer.Collision.ALWAYS_REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE));
			assertTrue(Files.exists(storeFile));
		}
	}

	@Test
	void anUndeclaredBodyPastTheLimitFailsOnlyItsOwnRequest(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			// No Content-Length and no declared range: the guardrail must judge the body byte count itself.
			peer.chunkedObjects = true;
			byte[] object = "an-object-body-longer-than-the-guardrail-allows\n".repeat(8)
					.getBytes(StandardCharsets.UTF_8);
			byte[] head = "a-tiny-head-document\n".getBytes(StandardCharsets.UTF_8);
			String sha1 = HashUtils.sha1(object);
			peer.store.put(sha1, object);
			peer.store.put("head", head);
			try (DownloadClient client = peer.client("test-secret")) {
				var future = client.downloadSmallObject(
						sha1.getBytes(StandardCharsets.UTF_8), directory.resolve("oversize"), 64L, null);
				assertThrows(ExecutionException.class, () -> future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertTrue(TlsPeer.rootCause(future).getMessage().contains("byte limit"));
				// The frame drain kept the lane aligned behind the abandoned body.
				Path headDestination = directory.resolve("head");
				TlsPeer.downloadDocument(client, "head", headDestination);
				assertArrayEquals(head, Files.readAllBytes(headDestination));
				assertEquals(1, peer.connections.get());
			}
		}
	}

	@Test
	void rangedRequestPastObjectSizeReadsAsStaleRange(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = "tiny".getBytes(StandardCharsets.UTF_8);
			String sha1 = HashUtils.sha1(object);
			peer.store.put(sha1, object);
			Path destination = directory.resolve("partial");
			Files.createDirectories(destination);
			Files.write(PartialResume.dataFile(destination), new byte[32]);
			try (DownloadClient client = peer.client("test-secret")) {
				var future = client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, 64, null);
				assertThrows(ExecutionException.class, () -> future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				Throwable cause = TlsPeer.rootCause(future);
				assertInstanceOf(HttpStatusException.class, cause);
				assertEquals(HttpStatusException.Verdict.STALE_RANGE, ((HttpStatusException) cause).verdict());
			}
			assertEquals(
					32, Files.size(PartialResume.dataFile(destination)),
					"a read-only scan and a failed range keep the valid resume prefix");
		}
	}

	@Test
	void mismatchedResumeStartReadsAsStaleRange(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[256 * 1024];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store.put(sha1, object);
			Path partial = directory.resolve("partial");
			Files.createDirectories(partial);
			Files.write(PartialResume.dataFile(partial), Arrays.copyOf(object, 100_000));
			peer.lieAboutResumeStart = true;
			try (DownloadClient client = peer.client("test-secret")) {
				var future = client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), partial, object.length, null);
				assertThrows(ExecutionException.class, () -> future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				Throwable cause = TlsPeer.rootCause(future);
				assertInstanceOf(HttpStatusException.class, cause);
				assertEquals(HttpStatusException.Verdict.STALE_RANGE, ((HttpStatusException) cause).verdict());
			}
		}
	}

	@Test
	void redirectIsFollowedToTheTarget(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = "redirected-object-bytes".getBytes(StandardCharsets.UTF_8);
			String sha1 = HashUtils.sha1(object);
			peer.store.put(sha1, object);
			peer.redirects.put("/journal", "/objects/" + sha1);
			try (DownloadClient client = peer.client("test-secret")) {
				Path destination = directory.resolve("journal");
				var fetch = client
						.downloadDocument(
								"journal".getBytes(StandardCharsets.UTF_8), destination, null, (IntConsumer) null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertEquals(destination, fetch.path());
				assertFalse(fetch.unchanged());
				assertArrayEquals(object, Files.readAllBytes(destination));
			}
		}
	}

	@Test
	void anAbsoluteRedirectToTheSameHostIsFollowed(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = "redirected-object-bytes".getBytes(StandardCharsets.UTF_8);
			String sha1 = HashUtils.sha1(object);
			peer.store.put(sha1, object);
			try (DownloadClient client = peer.client("test-secret")) {
				peer.redirects.put("/head", "https://" + client.endpointHost + ":" + peer.port() + "/objects/" + sha1);
				Path destination = directory.resolve("head");
				TlsPeer.downloadDocument(client, "head", destination);
				assertArrayEquals(object, Files.readAllBytes(destination));
				peer.redirects.put("/head", "http://" + client.endpointHost + ":" + peer.port() + "/objects/" + sha1);
				var downgraded = client.downloadDocument(
						"head".getBytes(StandardCharsets.UTF_8), directory.resolve("plain"), null, (IntConsumer) null);
				assertThrows(ExecutionException.class, () -> downgraded.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
			}
		}
	}

	@Test
	void redirectPreservesTheRawPathAndQuery(@TempDir Path directory) throws Exception {
		byte[] object = "presigned-object-bytes".getBytes(StandardCharsets.UTF_8);
		String sha1 = HashUtils.sha1(object);
		String tokenized = "/cdn/" + sha1 + "/a%20b.jar?X-Amz-Signature=abc%2Fdef&Expires=1700000000";
		try (TlsPeer peer = new TlsPeer(request -> {
			if (request.path().equals("/objects/" + sha1)) {
				return TlsPeer.Response.status("302 Found", "Location: " + tokenized);
			}
			if (request.path().equals(tokenized)) return TlsPeer.Response.ok(object);
			return TlsPeer.Response.status("404 Not Found");
		})) {
			try (DownloadClient client = peer.client("test-secret")) {
				Path destination = directory.resolve("object");
				var future = client.downloadSmallObject(sha1.getBytes(StandardCharsets.UTF_8), destination, -1L, null);
				assertEquals(destination, future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertEquals(
						List.of("/objects/" + sha1, tokenized), peer.requests,
						"the redirect target keeps its raw path, its percent-escape, and its signature query");
				assertArrayEquals(object, Files.readAllBytes(destination));
			}
		}
	}

	@Test
	void crossHostAndCrlfRedirectsFailLoudly(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.redirects.put("/head", "https://cdn.example.com/head");
			try (DownloadClient client = peer.client("test-secret")) {
				var future = client.downloadDocument(
						"head".getBytes(StandardCharsets.UTF_8), directory.resolve("head"), null, (IntConsumer) null);
				var thrown = assertThrows(
						ExecutionException.class, () -> future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertTrue(
						TlsPeer.rootCause(thrown).getMessage().contains("Cross-host redirect"),
						String.valueOf(TlsPeer.rootCause(thrown)));
			}
			assertEquals(1, peer.requests.size(), "the cross-host target was never fetched");

			peer.requests.clear();
			peer.redirects.put("/head", "/head%0d%0aX-Injected:%201");
			try (DownloadClient client = peer.client("test-secret")) {
				var future = client.downloadDocument(
						"head".getBytes(StandardCharsets.UTF_8), directory.resolve("head"), null, (IntConsumer) null);
				var thrown = assertThrows(
						ExecutionException.class, () -> future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertTrue(
						TlsPeer.rootCause(thrown).getMessage().contains("CR, LF, or space"),
						String.valueOf(TlsPeer.rootCause(thrown)));
			}
		}
	}

	@Test
	void redirectLoopFailsAfterThreeHops(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.redirects.put("/head", "/head");
			try (DownloadClient client = peer.client("test-secret")) {
				var future = client.downloadDocument(
						"head".getBytes(StandardCharsets.UTF_8), directory.resolve("head"), null, (IntConsumer) null);
				assertThrows(ExecutionException.class, () -> future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
			}
			// Three re-issues follow the initial request; the fourth redirect answer fails the fetch.
			assertEquals(4, peer.requests.size());
		}
	}

	private record TransferEncodingCase(String token, boolean rejected) {}

	static Stream<TransferEncodingCase> transferEncodings() {
		// A coding must sit under a final chunked framing, and a chain of codings is never offered.
		return Stream.of(
				new TransferEncodingCase("gzip", true), new TransferEncodingCase("zstd", true),
				new TransferEncodingCase("chunked, zstd", true), new TransferEncodingCase("gzip, zstd, chunked", true),
				new TransferEncodingCase("br, chunked", true), new TransferEncodingCase("identity", false));
	}

	@ParameterizedTest(name = "Transfer-Encoding: {0}")
	@MethodSource("transferEncodings")
	void transferEncodingTokensFrameOrFail(TransferEncodingCase encoding, @TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] head = "head-document".getBytes(StandardCharsets.UTF_8);
			byte[] journal = "journal-document".getBytes(StandardCharsets.UTF_8);
			peer.store.put("head", head);
			peer.store.put("journal", journal);
			peer.extraTransferEncoding = encoding.token();
			try (DownloadClient client = peer.client("test-secret")) {
				var future = client.downloadDocument(
						"head".getBytes(StandardCharsets.UTF_8), directory.resolve("head"), null, (IntConsumer) null);
				if (encoding.rejected()) {
					var thrown = assertThrows(
							ExecutionException.class, () -> future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
					assertTrue(
							TlsPeer.rootCause(thrown).getMessage().contains("Transfer-Encoding"),
							String.valueOf(TlsPeer.rootCause(thrown)));
					return;
				}
				future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertArrayEquals(head, Files.readAllBytes(directory.resolve("head")));
				TlsPeer.downloadDocument(client, "journal", directory.resolve("journal"));
				assertArrayEquals(journal, Files.readAllBytes(directory.resolve("journal")));
				assertEquals(
						1, peer.connections.get(),
						"the identity token framed by Content-Length and both responses rode one connection");
			}
		}
	}

	@Test
	void aForeignEtagHostAnswersTheDualValidatorAndIsReplayed(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.foreignEtags = true;
			byte[] head = "head-document-for-a-foreign-etag-host".getBytes(StandardCharsets.UTF_8);
			peer.store.put("head", head);
			String sha1 = HashUtils.sha1(head);
			try (DownloadClient client = peer.client("test-secret")) {
				Path destination = directory.resolve("head");
				var first = client
						.downloadDocument(
								"head".getBytes(StandardCharsets.UTF_8), destination, null, (IntConsumer) null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertEquals(destination, first.path());
				assertEquals(TlsPeer.foreignEtag(head), first.etag());
				var second = client
						.downloadDocument(
								"head".getBytes(StandardCharsets.UTF_8), destination,
								new PackTransport.DocumentConditional(sha1, first.etag()), (IntConsumer) null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertNull(second.path());
				assertTrue(second.unchanged());
				assertArrayEquals(head, Files.readAllBytes(destination));
				assertEquals(List.of('"' + sha1 + "\", " + TlsPeer.foreignEtag(head)), peer.ifNoneMatchLog);
			}
		}
	}

	@Test
	void aThrottledObjectRetriesOnTheSameLaneWithoutKillingItsNeighbors(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			List<String> hashes = TlsPeer.storeObjects(peer, 2);
			peer.throttleNextObjectRequests(1, 1);
			try (DownloadClient client = peer.client("test-secret")) {
				var first = client.downloadObject(
						hashes.get(0).getBytes(StandardCharsets.UTF_8), directory.resolve("throttled"),
						peer.store().get(hashes.get(0)).length, null);
				var neighbor = client.downloadObject(
						hashes.get(1).getBytes(StandardCharsets.UTF_8), directory.resolve("neighbor"),
						peer.store().get(hashes.get(1)).length, null);
				assertArrayEquals(
						peer.store().get(hashes.get(0)),
						TlsPeer.assembledBytes(
								first.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS),
								peer.store().get(hashes.get(0)).length));
				assertArrayEquals(
						peer.store().get(hashes.get(1)),
						TlsPeer.assembledBytes(
								neighbor.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS),
								peer.store().get(hashes.get(1)).length));
			}
			assertEquals(
					1, peer.connections.get(),
					"the throttled take must wait and retry on the same lane, not open a fresh one");
		}
	}

	@Test
	void firstFetchInstallsTheHeadMirrorAndTheSecondFetchIsUnchanged() throws Exception {
		server = new TlsPeer();
		GroupManifest manifest = TestPacks.manifest("mirror chain test", "config/example.txt", "chain-content");
		GenerationJsons.HeadDocumentFields head = TestPacks.head(manifest);
		byte[] headBytes = seedKnownHead(server, manifest);
		ClientStorage storage = storage();
		var first = fetchServerPack(storage);
		assertTrue(first.successful(), () -> "first fetch failed: " + first.failure());
		assertTrue(
				Files.exists(storage.historyHeadFile(MODPACK_ID)),
				"The fetched head document must land in the installed mirror");
		assertEquals(
				new String(headBytes, StandardCharsets.UTF_8),
				Files.readString(storage.historyHeadFile(MODPACK_ID), StandardCharsets.UTF_8));
		storage.writeActiveState(new ActivePointer(PackDocument.fromFields(head), null));
		var second = ManifestFetcher
				.requestServerModpackContentAsync(storage, connectionInfo(), secret(), false, MODPACK_ID)
				.get(20, TimeUnit.SECONDS);
		assertTrue(second.successful(), () -> "second fetch failed: " + second.failure());
		assertEquals(head.contentToken, second.content().contentToken);
		assertEquals(head.policySha1, second.content().policySha1);
		assertEquals(
				new String(headBytes, StandardCharsets.UTF_8),
				Files.readString(storage.historyHeadFile(MODPACK_ID), StandardCharsets.UTF_8));
	}

	@Test
	void aStoredRouteFetchReturnsItsHeadAndOneTransferSession() throws Exception {
		server = new TlsPeer();
		GroupManifest manifest = TestPacks.manifest("stored route test", "config/example.txt", "chain-content");
		GenerationJsons.HeadDocumentFields head = TestPacks.head(manifest);
		server.store.put("head", ConfigTools.GSON.toJson(head).getBytes(StandardCharsets.UTF_8));
		server.store.put("journal", journalBytes(head.contentToken, manifest));
		ClientStorage storage = storage();
		ModpackSync sync = new ModpackSync(storage, TestEnvironment.noopLoader());
		ModpackSync.Seeded seeded = new ModpackSync.Seeded(connectionInfo(), secret());
		try (ModpackSync.Fetched first = sync.fetch(seeded, MODPACK_ID, false)) {
			assertEquals(head.contentToken, first.fields().contentToken);
			assertNotNull(first.transport(), "the fetched head keeps the transfer session that serves its objects");
		}
		assertTrue(Files.exists(storage.historyHeadFile(MODPACK_ID)));
		storage.writeActiveState(new ActivePointer(PackDocument.fromFields(head), null));
		int afterFirst = server.requests.size();
		try (ModpackSync.Fetched second = sync.fetch(seeded, MODPACK_ID, false)) {
			assertEquals(head.contentToken, second.fields().contentToken);
			assertNotNull(second.transport());
		}
		assertEquals(
				afterFirst + 3, server.requests.size(),
				"a stored route recheck makes one signature probe, one conditional head request and one pipelined journal fetch");
	}

	@Test
	void aNotesOnlyJournalChangeIsFetchedWhileHeadIsUnchanged() throws Exception {
		server = new TlsPeer();
		GroupManifest manifest = TestPacks.manifest("notes caption", "config/example.txt", "chain-content");
		GenerationJsons.HeadDocumentFields head = TestPacks.head(manifest);
		byte[] headBytes = seedKnownHead(server, manifest);
		ClientStorage storage = storage();
		var first = fetchServerPack(storage);
		assertTrue(first.successful(), () -> "first fetch failed: " + first.failure());
		storage.writeActiveState(new ActivePointer(PackDocument.fromFields(head), null));
		assertEquals("First", Journal.openComplete(storage.historyJournalFile(MODPACK_ID)).head().notes());
		server.store.put("journal", journalBytes(head.contentToken, manifest, "Captioned later"));
		var second = ManifestFetcher
				.requestServerModpackContentAsync(storage, connectionInfo(), secret(), false, MODPACK_ID)
				.get(20, TimeUnit.SECONDS);
		assertTrue(second.successful(), () -> "second fetch failed: " + second.failure());
		assertEquals(head.contentToken, second.content().contentToken);
		assertEquals(
				new String(headBytes, StandardCharsets.UTF_8),
				Files.readString(storage.historyHeadFile(MODPACK_ID), StandardCharsets.UTF_8));
		assertEquals("Captioned later", Journal.openComplete(storage.historyJournalFile(MODPACK_ID)).head().notes());
	}

	@Test
	void aVouchedRecheckSurvivesACloseFramedHost() throws Exception {
		server = new TlsPeer();
		GroupManifest manifest = TestPacks.manifest("close framed recheck", "config/example.txt", "chain-content");
		GenerationJsons.HeadDocumentFields head = TestPacks.head(manifest);
		byte[] headBytes = seedKnownHead(server, manifest);
		ClientStorage storage = storage();
		var first = fetchServerPack(storage);
		assertTrue(first.successful(), () -> "first fetch failed: " + first.failure());
		assertTrue(
				Files.exists(storage.historyHeadFile(MODPACK_ID)),
				"the first fetch must install the vouching head mirror");
		storage.writeActiveState(new ActivePointer(PackDocument.fromFields(head), null));
		// The re-check vouches and pipelines the journal behind the head; the host close-frames every document, so the
		// head's body ends at EOF and spends the lane - the pipelined journal response never parses. One fresh-lane
		// retry must recover the re-check instead of failing the whole manifest fetch forever.
		server.cooperate = false;
		server.closeFramedDocuments = true;
		var second = ManifestFetcher
				.requestServerModpackContentAsync(storage, connectionInfo(), secret(), false, MODPACK_ID)
				.get(20, TimeUnit.SECONDS);
		assertTrue(second.successful(), () -> "vouched re-check failed: " + second.failure());
		assertEquals(head.contentToken, second.content().contentToken);
		assertEquals(
				new String(headBytes, StandardCharsets.UTF_8),
				Files.readString(storage.historyHeadFile(MODPACK_ID), StandardCharsets.UTF_8));
	}

	@Test
	void aForeignEtagHostCachesValidatorsAndUnchangedSyncsStayCheap() throws Exception {
		server = new TlsPeer();
		server.foreignEtags = true;
		GroupManifest manifest = TestPacks.manifest("foreign etag test", "config/example.txt", "chain-content");
		GenerationJsons.HeadDocumentFields head = TestPacks.head(manifest);
		byte[] headBytes = seedKnownHead(server, manifest);
		ClientStorage storage = storage();
		var first = fetchServerPack(storage);
		assertTrue(first.successful(), () -> "first fetch failed: " + first.failure());
		storage.writeActiveState(new ActivePointer(PackDocument.fromFields(head), null));
		int afterFirst = server.requests.size();
		var second = ManifestFetcher
				.requestServerModpackContentAsync(storage, connectionInfo(), secret(), false, MODPACK_ID)
				.get(20, TimeUnit.SECONDS);
		assertTrue(second.successful(), () -> "second fetch failed: " + second.failure());
		assertEquals(
				new String(headBytes, StandardCharsets.UTF_8), Files.readString(storage.historyHeadFile(MODPACK_ID)));
		assertEquals(
				afterFirst + 3, server.requests.size(),
				"requests=" + server.requests + " ifnm=" + server.ifNoneMatchLog);
		assertTrue(
				server.ifNoneMatchLog.stream().anyMatch(value -> value.contains(TlsPeer.foreignEtag(headBytes))),
				"the replayed foreign etag must ride the dual validator");
		assertTrue(
				server.ifNoneMatchLog.stream().allMatch(value -> value.startsWith("\"") && value.contains("\", \"")),
				"every conditional request carries the sha1 first and the host etag behind it");

		GroupManifest updated = TestPacks.manifest("foreign etag test", "config/example.txt", "changed-content");
		GenerationJsons.HeadDocumentFields newHead = TestPacks.head(updated);
		byte[] newHeadBytes = ConfigTools.GSON.toJson(newHead).getBytes(StandardCharsets.UTF_8);
		byte[] newJournalBytes = journalBytes(newHead.contentToken, updated);
		server.store.put("head", newHeadBytes);
		server.store.put("journal", newJournalBytes);
		int afterSecond = server.requests.size();
		var third = ManifestFetcher
				.requestServerModpackContentAsync(storage, connectionInfo(), secret(), false, MODPACK_ID)
				.get(20, TimeUnit.SECONDS);
		assertTrue(third.successful(), () -> "third fetch failed: " + third.failure());
		assertEquals(
				new String(newHeadBytes, StandardCharsets.UTF_8),
				Files.readString(storage.historyHeadFile(MODPACK_ID)));
		assertEquals(afterSecond + 3, server.requests.size(), "a changed generation must be served, not 304'd");
		storage.writeActiveState(new ActivePointer(PackDocument.fromFields(newHead), null));
		int afterThird = server.requests.size();
		var fourth = ManifestFetcher
				.requestServerModpackContentAsync(storage, connectionInfo(), secret(), false, MODPACK_ID)
				.get(20, TimeUnit.SECONDS);
		assertTrue(fourth.successful(), () -> "fourth fetch failed: " + fourth.failure());
		assertEquals(afterThird + 3, server.requests.size());
		var lastTwo = server.ifNoneMatchLog.subList(server.ifNoneMatchLog.size() - 2, server.ifNoneMatchLog.size());
		assertTrue(
				lastTwo.get(0).contains(TlsPeer.foreignEtag(newHeadBytes)),
				"head validator must be the new generation's etag");
		assertTrue(
				lastTwo.get(1).contains(TlsPeer.foreignEtag(newJournalBytes)),
				"journal validator must be the new generation's etag");
	}

	private byte[] seedKnownHead(TlsPeer peer, GroupManifest manifest) throws IOException {
		GenerationJsons.HeadDocumentFields head = TestPacks.head(manifest);
		byte[] headBytes = ConfigTools.GSON.toJson(head).getBytes(StandardCharsets.UTF_8);
		peer.store.put("head", headBytes);
		peer.store.put("journal", journalBytes(head.contentToken, manifest));
		return headBytes;
	}

	private ManifestFetcher.ManifestFetchResult fetchServerPack(ClientStorage storage) throws Exception {
		return ManifestFetcher.requestServerModpackContentAsync(storage, connectionInfo(), secret(), false, MODPACK_ID)
				.get(20, TimeUnit.SECONDS);
	}

	private byte[] journalBytes(String headToken, GroupManifest manifest) throws IOException {
		return journalBytes(headToken, manifest, "First");
	}

	private byte[] journalBytes(String headToken, GroupManifest manifest, String notes) throws IOException {
		Path file = Files.createTempFile(temporaryDirectory, "journal-", ".jsonl");
		Journal journal = Journal.open(file);
		journal.append(
				new JournalEntry(
						1, headToken,
						HashUtils.sha1(ConfigTools.GSON.toJson(manifest.toFields()).getBytes(StandardCharsets.UTF_8)),
						TestPacks.CREATED, notes, JournalEntry.NO_RESTORE,
						List.of(JournalEntry.Change.added("config/example.txt", headToken, 1))));
		byte[] bytes = Files.readAllBytes(file);
		Files.delete(file);
		return bytes;
	}

	private ClientStorage storage() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		Files.createDirectories(storage.modsDirectory());
		return storage;
	}

	private ConnectionJsons.ConnectionInfo connectionInfo() {
		return server.pinnedConnectionInfo();
	}

	private Secrets.Secret secret() {
		byte[] bytes = new byte[32];
		new SecureRandom().nextBytes(bytes);
		return new Secrets.Secret(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), 0L);
	}
}
