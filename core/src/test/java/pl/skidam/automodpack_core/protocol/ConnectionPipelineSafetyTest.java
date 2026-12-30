package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import pl.skidam.automodpack_core.utils.HashUtils;

/** The lane safety net: decoder return, zero-length framing, verdict locality and cooldown arithmetic. */
class ConnectionPipelineSafetyTest {

	@Test
	void aZstdResponseReturnsItsDecoderToTheIdlePool(@TempDir Path directory) throws Exception {
		List<InputStream> held = new ArrayList<>();
		try {
			// Empty the pool so the only decoder that can come back is the one this response borrowed.
			while (ZstdDecoderPool.idle() > 0) held.add(WireCodec.ZSTD.unwrap(new ByteArrayInputStream(new byte[0])));
			try (TlsPeer peer = new TlsPeer()) {
				peer.compressDocuments = true;
				byte[] document = "a zstd document the connection must decode".repeat(1000)
						.getBytes(StandardCharsets.UTF_8);
				String key = HashUtils.sha1(document);
				peer.store().put(key, document);
				try (DownloadClient client = peer.client("test-secret")) {
					TlsPeer.downloadDocument(client, key, directory.resolve("document"));
				}
				assertTrue(peer.lastResponseZstd.get(), "the peer must have answered zstd");
			}
			assertTrue(ZstdDecoderPool.idle() >= 1, "the response's decoder must return to the idle pool");
		} finally {
			for (InputStream stream : held) stream.close();
		}
	}

