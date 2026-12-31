package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ForceProfile;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.fs.Sha512Cache;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.utils.BoundedFanOut;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;
import pl.skidam.automodpack_core.utils.Threads;

/**
 * Verified downloads remain private until all content and namespace barriers have completed. {@link #flush} forces
 * every held file (in parallel across up to 4 workers on non-rotational stores), publishes them to the CAS, forces
 * touched shard directories, and writes cache records. On rotational stores one background thread forces held files
 * while the downloads run, so {@link #flush} forces only what it did not reach. A force that failed fails only its own
 * object; the rest publish. Held files surviving a crash are untrusted and must be rehashed.
 */
final class ObjectBatch {
	private static final Logger LOGGER = LogManager.getLogger(ObjectBatch.class);

	static final class Held {
		final String sha1;
		final String sha512;
		final long size;
		final Path file;
		final QueuedDownload task;
		/** Written by the thread that forces the file, read after the background force and the join fan-out are done. */
		Throwable failure;
		/** Only a forced object may publish. */
		boolean forced;
		/** Done once the background thread no longer touches the file, whether it forced the file or left it to the join. */
		CompletableFuture<Void> background = CompletableFuture.completedFuture(null);

		Held(String sha1, long size, Path file, QueuedDownload task) {
			this(sha1, null, size, file, task);
		}

		Held(String sha1, String sha512, long size, Path file, QueuedDownload task) {
			this.sha1 = sha1;
			this.sha512 = sha512;
			this.size = size;
			this.file = file;
			this.task = task;
		}
	}

	enum Step {
		BEFORE_FORCE, FORCED, BEFORE_PUBLISH, PUBLISHED, DIRECTORY_FORCED, BEFORE_RECORD, RECORDED
	}

	@FunctionalInterface
	interface Probe {
		void reached(Step step, Path path);
	}

	// Receipt, 256 CAS shard directories forced: Linux NVMe 1 worker 90-390 ms, 4 workers 27-180 ms, 8 workers 74-90 ms;
	// Windows 11 NTFS 15 ms vs 5 ms, where a directory cannot be opened for a force at all. Rotational stores never fan out.
	// Receipt, join-time file forces on Linux NVMe/btrfs: 64 x 256 KiB fresh files 1 worker 92-100 ms vs 4 workers 25-29 ms;
	// 256 x 64 KiB files 1 worker 143-178 ms vs 4 workers 52-53 ms. The same cap serves both joins on solid-state stores.
	private static final int MAX_PARALLEL_FORCES = 4;
	// Receipt, background thread vs forcing at join on a spinning disk (NTFS in a Windows 11 VM, same files each way):
	// 90 files at 12.5 MB/s waited 81 ms vs 964-1141 ms at join; 200 files at 100 MB/s took 5.3-6.9 s vs 6.5-8.4 s overall.

	private final Probe probe;
	private final DataRootResolver.Layout dataLayout;
	private final DataRootResolver.Location owner;
	private final Path stagingDirectory;
	/** Null when every force runs on the thread that calls {@link #flush}. */
	private final ExecutorService backgroundForce;
	private final CompletableFuture<Boolean> notRotational;
	private final Object admission = new Object();
	private final ArrayDeque<Held> held = new ArrayDeque<>();
	private final Set<Path> owned = ConcurrentHashMap.newKeySet();
	// Serializes whole flushes, so only one publisher owns the cache file and one drain wins the ledger.
	private final Object flushLock = new Object();
	private volatile Boolean enforcementWorks;
	// Written under admission, so no hold submits to a pool that is already shut down.
	private volatile boolean closed;
	// Under admission: the run published for the last time, so nothing held from here on is ever flushed.
	private boolean ended;
	// One additive lease per batch: every held object is pinned before it can reach the CAS, and a growing download
	// never replaces another in-flight pin the way a receipt rewrite did.
	private SharedObjectOwnership.Lease objectLease;

	static ObjectBatch parallel(
			DataRootResolver.Layout layout,
			Path stagingDirectory,
			DataRootResolver.Location owner) {
		return new ObjectBatch(layout, stagingDirectory, (step, path) -> {}, ForceProfile.MEASURED, owner);
	}

	ObjectBatch(DataRootResolver.Layout layout) {
		this(layout, layout.stagingDirectory(), (step, path) -> {}, null, null);
	}

