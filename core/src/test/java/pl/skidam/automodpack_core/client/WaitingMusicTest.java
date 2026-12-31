package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileLocks;
import pl.skidam.automodpack_core.protocol.DownloadClient;
import pl.skidam.automodpack_core.protocol.HttpStatusException;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The custom track's lifecycle: the advertised hash is the CAS key, so a hit never asks, a change streams, absence is bundled. */
class WaitingMusicTest {
	private static final byte[] TRACK = "waiting-music-bytes".getBytes(StandardCharsets.UTF_8);
	private static final byte[] NEW_TRACK = "waiting-music-bytes-v2".getBytes(StandardCharsets.UTF_8);
	private static final String TRACK_SHA1 = HashUtils.sha1(TRACK);
	private static final String NEW_TRACK_SHA1 = HashUtils.sha1(NEW_TRACK);

	// The run writes and immediately deletes CAS objects, cache records, and staging temps; Windows runners
	// hold such newborn files open (Defender, the indexer) and JUnit's cleanup then fails the test on a file
	// nobody needs. The runner is ephemeral, so the residue is left behind on purpose.
	@TempDir(cleanup = CleanupMode.NEVER)
	Path tempDir;

	@AfterEach
	void tearDown() {
		WaitingMusic.endRun();
	}

	private ClientStorage storage() throws Exception {
		return TestDataRoot
				.open(tempDir.resolve("game-" + UUID.randomUUID()), tempDir.resolve("data-" + UUID.randomUUID()));
	}

	private Path object(ClientStorage storage, String sha1) {
		return storage.objectFile(sha1);
	}