	@Test
	void aZeroLengthGzipBodyTerminatesImmediately(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer(
				request -> new TlsPeer.Response("200 OK", new byte[0], false, false, 0, "Content-Encoding: gzip"))) {
			String sha1 = HashUtils.sha1("zero-length-gzip".getBytes(StandardCharsets.UTF_8));
			try (Connection connection = peer.rawConnection("test-secret", () -> {})) {
				Path destination = directory.resolve("empty");
				CompletableFuture<Path> future = connection.sendDownloadFile(
						sha1.getBytes(StandardCharsets.UTF_8),
						Connection.ObjectTake.wholeObject(destination, null, -1L));
				assertEquals(destination, future.get(5, TimeUnit.SECONDS), "a zero-length body must not spin forever");
				assertEquals(0, Files.size(destination));
			}
		}
	}

	@ParameterizedTest
	@ValueSource(ints = {1, 2})
	void aLaneThatGetsNoThreadFailsItsRequestInsteadOfKeepingIt(int refusedLoop, @TempDir Path directory)
			throws Exception {
		AtomicInteger loops = new AtomicInteger();
		Executor outOfThreads = loop -> {
			if (loops.incrementAndGet() == refusedLoop) throw new Error("planted");
			DownloadClient.NET_EXECUTOR.execute(loop);
		};
		try (TlsPeer peer = new TlsPeer(request -> { throw new IllegalStateException("never answered"); });
				Connection connection = peer.rawConnection("test-secret", () -> {}, outOfThreads)) {
			CompletableFuture<Path> future = connection.sendDownloadFile(
					HashUtils.sha1(new byte[0]).getBytes(StandardCharsets.UTF_8),
					Connection.ObjectTake.wholeObject(directory.resolve("object"), null, -1L));
			ExecutionException thrown = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
			assertEquals("planted", TlsPeer.rootCause(thrown).getMessage());
		}
	}

	@ParameterizedTest
	@CsvSource({"3, true", "4, false", "+3, false", "'3,', false"})
	void aSecondContentLengthMayOnlyRepeatTheFirst(String second, boolean accepted, @TempDir Path directory)
			throws Exception {
		byte[] object = {1, 2, 3};
		try (TlsPeer peer = new TlsPeer(
				request -> new TlsPeer.Response("200 OK", object, false, false, 0, "Content-Length: " + second));
				Connection connection = peer.rawConnection("test-secret", () -> {})) {
			CompletableFuture<Path> future = connection.sendDownloadFile(
					HashUtils.sha1(object).getBytes(StandardCharsets.UTF_8),
					Connection.ObjectTake.wholeObject(directory.resolve("object"), null, -1L));
			if (accepted) future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
			else assertThrows(ExecutionException.class, () -> future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
		}
	}

	@Test
	void codingsNamedOnSeparateLinesAreRefusedAsAChain(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer(
				request -> new TlsPeer.Response(
						"200 OK", new byte[]{1, 2, 3}, false, false, 0,
						"Content-Encoding: gzip\r\nContent-Encoding: identity"));
				Connection connection = peer.rawConnection("test-secret", () -> {})) {
			CompletableFuture<Path> future = connection.sendDownloadFile(
					HashUtils.sha1(new byte[]{1, 2, 3}).getBytes(StandardCharsets.UTF_8),
					Connection.ObjectTake.wholeObject(directory.resolve("object"), null, -1L));
			ExecutionException thrown = assertThrows(
					ExecutionException.class, () -> future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
			assertTrue(TlsPeer.rootCause(thrown).getMessage().contains("Content-Encoding chain"), thrown.toString());
		}
	}

	@Test
	void aDeclaredLengthOfACodedBodyIsNotTheObjectsSize(@TempDir Path directory) throws Exception {
		byte[] object = "a repeated line a proxy compresses\n".repeat(500).getBytes(StandardCharsets.UTF_8);
		ByteArrayOutputStream wire = new ByteArrayOutputStream();
		try (GZIPOutputStream gzip = new GZIPOutputStream(wire)) {
			gzip.write(object);
		}
		byte[] sha1 = HashUtils.sha1(object).getBytes(StandardCharsets.UTF_8);
		try (TlsPeer peer = new TlsPeer(
				request -> new TlsPeer.Response(
						"200 OK", wire.toByteArray(), false, false, 0, "Content-Encoding: gzip"));
				Connection connection = peer.rawConnection("test-secret", () -> {})) {
			ByteArrayOutputStream decoded = new ByteArrayOutputStream();
			connection.sendDownloadFile(sha1, Connection.ObjectTake.openEnded(decoded, null, 0, object.length))
					.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
			assertArrayEquals(object, decoded.toByteArray());

			Path whole = directory.resolve("whole");
			connection
					.sendDownloadFile(
							sha1, Connection.ObjectTake.rangedSlice(whole, null, 0, object.length - 1, object.length))
					.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
			assertArrayEquals(object, Files.readAllBytes(whole));

			ExecutionException ignored = assertThrows(
					ExecutionException.class,
					() -> connection
							.sendDownloadFile(
									sha1,
									Connection.ObjectTake
											.rangedSlice(directory.resolve("part"), null, 0, 99, object.length))
							.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
			assertInstanceOf(RangeUnusableException.class, ignored.getCause());
		}
	}

	@Test
	void aStaleRangeFailsItsOwnRequestAndOnlyTransientlyItsSibling(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[256 * 1024];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			peer.lieAboutResumeStart = true;
			peer.expectPipeline(2);
			try (Connection connection = peer.rawConnection("test-secret", () -> {})) {
				CompletableFuture<Path> stale = connection.sendDownloadFile(
						sha1.getBytes(StandardCharsets.UTF_8),
						Connection.ObjectTake.rangedSlice(directory.resolve("stale"), null, 0, 99, object.length));
				CompletableFuture<Path> sibling = connection.sendDownloadFile(
						sha1.getBytes(StandardCharsets.UTF_8),
						Connection.ObjectTake.wholeObject(directory.resolve("sibling"), null, -1L));
				ExecutionException staleFailure = assertThrows(
						ExecutionException.class, () -> stale.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertInstanceOf(HttpStatusException.class, staleFailure.getCause());
				assertEquals(
						HttpStatusException.Verdict.STALE_RANGE,
						((HttpStatusException) staleFailure.getCause()).verdict());
				ExecutionException siblingFailure = assertThrows(
						ExecutionException.class, () -> sibling.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertInstanceOf(IOException.class, siblingFailure.getCause());
				assertFalse(
						siblingFailure.getCause() instanceof HttpStatusException,
						"a sibling must never inherit the head's verdict: " + siblingFailure.getCause());
			}
		}
	}
}