	ObjectBatch(DataRootResolver.Layout layout, Path stagingDirectory, Probe probe, ForceProfile.Check forceProfile) {
		this(layout, stagingDirectory, probe, forceProfile, null);
	}

	/** Without a force profile the batch starts no threads and forces everything on the thread that flushes. */
	ObjectBatch(DataRootResolver.Layout layout, Path stagingDirectory, Probe probe, ForceProfile.Check forceProfile,
			DataRootResolver.Location owner) {
		this.dataLayout = Objects.requireNonNull(layout, "layout");
		this.stagingDirectory = Objects.requireNonNull(stagingDirectory, "stagingDirectory");
		this.probe = Objects.requireNonNull(probe, "probe");
		this.owner = owner;
		if (forceProfile == null) {
			this.backgroundForce = null;
			this.notRotational = CompletableFuture.completedFuture(false);
		} else {
			this.backgroundForce = Executors.newSingleThreadExecutor(Threads.daemon("AutoModpackObjectForce"));
			// Measured before the downloads load the disk, which could make a solid-state store look rotational.
			this.notRotational = CompletableFuture
					.supplyAsync(() -> forceProfile.isNotRotational(layout.stagingDirectory()), backgroundForce);
		}
	}

	void hold(Held object) {
		synchronized (admission) {
			if (ended) {
				releaseSliceGuard(object.task);
				return;
			}
			owned.add(object.file);
			held.add(object);
			if (backgroundForce == null || closed) return;
			object.background = CompletableFuture
					.runAsync(() -> { if (!closed && !canParallelForce()) forceOnce(object); }, backgroundForce);
		}
	}

	/** Pins a whole flush batch before any of its bytes can enter the CAS, one lease write instead of one per object. */
	private synchronized void pin(List<Held> pending) throws IOException {
		if (owner == null) return;
		Set<String> hashes = new HashSet<>();
		for (Held object : pending) hashes.add(object.sha1);
		if (hashes.isEmpty()) return;
		if (objectLease == null) objectLease = SharedObjectOwnership.acquireLease(owner, hashes);
		else objectLease.add(hashes);
	}

	private synchronized void releaseLease() {
		SharedObjectOwnership.Lease lease = objectLease;
		objectLease = null;
		if (lease == null) return;
		try {
			lease.close();
		} catch (IOException e) {
			LOGGER.warn("Could not release the object lease for {}", dataLayout.root(), e);
		}
	}

	int size() {
		synchronized (admission) {
			return held.size();
		}
	}

	boolean holds(Path file) {
		return owned.contains(file);
	}

	/** Creates the task's slice directory {@code staging/<sha1>/}; null with the failure recorded means the attempt cannot start. */
	Path preparePartial(QueuedDownload task) {
		try {
			if (task.partialFile == null) {
				task.partialFile = PartialResume.directory(stagingDirectory, task.sha1);
				Files.createDirectories(task.partialFile);
				task.sliceGuard = PartialResume.acquireSlice(task.partialFile);
			}
			return task.partialFile;
		} catch (IOException e) {
			task.lastFailureCategory = DownloadManager.FailureCategory.LOCAL_STORAGE;
			LOGGER.warn("Failed to create temporary CAS object {}", task.sha1, e);
			return null;
		}
	}

	/**
	 * Verifies the finished slices and swaps them into the CAS store; false with the failure recorded means the download is
	 * retried. A one-tile object is moved to a private name and published as is; a larger one is hashed in one pass and
	 * published without stitching, so the payload is written once by its transfer and read once by its hash.
	 */
	boolean promote(QueuedDownload task, Path partial) {
		return promote(task, partial, null, null);
	}

	/**
	 * Same promotion when the caller already computed the exact in-order SHA-1 (sequential stream or verified ZIP delta),
	 * skipping a redundant full disk read-back while still checking exact size and digest.
	 */
	boolean promote(QueuedDownload task, Path partial, String precomputedSha1) {
		return promote(task, partial, precomputedSha1, null);
	}

