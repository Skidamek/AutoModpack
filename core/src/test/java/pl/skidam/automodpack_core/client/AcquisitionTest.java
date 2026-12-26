package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.screen.DownloadView;

/** The download slot under a cancel, a close, and the hand-over of a background download, against a host that stalls. */
@ExtendWith(FabricEnvironment.class)
class AcquisitionTest {
	private static final String FILE = "config/base.toml";

	@TempDir
	Path temporaryDirectory;

	/** A host whose transfer blocks its worker until the test lets go, and which then fails. */
	private static final class StallingHost extends OfflineTransport {
		final CountDownLatch asked = new CountDownLatch(1);
		final CountDownLatch letGo = new CountDownLatch(1);
		volatile boolean workerLeft;

		@Override
		public CompletableFuture<Path> downloadObject(byte[] key, Path to, long size, IntConsumer progress) {
			asked.countDown();
			try {
				letGo.await(30, TimeUnit.SECONDS);
				Thread.sleep(200);
			} catch (InterruptedException e) {
				throw new AssertionError("a download worker must never be interrupted", e);
			}
			workerLeft = true;
			return CompletableFuture.failedFuture(new IOException("the host went away"));
		}
	}

	private static final class Player implements AcquisitionView {
		final AtomicInteger shown = new AtomicInteger();
		volatile Runnable cancel;

		@Override
		public boolean facesPlayer() {
			return true;
		}

		@Override
		public void downloading(DownloadView run, Runnable cancel) {
			this.cancel = cancel;
			shown.incrementAndGet();
		}
	}

	private SelectedModpackTarget missingFrom(ClientScenario client) throws Exception {
		SelectedModpackTarget target = client.pack("acquir1", Map.of(FILE, "base"));
		assertTrue(
				ImmutableFiles
						.deleteIfExists(client.storage.objectFile(target.flatTarget().list.iterator().next().sha1)));
		return target;
	}

	private static Acquisition over(ClientScenario client, OfflineTransport host) {
		PackConnection connection = new PackConnection(client.storage, PackSession.Source.live(null, host));
		return new Acquisition(client.storage, connection, new SourceLookup(client.storage.identity().platforms));
	}

	private static CompletableFuture<Void> running(
			Acquisition acquisition,
			SelectedModpackTarget target,
			Player player) {
		return CompletableFuture.runAsync(() -> {
			try {
				acquisition.acquire(target, player);
			} catch (RuntimeException e) {
				throw e;
			} catch (Exception e) {
				throw new CompletionException(e);
			}
		});
	}

	@Test
	void aCancelEndsTheRunAfterItsWorkersAndRefusesEveryLaterOne() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget target = missingFrom(client);
		StallingHost host = new StallingHost();
		Player player = new Player();
		try (Acquisition acquisition = over(client, host)) {
			CompletableFuture<Void> run = running(acquisition, target, player);
			assertTrue(host.asked.await(30, TimeUnit.SECONDS));

			player.cancel.run();
			assertFalse(host.workerLeft, "the cancel itself never waits for a worker");
			host.letGo.countDown();

			ExecutionException stopped = assertThrows(ExecutionException.class, () -> run.get(30, TimeUnit.SECONDS));
			assertInstanceOf(InterruptedException.class, stopped.getCause(), "a cancel is no failure");
			assertTrue(host.workerLeft, "the slot is free only after the last worker left");
			assertThrows(InterruptedException.class, () -> acquisition.acquire(target, player));
			assertEquals(1, player.shown.get(), "a run after the cancel never shows");
		}
	}

	@Test
	void aClosedSessionRefusesARunThatStartsLate() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget target = missingFrom(client);
		StallingHost host = new StallingHost();
		Player player = new Player();
		Acquisition acquisition = over(client, host);
		acquisition.close();

		assertThrows(InterruptedException.class, () -> acquisition.acquire(target, player));
		assertEquals(0, player.shown.get());
		assertEquals(1, host.asked.getCount(), "nothing is asked of the host");
	}

	@Test
	void anApprovedUpdateTakesOverTheRunningBackgroundDownload() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget target = missingFrom(client);
		StallingHost host = new StallingHost();
		Player player = new Player();
		try (Acquisition acquisition = over(client, host)) {
			acquisition.startBackground(target);
			assertTrue(host.asked.await(30, TimeUnit.SECONDS));

			CompletableFuture<Void> waiting = CompletableFuture.runAsync(() -> acquisition.finishBackground(player));
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
			while (player.shown.get() == 0 && System.nanoTime() < deadline) Thread.sleep(5);
			assertEquals(1, player.shown.get(), "the player sees the download that already runs");
			assertFalse(waiting.isDone(), "the approved update waits for the slot");

			host.letGo.countDown();
			waiting.get(30, TimeUnit.SECONDS);
			assertTrue(host.workerLeft);
			assertFalse(acquisition.isCancelled());
		}
	}
}
