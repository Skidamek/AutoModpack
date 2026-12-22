package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.RetentionPolicy;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/** Client storage locking: lock-free reads during held writes, cross-instance state writes, and single-flight apply. */
class ClientStorageLocksTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void stateHistoryReadsAndFileCopiesCompleteWhileTheApplyLockIsHeld() throws Exception {
		ClientStorage storage = timelineStorage();
		Path live = storage.gamePath("options.txt");
		byte[] content = Files.readAllBytes(live);
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		Future<?> holding = pool.submit(() -> {
			try {
				storage.apply(() -> {
					entered.countDown();
					Latch.await(release);
					return null;
				});
			} catch (IOException e) {
				throw new AssertionError(e);
			}
		});
		try {
			assertTrue(entered.await(10, TimeUnit.SECONDS));
			assertReadsComplete(pool, storage, live, content);
		} finally {
			release.countDown();
			holding.get(10, TimeUnit.SECONDS);
			pool.shutdownNow();
		}
	}

	@Test
	void stateHistoryReadsAndFileCopiesCompleteWhileACasSweepHoldsTheOwnershipLock() throws Exception {
		ClientStorage storage = timelineStorage();
		Path live = storage.gamePath("options.txt");
		byte[] content = Files.readAllBytes(live);
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		Future<?> sweep = pool.submit(
				() -> SharedObjectOwnership
						.withGlobalReferences(storage.dataLocation(), "client", Set.of(), globallyReferenced -> {
							entered.countDown();
							Latch.await(release);
							return null;
						}));
		try {
			assertTrue(entered.await(10, TimeUnit.SECONDS));
			assertReadsComplete(pool, storage, live, content);
		} finally {
			release.countDown();
			sweep.get(10, TimeUnit.SECONDS);
			pool.shutdownNow();
		}
	}

	@Test
	void ownershipPublishAndPruneCompleteWhileTheMutationLockIsHeld() throws Exception {
		ClientStorage storage = timelineStorage();
		CountDownLatch held = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		Future<?> writer = pool.submit(() -> ClientStorageMutation.run(storage, () -> {
			held.countDown();
			Latch.await(release);
			return null;
		}));
		try {
			assertTrue(held.await(10, TimeUnit.SECONDS));
			Future<?> publish = pool.submit(() -> {
				ClientObjectStore.publishOwnership(storage);
				return null;
			});
			publish.get(10, TimeUnit.SECONDS);
			Future<ClientObjectStore.PruneResult> prune = pool.submit(
					() -> ClientObjectStore
							.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS)));
			assertNotNull(prune.get(10, TimeUnit.SECONDS));
		} finally {
			release.countDown();
			writer.get(10, TimeUnit.SECONDS);
			pool.shutdownNow();
		}
	}

	@Test
	void twoStorageInstancesPreserveConcurrentSectionWrites() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("shared-game"));
		Path data = temporaryDirectory.resolve("shared-data");
		ClientStorage first = TestDataRoot.open(game, data);
		Files.createDirectories(first.modsDirectory());
		ClientStorage.forget(game);
		ClientStorage second = TestDataRoot.open(game, data);
		assertNotSame(first, second);
		int writes = 60;
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			List<Future<?>> futures = new ArrayList<>();
			futures.add(pool.submit(() -> {
				start.await();
				for (int i = 0; i < writes; i++) RelayConsent.setRelayed(first, String.format("relay%02d", i), true);
				return null;
			}));
			futures.add(pool.submit(() -> {
				start.await();
				for (int i = 0; i < writes; i++) {
					second.selections().put(String.format("selec%02d", i), SelectionIntent.ofEnabled(Set.of("group")));
				}
				return null;
			}));
			start.countDown();
			for (Future<?> future : futures) future.get(20, TimeUnit.SECONDS);
		} finally {
			pool.shutdownNow();
		}
		StateSnapshot snapshot = second.stateSnapshot();
		assertEquals(writes, snapshot.relayedPacks().size());
		assertEquals(writes, snapshot.selections().size());
	}

	@Test
	void applyTransactionsAreSingleFlightAndRespectGlobalLockOrder() throws Exception {
		ClientStorage storage = timelineStorage();
		ExecutorService pool = Executors.newFixedThreadPool(2);
		CountDownLatch firstEntered = new CountDownLatch(1);
		CountDownLatch releaseFirst = new CountDownLatch(1);
		AtomicInteger running = new AtomicInteger();
		CopyOnWriteArrayList<String> events = new CopyOnWriteArrayList<>();
		try {
			Future<String> first = pool.submit(() -> storage.apply(() -> {
				assertEquals(1, running.incrementAndGet());
				events.add("first-enter");
				firstEntered.countDown();
				Latch.await(releaseFirst);
				events.add("first-exit");
				running.decrementAndGet();
				return "first";
			}));
			assertTrue(firstEntered.await(10, TimeUnit.SECONDS));
			Future<String> second = pool.submit(() -> storage.apply(() -> {
				assertEquals(0, running.get(), "the second apply transaction must wait for the first");
				events.add("second-enter");
				return "second";
			}));
			assertFalse(second.isDone(), "the second apply transaction waits on apply.lock");
			releaseFirst.countDown();
			assertEquals("first", first.get(10, TimeUnit.SECONDS));
			assertEquals("second", second.get(10, TimeUnit.SECONDS));
			assertEquals(List.of("first-enter", "first-exit", "second-enter"), events);
			assertTrue(Files.exists(storage.applyLockFile()));
		} finally {
			releaseFirst.countDown();
			pool.shutdownNow();
		}

		IllegalStateException violation = assertThrows(
				IllegalStateException.class, () -> ClientStorageMutation.run(storage, () -> storage.apply(() -> null)));
		assertTrue(violation.getMessage().contains("Lock order violation"), violation.getMessage());
	}

	@Test
	void forgetModpackWaitsForAnInFlightApplyAndCannotDeleteTheStateItCommits() throws Exception {
		ClientStorage storage = TestDataRoot.open(
				Files.createDirectories(temporaryDirectory.resolve("forget-race-game")),
				temporaryDirectory.resolve("forget-race-data"));
		Files.createDirectories(storage.modsDirectory());
		byte[] content = "forget-race-content".getBytes(StandardCharsets.UTF_8);
		String hash = UpdateTestFixtures.store(storage, content);
		String path = "mods/race.jar";
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, path, "mod", false, hash, content.length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				List.of(
						PlanRows.operation(
								Root.PROJECTION, path, OperationType.INSTALL_OBJECT, hash, content.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, path, true, hash, content.length)));
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, plan, target);
		String modpackId = target.manifest().modpackId();
		CountDownLatch inBuild = new CountDownLatch(1);
		CountDownLatch releaseBuild = new CountDownLatch(1);
		CountDownLatch forgetEntered = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			Future<UpdateCommit.Outcome> apply = pool
					.submit(() -> new UpdateCommit(storage).run(new UpdateCommit.Fresh(() -> {
						inBuild.countDown();
						Latch.await(releaseBuild);
						return new UpdateCommit.Built(transaction, target);
					}, null)));
			assertTrue(inBuild.await(10, TimeUnit.SECONDS));
			Future<?> forget = pool.submit(() -> {
				forgetEntered.countDown();
				new PackLifecycle(storage).forgetModpack(modpackId);
				return null;
			});
			assertTrue(forgetEntered.await(10, TimeUnit.SECONDS));
			assertThrows(
					TimeoutException.class, () -> forget.get(1, TimeUnit.SECONDS),
					"forgetModpack must wait for the in-flight apply to release the apply lock");
			releaseBuild.countDown();
			assertInstanceOf(UpdateCommit.Applied.class, apply.get(20, TimeUnit.SECONDS));
			ExecutionException refused = assertThrows(ExecutionException.class, () -> forget.get(20, TimeUnit.SECONDS));
			assertInstanceOf(IOException.class, refused.getCause());
			assertTrue(
					Files.exists(storage.generationRecordFile(modpackId, target.document().policySha1())),
					"the committed pack's catalog record survives");
			assertTrue(Files.exists(storage.historyJournalFile(modpackId)), "the committed pack's mirror survives");
			assertTrue(storage.selections().get(modpackId).isPresent(), "the committed pack's selection survives");
			assertEquals(target.document().contentToken(), storage.activeState().contentToken());
		} finally {
			releaseBuild.countDown();
			pool.shutdownNow();
		}
	}

	private static void assertReadsComplete(ExecutorService pool, ClientStorage storage, Path live, byte[] content)
			throws Exception {
		Future<List<StateHistory.SnapshotView>> views = pool.submit(() -> StateHistory.views(storage));
		List<StateHistory.SnapshotView> entries = views.get(10, TimeUnit.SECONDS);
		assertFalse(entries.isEmpty());
		Future<Path> copy = pool.submit(() -> StateHistory.saveFileCopy(storage, 1, Root.GAME_DIR, "options.txt"));
		Path restored = copy.get(10, TimeUnit.SECONDS);
		assertArrayEquals(content, Files.readAllBytes(restored));
		assertTrue(Files.isRegularFile(live));
	}

	private ClientStorage timelineStorage() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(Files.createDirectories(temporaryDirectory.resolve("game")), temporaryDirectory.resolve("data"));
		Files.createDirectories(storage.modsDirectory());
		Path live = storage.gamePath("options.txt");
		Files.write(live, "options-content".getBytes(StandardCharsets.UTF_8));
		StateHistory.snapshotIfDirty(
				storage, Set.of(new InstanceTree.Key(Root.GAME_DIR, "", "options.txt")), ClientStateJournal.Kind.LIVE,
				"", "txn-options");
		return storage;
	}

	private static final class Latch {
		private Latch() {}

		static void await(CountDownLatch latch) {
			try {
				if (!latch.await(10, TimeUnit.SECONDS)) throw new AssertionError("latch timed out");
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AssertionError(e);
			}
		}
	}
}