	boolean promote(QueuedDownload task, Path partial, String precomputedSha1, String precomputedSha512) {
		Path assembled = PartialResume.newHeldFile(partial);
		boolean heldHere = false;
		try {
			String sha1;
			String sha512;
			if (precomputedSha1 != null && (precomputedSha512 != null || task.expectedSha512 == null)) {
				if (!PartialResume.adoptSoleTile(partial, assembled, task.fileSize)) {
					PartialResume.assembleVerified(partial, assembled, task.fileSize);
				}
				sha1 = precomputedSha1;
				sha512 = precomputedSha512;
			} else if (PartialResume.adoptSoleTile(partial, assembled, task.fileSize)) {
				HashUtils.ContentDigests digests = HashUtils.digestBoth(assembled);
				sha1 = digests.sha1();
				sha512 = digests.sha512();
			} else {
				HashUtils.ContentDigests digests = PartialResume.assembleHashingBoth(partial, assembled, task.fileSize);
				sha1 = digests.sha1();
				sha512 = digests.sha512();
			}
			VerifiedFileTransfer
					.requireHashed(assembled, task.fileSize, task.sha1, sha1, task.expectedSha512, sha512, task.name);
			PartialResume.deleteTiles(partial, task.fileSize);
			hold(new Held(task.sha1, sha512, task.fileSize, assembled, task));
			heldHere = true;
			// The batch owns the slice directory from here: it deletes it once the object is durable in the store.
			task.partialFile = null;
		} catch (Sha1CollisionException collision) {
			task.collision = collision;
			task.lastFailureCategory = DownloadManager.FailureCategory.COLLISION;
			LOGGER.error("SHA-1 collision detected for downloaded file {}", task.name, collision);
			deletePartial(task);
			return false;
		} catch (VerifiedFileTransfer.VerificationMismatchException e) {
			task.lastFailureCategory = DownloadManager.FailureCategory.REMOTE_SOURCE;
			LOGGER.warn("Size or hash mismatch for downloaded file {}", task.name);
			deletePartial(task);
			return false;
		} catch (IOException e) {
			task.lastFailureCategory = DownloadManager.FailureCategory.LOCAL_STORAGE;
			LOGGER.warn("Failed to persist verified CAS object {}", task.name, e);
			deletePartial(task);
			return false;
		} finally {
			if (!heldHere) {
				try {
					ImmutableFiles.deleteIfExists(assembled);
				} catch (IOException ignored) {
					// Best-effort cleanup in a finally block; it must not mask the outcome above.
				}
			}
		}
		task.lastFailureCategory = DownloadManager.FailureCategory.UNKNOWN;
		return true;
	}

	/**
	 * Holds an object an earlier run verified but may have lost to a power cut before its sync, so this run's batch
	 * publishes it with everything else. The held bytes are untrusted, so they are hashed again; true means the batch
	 * now owns them.
	 */
	boolean adoptHeld(QueuedDownload task) {
		Path directory = PartialResume.directory(stagingDirectory, task.sha1);
		try {
			for (Path heldFile : PartialResume.heldFiles(directory)) {
				if (holds(heldFile)) continue;
				try {
					HashUtils.ContentDigests digests = HashUtils.digestBoth(heldFile);
					VerifiedFileTransfer.requireHashed(
							heldFile, task.fileSize, task.sha1, digests.sha1(), task.expectedSha512, digests.sha512(),
							task.name);
					hold(new Held(task.sha1, digests.sha512(), task.fileSize, heldFile, task));
					return true;
				} catch (Sha1CollisionException collision) {
					LOGGER.warn("Dropping a held copy of {} that shares SHA-1 with a different SHA-512", task.name);
					ImmutableFiles.deleteIfExists(heldFile);
				} catch (VerifiedFileTransfer.VerificationMismatchException torn) {
					LOGGER.info("Dropping a held copy of {} that did not survive to its sync", task.name);
					ImmutableFiles.deleteIfExists(heldFile);
				}
			}
		} catch (IOException e) {
			LOGGER.debug("Could not adopt a held copy of {}; downloading it again", task.name, e);
		}
		return false;
	}

	/** Deletes the task's slice directory; the next attempt, if any, starts from zero. */
	static void deletePartial(QueuedDownload task) {
		releaseSliceGuard(task);
		if (task.partialFile == null) return;
		PartialResume.delete(task.partialFile);
		task.partialFile = null;
	}

	static void releaseSliceGuard(QueuedDownload task) {
		if (task.sliceGuard == null) return;
		task.sliceGuard.close();
		task.sliceGuard = null;
	}

