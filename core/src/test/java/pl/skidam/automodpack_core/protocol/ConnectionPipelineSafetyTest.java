package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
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
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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

	@Test
	void aNegativeNanoTimeOriginDoesNotArmAnUnstartedCooldown() {
		long negativeNow = Long.MIN_VALUE + 1;
		assertEquals(
				0L, LanePool.cooldownRemainingNanos(false, 0L, negativeNow),
				"an unarmed cooldown must not look active when nanoTime is negative");
		assertEquals(0, LanePool.cooldownShift(0), "a zero failure streak must never shift by a negative amount");
		assertEquals(0, LanePool.cooldownShift(1));
		assertEquals(2, LanePool.cooldownShift(3));
		assertEquals(30, LanePool.cooldownShift(64), "the shift stays capped");
		assertEquals(500L, LanePool.cooldownRemainingNanos(true, negativeNow + 500L, negativeNow));
	}
}
