package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.net.RateFuse;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Seeded schedules over the wire and the tile directory: pipelined responses keep their own verdicts, positional tiles always
 * scan inside the object and heal oversized state, and both clocks behave the same at every origin.
 *
 * <p>
 * The tile size is the shipped 4 MiB {@link NetUtils#WIRE_CHUNK_BYTES} constant, so the scan schedules use sparse data
 * files and only the bounded fault/resume schedules write real payload bytes.
 */
class WireAndTilingPropertyTest {

	private static final long WIRE_SEED = 0x51ED_2026_1207L;
	private static final long TILE_SEED = 0x71E5_2026_1207L;
	private static final long RESUME_SEED = 0x2E5E_2026_1207L;
	private static final long CLOCK_SEED = 0xC10C_2026_1207L;
	private static final long FUSE_SEED = 0x3F5E_2026_1207L;

	private static final int WIRE_SCHEDULES = 54;
	private static final int TILE_SCHEDULES = 200;
	private static final int RESUME_SCHEDULES = 12;
	private static final int CLOCK_OFFSETS = 500;

	private static final long TILE_BYTES = NetUtils.WIRE_CHUNK_BYTES;
	private static final long MAX_LAYOUT_BYTES = 12L * TILE_BYTES;

	@Test
	void pipelinedSequencesSettleOnceAndKeepEachVerdictOnItsOwnRequest(@TempDir Path root) throws Exception {
		List<InputStream> held = new ArrayList<>();
		while (ZstdDecoderPool.idle() > 0) held.add(WireCodec.ZSTD.unwrap(new ByteArrayInputStream(new byte[0])));
		try {
			Map<String, PlannedResponse> plans = new ConcurrentHashMap<>();
			try (TlsPeer peer = new TlsPeer(request -> answer(request, plans))) {
				Random random = new Random(WIRE_SEED);
				List<ResponseKind> deck = kindDeck(random);
				int[] kindCounts = new int[ResponseKind.values().length];
				List<List<StepSpec>> schedules = new ArrayList<>(WIRE_SCHEDULES);
				int deckIndex = 0;
				for (int schedule = 0; schedule < WIRE_SCHEDULES; schedule++) {
					int length = schedule == 0 ? 3 : 1 + random.nextInt(4);
					List<StepSpec> steps = new ArrayList<>(length);
					for (int index = 0; index < length; index++) {
						ResponseKind kind = schedule == 0
								? new ResponseKind[]{ResponseKind.STALE, ResponseKind.OK, ResponseKind.ZSTD}[index]
								: deck.get(deckIndex++ % deck.size());
						kindCounts[kind.ordinal()]++;
						int bodyLength = kind == ResponseKind.EMPTY_GZIP ? 0 : 16 + random.nextInt(8192);
						byte[] body = new byte[bodyLength];
						random.nextBytes(body);
						steps.add(new StepSpec(kind, body, root.resolve("wire-" + schedule + "-" + index)));
					}
					schedules.add(steps);
				}
				long keyCounter = 0;
				boolean sawZstd = false;
				Connection connection = peer.rawConnection("test-secret", () -> {});
				try {
					for (int batchStart = 0; batchStart < schedules.size();) {
						int batchEnd = batchStart;
						long batchDebit = 0;
						int batchSteps = 0;
						while (batchEnd < schedules.size()) {
							List<StepSpec> candidate = schedules.get(batchEnd);
							long candidateDebit = scheduleDebit(candidate);
							if (batchEnd > batchStart && (batchDebit + candidateDebit > NetUtils.PIPELINE_WINDOW_BYTES
									|| batchSteps + candidate.size() > 64)) {
								break;
							}
							batchDebit += candidateDebit;
							batchSteps += candidate.size();
							batchEnd++;
							if (firstStaleSpec(candidate) >= 0) break;
						}
						GroupGate gate = new GroupGate();
						List<Step> steps = new ArrayList<>();
						for (int schedule = batchStart; schedule < batchEnd; schedule++) {
							List<StepSpec> specs = schedules.get(schedule);
							for (int index = 0; index < specs.size(); index++) {
								StepSpec spec = specs.get(index);
								String key = String.format(Locale.ROOT, "%040x", keyCounter++);
								plans.put(key, new PlannedResponse(spec.kind(), spec.body(), gate));
								steps.add(new Step(key, spec.kind(), spec.body(), spec.destination(), schedule, index));
							}
						}
						int staleIndex = firstStale(steps);
						int expectedReads = peer.readRequests.get() + steps.size();
						List<CompletableFuture<Path>> futures = new ArrayList<>(steps.size());
						List<AtomicInteger> settlements = new ArrayList<>(steps.size());
						try {
							for (Step step : steps) {
								futures.add(
										connection.sendDownloadFile(
												step.key().getBytes(StandardCharsets.UTF_8), take(step)));
								settlements.add(new AtomicInteger());
							}
							peer.awaitRequests(expectedReads);
						} finally {
							// The first answer of the batch waits here, so every request in it was in flight before any answer.
							gate.open();
						}
						for (int index = 0; index < steps.size(); index++) {
							Step step = steps.get(index);
							String label = "seed " + (WIRE_SEED + step.schedule()) + " step " + step.index();
							Throwable failure = awaitSettlement(futures.get(index), settlements.get(index));
							assertEquals(1, settlements.get(index).get(), label + " must settle exactly once");
							if (staleIndex >= 0 && index > staleIndex) {
								assertNotNull(failure, label + " is behind a stale range and must fail");
								assertFalse(
										failure instanceof HttpStatusException,
										label + " must not inherit the stale range verdict: " + failure);
								continue;
							}
							if (index == staleIndex) {
								assertInstanceOf(
										HttpStatusException.class, failure,
										label + " must carry its own stale range verdict");
								assertEquals(
										HttpStatusException.Verdict.STALE_RANGE,
										((HttpStatusException) failure).verdict());
								continue;
							}
							assertStepOutcome(step, failure, WIRE_SEED + step.schedule());
						}
						boolean zstdDelivered = false;
						for (int index = 0; index < steps.size(); index++) {
							if (steps.get(index).kind() == ResponseKind.ZSTD
									&& (staleIndex < 0 || index < staleIndex)) {
								zstdDelivered = true;
							}
						}
						if (zstdDelivered) {
							sawZstd = true;
							assertTrue(
									ZstdDecoderPool.idle() >= 1, "schedule " + steps.get(0).schedule()
											+ ": a zstd response must return its decoder to the idle pool");
						}
						if (staleIndex >= 0) {
							// A stale range spends the lane; the next batch proves alignment starts from a fresh one.
							connection.close();
							connection = peer.rawConnection("test-secret", () -> {});
						}
						batchStart = batchEnd;
					}
				} finally {
					connection.close();
				}
				for (ResponseKind kind : ResponseKind.values()) {
					assertTrue(kindCounts[kind.ordinal()] > 0, "the schedule must exercise " + kind);
				}
				assertTrue(sawZstd, "the schedule must deliver at least one zstd response");
			}
		} finally {
			for (InputStream stream : held) stream.close();
		}
	}

	@Test
	void randomTileLayoutsAlwaysScanInsideTheObjectAndNeverMutateIt(@TempDir Path root) throws Exception {
		for (int schedule = 0; schedule < TILE_SCHEDULES; schedule++) {
			long scheduleSeed = TILE_SEED + schedule;
			Random random = new Random(scheduleSeed);
			long fileSize = 1 + random.nextLong(MAX_LAYOUT_BYTES);
			String label = "seed " + scheduleSeed + " size " + fileSize;
			Path directory = root.resolve("tiles-" + schedule);
			Files.createDirectories(directory);

			long dataLength = chooseDataLength(random, fileSize);
			if (dataLength >= 0) setLength(PartialResume.dataFile(directory), dataLength);

			List<Path> markers = new ArrayList<>();
			List<Path> ignored = new ArrayList<>();
			long tiles = (fileSize - 1) / TILE_BYTES + 1;
			Set<Long> touched = new HashSet<>();
			int artifacts = 1 + random.nextInt(4);
			if (artifacts > tiles) artifacts = (int) tiles;
			while (touched.size() < artifacts) touched.add(random.nextLong(tiles));
			for (long tile : touched) {
				long start = tile * TILE_BYTES;
				long tileLength = Math.min(TILE_BYTES, fileSize - start);
				switch (random.nextInt(5)) {
					case 0 -> {
					}
					case 1 -> {
						Path marker = PartialResume.doneFile(directory, start);
						Files.createFile(marker);
						markers.add(marker);
					}
					case 2 -> {
						Path marker = PartialResume.progressFile(directory, start);
						Files.writeString(
								marker, Long.toString(random.nextLong(tileLength + 1)), StandardCharsets.UTF_8);
						markers.add(marker);
					}
					case 3 -> {
						Path held = directory.resolve(".held." + UUID.randomUUID() + ".obj");
						setLength(held, tileLength);
						ignored.add(held);
					}
					default -> {
						Path stray = directory.resolve("stray-" + tile);
						setLength(stray, 1 + random.nextInt(64));
						ignored.add(stray);
					}
				}
			}
			Path stray = directory.resolve("0007");
			Files.write(stray, new byte[12]);
			ignored.add(stray);

			PartialResume.Tiles tilesView = PartialResume.scan(directory, fileSize);
			long tileCount = (fileSize - 1) / TILE_BYTES + 1;
			long presentSum = 0;
			int missingTiles = 0;
			for (long tile = 0; tile < tileCount; tile++) {
				long start = tile * TILE_BYTES;
				long tileLength = Math.min(TILE_BYTES, fileSize - start);
				long present = tilesView.present(start);
				assertTrue(present >= 0, label + ": tile " + tile + " present is negative");
				assertTrue(
						present <= tileLength,
						label + ": tile " + tile + " present " + present + " exceeds its " + tileLength + " bytes");
				assertEquals(
						present == tileLength, tilesView.whole(start),
						label + ": tile " + tile + " whole disagrees with present");
				if (present < tileLength) missingTiles++;
				presentSum += present;
			}
			long remainingSum = 0;
			long previousEnd = -1;
			List<long[]> remaining = tilesView.remaining();
			assertEquals(missingTiles, remaining.size(), label + ": one remaining range per missing tile");
			for (long[] range : remaining) {
				assertTrue(range[0] <= range[1], label + ": remaining range starts after it ends");
				assertTrue(range[0] >= 0 && range[1] < fileSize, label + ": remaining range leaves the object");
				assertTrue(range[0] > previousEnd, label + ": remaining ranges are ordered and disjoint");
				previousEnd = range[1];
				remainingSum += range[1] - range[0] + 1;
			}
			assertEquals(presentSum, tilesView.presentBytes(), label + ": present bytes differ from the per-tile sum");
			assertTrue(tilesView.presentBytes() <= fileSize, label + ": present bytes exceed the object");
			assertEquals(
					fileSize, presentSum + remainingSum,
					label + ": present and remaining bytes must partition the object");
			assertTrue(
					tilesView.nextByte() >= 0 && tilesView.nextByte() <= fileSize,
					label + ": next byte leaves the object");
			assertEquals(
					tilesView.nextByte() == fileSize, tilesView.complete(),
					label + ": complete disagrees with the next byte");

			PartialResume.Tiles again = PartialResume.scan(directory, fileSize);
			assertEquals(tilesView.nextByte(), again.nextByte(), label + ": a second scan moves the resume point");
			for (long tile = 0; tile < tileCount; tile++) {
				assertEquals(
						tilesView.present(tile * TILE_BYTES), again.present(tile * TILE_BYTES),
						label + ": a second scan changes tile " + tile);
			}

			// Strictly read-only: nothing is deleted, truncated, or trimmed by a scan.
			if (dataLength >= 0) {
				assertEquals(
						dataLength, Files.size(PartialResume.dataFile(directory)),
						label + ": a scan must not touch the data file");
			}
			for (Path marker : markers) {
				assertTrue(Files.exists(marker), label + ": a scan must not remove a marker: " + marker);
			}
			for (Path kept : ignored) {
				assertTrue(Files.exists(kept), label + ": a name that is not a tile must be left alone: " + kept);
			}
		}
	}

	@Test
	void interruptedWritesResumeAtTheirOwnOffsetsAndAssembleTheExactHash(@TempDir Path root) throws Exception {
		for (int schedule = 0; schedule < RESUME_SCHEDULES; schedule++) {
			long scheduleSeed = RESUME_SEED + 31L * schedule;
			Random random = new Random(scheduleSeed);
			long fileSize = 1 + random.nextLong(MAX_LAYOUT_BYTES);
			String label = "seed " + scheduleSeed + " size " + fileSize;
			byte[] object = deterministicBytes(scheduleSeed, Math.toIntExact(fileSize));
			String sha1 = HashUtils.sha1(object);
			Path directory = PartialResume.directory(root.resolve("resume-" + schedule), sha1);
			Files.createDirectories(directory);

			long written = 0;
			int faults = 1 + random.nextInt(4);
			for (int fault = 0; fault < faults && written < fileSize; fault++) {
				long step = Math.min(TILE_BYTES, fileSize - written);
				long stop = written + 1 + random.nextLong(step);
				try (OutputStream out = PartialResume.writer(directory, fileSize, written)) {
					out.write(object, Math.toIntExact(written), Math.toIntExact(stop - written));
				}
				written = stop;
				PartialResume.Tiles scanned = PartialResume.scan(directory, fileSize);
				assertTrue(
						scanned.presentBytes() <= fileSize,
						label + ": fault " + fault + " counted more bytes than the object holds");
				if (written < fileSize) {
					assertEquals(
							written, scanned.nextByte(),
							label + ": fault " + fault + " did not resume exactly where the write stopped");
				} else {
					assertTrue(
							scanned.complete(), label + ": a fault that wrote the whole object must read as complete");
				}
			}
			if (written < fileSize) {
				long resumeAt = PartialResume.scan(directory, fileSize).nextByte();
				long tileStart = resumeAt / TILE_BYTES * TILE_BYTES;
				Files.createFile(PartialResume.doneFile(directory, tileStart));
				PartialResume.Tiles healed = PartialResume.scan(directory, fileSize);
				assertEquals(
						resumeAt, healed.nextByte(),
						label + ": a commit marker with no bytes behind it must never advance the resume point");
				if (healed.nextByte() < fileSize) {
					try (OutputStream out = PartialResume.writer(directory, fileSize, healed.nextByte())) {
						out.write(
								object, Math.toIntExact(healed.nextByte()),
								Math.toIntExact(fileSize - healed.nextByte()));
					}
				}
			}
			PartialResume.Tiles complete = PartialResume.scan(directory, fileSize);
			assertTrue(complete.complete(), label + ": a resumed object must read as complete");
			Path assembled = root.resolve("assembled-" + schedule);
			assertEquals(
					sha1, PartialResume.assembleHashing(directory, assembled, fileSize),
					label + ": assembly must hash the exact object");
			assertEquals(fileSize, Files.size(assembled), label + ": the assembled object must have the object's size");
		}
	}

	@Test
	void laneCooldownArithmeticIsInvariantUnderEveryClockOrigin() {
		long[] origins = clockOrigins();
		Random random = new Random(CLOCK_SEED);
		for (int trial = 0; trial < CLOCK_OFFSETS; trial++) {
			long origin = origins[trial % origins.length];
			long offset = random.nextLong(1L << 31);
			long until = origin + offset;
			String label = "origin " + origin + " offset " + offset;
			assertEquals(
					offset, LanePool.cooldownRemainingNanos(true, until, origin),
					label + ": an armed cooldown must measure its own offset");
			assertEquals(
					0L, LanePool.cooldownRemainingNanos(false, until, origin),
					label + ": an unarmed cooldown must report none");
			int streak = random.nextInt(1000);
			assertEquals(
					Math.min(Math.max(0, streak - 1), 30), LanePool.cooldownShift(streak),
					label + ": the shift must stay capped and non-negative");
		}
		assertEquals(500L, LanePool.cooldownRemainingNanos(true, Long.MIN_VALUE + 500, Long.MIN_VALUE));
		assertEquals(
				1000L, LanePool.cooldownRemainingNanos(true, Long.MAX_VALUE - 500 + 1000, Long.MAX_VALUE - 500),
				"a cooldown crossing Long.MAX_VALUE still measures its offset");
		assertEquals(0, LanePool.cooldownShift(0));
		assertEquals(0, LanePool.cooldownShift(1));
		assertEquals(30, LanePool.cooldownShift(64));
	}

	@Test
	void theRateFuseTripsOnTheSameWindowUnderEveryClockOrigin() {
		long[] origins = clockOrigins();
		Random random = new Random(FUSE_SEED);
		for (int trial = 0; trial < CLOCK_OFFSETS; trial++) {
			long windowNanos = 1_000_000L + random.nextLong(999_000_000L);
			long floor = 1 + random.nextLong(1_000_000L);
			int corroborating = 1 + random.nextInt(6);
			int windows = corroborating + random.nextInt(5);
			long[] windowBytes = new long[windows];
			for (int window = 0; window < windows; window++) {
				int pick = random.nextInt(6);
				if (pick == 0) {
					windowBytes[window] = 0;
				} else if (pick <= 3) {
					windowBytes[window] = random.nextLong(floor);
				} else {
					windowBytes[window] = floor + random.nextLong(floor * 2 + 1);
				}
			}
			int expectedTrip = referenceTrip(windowNanos, floor, corroborating, windowBytes);
			for (long origin : origins) {
				String label = "trial " + trial + " origin " + origin;
				// RateFuse uses 0 as its unarmed window sentinel, so the series starts two nanos past the origin and never samples exactly zero.
				AtomicLong now = new AtomicLong(origin + 2);
				AtomicInteger trips = new AtomicInteger();
				RateFuse fuse = new RateFuse(floor, windowNanos, corroborating, now::get, trips::incrementAndGet);
				fuse.onBytes(windowBytes[0]);
				int tripWindow = -1;
				for (int window = 0; window < windows; window++) {
					if (window > 0) fuse.onBytes(windowBytes[window]);
					now.addAndGet(windowNanos);
					fuse.tick();
					if (trips.get() > 0) {
						tripWindow = window + 1;
						break;
					}
				}
				assertEquals(expectedTrip, tripWindow, label + ": the trip window must not depend on the clock origin");
				assertTrue(trips.get() <= 1, label + ": the one-shot fuse must trip at most once");
			}
		}
	}

	@Test
	void aSharedFloorIsReadAtEveryWindowClose() {
		long windowNanos = 1_000_000_000L;
		AtomicLong now = new AtomicLong(2);
		AtomicLong floor = new AtomicLong(1_000);
		AtomicInteger trips = new AtomicInteger();
		RateFuse fuse = new RateFuse(floor::get, windowNanos, 2, now::get, trips::incrementAndGet);
		// 600 B/s is a trickle for a lone body, then a fair share once a second body halves the floor.
		fuse.onBytes(600);
		now.addAndGet(windowNanos);
		fuse.tick();
		floor.set(500);
		fuse.onBytes(600);
		now.addAndGet(windowNanos);
		fuse.tick();
		assertEquals(0, trips.get(), "a window at its share of a shared link breaks the streak");
		floor.set(1_000);
		for (int window = 0; window < 2; window++) {
			fuse.onBytes(600);
			now.addAndGet(windowNanos);
			fuse.tick();
		}
		assertEquals(1, trips.get(), "alone again, two sub-floor windows trip");
	}

	private static long[] clockOrigins() {
		return new long[]{Long.MIN_VALUE, -1_000_000_000_000_000L, -1L, 0L, Long.MAX_VALUE - 1_000_000_000L};
	}

	private static int referenceTrip(long windowNanos, long floor, int corroborating, long[] windowBytes) {
		int streak = 0;
		double windowSeconds = windowNanos / 1_000_000_000.0;
		for (int window = 0; window < windowBytes.length; window++) {
			long bytes = windowBytes[window];
			long rate = (long) (bytes / windowSeconds);
			if (bytes <= 0 || rate >= floor) {
				streak = 0;
				continue;
			}
			if (++streak >= corroborating) return window + 1;
		}
		return -1;
	}

	private static long chooseDataLength(Random random, long fileSize) {
		return switch (random.nextInt(5)) {
			case 0 -> -1;
			case 1 -> 0;
			case 2 -> random.nextLong(fileSize + 1);
			case 3 -> fileSize;
			default -> fileSize + random.nextLong(5 * TILE_BYTES);
		};
	}

	private static Connection.ObjectTake take(Step step) {
		if (wholeTake(step.kind(), step.index())) {
			return Connection.ObjectTake.wholeObject(step.destination(), null, -1L);
		}
		return Connection.ObjectTake
				.rangedSlice(step.destination(), null, 0L, step.body().length - 1L, step.body().length);
	}

	/** Half of the identity responses go out as a whole-object take, the rest as a bounded ranged take charging only their slice. */
	private static boolean wholeTake(ResponseKind kind, int index) {
		return kind == ResponseKind.EMPTY_GZIP || (kind == ResponseKind.OK && index % 2 == 0);
	}

	/** The unsettled-byte window one schedule debits: a whole-object take charges a whole tile, a ranged one its exact slice. */
	private static long scheduleDebit(List<StepSpec> steps) {
		long debit = 0;
		for (int index = 0; index < steps.size(); index++) {
			StepSpec step = steps.get(index);
			debit += wholeTake(step.kind(), index) ? TILE_BYTES : step.body().length;
		}
		return debit;
	}

	private static int firstStale(List<Step> steps) {
		for (int index = 0; index < steps.size(); index++) {
			if (steps.get(index).kind() == ResponseKind.STALE) return index;
		}
		return -1;
	}

	private static int firstStaleSpec(List<StepSpec> steps) {
		for (int index = 0; index < steps.size(); index++) {
			if (steps.get(index).kind() == ResponseKind.STALE) return index;
		}
		return -1;
	}

	private static List<ResponseKind> kindDeck(Random random) {
		List<ResponseKind> deck = new ArrayList<>();
		for (int round = 0; round < 7; round++) {
			deck.add(ResponseKind.STALE);
			for (int ok = 0; ok < 8; ok++) deck.add(ResponseKind.OK);
			for (int zstd = 0; zstd < 6; zstd++) deck.add(ResponseKind.ZSTD);
			for (int gzip = 0; gzip < 6; gzip++) deck.add(ResponseKind.GZIP);
			for (int empty = 0; empty < 2; empty++) deck.add(ResponseKind.EMPTY_GZIP);
			for (int missing = 0; missing < 8; missing++) deck.add(ResponseKind.MISSING);
			for (int throttled = 0; throttled < 9; throttled++) deck.add(ResponseKind.THROTTLED);
		}
		Collections.shuffle(deck, random);
		return deck;
	}

	private static Throwable awaitSettlement(CompletableFuture<Path> future, AtomicInteger settlements)
			throws Exception {
		CompletableFuture<Void> observed = future.handle((value, failure) -> {
			settlements.incrementAndGet();
			return null;
		});
		observed.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
		try {
			future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
			return null;
		} catch (ExecutionException failure) {
			return failure.getCause();
		}
	}

	private static void assertStepOutcome(Step step, Throwable failure, long scheduleSeed) throws IOException {
		String label = "seed " + scheduleSeed + " kind " + step.kind();
		switch (step.kind()) {
			case MISSING -> {
				assertInstanceOf(HttpStatusException.class, failure, label + " must fail with its status");
				assertEquals(404, ((HttpStatusException) failure).status(), label);
				assertEquals(HttpStatusException.Verdict.MISSING, ((HttpStatusException) failure).verdict(), label);
			}
			case THROTTLED -> {
				assertInstanceOf(HttpStatusException.class, failure, label + " must fail with its status");
				assertEquals(503, ((HttpStatusException) failure).status(), label);
				assertEquals(HttpStatusException.Verdict.THROTTLED, ((HttpStatusException) failure).verdict(), label);
				assertEquals(
						1000L, ((HttpStatusException) failure).retryAfterMillis(),
						label + " must carry the Retry-After delay");
			}
			default -> {
				assertNull(failure, label + " must settle at its destination: " + failure);
				assertArrayEquals(
						step.body(), Files.readAllBytes(step.destination()), label + " must write the decoded body");
			}
		}
	}

	private static TlsPeer.Response answer(TlsPeer.Request request, Map<String, PlannedResponse> plans)
			throws Exception {
		String path = request.path();
		String key = path.startsWith("/objects/") ? path.substring("/objects/".length()) : path;
		PlannedResponse plan = plans.get(key);
		if (plan == null) return TlsPeer.Response.status("404 Not Found");
		plan.gate().awaitFirstResponse();
		return switch (plan.kind()) {
			case OK -> TlsPeer.Response.ok(plan.body());
			case EMPTY_GZIP -> new TlsPeer.Response("200 OK", new byte[0], false, false, 0L, "Content-Encoding: gzip");
			case MISSING -> TlsPeer.Response.status("404 Not Found");
			case THROTTLED -> TlsPeer.Response.status("503 Service Unavailable", "Retry-After: 1");
			case STALE -> new TlsPeer.Response(
					"206 Partial Content", plan.body(), false, false, 0L, contentRange(5, plan.body().length));
			case ZSTD -> codedResponse(WireCodec.ZSTD, plan.body());
			case GZIP -> codedResponse(WireCodec.GZIP, plan.body());
		};
	}

	private static TlsPeer.Response codedResponse(WireCodec codec, byte[] body) throws IOException {
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		try (OutputStream out = codec.wrap(buffer)) {
			out.write(body);
		}
		return new TlsPeer.Response(
				"206 Partial Content", buffer.toByteArray(), false, false, 0L, contentRange(0, body.length),
				"Content-Encoding: " + codec.wireName());
	}

	private static String contentRange(long start, int length) {
		return "Content-Range: bytes " + start + "-" + (length - 1) + "/" + length;
	}

	private static byte[] deterministicBytes(long seed, int size) {
		byte[] bytes = new byte[size];
		long state = seed * 0x9E3779B97F4A7C15L + 1L;
		int index = 0;
		while (index + 8 <= size) {
			state ^= state >>> 12;
			state ^= state << 25;
			state ^= state >>> 27;
			long value = state * 0x2545F4914F6CDD1DL;
			for (int byteIndex = 0; byteIndex < 8; byteIndex++) bytes[index++] = (byte) (value >>> (byteIndex * 8));
		}
		while (index < size) {
			state = state * 6364136223846793005L + 1442695040888963407L;
			bytes[index++] = (byte) (state >>> 56);
		}
		return bytes;
	}

	private static void setLength(Path file, long length) throws IOException {
		try (RandomAccessFile handle = new RandomAccessFile(file.toFile(), "rw")) {
			handle.setLength(length);
		}
	}

	private enum ResponseKind {
		OK, ZSTD, GZIP, EMPTY_GZIP, MISSING, THROTTLED, STALE
	}

	/** Holds the first answer of one batch until every request of that batch reached the peer. */
	private static final class GroupGate {
		private final AtomicBoolean opened = new AtomicBoolean();
		private final CountDownLatch release = new CountDownLatch(1);

		void awaitFirstResponse() throws InterruptedException {
			if (opened.compareAndSet(false, true)) release.await(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
		}

		void open() {
			release.countDown();
		}
	}

	private record PlannedResponse(ResponseKind kind, byte[] body, GroupGate gate) {}

	private record StepSpec(ResponseKind kind, byte[] body, Path destination) {}

	private record Step(String key, ResponseKind kind, byte[] body, Path destination, int schedule, int index) {}
}