	/**
	 * Releases the batch's ownership lease once a flush already in flight has finished. The background thread ends after
	 * the force it is in, never interrupted because that would close the file mid-force; a later flush forces the rest.
	 */
	void close() {
		synchronized (admission) {
			closed = true;
			if (backgroundForce != null) backgroundForce.shutdown();
		}
		synchronized (flushLock) {
			releaseLease();
		}
	}

	/**
	 * Closes the batch after its run's last flush. A worker of a cancelled run can still verify an object after that, and
	 * its file stays in staging, where {@link #adoptHeld} lets the next run take it.
	 */
	void end() {
		close();
		synchronized (admission) {
			ended = true;
			for (Held unpublished : held) {
				releaseSliceGuard(unpublished.task);
				owned.remove(unpublished.file);
			}
			held.clear();
		}
	}

	/** Waits for the background thread of a closed batch; false when it is still at the disk after {@code nanos}. */
	boolean awaitBackground(long nanos) throws InterruptedException {
		return backgroundForce == null || backgroundForce.awaitTermination(nanos, TimeUnit.NANOSECONDS);
	}

	/**
	 * Forces every held file before publishing any, then persists namespace barriers and cache records.
	 */
	List<QueuedDownload> flush() {
		synchronized (flushLock) {
			List<Held> pending;
			synchronized (admission) {
				pending = new ArrayList<>(held);
				held.clear();
			}
			try {
				return pending.isEmpty() ? List.of() : publish(pending);
			} finally {
				for (Held next : pending) owned.remove(next.file);
			}
		}
	}

	/** The batch's own force: one read-only enforcement verdict per store, then the seal-and-force itself. */
	private void forceHeld(Path file) throws IOException {
		probe.reached(Step.BEFORE_FORCE, file);
		if (enforcementWorks == null) enforcementWorks = ImmutableFiles.enforcementWorks(file);
		ImmutableFiles.protectAndForce(file, enforcementWorks);
		probe.reached(Step.FORCED, file);
	}

	private void forceOnce(Held held) {
		if (held.forced || held.failure != null) return;
		try {
			forceHeld(held.file);
			held.forced = true;
		} catch (IOException failure) {
			held.failure = failure;
		}
	}

	private List<QueuedDownload> publish(List<Held> pending) {
		List<QueuedDownload> failed = new ArrayList<>();
		// Join ignores interrupts and leaves the background thread done with every file before any is published or deleted.
		CompletableFuture.allOf(pending.stream().map(object -> object.background).toArray(CompletableFuture[]::new))
				.join();
		try {
			pin(pending);
		} catch (IOException e) {
			for (Held object : pending) {
				fail(object, failed, e);
				discard(object);
			}
			return failed;
		}
		forceAtJoinAll(pending);
		List<Held> forced = new ArrayList<>(pending.size());
		for (Held next : pending) {
			if (next.forced) forced.add(next);
			else fail(next, failed, next.failure);
		}

		Map<Path, List<Held>> byDirectory = new LinkedHashMap<>();
		Identity identity = Identity.of(dataLayout.root());
		Sha512Cache sha512Cache = identity.sha512;
		for (Held object : forced) {
			try {
				probe.reached(Step.BEFORE_PUBLISH, object.file);
				Path parent = VerifiedFileTransfer
						.publish(
								VerifiedFileTransfer.Request
										.of(
												object.file, dataLayout.objectFile(object.sha1), object.size,
												object.sha1, VerifiedFileTransfer.How.MOVE,
												VerifiedFileTransfer.Collision.ALWAYS_REPLACE,
												VerifiedFileTransfer.Protection.IMMUTABLE)
										.cache(identity.files)
										.expectedSha512(object.sha512)
										.sha512Cache(sha512Cache)
										.fileName(object.task.name)
										.deferred()
										.sealedSource())
						.directory();
				probe.reached(Step.PUBLISHED, dataLayout.objectFile(object.sha1));
				byDirectory.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(object);
			} catch (IOException e) {
				fail(object, failed, e);
			}
		}
		fanOut("AutoModpackCasDirForce", List.copyOf(byDirectory.keySet()), this::forceDirectory);
		List<Held> durable = new ArrayList<>(forced.size());
		for (List<Held> objects : byDirectory.values()) durable.addAll(objects);
		if (!durable.isEmpty()) {
			Map<Path, String> records = new LinkedHashMap<>(durable.size());
			for (Held object : durable) {
				Path target = dataLayout.objectFile(object.sha1);
				probe.reached(Step.BEFORE_RECORD, target);
				records.put(target, object.sha1);
				if (object.sha512 != null) {
					try {
						sha512Cache.recordImmutable(target, object.sha1, object.sha512);
					} catch (IOException e) {
						LOGGER.debug("Could not record cached SHA-512 for published CAS object {}", object.sha1, e);
					}
				}
			}
			FileCache cache = identity.files;
			try {
				cache.overwriteCacheBatch(records);
				for (Held object : durable) probe.reached(Step.RECORDED, dataLayout.objectFile(object.sha1));
			} catch (IOException batchFailure) {
				// One bad stat must not hide the rest: fall back to the per-object path that isolates it.
				for (Held object : durable) {
					try {
						cache.overwriteCache(dataLayout.objectFile(object.sha1), object.sha1);
						probe.reached(Step.RECORDED, dataLayout.objectFile(object.sha1));
					} catch (IOException e) {
						LOGGER.warn(
								"Could not record cached hash for published CAS object {}; it will be rehashed on next read",
								object.sha1, e);
					}
				}
			}
		}
		for (Held next : pending) discard(next);
		return failed;
	}

