package pl.skidam.automodpack_core.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.BinaryRecordCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileLocks;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Stateful property tests over the three storage invariants that hurt most when they break: a shared collection that
 * unlinks pinned bytes, a nested lock that overlaps itself, and a warm cache that drops a record while a lock-free
 * reader is looking at it.
 *
 * <p>
 * Each property is deterministic: the collection and lock schedules are seeded and print the seed on failure, and the
 * cache property prints the round. No property waits on a clock: the GC schedule is a randomized interleaving of two
 * instances on one thread, and the thread-driven properties synchronize on latches and completion, never on sleeps.
 * </p>
 */
class GcAndConcurrencyPropertyTest {
	private static final int GC_SCHEDULES = 100;
	private static final int GC_OPERATIONS = 24;

	@TempDir
	Path temporaryDirectory;

	/**
	 * Two instances, one data root. A receipt is every byte its owner can still reach, a lease is a pin for bytes an
	 * operation is still acquiring, and collection may only unlink what neither names. The schedule interleaves stores,
	 * durable publishes, additive leases, bit-flip corruption with re-store healing, and collections from both
	 * instances; after every step nothing a live receipt or an open lease names may be gone.
	 */
	@Test
	void sharedCollectionNeverUnlinksAnythingALiveReceiptOrLeaseNames() throws Exception {
		Path dataRoot = temporaryDirectory.resolve("gc-data");
		ClientStorage alpha = TestDataRoot.open(temporaryDirectory.resolve("gc-alpha-game"), dataRoot);
		ClientStorage beta = TestDataRoot.open(temporaryDirectory.resolve("gc-beta-game"), dataRoot);
		assertNotEquals(
				alpha.dataLocation().ownerId(), beta.dataLocation().ownerId(),
				"the two instances must be distinct owners of one data root");
		assertEquals(
				alpha.objectsDirectory(), beta.objectsDirectory(),
				"the two instances must share one content-addressed store");

		Map<String, byte[]> payloads = payloads(4);
		assertCollectionActuallyBites(alpha, beta);
		clearSharedStore(alpha);
		assertLeaseAndReceiptHandoffKeepsItsBytes(alpha, beta, payloads);
		clearSharedStore(alpha);

		for (int schedule = 0; schedule < GC_SCHEDULES; schedule++) {
			long seed = 1_000L + schedule;
			try {
				runGcSchedule(seed, alpha, beta, payloads);
			} catch (Throwable failure) {
				throw new AssertionError("Shared CAS GC property failed for seed " + seed, failure);
			} finally {
				clearSharedStore(alpha);
			}
		}
	}