	private void awaitObject(ClientStorage storage, String sha1, boolean present) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 20_000;
		boolean exists = Files.exists(object(storage, sha1));
		while (exists != present && System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
			exists = Files.exists(object(storage, sha1));
		}
		assertEquals(present, exists);
	}

	@Test
	void firstContactStreamsAndCachesSecondContactNeverAsks() throws Exception {
		ClientStorage storage = storage();
		FakeTransport transport = new FakeTransport(TRACK);
		transport.hold();
		WaitingMusic.Session session = WaitingMusic.start(transport, storage, TRACK_SHA1);
		assertEquals(WaitingMusic.Kind.STREAM, session.kind(() -> false));
		transport.release();
		assertArrayEquals(TRACK, session.audio(() -> false).readAllBytes());
		transport.awaitDone();
		awaitObject(storage, TRACK_SHA1, true);
		assertEquals(object(storage, TRACK_SHA1), session.loopFile(), "a finished stream loops the stored object");
		assertEquals(
				WaitingMusic.Kind.LOOP, session.kind(() -> false),
				"once the object is stored the same session must loop it, not reopen the consumed stream");
		assertEquals(
				StoragePaths.WAITING_MUSIC_MAX_BYTES, transport.lastLimit,
				"the fetch carries the waiting-track guardrail");
		WaitingMusic.endRun();

		FakeTransport quiet = new FakeTransport(TRACK);
		WaitingMusic.Session again = WaitingMusic.start(quiet, storage, TRACK_SHA1);
		assertEquals(WaitingMusic.Kind.LOOP, again.kind(() -> false));
		assertEquals(object(storage, TRACK_SHA1), again.loopFile());
		quiet.awaitIdle();
		assertEquals(0, quiet.fetches.get(), "a hash hit must not touch the wire");
		WaitingMusic.endRun();
	}

	@Test
	void noAdvertisedTrackPlaysBundledAndLeavesStoredObjectsAlone() throws Exception {
		ClientStorage storage = storage();
		FakeTransport transport = new FakeTransport(TRACK);
		WaitingMusic.start(transport, storage, TRACK_SHA1);
		transport.awaitDone();
		awaitObject(storage, TRACK_SHA1, true);
		WaitingMusic.endRun();

		FakeTransport withdrawn = new FakeTransport(TRACK);
		WaitingMusic.Session session = WaitingMusic.start(withdrawn, storage, "");
		assertEquals(WaitingMusic.Kind.BUNDLED, session.kind(() -> false));
		withdrawn.awaitIdle();
		assertEquals(0, withdrawn.fetches.get());
		awaitObject(storage, TRACK_SHA1, true);
	}

	@Test
	void aChangedTrackStreamsInsteadOfPlayingTheStaleObject() throws Exception {
		ClientStorage storage = storage();
		FakeTransport transport = new FakeTransport(TRACK);
		WaitingMusic.start(transport, storage, TRACK_SHA1);
		transport.awaitDone();
		awaitObject(storage, TRACK_SHA1, true);
		WaitingMusic.endRun();

		FakeTransport changed = new FakeTransport(NEW_TRACK);
		changed.hold();
		WaitingMusic.Session session = WaitingMusic.start(changed, storage, NEW_TRACK_SHA1);
		assertEquals(WaitingMusic.Kind.STREAM, session.kind(() -> false));
		changed.release();
		assertArrayEquals(NEW_TRACK, session.audio(() -> false).readAllBytes());
		changed.awaitDone();
		awaitObject(storage, NEW_TRACK_SHA1, true);
		assertTrue(Files.exists(object(storage, TRACK_SHA1)), "the previous pack's object stays in CAS");
		WaitingMusic.endRun();
	}

	@Test
	void aMissingObjectFailsToBundledAndLeavesOtherObjects() throws Exception {
		ClientStorage storage = storage();
		FakeTransport transport = new FakeTransport(TRACK);
		WaitingMusic.start(transport, storage, TRACK_SHA1);
		transport.awaitDone();
		awaitObject(storage, TRACK_SHA1, true);
		WaitingMusic.endRun();

		FakeTransport missing = new FakeTransport(NEW_TRACK);
		missing.serverHasTrack = false;
		WaitingMusic.Session session = WaitingMusic.start(missing, storage, NEW_TRACK_SHA1);
		missing.awaitDone();
		assertEquals(WaitingMusic.Kind.BUNDLED, session.kind(() -> false));
		awaitObject(storage, TRACK_SHA1, true);
		awaitObject(storage, NEW_TRACK_SHA1, false);
		WaitingMusic.endRun();
	}

	@Test
	void aBodyThatBreaksItsHashIsNotStored() throws Exception {
		ClientStorage storage = storage();
		FakeTransport transport = new FakeTransport(TRACK);
		transport.corrupt = true;
		WaitingMusic.Session session = WaitingMusic.start(transport, storage, TRACK_SHA1);
		transport.awaitDone();
		assertNull(session.loopFile(), "a broken body never becomes the loop file");
		awaitObject(storage, TRACK_SHA1, false);
		WaitingMusic.endRun();
	}

	@Test
	void aStreamThatBreaksFailsItsListenerInsteadOfEnding() throws Exception {
		FakeTransport transport = new FakeTransport(TRACK);
		transport.failure = new SlowToExplain(new IOException("connection reset"));
		WaitingMusic.Session session = WaitingMusic.start(transport, storage(), TRACK_SHA1);
		assertEquals(WaitingMusic.Kind.STREAM, session.kind(() -> false));
		InputStream audio = session.audio(() -> false);
		assertEquals(TRACK.length, audio.read(new byte[TRACK.length]));
		assertThrows(IOException.class, audio::read);
	}

	/** Leaves the listener time to look between the fetch's end and its reason, longer than the 100 ms it polls at. */
	private static final class SlowToExplain extends CompletionException {
		SlowToExplain(Throwable cause) {
			super(cause);
		}

		@Override
		public synchronized Throwable getCause() {
			try {
				Thread.sleep(300);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return super.getCause();
		}
	}

	@Test
	void aListenWithoutARouteLoopsACachedObjectAndBundlesWhenTheObjectIsMissing() throws Exception {
		ClientStorage storage = storage();
		FakeTransport transport = new FakeTransport(TRACK);
		WaitingMusic.start(transport, storage, TRACK_SHA1);
		transport.awaitDone();
		awaitObject(storage, TRACK_SHA1, true);
		WaitingMusic.endRun();

		WaitingMusic.Session cached = WaitingMusic.bundled(storage, TRACK_SHA1);
		assertEquals(WaitingMusic.Kind.LOOP, cached.kind(() -> false));
		assertEquals(object(storage, TRACK_SHA1), cached.loopFile());
		WaitingMusic.endRun();

		WaitingMusic.Session missing = WaitingMusic.bundled(storage, NEW_TRACK_SHA1);
		assertEquals(WaitingMusic.Kind.BUNDLED, missing.kind(() -> false));
		assertNull(missing.loopFile());
	}

	@Test
	void aSecondStartWithTheSameHashDoesNotFetchAgain() throws Exception {
		ClientStorage storage = storage();
		FakeTransport transport = new FakeTransport(TRACK);
		WaitingMusic.Session first = WaitingMusic.start(transport, storage, TRACK_SHA1);
		WaitingMusic.Session second = WaitingMusic.start(transport, storage, TRACK_SHA1);
		assertSame(first, second);
		transport.awaitDone();
		assertEquals(1, transport.fetches.get());
		WaitingMusic.endRun();
	}

	@Test
	void oversizedCachedCasObjectIsRejectedBeforeHashingOrDecoding() throws Exception {
		ClientStorage storage = storage();
		byte[] oversized = new byte[(int) StoragePaths.WAITING_MUSIC_MAX_BYTES + 1];
		oversized[0] = 0x42;
		String sha1 = HashUtils.sha1(oversized);
		Path cached = object(storage, sha1);
		Files.createDirectories(cached.getParent());
		Files.write(cached, oversized);
		FileCache.resetComputedHashCount();

		WaitingMusic.Session session = WaitingMusic.bundled(storage, sha1);

		assertEquals(WaitingMusic.Kind.BUNDLED, session.kind(() -> false));
		assertNull(session.loopFile());
		assertEquals(0L, FileCache.computedHashCount(), "oversized cached CAS objects are rejected before hashing");
	}

	@Test
	void cachedCasTripwireHitAvoidsFullHash() throws Exception {
		ClientStorage storage = storage();
		Path cached = object(storage, TRACK_SHA1);
		Files.createDirectories(cached.getParent());
		Files.write(cached, TRACK);
		// A timestamp safely older than the cache clock keeps the named tripwire non-racy.
		Files.setLastModifiedTime(cached, FileTime.fromMillis(1_600_000_000_000L));

		WaitingMusic.Session first = WaitingMusic.bundled(storage, TRACK_SHA1);
		assertEquals(WaitingMusic.Kind.LOOP, first.kind(() -> false));
		WaitingMusic.endRun();

		FileCache.resetComputedHashCount();
		WaitingMusic.Session second = WaitingMusic.bundled(storage, TRACK_SHA1);
		assertEquals(WaitingMusic.Kind.LOOP, second.kind(() -> false));
		assertEquals(cached, second.loopFile());
		assertEquals(0L, FileCache.computedHashCount(), "a matching CAS tripwire skips the full-file hash");
	}

	@Test
	void beginAndEndRunSerializeOnBackgroundLifecycleThread() throws Exception {
		ClientStorage storage = storage();
		Path owners = storage.dataLocation().layout().objectOwnersDirectory();

		FakeTransport first = new FakeTransport(TRACK);
		first.hold();
		WaitingMusic.Session firstSession = WaitingMusic.start(first, storage, TRACK_SHA1);
		assertEquals(WaitingMusic.Kind.STREAM, firstSession.kind(() -> false));
		assertEquals(1L, leaseCount(owners), "the streamed track holds one lease");

		WaitingMusic.endRun();
		FakeTransport second = new FakeTransport(NEW_TRACK);
		second.hold();
		WaitingMusic.Session secondSession = WaitingMusic.start(second, storage, NEW_TRACK_SHA1);
		assertEquals(WaitingMusic.Kind.STREAM, secondSession.kind(() -> false));
		assertEquals(1L, leaseCount(owners), "endRun releases the old lease before the next begin acquires its own");

		WaitingMusic.endRun();
		awaitLeaseCount(owners, 0L);
		first.release();
		second.release();
		first.awaitDone();
		second.awaitDone();
	}

	@Test
	void startThenImmediateEndRunSkipsIoLeaseAndFetch() throws Exception {
		ClientStorage storage = storage();
		Path cached = object(storage, TRACK_SHA1);
		Files.createDirectories(cached.getParent());
		Files.write(cached, TRACK);
		// Old enough that a hash of it would be cached, so the cache tells whether anything read this file.
		Files.setLastModifiedTime(cached, FileTime.fromMillis(1_600_000_000_000L));

		FakeTransport transport = new FakeTransport(TRACK);
		WaitingMusic.Session session;
		synchronized (WaitingMusic.LOCK) {
			session = WaitingMusic.start(transport, storage, TRACK_SHA1);
			WaitingMusic.endRun();
		}

		assertTimeoutPreemptively(
				Duration.ofSeconds(5), () -> assertEquals(WaitingMusic.Kind.BUNDLED, session.kind(() -> false)),
				"an ended session must not leave kind() waiting");
		transport.awaitIdle();
		assertEquals(0, transport.fetches.get());
		assertNull(session.loopFile());
		assertNull(
				storage.identity().files.getImmutableHashCachedOnly(cached, FileCache.statSnapshot(cached)),
				"an ended begin skips cached-object hashing");
		awaitLeaseCount(storage.dataLocation().layout().objectOwnersDirectory(), 0L);
	}

	@Test
	void startDoesNotBlockTheCallerOnOwnershipLock() throws Exception {
		ClientStorage storage = storage();
		Path lockFile = storage.dataLocation().layout().objectOwnershipLockFile();
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Thread locker = new Thread(() -> {
			try {
				FileLocks.withLock(lockFile, LinkOption.NOFOLLOW_LINKS, () -> {
					locked.countDown();
					try {
						release.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new IOException(e);
					}
					return null;
				});
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
		}, "waiting-music-lock-holder");
		locker.start();
		FakeTransport transport = new FakeTransport(NEW_TRACK);
		transport.hold();
		try {
			assertTrue(locked.await(20, TimeUnit.SECONDS), "lock holder started");
			long started = System.nanoTime();
			WaitingMusic.Session session = WaitingMusic.start(transport, storage, NEW_TRACK_SHA1);
			long elapsedMillis = (System.nanoTime() - started) / 1_000_000L;
			assertTrue(
					elapsedMillis < 500L, "start returned without taking the ownership lock: " + elapsedMillis + " ms");
			release.countDown();
			assertEquals(WaitingMusic.Kind.STREAM, session.kind(() -> false));
		} finally {
			release.countDown();
			locker.join(20_000);
			transport.release();
			WaitingMusic.endRun();
		}
		transport.awaitDone();
		awaitLeaseCount(storage.dataLocation().layout().objectOwnersDirectory(), 0L);
	}

	private static long leaseCount(Path owners) throws IOException {
		if (!Files.isDirectory(owners)) return 0L;
		try (Stream<Path> files = Files.list(owners)) {
			return files.filter(path -> path.getFileName().toString().endsWith(".lease")).count();
		}
	}

	private static void awaitLeaseCount(Path owners, long expected) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 20_000;
		while (System.currentTimeMillis() < deadline) {
			try {
				if (leaseCount(owners) == expected) return;
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
			Thread.sleep(10);
		}
		try {
			assertEquals(expected, leaseCount(owners));
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** A platform-style source: serves the object body with its tap, records every fetch. */
	private static final class FakeTransport extends OfflineTransport {
		private final byte[] track;
		private volatile boolean serverHasTrack = true;
		private volatile boolean corrupt;
		private volatile RuntimeException failure;
		private final AtomicInteger fetches = new AtomicInteger();
		private volatile long lastLimit = -1;
		private volatile boolean done;
		private volatile CountDownLatch released = new CountDownLatch(0);

		FakeTransport(byte[] track) {
			this.track = track;
		}

		/** Holds the fetch open after the streamed bytes, so the session is observably still streaming until {@link #release}. */
		void hold() {
			released = new CountDownLatch(1);
		}

		void release() {
			released.countDown();
		}

		void awaitDone() throws InterruptedException {
			long deadline = System.currentTimeMillis() + 20_000;
			while (!done && System.currentTimeMillis() < deadline) Thread.sleep(5);
			assertTrue(done, "the fetch never finished");
		}

		/** A fetch submitted by begin() is enqueued on the wire executor ahead of the handshake task, so its attempt is counted when this returns. */
		void awaitIdle() throws Exception {
			CompletableFuture<Void> handshake = new CompletableFuture<>();
			CompletableFuture.runAsync(() -> handshake.complete(null), DownloadClient.NET_EXECUTOR)
					.get(20, TimeUnit.SECONDS);
		}

		@Override
		public CompletableFuture<Path> downloadSmallObject(
				byte[] key,
				Path destination,
				long maxBytes,
				OutputStream tap) {
			lastLimit = maxBytes;

			fetches.incrementAndGet();
			if (!serverHasTrack) {
				done = true;
				return CompletableFuture.failedFuture(HttpStatusException.of(404, false, -1));
			}
			byte[] served = corrupt ? "not-the-advertised-bytes".getBytes(StandardCharsets.UTF_8) : track;
			return CompletableFuture.runAsync(() -> {
				try {
					if (tap != null) tap.write(served);
					released.await();
					if (failure != null) throw failure;
					Files.write(destination, served);
					done = true;
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException(e);
				}
			}).thenApply(ignored -> destination);
		}
	}
}