	/** Forces held objects at join; fans out across a small pool on non-rotational stores when multiple objects wait. */
	private void forceAtJoinAll(List<Held> items) {
		// Seed enforcementWorks on this thread before workers read it so each worker sees the same verdict without racing.
		if (enforcementWorks == null && !items.isEmpty()) forceOnce(items.get(0));
		fanOut("AutoModpackJoinForce", items, this::forceOnce);
	}

	private <T> void fanOut(String name, List<T> items, Consumer<T> action) {
		if (items.isEmpty()) return;
		if (!canParallelForce()) {
			for (T item : items) action.accept(item);
			return;
		}
		try {
			BoundedFanOut.map(name, parallelForces(), items, item -> {
				action.accept(item);
				return null;
			});
		} catch (InterruptedIOException e) {
			// Durability outranks the interrupt: whatever the pool did not reach is forced here.
			for (T item : items) action.accept(item);
		}
	}

	private Void forceDirectory(Path directory) {
		FileTrees.forceDirectory(directory);
		probe.reached(Step.DIRECTORY_FORCED, directory);
		return null;
	}

	private boolean canParallelForce() {
		return notRotational.join();
	}

	private static int parallelForces() {
		return Math.min(MAX_PARALLEL_FORCES, Runtime.getRuntime().availableProcessors());
	}

	/** A held object whose own publication failed is still a success when the store already has its verified bytes. */
	private void fail(Held object, List<QueuedDownload> failed, Throwable cause) {
		if (cause instanceof Sha1CollisionException collision) {
			object.task.collision = collision;
			object.task.lastFailureCategory = DownloadManager.FailureCategory.COLLISION;
			LOGGER.error("Refusing to overwrite colliding CAS object {} for {}", object.sha1, object.task.name, cause);
			failed.add(object.task);
			return;
		}
		Path target = dataLayout.objectFile(object.sha1);
		if (FileIntegrity.matches(target, object.size, object.sha1)) {
			LOGGER.debug("Verified CAS object {} was published by another download", object.sha1, cause);
			return;
		}
		if (!Files.exists(object.file, LinkOption.NOFOLLOW_LINKS)) {
			// The staged bytes were removed under the run: no storage condition failed and the next acquisition can fetch them again.
			LOGGER.warn(
					"The staged copy of {} was removed before it could be published; it is downloaded again",
					object.task.name);
			object.task.lastFailureCategory = DownloadManager.FailureCategory.UNKNOWN;
		} else {
			LOGGER.warn("Failed to persist verified CAS object {}", object.task.name, cause);
			object.task.lastFailureCategory = DownloadManager.FailureCategory.LOCAL_STORAGE;
		}
		failed.add(object.task);
	}

	private static void discard(Held object) {
		try {
			ImmutableFiles.deleteIfExists(object.file);
		} catch (IOException ignored) {
			// Best-effort cleanup of a discarded object.
		}
		releaseSliceGuard(object.task);
		PartialResume.delete(object.file.getParent());
	}
}