	/**
	 * Two in-flight leases on one instance are separate additive files, so closing either reclaims exactly its own
	 * unreferenced bytes and never the other lease's.
	 */
	@Test
	void twoLeasesOnOneInstanceNeverClobberEachOther() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("two-lease-game"), temporaryDirectory.resolve("two-lease-data"));
		String first = storeObject(storage, "first-in-flight-object");
		String second = storeObject(storage, "second-in-flight-object");

		try (SharedObjectOwnership.Lease firstLease = ClientObjectStore.acquireLease(storage, Set.of(first));
				SharedObjectOwnership.Lease secondLease = ClientObjectStore.acquireLease(storage, Set.of(second))) {
			assertEquals(
					0, ClientObjectStore.pruneUnreachableObjects(storage).deletedObjectCount(),
					"both leases must survive a collection from their own instance");
			assertTrue(Files.isRegularFile(storage.objectFile(first), LinkOption.NOFOLLOW_LINKS));
			assertTrue(Files.isRegularFile(storage.objectFile(second), LinkOption.NOFOLLOW_LINKS));

			firstLease.close();
			assertEquals(
					1, ClientObjectStore.pruneUnreachableObjects(storage).deletedObjectCount(),
					"closing one lease reclaims only the object it pinned");
			assertFalse(Files.exists(storage.objectFile(first), LinkOption.NOFOLLOW_LINKS));
			assertTrue(
					Files.isRegularFile(storage.objectFile(second), LinkOption.NOFOLLOW_LINKS),
					"the other lease's pin must never be clobbered");
		}

		assertEquals(
				1, ClientObjectStore.pruneUnreachableObjects(storage).deletedObjectCount(),
				"after the last lease closes its unreferenced object is reclaimed");
		assertFalse(Files.exists(storage.objectFile(second), LinkOption.NOFOLLOW_LINKS));
	}

	/** Growing one lease is additive, so an object held before the growth is still pinned after it. */
	@Test
	void aGrowingLeaseKeepsEveryAdditionUntilItCloses() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("grow-lease-game"), temporaryDirectory.resolve("grow-lease-data"));
		String first = storeObject(storage, "first-growing-object");
		String second = storeObject(storage, "second-growing-object");
		String orphan = storeObject(storage, "growing-orphan");

		try (SharedObjectOwnership.Lease lease = ClientObjectStore.acquireLease(storage, Set.of(first))) {
			lease.add(Set.of(second));
			assertEquals(
					1, ClientObjectStore.pruneUnreachableObjects(storage).deletedObjectCount(),
					"only the unleased orphan is collectable");
			assertTrue(Files.isRegularFile(storage.objectFile(first), LinkOption.NOFOLLOW_LINKS));
			assertTrue(Files.isRegularFile(storage.objectFile(second), LinkOption.NOFOLLOW_LINKS));
			assertFalse(Files.exists(storage.objectFile(orphan), LinkOption.NOFOLLOW_LINKS));
		}

		assertEquals(2, ClientObjectStore.pruneUnreachableObjects(storage).deletedObjectCount());
	}

	/**
	 * A collection from the lease's own instance rewrites that instance's durable receipt first; the lease file is the
	 * one pin such a rewrite cannot drop, which is exactly the window the old single-slot temporary pin lost.
	 */
	@Test
	void aSameInstanceCollectionRewriteCannotDropItsOwnLease() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("self-prune-game"), temporaryDirectory.resolve("self-prune-data"));
		String leased = storeObject(storage, "in-flight-acquisition");
		assertFalse(receiptHashes(storage).contains(leased));

		try (SharedObjectOwnership.Lease lease = ClientObjectStore.acquireLease(storage, Set.of(leased))) {
			assertEquals(
					0, ClientObjectStore.pruneUnreachableObjects(storage).deletedObjectCount(),
					"a same-instance collection must respect the lease it did not write into its receipt");
			assertFalse(
					receiptHashes(storage).contains(leased),
					"the durable receipt stays a durable-state receipt, never a parking place for in-flight pins");
			assertTrue(Files.isRegularFile(storage.objectFile(leased), LinkOption.NOFOLLOW_LINKS));
		}

		assertEquals(
				1, ClientObjectStore.pruneUnreachableObjects(storage).deletedObjectCount(),
				"the object is reclaimed as soon as the lease closes");
		assertFalse(Files.exists(storage.objectFile(leased), LinkOption.NOFOLLOW_LINKS));
	}

	private static String storeObject(ClientStorage storage, String content) throws Exception {
		byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		return hash;
	}

	/** A sweep must delete an unpinned object and must keep another instance's pinned one, or the property above is vacuous. */
	private static void assertCollectionActuallyBites(ClientStorage alpha, ClientStorage beta) throws Exception {
		byte[] orphan = "an-object-nobody-pins".getBytes(StandardCharsets.UTF_8);
		String orphanHash = HashUtils.sha1(orphan);
		ClientObjectStore.storeObject(alpha, orphanHash, orphan);
		assertEquals(
				1, ClientObjectStore.pruneUnreachableObjects(alpha).deletedObjectCount(),
				"collection must remove an object no receipt and no lease names");

		byte[] pinned = "an-object-alpha-pins".getBytes(StandardCharsets.UTF_8);
		String pinnedHash = HashUtils.sha1(pinned);
		ClientObjectStore.storeObject(alpha, pinnedHash, pinned);
		SharedObjectOwnership.publish(alpha.dataLocation(), "client", Set.of(pinnedHash));
		assertEquals(
				0, ClientObjectStore.pruneUnreachableObjects(beta).deletedObjectCount(),
				"collection must keep an object another instance's receipt names");
		assertTrue(Files.isRegularFile(alpha.objectFile(pinnedHash), LinkOption.NOFOLLOW_LINKS));
	}

	/**
	 * The handoff a real acquisition follows, in one fixed order so the guarantee is proven and not just sampled: another
	 * instance's collection keeps a live lease's bytes, a publish inside the lease makes them durable, and only a
	 * receipt that stops naming them makes them collectable again.
	 */
	private static void assertLeaseAndReceiptHandoffKeepsItsBytes(
			ClientStorage alpha,
			ClientStorage beta,
			Map<String, byte[]> payloads) throws Exception {
		List<Map.Entry<String, byte[]>> entries = new ArrayList<>(payloads.entrySet());
		Map.Entry<String, byte[]> first = entries.get(0);
		Map.Entry<String, byte[]> second = entries.get(1);
		ClientObjectStore.storeObject(alpha, first.getKey(), first.getValue());

		try (SharedObjectOwnership.Lease lease = ClientObjectStore.acquireLease(alpha, Set.of(first.getKey()))) {
			assertTrue(
					Files.isRegularFile(lease.file(), LinkOption.NOFOLLOW_LINKS),
					"the lease must be on disk while it pins");
			assertEquals(
					0, ClientObjectStore.pruneUnreachableObjects(beta).deletedObjectCount(),
					"another instance's collection must keep a live lease's bytes");
			assertTrue(Files.isRegularFile(alpha.objectFile(first.getKey()), LinkOption.NOFOLLOW_LINKS));
			// Publishing before the lease closes is the handoff that turns an in-flight pin into a durable one.
			ClientObjectStore.storeObject(alpha, second.getKey(), second.getValue());
			SharedObjectOwnership.publish(alpha.dataLocation(), "client", Set.of(first.getKey(), second.getKey()));
		}

		assertEquals(
				0, ClientObjectStore.pruneUnreachableObjects(beta).deletedObjectCount(),
				"a closed lease whose bytes a receipt now names must still keep them");
		assertTrue(Files.isRegularFile(alpha.objectFile(first.getKey()), LinkOption.NOFOLLOW_LINKS));
		assertTrue(Files.isRegularFile(alpha.objectFile(second.getKey()), LinkOption.NOFOLLOW_LINKS));
		SharedObjectOwnership.publish(alpha.dataLocation(), "client", Set.of());
		assertEquals(
				2, ClientObjectStore.pruneUnreachableObjects(beta).deletedObjectCount(),
				"dropping the durable receipt must make exactly those bytes collectable again");
		assertFalse(Files.exists(alpha.objectFile(first.getKey()), LinkOption.NOFOLLOW_LINKS));
		assertFalse(Files.exists(alpha.objectFile(second.getKey()), LinkOption.NOFOLLOW_LINKS));
	}

	private static void runGcSchedule(long seed, ClientStorage alpha, ClientStorage beta, Map<String, byte[]> payloads)
			throws Exception {
		Random random = new Random(seed);
		ClientStorage[] instances = {alpha, beta};
		List<LeasePin> leases = new ArrayList<>();
		// Only a publish or a collection writes a receipt, so the cached sets stay the ground truth between those steps.
		Map<String, Set<String>> receipts = new HashMap<>();
		receipts.put(alpha.dataLocation().ownerId(), receiptHashes(alpha));
		receipts.put(beta.dataLocation().ownerId(), receiptHashes(beta));
		try {
			// Two payloads start present; the schedule's own stores add the rest, keeping the durable write count bounded.
			List<Map.Entry<String, byte[]>> initial = new ArrayList<>(payloads.entrySet());
			for (int index = 0; index < 2; index++) {
				ClientObjectStore.storeObject(
						instances[random.nextInt(instances.length)], initial.get(index).getKey(),
						initial.get(index).getValue());
			}

			int heals = 0;
			for (int step = 0; step < GC_OPERATIONS; step++) {
				ClientStorage instance = instances[random.nextInt(instances.length)];
				int operation = random.nextInt(10);
				if (operation < 2 || (operation < 4 && heals >= 2)) {
					Map.Entry<String, byte[]> payload = randomPayload(random, payloads);
					ClientObjectStore.storeObject(instance, payload.getKey(), payload.getValue());
				} else if (operation < 4) {
					heals++;
					healOneBitFlip(random, instance, payloads, seed, step);
				} else if (operation < 6) {
					leases.add(acquireLease(random, instance, payloads));
				} else if (operation < 8) {
					closeOneLease(random, leases, seed, step);
				} else if (operation == 8) {
					publish(random, instance, payloads);
					receipts.put(instance.dataLocation().ownerId(), receiptHashes(instance));
				} else {
					ClientObjectStore.pruneUnreachableObjects(instance);
					receipts.put(instance.dataLocation().ownerId(), receiptHashes(instance));
				}
				assertNothingPinnedWasUnlinked(seed, step, alpha, receipts, leases);
			}
		} finally {
			for (LeasePin pin : leases) pin.lease().close();
		}
	}

	/** A same-size bit flip must be visible to the named tripwire and healed by the next store of those bytes. */
	private static void healOneBitFlip(
			Random random,
			ClientStorage storage,
			Map<String, byte[]> payloads,
			long seed,
			int step) throws IOException {
		List<Map.Entry<String, byte[]>> present = payloads.entrySet()
				.stream()
				.filter(payload -> Files.isRegularFile(storage.objectFile(payload.getKey()), LinkOption.NOFOLLOW_LINKS))
				.toList();
		if (present.isEmpty()) return;
		Map.Entry<String, byte[]> payload = present.get(random.nextInt(present.size()));
		String hash = payload.getKey();
		byte[] canonical = payload.getValue();
		Path object = storage.objectFile(hash);

		byte[] flipped = canonical.clone();
		flipped[flipped.length - 1] ^= 1;
		// The store seals every object; this test plays a real disk bit flip over those bytes, so it takes the name
		// writable first exactly like a filesystem corruption would.
		ImmutableFiles.unprotect(object);
		Files.write(object, flipped);
		// A later mtime makes the disturbance unambiguous on filesystems with coarse timestamps.
		Files.setLastModifiedTime(object, FileTime.fromMillis(System.currentTimeMillis() + 5_000L));
		assertFalse(
				FileIntegrity.matchesNamed(object, canonical.length, hash, storage.identity().files),
				() -> "seed " + seed + " step " + step + ": the named tripwire must see a same-size bit flip");

		ClientObjectStore.storeObject(storage, hash, canonical);
		assertArrayEquals(
				canonical, Files.readAllBytes(object), () -> "seed " + seed + " step " + step
						+ ": storing the canonical bytes must heal a bit-flipped object");
		assertTrue(
				FileIntegrity.matchesNamed(object, canonical.length, hash, storage.identity().files),
				() -> "seed " + seed + " step " + step + ": the healed object must pass its named tripwire");
	}

	private static LeasePin acquireLease(Random random, ClientStorage storage, Map<String, byte[]> payloads)
			throws IOException {
		List<Map.Entry<String, byte[]>> shuffled = new ArrayList<>(presentPayloads(storage, payloads));
		for (int index = shuffled.size() - 1; index > 0; index--) {
			int swap = random.nextInt(index + 1);
			Map.Entry<String, byte[]> held = shuffled.get(index);
			shuffled.set(index, shuffled.get(swap));
			shuffled.set(swap, held);
		}
		Set<String> pinned = new HashSet<>();
		int count = Math.min(shuffled.size(), 1 + random.nextInt(2));
		for (int index = 0; index < count; index++) {
			Map.Entry<String, byte[]> payload = shuffled.get(index);
			// Acquire pins what an operation already downloaded: the bytes exist before the lease names them.
			ClientObjectStore.storeObject(storage, payload.getKey(), payload.getValue());
			pinned.add(payload.getKey());
		}
		return new LeasePin(ClientObjectStore.acquireLease(storage, pinned), Set.copyOf(pinned));
	}

	private static void closeOneLease(Random random, List<LeasePin> leases, long seed, int step) throws IOException {
		if (leases.isEmpty()) return;
		LeasePin pin = leases.remove(random.nextInt(leases.size()));
		pin.lease().close();
		assertFalse(
				Files.exists(pin.lease().file(), LinkOption.NOFOLLOW_LINKS),
				() -> "seed " + seed + " step " + step + ": closing a lease must remove exactly its file");
	}

	private static void publish(Random random, ClientStorage storage, Map<String, byte[]> payloads) throws IOException {
		List<Map.Entry<String, byte[]>> entries = new ArrayList<>(presentPayloads(storage, payloads));
		Set<String> published = new HashSet<>();
		for (int index = 0; index < 1 + random.nextInt(2); index++) {
			Map.Entry<String, byte[]> payload = entries.get(random.nextInt(entries.size()));
			// A durable receipt is published only for bytes the instance holds or is holding a lease for.
			ClientObjectStore.storeObject(storage, payload.getKey(), payload.getValue());
			published.add(payload.getKey());
		}
		SharedObjectOwnership.publish(storage.dataLocation(), "client", published);
	}

	private static void assertNothingPinnedWasUnlinked(
			long seed,
			int step,
			ClientStorage alpha,
			Map<String, Set<String>> receipts,
			List<LeasePin> leases) {
		Set<String> pinned = new HashSet<>();
		for (Set<String> receipt : receipts.values()) pinned.addAll(receipt);
		for (LeasePin pin : leases) {
			assertTrue(
					Files.isRegularFile(pin.lease().file(), LinkOption.NOFOLLOW_LINKS),
					() -> "seed " + seed + " step " + step + ": an open lease file vanished");
			pinned.addAll(pin.hashes());
		}
		for (String hash : pinned) {
			assertTrue(
					Files.isRegularFile(alpha.objectFile(hash), LinkOption.NOFOLLOW_LINKS), () -> "seed " + seed
							+ " step " + step + ": collection unlinked still-pinned object " + hash + " of " + pinned);
		}
	}

	private static Set<String> receiptHashes(ClientStorage storage) throws IOException {
		Path receipt = storage.dataLocation()
				.layout()
				.objectOwnersDirectory()
				.resolve(storage.dataLocation().ownerId() + ".client.json");
		if (!Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS)) return Set.of();
		StorageJsons.ObjectOwnershipFields fields = ConfigTools.read(receipt, StorageJsons.ObjectOwnershipFields.class)
				.orElseThrow();
		return fields.objectHashes == null ? Set.of() : Set.copyOf(fields.objectHashes);
	}

	private static List<Map.Entry<String, byte[]>> presentPayloads(
			ClientStorage storage,
			Map<String, byte[]> payloads) {
		List<Map.Entry<String, byte[]>> present = new ArrayList<>();
		for (Map.Entry<String, byte[]> payload : payloads.entrySet()) {
			if (Files.isRegularFile(storage.objectFile(payload.getKey()), LinkOption.NOFOLLOW_LINKS)) {
				present.add(payload);
			}
		}
		return present.isEmpty() ? new ArrayList<>(payloads.entrySet()) : present;
	}

	private static Map.Entry<String, byte[]> randomPayload(Random random, Map<String, byte[]> payloads) {
		List<Map.Entry<String, byte[]>> entries = new ArrayList<>(payloads.entrySet());
		return entries.get(random.nextInt(entries.size()));
	}

	private static Map<String, byte[]> payloads(int count) {
		Map<String, byte[]> payloads = new LinkedHashMap<>();
		for (int index = 0; index < count; index++) {
			byte[] bytes = ("shared-object-" + index + "-payload").getBytes(StandardCharsets.UTF_8);
			payloads.put(HashUtils.sha1(bytes), bytes);
		}
		return payloads;
	}

	private static void clearSharedStore(ClientStorage storage) throws IOException {
		FileTrees.delete(storage.objectsDirectory());
		FileTrees.delete(storage.dataLocation().layout().objectOwnersDirectory());
	}

	private record LeasePin(SharedObjectOwnership.Lease lease, Set<String> hashes) {}

	/**
	 * Eight threads nest one to four {@link FileLocks} acquisitions over four shared lock files, always in one global
	 * order so the property is about overlapping file locks rather than about a deliberately introduced deadlock. The
	 * witness counter proves that at most one thread is ever inside a lock file, and the plain counters at the end prove
	 * each guarded section is exclusive: a lost update is a broken lock.
	 */
	@Test
	void nestedFileLocksNeverOverlapAndKeepTheCriticalSectionExclusive() throws Exception {
		Path directory = Files.createDirectories(temporaryDirectory.resolve("locks"));
		List<Path> lockFiles = List.of(
				directory.resolve("alpha.lock"), directory.resolve("beta.lock"), directory.resolve("gamma.lock"),
				directory.resolve("global.lock"));
		int threads = 8;
		int contendedIterations = 24;
		int reentrantIterations = 8;
		AtomicIntegerArray inside = new AtomicIntegerArray(lockFiles.size());
		AtomicInteger violations = new AtomicInteger();
		// One counter per guarding lock: phase A increments under the global lock, phase B under its own shared file.
		int[] contendedCounter = {0};
		int[] reentrantCounters = new int[3];
		List<String> failures = Collections.synchronizedList(new ArrayList<>());
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		List<Future<?>> futures = new ArrayList<>();
		try {
			for (int worker = 0; worker < threads; worker++) {
				long seed = 9_000L + worker;
				int workerIndex = worker;
				futures.add(pool.submit(() -> {
					try {
						worker(
								seed, workerIndex, start, lockFiles, contendedIterations, reentrantIterations, inside,
								violations, contendedCounter, reentrantCounters);
					} catch (Throwable failure) {
						failures.add("worker " + workerIndex + " seed " + seed + ": " + failure);
					}
				}));
			}
			start.countDown();
			for (Future<?> future : futures) future.get(30, TimeUnit.SECONDS);
		} catch (ExecutionException e) {
			fail("a FileLocks worker failed", e.getCause());
		} catch (TimeoutException e) {
			fail("FileLocks workers did not finish, so a nested acquisition waited forever");
		} finally {
			start.countDown();
			pool.shutdownNow();
		}

		assertTrue(failures.isEmpty(), () -> "FileLocks failures: " + failures);
		assertEquals(0, violations.get(), "two threads were inside the same lock file at once");
		assertEquals(
				threads * contendedIterations, contendedCounter[0],
				"the innermost, globally ordered critical section lost an update");
		assertEquals(
				threads * reentrantIterations, reentrantCounters[0] + reentrantCounters[1] + reentrantCounters[2],
				"a same-file re-entrant critical section lost an update");
		assertTrue(
				Files.isRegularFile(lockFiles.get(0), LinkOption.NOFOLLOW_LINKS),
				"the workers must have opened the lock files they locked");
	}

	private static void worker(
			long seed,
			int worker,
			CountDownLatch start,
			List<Path> lockFiles,
			int contendedIterations,
			int reentrantIterations,
			AtomicIntegerArray inside,
			AtomicInteger violations,
			int[] contendedCounter,
			int[] reentrantCounters) throws Exception {
		Random random = new Random(seed);
		start.await();
		for (int iteration = 0; iteration < contendedIterations; iteration++) {
			List<Integer> nest = new ArrayList<>();
			int depth = 1 + random.nextInt(4);
			// Distinct files in ascending order, the global lock last: every thread takes the same order, so no schedule deadlocks.
			for (int level = 0; level < depth - 1; level++) {
				int candidate = random.nextInt(lockFiles.size() - 1);
				if (!nest.contains(candidate)) nest.add(candidate);
			}
			nest.add(lockFiles.size() - 1);
			nest.sort(Integer::compareTo);
			nested(lockFiles, nest, 0, inside, violations, contendedCounter);
		}
		int sharedIndex = worker % 3;
		Path shared = lockFiles.get(sharedIndex);
		for (int iteration = 0; iteration < reentrantIterations; iteration++) {
			FileLocks.withLock(
					shared,
					() -> FileLocks.withLock(
							shared, LinkOption.NOFOLLOW_LINKS,
							() -> FileLocks.withLock(shared, () -> FileLocks.withLock(shared, () -> {
								// Four same-thread acquisitions own one file lock; a fifth channel.lock() here would be the overlap.
								reentrantCounters[sharedIndex]++;
								return null;
							}))));
		}
	}

	private static void nested(
			List<Path> lockFiles,
			List<Integer> nest,
			int level,
			AtomicIntegerArray inside,
			AtomicInteger violations,
			int[] contendedCounter) throws IOException {
		int index = nest.get(level);
		Path lockFile = lockFiles.get(index);
		FileLocks.LockedOperation<Void> body = () -> {
			if (inside.getAndIncrement(index) != 0) violations.incrementAndGet();
			try {
				if (level + 1 == nest.size()) contendedCounter[0]++;
				else nested(lockFiles, nest, level + 1, inside, violations, contendedCounter);
			} finally {
				inside.decrementAndGet(index);
			}
			return null;
		};
		if (level % 2 == 1) FileLocks.withLock(lockFile, LinkOption.NOFOLLOW_LINKS, body);
		else FileLocks.withLock(lockFile, body);
	}

	/**
	 * A warm cache serves lock-free readers while one writer flushes dirty puts and an outside instance rewrites the
	 * file. A key the disk generation keeps must never read as absent during the merge, a flush's pending put must be
	 * in the encoded file it wrote, and that file must decode back to the same records.
	 */
	@Test
	void lockFreeReadsNeverLoseASurvivingKeyAcrossFlushesAndReplacements() throws Exception {
		Path cacheFile = temporaryDirectory.resolve("linear-cache.bin");
		Path replacementFile = temporaryDirectory.resolve("linear-replacement.bin");
		Path decodedFile = temporaryDirectory.resolve("linear-decoded.bin");
		StringRecords cache = StringRecords.open(cacheFile);
		StringRecords external = StringRecords.open(replacementFile);
		StringRecords decoder = StringRecords.open(decodedFile);
		int survivors = 128;
		for (int index = 0; index < survivors; index++) {
			cache.put("key-" + index);
			external.put("key-" + index);
		}
		cache.flush();
		external.flush();

		AtomicBoolean stop = new AtomicBoolean();
		AtomicInteger reads = new AtomicInteger();
		AtomicInteger misses = new AtomicInteger();
		AtomicReference<String> firstMissing = new AtomicReference<>();
		AtomicReference<Throwable> readerFailure = new AtomicReference<>();
		CountDownLatch observing = new CountDownLatch(1);
		Thread reader = new Thread(() -> {
			try {
				while (!stop.get()) {
					for (int index = 0; index < survivors; index++) {
						String key = "key-" + index;
						if (cache.read(key) == null && misses.getAndIncrement() == 0) firstMissing.set(key);
					}
					if (reads.incrementAndGet() == 1) observing.countDown();
					Thread.onSpinWait();
				}
			} catch (Throwable failure) {
				readerFailure.set(failure);
			}
		}, "linear-cache-reader");
		reader.start();
		try {
			assertTrue(
					observing.await(10, TimeUnit.SECONDS),
					"the reader must complete a full pass before the writer starts");
			long baseMillis = System.currentTimeMillis() + 300_000L;
			int rounds = 50;
			for (int round = 0; round < rounds; round++) {
				int currentRound = round;
				String dirtyKey = "dirty-" + round;
				cache.put(dirtyKey);
				cache.flush();

				long stamp = baseMillis + round * 10_000L;
				decodeInto(decoder, cacheFile, decodedFile, stamp + 1L);
				assertEquals(
						dirtyKey, decoder.read(dirtyKey),
						() -> "round " + currentRound + ": a flushed dirty put is not in the file the flush encoded");
				for (int index = 0; index < survivors; index++) {
					String key = "key-" + index;
					assertEquals(
							key, decoder.read(key),
							() -> "round " + currentRound + ": the encoded file lost surviving key " + key);
				}

				// The outside instance publishes its own generation, which keeps every surviving key and adds one.
				String externalKey = "external-" + round;
				external.put(externalKey);
				external.flush();
				Files.copy(replacementFile, cacheFile, StandardCopyOption.REPLACE_EXISTING);
				Files.setLastModifiedTime(cacheFile, FileTime.fromMillis(stamp));
				cache.reload();
				assertNotNull(
						cache.read(externalKey),
						() -> "round " + currentRound + ": a reload must merge the key the outside generation added");
				for (int index = 0; index < survivors; index++) {
					String key = "key-" + index;
					assertNotNull(
							cache.read(key),
							() -> "round " + currentRound + ": a surviving key vanished during the reload");
				}
			}
		} finally {
			stop.set(true);
			reader.join(10_000);
		}

		assertFalse(reader.isAlive(), "the reader must stop promptly");
		assertNull(readerFailure.get(), () -> "the reader failed: " + readerFailure.get());
		assertTrue(reads.get() > 0, "the reader must have observed the cache while it flushed and reloaded");
		assertEquals(0, misses.get(), () -> "a surviving key read as absent during a reload: " + firstMissing.get());
	}

	private static void decodeInto(StringRecords decoder, Path cacheFile, Path decodedFile, long stampMillis)
			throws IOException {
		Files.copy(cacheFile, decodedFile, StandardCopyOption.REPLACE_EXISTING);
		Files.setLastModifiedTime(decodedFile, FileTime.fromMillis(stampMillis));
		decoder.reload();
	}

	/** Each value is its own key, so a decode either keeps a record byte for byte or drops it, never rewrites it. */
	private static final class StringRecords extends BinaryRecordCache<String> {
		private StringRecords(Path cacheFile) {
			super(cacheFile, "concurrency property test");
		}

		static StringRecords open(Path cacheFile) {
			StringRecords records = new StringRecords(cacheFile);
			records.syncFromDisk();
			return records;
		}

		private void put(String key) {
			writeRecord(key, key);
		}

		private String read(String key) {
			return readRecord(key);
		}

		private void reload() {
			syncFromDisk();
		}

		@Override
		protected int formatVersion() {
			return 1;
		}

		@Override
		protected void writeValue(DataOutputStream out, String record) throws IOException {
			writeString(out, record);
		}

		@Override
		protected String readValue(DataInputStream in) throws IOException {
			return readString(in);
		}

		@Override
		protected boolean belongsTo(String record, String key) {
			return record != null && record.equals(key);
		}
	}
}
