package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import pl.skidam.automodpack_core.utils.HashUtils;

/** The whole-object transfer contract, its partial tiles, pipeline windows, and the zstd decoder pool. */
class ObjectTransferTest {
	private static final int WINDOW_TAKES = (int) (NetUtils.PIPELINE_WINDOW_BYTES / NetUtils.WIRE_CHUNK_BYTES);

	@Test
	void transfersTileNonChunkMultipleSizesExactly(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[NetUtils.WIRE_CHUNK_BYTES * 2 + 1234];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			try (DownloadClient client = peer.client("test-secret")) {
				Path destination = directory.resolve("object");
				client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, object.length, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertArrayEquals(object, TlsPeer.assembledBytes(destination, object.length));
				assertTrue(
						client.windowSummary().contains("3 takes (0 retried)"),
						"the honest receipt counts the three takes: " + client.windowSummary());
			}
			long next = 0;
			for (long[] range : peer.ranges.stream().sorted(Comparator.comparingLong(range -> range[0])).toList()) {
				assertEquals(next, range[0], "a take must start exactly where the coverage ends");
				next = range[1] + 1;
			}
			assertEquals(object.length, next, "the takes must cover every byte of the object exactly once");
		}
	}

	@Test
	void rangedTakesAskForAndDecodeTheZstdTransferCoding(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.honorTe = true;
			// Compressible bytes, so a coded answer is visibly smaller than the slice it carries.
			byte[] object = new byte[NetUtils.WIRE_CHUNK_BYTES * 2 + 1234];
			for (int i = 0; i < object.length; i++) object[i] = (byte) (i % 61);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			try (DownloadClient client = peer.client("test-secret")) {
				Path destination = directory.resolve("object");
				client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, object.length, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertArrayEquals(object, TlsPeer.assembledBytes(destination, object.length));
			}
			List<TlsPeer.Request> ranged = peer.requestLog.stream().filter(request -> request.range() != null).toList();
			assertEquals(3, ranged.size(), ranged::toString);
			assertTrue(
					ranged.stream().allMatch(request -> request.te() != null && request.te().contains("zstd")),
					ranged::toString);
		}
	}

	@ParameterizedTest(name = "TE honored: {0}")
	@ValueSource(booleans = {true, false})
	void aFrontDroppingTeGetsLargeObjectsInOneCodedTake(boolean honorTe, @TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			// Dropping TE is the AutoModpack server behind nginx, Caddy or HAProxy: Accept-Encoding still arrives.
			peer.honorTe = honorTe;
			peer.compressDocuments = true;
			peer.codedWholeObjects = !honorTe;
			peer.store().put("head", "head-document".getBytes(StandardCharsets.UTF_8));
			byte[] object = new byte[NetUtils.WIRE_CHUNK_BYTES * 2 + 1234];
			for (int i = 0; i < object.length; i++) object[i] = (byte) (i % 61);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			try (DownloadClient client = peer.client("test-secret")) {
				TlsPeer.downloadDocument(client, "head", directory.resolve("head"));
				Path destination = directory.resolve("object");
				client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, object.length, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertArrayEquals(object, TlsPeer.assembledBytes(destination, object.length));
			}
			List<TlsPeer.Request> takes = peer.requestLog.stream()
					.filter(request -> request.path().endsWith(sha1))
					.toList();
			if (honorTe) {
				assertEquals(3, takes.size(), "TE arrives, so tiles compress hop by hop: " + takes);
			} else {
				assertEquals(1, takes.size(), "the document showed TE dropped, so one coded whole take: " + takes);
				assertNull(takes.get(0).range(), takes::toString);
			}
		}
	}

	@Test
	void resumeStartsBehindTheStoredPrefixAndCompleteSizesSkipTheWire(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[256 * 1024];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			try (DownloadClient client = peer.client("test-secret")) {
				Path destination = directory.resolve("object");
				Files.createDirectories(destination);
				Files.write(PartialResume.dataFile(destination), Arrays.copyOf(object, 100_000));
				client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, object.length, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertEquals(1, peer.ranges.size());
				assertEquals(
						100_000, peer.ranges.get(0)[0],
						"the resumed transfer requests exactly behind the stored prefix");
				peer.requests.clear();
				assertEquals(
						destination,
						client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, object.length, null)
								.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertEquals(0, peer.requests.size(), "a complete-sized destination must not touch the wire");
				assertArrayEquals(object, TlsPeer.assembledBytes(destination, object.length));
			}
		}
	}

	@Test
	void aTransferPastThePoolWindowKeepsAtMostThePoolBoundUnsettled(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			// The hash is unstored and every response is delayed far past the test: nothing settles, so the wire shows the raw bound.
			byte[] sha1 = HashUtils.sha1("an-unstored-oversized-object".getBytes(StandardCharsets.UTF_8))
					.getBytes(StandardCharsets.UTF_8);
			int poolBound = (int) (DownloadClient.LANES * (NetUtils.PIPELINE_WINDOW_BYTES / NetUtils.WIRE_CHUNK_BYTES));
			long fileSize = (long) NetUtils.WIRE_CHUNK_BYTES * poolBound + 1;
			peer.setResponseDelayMillis(30_000);
			try (DownloadClient client = peer.client("test-secret")) {
				CompletableFuture<Path> transfer = client
						.downloadObject(sha1, directory.resolve("object"), fileSize, null);
				long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
				while (peer.requests.size() < poolBound && System.nanoTime() < deadline) Thread.sleep(50);
				assertEquals(
						poolBound, peer.requests.size(),
						"the transfer must fill exactly the pool's unsettled-take bound, requests: "
								+ peer.requests.size());
				Thread.sleep(250);
				assertEquals(
						poolBound, peer.requests.size(),
						"takes past the bound must queue unsettled, requests: " + peer.requests.size());
				client.abortTransfers();
				assertThrows(
						ExecutionException.class, () -> transfer.get(5, TimeUnit.SECONDS),
						"an aborted transfer must fail, never hang");
			}
		}
	}

	@Test
	void abortThenANewDownloadOnTheSameClientSucceeds(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[256 * 1024];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			peer.setResponseDelayMillis(30_000);
			try (DownloadClient client = peer.client("test-secret")) {
				Path cancelledDestination = directory.resolve("cancelled");
				CompletableFuture<Path> cancelled = client.downloadObject(
						sha1.getBytes(StandardCharsets.UTF_8), cancelledDestination, object.length, null);
				long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
				while (peer.requests.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
				assertFalse(peer.requests.isEmpty(), "the cancelled transfer must have reached the wire");
				client.abortTransfers();
				assertThrows(
						ExecutionException.class, () -> cancelled.get(5, TimeUnit.SECONDS),
						"an aborted transfer must fail, never hang");
				peer.setResponseDelayMillis(0);
				assertEquals(
						cancelledDestination,
						client.downloadObject(
								sha1.getBytes(StandardCharsets.UTF_8), cancelledDestination, object.length, null)
								.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertArrayEquals(object, TlsPeer.assembledBytes(cancelledDestination, object.length));
			}
		}
	}

	@Test
	void aMissingObjectFailsTheTransferWithoutRetryingARange(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] sha1 = HashUtils.sha1("a-missing-object".getBytes(StandardCharsets.UTF_8))
					.getBytes(StandardCharsets.UTF_8);
			long fileSize = NetUtils.WIRE_CHUNK_BYTES * 2L + 1234;
			peer.expectPipeline(3);
			try (DownloadClient client = peer.client("test-secret")) {
				var thrown = assertThrows(
						ExecutionException.class,
						() -> client.downloadObject(sha1, directory.resolve("object"), fileSize, null)
								.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				Throwable cause = TlsPeer.rootCause(thrown);
				assertInstanceOf(HttpStatusException.class, cause);
				assertEquals(HttpStatusException.Verdict.MISSING, ((HttpStatusException) cause).verdict());
				assertTrue(peer.pipelineArrived(), "all three takes reached the socket before the first answer");
			}
			assertEquals(3, peer.requests.size(), "each take asked exactly once - a 404 range is never retried");
		}
	}

	@Test
	void aMissingObjectFailsOnlyItsOwnRequestOnASharedLane(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[256 * 1024];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			String missing = HashUtils.sha1("a-missing-object-on-a-shared-lane".getBytes(StandardCharsets.UTF_8));
			peer.expectPipeline(2);
			try (Connection connection = peer.rawConnection("test-secret", () -> {})) {
				CompletableFuture<Path> absent = connection.sendDownloadFile(
						missing.getBytes(StandardCharsets.UTF_8),
						Connection.ObjectTake.wholeObject(directory.resolve("absent"), null, -1L));
				CompletableFuture<Path> present = connection.sendDownloadFile(
						sha1.getBytes(StandardCharsets.UTF_8),
						Connection.ObjectTake.wholeObject(directory.resolve("present"), null, -1L));
				ExecutionException failed = assertThrows(
						ExecutionException.class, () -> absent.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				Throwable cause = TlsPeer.rootCause(failed);
				assertInstanceOf(HttpStatusException.class, cause);
				assertEquals(HttpStatusException.Verdict.MISSING, ((HttpStatusException) cause).verdict());
				assertEquals(directory.resolve("present"), present.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertArrayEquals(object, Files.readAllBytes(directory.resolve("present")));
				assertTrue(peer.pipelineArrived(), "both requests reached the socket before the first answer");
			}
		}
	}

	@Test
	void aDroppedRangeRetriesInPlaceAndStillPromotes(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[NetUtils.WIRE_CHUNK_BYTES * 2 + 1234];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			peer.dropNextObjectRequest();
			try (DownloadClient client = peer.client("test-secret")) {
				Path destination = directory.resolve("object");
				client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, object.length, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertArrayEquals(object, TlsPeer.assembledBytes(destination, object.length));
				assertTrue(
						peer.requests.size() > 3,
						"the dropped take must have been retried, requests: " + peer.requests.size());
				assertTrue(
						client.windowSummary()
								.matches("\\d+ takes \\([1-9]\\d* retried\\), [\\d.]+ \\S+ over \\d+ lanes?"),
						"the honest receipt counts the lane's retried takes: " + client.windowSummary());
			}
		}
	}

	private record RangeCase(String name, Consumer<TlsPeer> arm, boolean unconsumed) {}

	static Stream<RangeCase> rangeIgnoringHosts() {
		return Stream.of(
				new RangeCase("range ignored", peer -> peer.ignoreRanges = true, false),
				new RangeCase("close framed", peer -> peer.closeFramedObjects = true, false),
				new RangeCase("chunked", peer -> {
					peer.ignoreRanges = true;
					peer.chunkedObjects = true;
				}, true));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("rangeIgnoringHosts")
	void aRangeIgnoringHostFailsFastThenDownloadsInOneOpenEndedTake(RangeCase range, @TempDir Path directory)
			throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[NetUtils.WIRE_CHUNK_BYTES * 2 + 1234];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			range.arm().accept(peer);
			try (DownloadClient client = peer.client("test-secret")) {
				Path destination = directory.resolve("object");
				var thrown = assertThrows(
						ExecutionException.class,
						() -> client
								.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, object.length, null)
								.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertInstanceOf(RangeIgnoredException.class, TlsPeer.rootCause(thrown));
				assertTrue(client.rangeIgnoredHost(), "the capability flag is set for the whole client");
				if (range.unconsumed()) {
					assertTrue(
							PartialResume.remaining(destination, object.length).stream().anyMatch(item -> item[0] == 0),
							"the body was never consumed into a finished slice");
				}
				assertEquals(
						destination,
						client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, object.length, null)
								.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertArrayEquals(object, TlsPeer.assembledBytes(destination, object.length));
			}
			assertTrue(peer.ranges.isEmpty(), "every take was answered by the barebones head rules, never a 206");
		}
	}

	@Test
	void aWholeFileTakeAcceptsARangeIgnoringHostsBounded200(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = "a-small-object-under-one-chunk".getBytes(StandardCharsets.UTF_8);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			peer.ignoreRanges = true;
			try (DownloadClient client = peer.client("test-secret")) {
				Path destination = directory.resolve("object");
				assertEquals(
						destination,
						client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, object.length, null)
								.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertArrayEquals(object, TlsPeer.assembledBytes(destination, object.length));
				assertFalse(client.rangeIgnoredHost(), "an honest-length 200 is not a range-ignoring verdict");
			}
			assertEquals(1, peer.requests.size(), "the whole file rode one take, no tiling");
			assertTrue(peer.ranges.isEmpty(), "the server never answered a range");
		}
	}

	@Test
	void anOpenEndedTakeOnADroppingHostFailsAfterTheTakeBudget(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[256 * 1024];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			peer.closeFramedObjects = true;
			try (DownloadClient client = peer.client("test-secret")) {
				Path destination = directory.resolve("object");
				var thrown = assertThrows(
						ExecutionException.class,
						() -> client
								.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, object.length, null)
								.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertInstanceOf(RangeIgnoredException.class, TlsPeer.rootCause(thrown));
				for (int i = 0; i < 20; i++) peer.dropNextObjectRequest();
				assertThrows(
						ExecutionException.class,
						() -> client
								.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, object.length, null)
								.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
			}
		}
	}

	@Test
	void aRangeLandsAtItsOffsetsAcrossWireChunksAndNothingElseIsWritten(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[NetUtils.WIRE_CHUNK_BYTES * 2 + 12_345];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			Path file = directory.resolve("rebuild");
			long start = 1000;
			long end = NetUtils.WIRE_CHUNK_BYTES + 777_777L;
			try (DownloadClient client = peer.client("test-secret")) {
				client.downloadRange(sha1.getBytes(StandardCharsets.UTF_8), file, object.length, start, end, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
			}
			byte[] written = Files.readAllBytes(file);
			assertEquals(end, written.length, "nothing lands past the range");
			assertArrayEquals(
					Arrays.copyOfRange(object, (int) start, (int) end),
					Arrays.copyOfRange(written, (int) start, (int) end));
			assertArrayEquals(new byte[(int) start], Arrays.copyOf(written, (int) start), "nothing lands before it");
			try (var listing = Files.list(directory)) {
				assertEquals(List.of(file), listing.toList(), "no staging marker is created");
			}
		}
	}

	@Test
	void aPartialOfALongerObjectIsTheWrongObject(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[200];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			try (DownloadClient client = peer.client("test-secret")) {
				var failure = assertThrows(
						ExecutionException.class,
						() -> client
								.downloadObject(
										sha1.getBytes(StandardCharsets.UTF_8), directory.resolve("object"), 100, null)
								.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertInstanceOf(
						ObjectSizeMismatchException.class, TlsPeer.rootCause(failure),
						String.valueOf(TlsPeer.rootCause(failure)));
			}
		}
	}

	@Test
	void aWrongDeclaredLengthOnAFullObjectTakeFailsBeforeConsuming(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[200];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			peer.ignoreRanges = true;
			try (DownloadClient client = peer.client("test-secret")) {
				Path destination = directory.resolve("object");
				var first = assertThrows(
						ExecutionException.class,
						() -> client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, 100, null)
								.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertInstanceOf(RangeIgnoredException.class, TlsPeer.rootCause(first));
				var second = assertThrows(
						ExecutionException.class,
						() -> client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, 100, null)
								.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertInstanceOf(
						ObjectSizeMismatchException.class, TlsPeer.rootCause(second),
						String.valueOf(TlsPeer.rootCause(second)));
			}
			assertTrue(
					PartialResume.remaining(directory.resolve("object"), 100).stream().anyMatch(item -> item[0] == 0),
					"the body was never consumed into a finished slice");
		}
	}

	@ParameterizedTest(name = "chunked={0}")
	@ValueSource(booleans = {false, true})
	void aPartialAnswerPastItsSliceNeverLandsPastTheSlice(boolean chunked, @TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			String sha1 = TlsPeer.storeObjects(peer, 1).get(0);
			long size = peer.store().get(sha1).length;
			peer.overlongPartials = true;
			peer.chunkedObjects = chunked;
			try (Connection connection = peer.rawConnection("test-secret", () -> {})) {
				Path destination = directory.resolve(chunked ? "streamed" : "declared");
				var thrown = assertThrows(
						ExecutionException.class, () -> takeSlice(connection, sha1, destination, size)
								.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertTrue(
						TlsPeer.rootCause(thrown)
								.getMessage()
								.contains(chunked ? "ran past the 10 byte" : "runs past the 10 byte"),
						String.valueOf(TlsPeer.rootCause(thrown)));
				if (!chunked) {
					assertFalse(Files.exists(destination), "a declared overrun is refused before a byte lands");
				} else {
					assertTrue(
							!Files.exists(destination) || Files.size(destination) <= 10,
							"a streamed overrun stops at the slice");
				}
			}
		}
	}

	private static CompletableFuture<Path> takeSlice(Connection connection, String sha1, Path destination, long size) {
		return connection.sendDownloadFile(
				sha1.getBytes(StandardCharsets.UTF_8),
				Connection.ObjectTake.rangedSlice(destination, null, 0, 9, size));
	}

	@Test
	void remainingRangesSkipCompleteTilesAndResumeShortOnes(@TempDir Path directory) throws Exception {
		String sha1 = HashUtils.sha1("object");
		Path dir = PartialResume.directory(directory, sha1);
		long size = NetUtils.WIRE_CHUNK_BYTES * 2L + 100;
		Files.createDirectories(dir);
		// The data file carries tile 0 whole plus the first 50 bytes of tile 1; the markers are what make that progress.
		Files.write(PartialResume.dataFile(dir), new byte[(int) (NetUtils.WIRE_CHUNK_BYTES + 50)]);
		Files.createFile(PartialResume.doneFile(dir, 0));
		Files.writeString(PartialResume.progressFile(dir, NetUtils.WIRE_CHUNK_BYTES), "50");
		List<long[]> remaining = PartialResume.remaining(dir, size);
		assertEquals(2, remaining.size());
		assertEquals(NetUtils.WIRE_CHUNK_BYTES + 50, remaining.get(0)[0]);
		assertEquals(NetUtils.WIRE_CHUNK_BYTES * 2L - 1, remaining.get(0)[1]);
		assertEquals(NetUtils.WIRE_CHUNK_BYTES * 2L, remaining.get(1)[0]);
		assertEquals(size - 1, remaining.get(1)[1]);
		assertEquals(NetUtils.WIRE_CHUNK_BYTES + 50, PartialResume.presentBytes(dir, size));
		assertEquals(size - NetUtils.WIRE_CHUNK_BYTES - 50, PartialResume.remainingBytes(directory, sha1, size));
		assertEquals(size, PartialResume.remainingBytes(directory, HashUtils.sha1("absent"), size));
	}

	@Test
	void aDataFilePastItsFirstTileIsNotProgressForIt(@TempDir Path directory) throws Exception {
		long size = NetUtils.WIRE_CHUNK_BYTES * 2L;
		Path dir = PartialResume.directory(directory, HashUtils.sha1("hole"));
		Files.createDirectories(dir);
		// A later tile's positional write extends the file across tile 0 without ever writing tile 0's bytes.
		Files.write(PartialResume.dataFile(dir), new byte[(int) (NetUtils.WIRE_CHUNK_BYTES + 10)]);
		assertFalse(PartialResume.complete(dir, size));
		assertEquals(
				0, PartialResume.nextByte(dir, size),
				"a file length past tile 0 never proves tile 0's bytes are there");
	}

	@Test
	void aTileIsCommittedOnlyOnceItsBytesCoverIt(@TempDir Path directory) throws Exception {
		long tile = NetUtils.WIRE_CHUNK_BYTES;
		byte[] whole = new byte[(int) tile];
		Arrays.fill(whole, (byte) 7);
		Path dir = PartialResume.directory(directory, HashUtils.sha1("commit"));
		Files.createDirectories(dir);
		Path data = PartialResume.dataFile(dir);
		Files.write(data, Arrays.copyOf(whole, (int) tile - 1));
		assertFalse(
				PartialResume.commit(dir, 0, tile),
				"a short tile never commits, or a reader counts a partial tile as progress");
		assertFalse(
				Files.exists(PartialResume.doneFile(dir, 0)), "nothing claims a tile whose bytes are not all there");
		assertEquals(tile - 1, PartialResume.nextByte(dir, tile));
		Files.write(data, whole);
		assertTrue(PartialResume.commit(dir, 0, tile), "a tile whose range the data file covers commits");
		assertTrue(Files.exists(PartialResume.doneFile(dir, 0)));
		assertTrue(PartialResume.complete(dir, tile));
	}

	@Test
	void assembleMovesTheDataFileInsteadOfKeepingASecondWritableName(@TempDir Path directory) throws Exception {
		byte[] object = new byte[NetUtils.WIRE_CHUNK_BYTES + 1234];
		for (int i = 0; i < object.length; i++) object[i] = (byte) i;
		Path dir = PartialResume.directory(directory, HashUtils.sha1(object));
		Files.createDirectories(dir);
		Files.write(PartialResume.dataFile(dir), object);
		Files.createFile(PartialResume.doneFile(dir, 0));
		Files.createFile(PartialResume.doneFile(dir, NetUtils.WIRE_CHUNK_BYTES));
		Path assembled = directory.resolve("out");
		assertEquals(HashUtils.sha1(object), PartialResume.assembleHashing(dir, assembled, object.length));
		assertArrayEquals(object, Files.readAllBytes(assembled));
		assertFalse(Files.exists(PartialResume.dataFile(dir)), "assembly moves the one data file out of staging");
	}

	@Test
	void aRangeIgnoringStreamSkipsAnAlreadyWholeTileWithoutShiftingTheNextOne(@TempDir Path directory)
			throws Exception {
		// Three tiles: tile 1 is already whole when a range-ignoring host replays the object from byte zero. The writer
		// must consume tile 1's input slice while skipping its bytes, or every later byte lands one tile early.
		byte[] object = new byte[NetUtils.WIRE_CHUNK_BYTES * 2 + 50];
		for (int i = 0; i < object.length; i++) object[i] = (byte) (i * 31 + 7);
		String sha1 = HashUtils.sha1(object);
		Path dir = PartialResume.directory(directory, sha1);
		Files.createDirectories(dir);
		Files.write(PartialResume.dataFile(dir), object);
		Files.createFile(PartialResume.doneFile(dir, NetUtils.WIRE_CHUNK_BYTES));
		assertTrue(
				PartialResume.scan(dir, object.length).whole(NetUtils.WIRE_CHUNK_BYTES),
				"the middle tile starts whole");
		try (var out = PartialResume.writer(dir, object.length, 0)) {
			out.write(object);
		}
		assertTrue(PartialResume.complete(dir, object.length));
		Path assembled = directory.resolve("out");
		assertEquals(sha1, PartialResume.assembleHashing(dir, assembled, object.length));
		assertArrayEquals(
				object, Files.readAllBytes(assembled), "the tile after the skipped one must hold its own bytes");
	}

	@ParameterizedTest(name = "leading={0}")
	@ValueSource(booleans = {false, true})
	void aWriterConsumesTheInputSliceOfATileSomebodyElseAlreadyFilled(boolean leading, @TempDir Path directory)
			throws Exception {
		byte[] object = new byte[NetUtils.WIRE_CHUNK_BYTES + 50];
		for (int i = 0; i < object.length; i++) object[i] = (byte) i;
		Path dir = PartialResume.directory(directory, HashUtils.sha1(object));
		Files.createDirectories(dir);
		long filler = leading ? 0 : NetUtils.WIRE_CHUNK_BYTES;
		Files.write(PartialResume.dataFile(dir), object);
		Files.createFile(PartialResume.doneFile(dir, filler));
		try (var out = PartialResume.writer(dir, object.length, 0)) {
			out.write(object);
		}
		assertTrue(PartialResume.complete(dir, object.length));
		Path assembled = directory.resolve("out");
		PartialResume.assembleHashing(dir, assembled, object.length);
		assertArrayEquals(object, Files.readAllBytes(assembled));
	}

	@Test
	void sequentialWriterFillsTilesFromAShortPrefix(@TempDir Path directory) throws Exception {
		byte[] object = "hello-world-partial-resume-slices".getBytes(StandardCharsets.UTF_8);
		Path dir = PartialResume.directory(directory, HashUtils.sha1(object));
		Files.createDirectories(dir);
		Files.write(PartialResume.dataFile(dir), Arrays.copyOf(object, 5));
		try (var out = PartialResume.writer(dir, object.length, 5)) {
			out.write(object, 5, object.length - 5);
		}
		assertTrue(PartialResume.complete(dir, object.length));
		Path assembled = directory.resolve("out");
		PartialResume.assembleHashing(dir, assembled, object.length);
		assertArrayEquals(object, Files.readAllBytes(assembled));
	}

	@Test
	void keepOnlyDropsUnneededSliceDirectories(@TempDir Path directory) throws Exception {
		String keep = HashUtils.sha1("keep");
		String drop = HashUtils.sha1("drop");
		Files.createDirectories(PartialResume.directory(directory, keep).resolve("nested-not-used"));
		Files.createDirectories(PartialResume.directory(directory, drop));
		Files.write(PartialResume.sliceFile(PartialResume.directory(directory, drop), 0), new byte[]{1});
		PartialResume.keepOnly(directory, Set.of(keep));
		assertTrue(Files.isDirectory(PartialResume.directory(directory, keep)));
		assertFalse(Files.exists(PartialResume.directory(directory, drop)));
	}

	@Test
	void stitchingReturnsTheHashOfExactlyTheBytesItWrote(@TempDir Path directory) throws Exception {
		byte[] object = new byte[NetUtils.WIRE_CHUNK_BYTES * 2 + 3];
		new Random(9).nextBytes(object);
		Path dir = PartialResume.directory(directory, HashUtils.sha1(object));
		try (var out = PartialResume.writer(dir, object.length, 0)) {
			out.write(object);
		}
		Path assembled = directory.resolve("assembled");
		assertEquals(HashUtils.sha1(object), PartialResume.assembleHashing(dir, assembled, object.length));
		assertArrayEquals(object, Files.readAllBytes(assembled));
		assertThrows(
				IOException.class, () -> PartialResume.assembleHashing(
						PartialResume.directory(directory, HashUtils.sha1("missing")), directory.resolve("other"), 10));
	}

	@Test
	void onlyAWholeSoleTileIsAdoptedAndAFailedMoveLeavesItForStitching(@TempDir Path directory) throws Exception {
		byte[] object = "one tile".getBytes(StandardCharsets.UTF_8);
		Path dir = PartialResume.directory(directory, HashUtils.sha1(object));
		Files.createDirectories(dir);
		Path tile = PartialResume.sliceFile(dir, 0);
		Files.write(tile, object);
		Path taken = Files.writeString(directory.resolve("taken"), "someone else's file");
		assertFalse(
				PartialResume.adoptSoleTile(dir, taken, object.length),
				"a move that cannot complete falls back to stitching");
		assertArrayEquals(object, Files.readAllBytes(tile));
		assertEquals("someone else's file", Files.readString(taken));
		assertFalse(
				PartialResume.adoptSoleTile(dir, directory.resolve("big"), NetUtils.WIRE_CHUNK_BYTES + 1L),
				"a multi-tile object is never adopted from its first tile");
		assertFalse(PartialResume.adoptSoleTile(dir, directory.resolve("empty"), 0));
		assertTrue(Files.exists(tile));
		Path adopted = directory.resolve("adopted");
		assertTrue(PartialResume.adoptSoleTile(dir, adopted, object.length));
		assertArrayEquals(object, Files.readAllBytes(adopted));
		assertFalse(Files.exists(tile));
	}

	@Test
	void aFullWindowOfInFlightRequestsAnswersInOrderOnOneConnection(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			List<String> hashes = TlsPeer.storeObjects(peer, WINDOW_TAKES);
			peer.expectPipeline(WINDOW_TAKES);
			peer.setResponseDelayMillis(50);
			try (DownloadClient client = peer.client("test-secret")) {
				List<CompletableFuture<Path>> futures = new ArrayList<>();
				List<Integer> completionOrder = new CopyOnWriteArrayList<>();
				for (int i = 0; i < WINDOW_TAKES; i++) {
					final int index = i;
					CompletableFuture<Path> future = client.downloadSmallObject(
							hashes.get(i).getBytes(StandardCharsets.UTF_8), directory.resolve("object-" + i), -1L,
							null);
					future.whenComplete((path, error) -> completionOrder.add(index));
					futures.add(future);
				}
				CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				for (int i = 0; i < WINDOW_TAKES; i++) {
					assertArrayEquals(
							peer.store().get(hashes.get(i)), Files.readAllBytes(directory.resolve("object-" + i)));
				}
				assertEquals(1, peer.connections.get(), "the whole pipeline rides one lane");
				assertTrue(peer.pipelineArrived(), "all requests reached the socket before the first response left");
				assertEquals(
						expectedOrder(WINDOW_TAKES), completionOrder, "responses complete strictly in request order");
			}
		}
	}

	@Test
	void aDeclaredLengthPastTheLimitFailsOnlyItsOwnRequest(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			List<String> hashes = TlsPeer.storeObjects(peer, 2);
			String sha1 = hashes.get(0);
			try (DownloadClient client = peer.client("test-secret")) {
				CompletableFuture<Path> limited = client.downloadSmallObject(
						sha1.getBytes(StandardCharsets.UTF_8), directory.resolve("limited"), 4L, null);
				ExecutionException failed = assertThrows(
						ExecutionException.class, () -> limited.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertTrue(
						TlsPeer.rootCause(failed).getMessage().contains("byte limit"),
						String.valueOf(TlsPeer.rootCause(failed)));
				assertFalse(Files.exists(directory.resolve("limited")));
				Path whole = client
						.downloadSmallObject(
								sha1.getBytes(StandardCharsets.UTF_8), directory.resolve("whole"), -1L, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertArrayEquals(peer.store().get(sha1), Files.readAllBytes(whole));
				Path untouched = client.downloadSmallObject(
						hashes.get(1).getBytes(StandardCharsets.UTF_8), directory.resolve("untouched"), -1L, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertArrayEquals(peer.store().get(hashes.get(1)), Files.readAllBytes(untouched));
			}
		}
	}

	@Test
	void aMissingObjectFailsOnlyItsOwnRequestBehindIt(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			List<String> hashes = TlsPeer.storeObjects(peer, WINDOW_TAKES);
			String missing = hashes.set(WINDOW_TAKES / 2, "ffffffffffffffffffffffffffffffffffffffff");
			peer.store().remove(missing);
			peer.expectPipeline(WINDOW_TAKES);
			try (DownloadClient client = peer.client("test-secret")) {
				List<CompletableFuture<Path>> futures = new ArrayList<>();
				for (int i = 0; i < WINDOW_TAKES; i++) {
					futures.add(
							client.downloadSmallObject(
									hashes.get(i).getBytes(StandardCharsets.UTF_8), directory.resolve("object-" + i),
									-1L, null));
				}
				for (int i = 0; i < WINDOW_TAKES / 2; i++) futures.get(i).get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				ExecutionException failed = assertThrows(
						ExecutionException.class,
						() -> futures.get(WINDOW_TAKES / 2).get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				Throwable cause = TlsPeer.rootCause(failed);
				assertInstanceOf(HttpStatusException.class, cause);
				assertEquals(HttpStatusException.Verdict.MISSING, ((HttpStatusException) cause).verdict());
				for (int i = WINDOW_TAKES / 2 + 1; i < WINDOW_TAKES; i++) {
					Path path = futures.get(i).get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
					assertArrayEquals(peer.store().get(hashes.get(i)), Files.readAllBytes(path));
				}
				assertEquals(WINDOW_TAKES, peer.requests.size());
			}
		}
	}

	@Test
	void closingTheConnectionFailsEveryPendingFuture(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			List<String> hashes = TlsPeer.storeObjects(peer, 4);
			peer.setResponseDelayMillis(30_000);
			try (DownloadClient client = peer.client("test-secret")) {
				List<CompletableFuture<Path>> futures = new ArrayList<>();
				for (int i = 0; i < 4; i++) {
					futures.add(
							client.downloadSmallObject(
									hashes.get(i).getBytes(StandardCharsets.UTF_8), directory.resolve("object-" + i),
									-1L, null));
				}
				peer.awaitRequests(4);
				client.abortTransfers();
				for (CompletableFuture<Path> future : futures) {
					var thrown = assertThrows(
							Exception.class, () -> future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
					assertInstanceOf(IOException.class, TlsPeer.rootCause(thrown));
				}
			}
		}
	}

	@Test
	void aLateZeroOffsetWriteKeepsEarlierPositionedBytes(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[256 * 1024];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			Path partial = directory.resolve("partial");
			try (Connection connection = peer.rawConnection("test-secret", () -> {})) {
				connection
						.sendDownloadFile(
								sha1.getBytes(StandardCharsets.UTF_8),
								Connection.ObjectTake
										.rangedSlice(partial, null, 100_000, object.length - 1, object.length))
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				connection
						.sendDownloadFile(
								sha1.getBytes(StandardCharsets.UTF_8),
								Connection.ObjectTake.rangedSlice(partial, null, 0, 99_999, object.length))
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
			}
			assertArrayEquals(object, Files.readAllBytes(partial));
		}
	}

	private record WindowCase(String name, long objectSize, boolean openEnded, String reason) {}

	static Stream<WindowCase> windowCases() {
		return Stream.of(
				new WindowCase("big takes", NetUtils.WIRE_CHUNK_BYTES, false, "window"),
				new WindowCase("open-ended takes", -1, true, "window"),
				new WindowCase("small takes", 5 * 1024, false, "request"));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("windowCases")
	void theWindowAdmitsItsWholeBudgetAndRejectsTheNext(WindowCase window, @TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[(int) (window.objectSize() > 0 ? window.objectSize() : 1024)];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			peer.setResponseDelayMillis(30_000);
			int count = window.reason().equals("request") ? NetUtils.PIPELINE_MAX_REQUESTS : WINDOW_TAKES;
			try (Connection connection = peer.rawConnection("test-secret", () -> {})) {
				List<CompletableFuture<Path>> pending = new ArrayList<>();
				for (int i = 0; i < count; i++) {
					pending.add(
							submit(
									connection, sha1, directory.resolve(window.name() + "-" + i), window,
									object.length));
				}
				for (CompletableFuture<Path> future : pending) {
					assertFalse(future.isDone(), "every take inside the bound must stay unsettled");
				}
				var thrown = assertThrows(
						ExecutionException.class,
						() -> submit(
								connection, sha1, directory.resolve(window.name() + "-last"), window, object.length)
								.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertTrue(
						TlsPeer.rootCause(thrown).getMessage().contains(window.reason()),
						String.valueOf(TlsPeer.rootCause(thrown)));
			}
		}
	}

	private static CompletableFuture<Path> submit(
			Connection connection,
			String sha1,
			Path destination,
			WindowCase window,
			long size) {
		if (window.openEnded()) {
			return connection.sendDownloadFile(
					sha1.getBytes(StandardCharsets.UTF_8),
					Connection.ObjectTake.rangedSlice(destination, null, 0, -1, -1));
		}
		long end = window.objectSize() > 0 ? window.objectSize() - 1 : NetUtils.WIRE_CHUNK_BYTES - 1;
		return connection.sendDownloadFile(
				sha1.getBytes(StandardCharsets.UTF_8),
				Connection.ObjectTake.rangedSlice(destination, null, 0, end, size));
	}

	@Test
	void aSettleReleasesTheDebitBeforeTheSlotFreeCallbackRuns(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = new byte[NetUtils.WIRE_CHUNK_BYTES];
			new SecureRandom().nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			AtomicBoolean callbackFired = new AtomicBoolean();
			AtomicBoolean inlineDispatchAdmitted = new AtomicBoolean();
			AtomicReference<CompletableFuture<Path>> inlineDispatch = new AtomicReference<>();
			AtomicReference<Connection> lane = new AtomicReference<>();
			try (Connection connection = peer.rawConnection("test-secret", () -> {
				if (!callbackFired.compareAndSet(false, true)) return;
				CompletableFuture<Path> future = takeWholeChunk(lane.get(), sha1, directory.resolve("inline-dispatch"));
				inlineDispatch.set(future);
				inlineDispatchAdmitted.set(!future.isCompletedExceptionally());
			})) {
				lane.set(connection);
				for (int i = 0; i < 16; i++) {
					takeWholeChunk(connection, sha1, directory.resolve("take-" + i))
							.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				}
				assertTrue(callbackFired.get(), "the first settle must free a slot");
				assertTrue(
						inlineDispatchAdmitted.get(), "the settle's debit release must precede the slot-free callback");
				assertArrayEquals(
						object, Files.readAllBytes(inlineDispatch.get().get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)));
			}
		}
	}

	private static CompletableFuture<Path> takeWholeChunk(Connection connection, String sha1, Path destination) {
		return connection.sendDownloadFile(
				sha1.getBytes(StandardCharsets.UTF_8), Connection.ObjectTake
						.rangedSlice(destination, null, 0, NetUtils.WIRE_CHUNK_BYTES - 1L, NetUtils.WIRE_CHUNK_BYTES));
	}

	private static List<Integer> expectedOrder(int count) {
		List<Integer> order = new ArrayList<>();
		for (int i = 0; i < count; i++) order.add(i);
		return order;
	}

	private static byte[] payload(int seed, int size) {
		Random random = new Random(seed);
		byte[] data = new byte[size];
		String words = "automodpack zstd decoder pool reuse window ";
		for (int i = 0; i < size; i++) {
			data[i] = random.nextInt(8) == 0 ? (byte) random.nextInt(256)
					: (byte) words.charAt((i * 7 + seed) % words.length());
		}
		return data;
	}

	private static byte[] zstd(byte[] data) throws IOException {
		ByteArrayOutputStream sink = new ByteArrayOutputStream();
		try (OutputStream out = WireCodec.ZSTD.wrap(sink)) {
			out.write(data);
		}
		return sink.toByteArray();
	}

	private static byte[] unzstd(byte[] frame) throws IOException {
		try (InputStream in = WireCodec.ZSTD.unwrap(new ByteArrayInputStream(frame))) {
			return in.readAllBytes();
		}
	}

	@Test
	void manySmallStreamsDecodeExactlyOnRecycledDecoders() throws Exception {
		for (int i = 0; i < 200; i++) {
			byte[] data = payload(i, 1 + i * 97);
			assertArrayEquals(data, unzstd(zstd(data)), "stream " + i);
		}
		assertTrue(
				ZstdDecoderPool.idle() >= 1 && ZstdDecoderPool.idle() <= ZstdDecoderPool.MAX_IDLE,
				"idle " + ZstdDecoderPool.idle());
	}

	@Test
	void openStreamsNeverShareADecoder() throws Exception {
		byte[] a = payload(1, 300_000);
		byte[] b = payload(2, 300_000);
		ByteArrayOutputStream outA = new ByteArrayOutputStream();
		ByteArrayOutputStream outB = new ByteArrayOutputStream();
		try (InputStream inA = WireCodec.ZSTD.unwrap(new ByteArrayInputStream(zstd(a)));
				InputStream inB = WireCodec.ZSTD.unwrap(new ByteArrayInputStream(zstd(b)))) {
			byte[] buffer = new byte[4096];
			boolean doneA = false;
			boolean doneB = false;
			while (!doneA || !doneB) {
				if (!doneA) {
					int n = inA.read(buffer);
					if (n < 0) doneA = true;
					else outA.write(buffer, 0, n);
				}
				if (!doneB) {
					int n = inB.read(buffer);
					if (n < 0) doneB = true;
					else outB.write(buffer, 0, n);
				}
			}
		}
		assertArrayEquals(a, outA.toByteArray());
		assertArrayEquals(b, outB.toByteArray());
	}

	@Test
	void concurrentStreamsEachGetTheirOwnBytes() throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(8);
		try {
			List<Future<?>> futures = new ArrayList<>();
			for (int t = 0; t < 8; t++) {
				int thread = t;
				futures.add(pool.submit(() -> {
					for (int i = 0; i < 60; i++) {
						byte[] data = payload(thread * 1000 + i, 500 + (i * 4099) % 200_000);
						assertArrayEquals(data, unzstd(zstd(data)), "thread " + thread + " stream " + i);
					}
					return null;
				}));
			}
			for (Future<?> future : futures) future.get();
		} finally {
			pool.shutdownNow();
		}
		assertTrue(ZstdDecoderPool.idle() <= ZstdDecoderPool.MAX_IDLE);
	}

	@Test
	void aCorruptStreamLeavesItsRecycledDecoderClean() throws Exception {
		byte[] data = payload(7, 50_000);
		byte[] frame = zstd(data);
		for (int round = 0; round < 20; round++) {
			byte[] corrupt = frame.clone();
			corrupt[10 + round * 37 % (corrupt.length - 10)] ^= (byte) 0x5A;
			try {
				unzstd(corrupt);
			} catch (IOException | RuntimeException expected) {
				// MalformedInputException (a RuntimeException) or an IOException, exactly as with a fresh decoder
			}
			assertArrayEquals(data, unzstd(frame), "clean stream after corrupt round " + round);
		}
		byte[] truncated = Arrays.copyOf(frame, frame.length / 2);
		assertThrows(Exception.class, () -> unzstd(truncated));
		assertArrayEquals(data, unzstd(frame));
	}

	@Test
	void aClosedStreamRefusesReadsAndClosingTwiceIsHarmless() throws Exception {
		InputStream in = WireCodec.ZSTD
				.unwrap(new ByteArrayInputStream(zstd("hello".getBytes(StandardCharsets.UTF_8))));
		assertEquals('h', in.read());
		in.close();
		in.close();
		assertThrows(IOException.class, in::read);
		assertThrows(IOException.class, () -> in.read(new byte[8], 0, 8));
		assertArrayEquals(
				"again".getBytes(StandardCharsets.UTF_8), unzstd(zstd("again".getBytes(StandardCharsets.UTF_8))));
	}

	@Test
	void theLargestWindowThisProtocolEmitsStillDecodesOnAPooledDecoder() throws Exception {
		assertEquals(1 << 23, ZstdDecoderPool.MAX_WINDOW_BYTES);
		for (int size : new int[]{1 << 20, 32 << 20}) {
			byte[] data = payload(size, size);
			assertArrayEquals(data, unzstd(zstd(data)), "stream of " + size + " bytes");
		}
		byte[] twoMiBWindow = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0, 0x58, 0x29, 0, 0, 'h', 'e', 'l', 'l', 'o'};
		byte[] eightMiBWindow = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0, 0x68, 0x29, 0, 0, 'h', 'e', 'l', 'l', 'o'};
		byte[] sixteenMiBWindow = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0, 0x70, 0x29, 0, 0, 'h', 'e', 'l', 'l', 'o'};
		assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), unzstd(twoMiBWindow));
		assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), unzstd(eightMiBWindow));
		assertThrows(RuntimeException.class, () -> unzstd(sixteenMiBWindow));
	}

	@Test
	void theIdlePoolIsBoundedByTheWindowBytesItsDecodersHold() throws Exception {
		byte[] data = payload(9, 2 << 20);
		for (int i = 0; i < 20; i++) assertArrayEquals(data, unzstd(zstd(data)));
		assertTrue(ZstdDecoderPool.idle() <= ZstdDecoderPool.MAX_IDLE, "idle " + ZstdDecoderPool.idle());
		assertTrue(
				ZstdDecoderPool.idleBytes() <= ZstdDecoderPool.MAX_RETAINED_BYTES,
				"retained " + ZstdDecoderPool.idleBytes());
		assertTrue(ZstdDecoderPool.idleBytes() > 0, "a decoder that fits the budget is still reused");
	}

	@Test
	void aCountRejectDoesNotDropTheByteCharge() throws Exception {
		byte[] data = payload(11, 40_000);
		byte[] frame = zstd(data);
		List<InputStream> held = new ArrayList<>();
		List<InputStream> live = new ArrayList<>();
		try {
			int leftover = ZstdDecoderPool.idle();
			for (int i = 0; i < leftover; i++) held.add(WireCodec.ZSTD.unwrap(new ByteArrayInputStream(frame)));
			for (int i = 0; i < ZstdDecoderPool.MAX_IDLE + 1; i++) {
				InputStream in = WireCodec.ZSTD.unwrap(new ByteArrayInputStream(frame));
				in.readAllBytes();
				live.add(in);
			}
			for (int i = 0; i < ZstdDecoderPool.MAX_IDLE; i++) live.get(i).close();
			assertEquals(ZstdDecoderPool.MAX_IDLE, ZstdDecoderPool.idle());
			long bytes = ZstdDecoderPool.idleBytes();
			assertTrue(bytes > 0);
			live.get(ZstdDecoderPool.MAX_IDLE).close();
			assertEquals(ZstdDecoderPool.MAX_IDLE, ZstdDecoderPool.idle());
			assertEquals(
					bytes, ZstdDecoderPool.idleBytes(),
					"refusing a 9th decoder must not subtract bytes that were never added");
		} finally {
			for (InputStream in : live) in.close();
			for (InputStream in : held) in.close();
		}
	}

	@Test
	void aBlockHeaderInTheLastThreeBufferedBytesDecodes() throws Exception {
		byte[] frame = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0, 0, 0x28, 0, 0, 'h', 'e', 'l', 'l', 'o', 0x01, 0, 0};
		for (int i = 0; i < 3; i++) assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), unzstd(frame));
	}
}
