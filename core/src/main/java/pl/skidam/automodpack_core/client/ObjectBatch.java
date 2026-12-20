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
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.utils.BoundedFanOut;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Threads;

/**
 * Verified downloads remain private until all content and namespace barriers have completed. One daemon pre-forces held
 * files of at most 64 MiB while downloads continue, starting lazily on the first eligible object; producers append
 * references and never wait for force IO or queue capacity. Larger or unknown-size files use the join-time force, as does
 * every object on a store whose probe force is slow. {@link #flush} closes admission, waits for every admitted force,
 * forces any remainder, and only then publishes, forces touched store directories, and writes cache records. A force that
 * failed fails only its own object; the rest publish. Held files surviving a crash are untrusted and must be rehashed.
 */
final class ObjectBatch {
	private static final Logger LOGGER = LogManager.getLogger(ObjectBatch.class);

	static final class Held {
		final String sha1;
		final long size;
		final Path file;
		final QueuedDownload task;
		/** Written by the force thread, read by its owner after the pool drained. */
		Throwable failure;
		/** Only a forced object may publish. */
		boolean forced;

		Held(String sha1, long size, Path file, QueuedDownload task) {
			this.sha1 = sha1;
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

	// Overlap up to 64 MiB objects on non-rotational stores so typical mod JARs and resource packs force while downloads
	// continue instead of stalling sequentially at joinAll(). Rotational stores still stay on the join-time path.
	private static final long MAX_ASYNC_FORCE_BYTES = 64L << 20;
	// Receipt, 256 CAS shard directories forced: Linux NVMe 1 worker 90-390 ms, 4 workers 27-180 ms, 8 workers 74-90 ms;
	// Windows 11 NTFS 15 ms vs 5 ms, where a directory cannot be opened for a force at all. Rotational stores never fan out.
	// Receipt, join-time file forces on Linux NVMe/btrfs: 64 x 256 KiB fresh files 1 worker 92-100 ms vs 4 workers 25-29 ms;
	// 256 x 64 KiB files 1 worker 143-178 ms vs 4 workers 52-53 ms. The same cap serves both joins on solid-state stores.
	private static final int MAX_PARALLEL_FORCES = 4;

	private final Probe probe;
	private final DataRootResolver.Layout dataLayout;
	private final DataRootResolver.Location owner;
	private final Path stagingDirectory;
	private final boolean asynchronous;
	// Guards the held ledger, the closed flag, and pump submission, so closing admission cannot race a producer's hold.
	private final Object admission = new Object();
	private final Object overlapProbe = new Object();
	private final Object forceAdmission = new Object();
	private final ArrayDeque<Held> held = new ArrayDeque<>();
	private final Set<Path> owned = ConcurrentHashMap.newKeySet();
	// Serializes whole flushes, so only one publisher owns the cache file and one drain wins the ledger.
	private final Object flushLock = new Object();
	private volatile Boolean enforcementWorks;
	private Boolean overlapForces;
	private boolean closed;
	private ExecutorService forcePool;
	private boolean forcePoolClosed;
	private boolean forcePoolFailed;
	// One additive lease per batch: every held object is pinned before it can reach the CAS, and a growing download
	// never replaces another in-flight pin the way a receipt rewrite did.
	private SharedObjectOwnership.Lease objectLease;

	static ObjectBatch asynchronous(DataRootResolver.Layout layout, Path stagingDirectory) {
		return new ObjectBatch(layout, stagingDirectory, (step, path) -> {}, true, null);
	}

	static ObjectBatch asynchronous(
			DataRootResolver.Layout layout,
			Path stagingDirectory,
			DataRootResolver.Location owner) {
		return new ObjectBatch(layout, stagingDirectory, (step, path) -> {}, true, owner);
	}

	ObjectBatch(DataRootResolver.Layout layout) {
		this(layout, layout.stagingDirectory(), (step, path) -> {}, false, null);
	}

	ObjectBatch(DataRootResolver.Layout layout, Probe probe) {
		this(layout, layout.stagingDirectory(), probe, false, null);
	}

	ObjectBatch(DataRootResolver.Layout layout, Path stagingDirectory, Probe probe, boolean asynchronous) {
		this(layout, stagingDirectory, probe, asynchronous, null);
	}

	ObjectBatch(DataRootResolver.Layout layout, Path stagingDirectory, Probe probe, boolean asynchronous,
			DataRootResolver.Location owner) {
		this.dataLayout = Objects.requireNonNull(layout, "layout");
		this.stagingDirectory = Objects.requireNonNull(stagingDirectory, "stagingDirectory");
		this.probe = Objects.requireNonNull(probe, "probe");
		this.asynchronous = asynchronous;
		this.owner = owner;
	}

	void hold(Held object) {
		boolean overlap = overlaps(object.size);
		synchronized (admission) {
			owned.add(object.file);
			held.add(object);
			if (!closed && overlap) submitForce(object);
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

	private boolean overlaps(long size) {
		if (!asynchronous || size < 0 || size > MAX_ASYNC_FORCE_BYTES) return false;
		synchronized (overlapProbe) {
			if (overlapForces == null) {
				overlapForces = ForceProfile.isNotRotationalStore(dataLayout.stagingDirectory());
				if (!overlapForces) {
					LOGGER.info("This store is not proven solid-state; held objects are forced at join");
				}
			}
			return overlapForces;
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
		return promote(task, partial, null);
	}

	/**
	 * Same promotion when the caller already computed the exact in-order SHA-1 (sequential stream or verified ZIP delta),
	 * skipping a redundant full disk read-back while still checking exact size and digest.
	 */
	boolean promote(QueuedDownload task, Path partial, String precomputedSha1) {
		Path assembled = PartialResume.newHeldFile(partial);
		boolean heldHere = false;
		try {
			String hashed;
			if (precomputedSha1 != null) {
				if (!PartialResume.adoptSoleTile(partial, assembled, task.fileSize)) {
					PartialResume.assembleVerified(partial, assembled, task.fileSize);
				}
				hashed = precomputedSha1;
			} else if (PartialResume.adoptSoleTile(partial, assembled, task.fileSize)) {
				hashed = HashUtils.hashFile(assembled);
			} else {
				hashed = PartialResume.assembleHashing(partial, assembled, task.fileSize);
			}
			VerifiedFileTransfer.requireHashed(assembled, task.fileSize, task.sha1, hashed);
			PartialResume.deleteTiles(partial, task.fileSize);
			hold(new Held(task.sha1, task.fileSize, assembled, task));
			heldHere = true;
			// The batch owns the slice directory from here: it deletes it once the object is durable in the store.
			task.partialFile = null;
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
					VerifiedFileTransfer
							.requireHashed(heldFile, task.fileSize, task.sha1, HashUtils.hashFile(heldFile));
					hold(new Held(task.sha1, task.fileSize, heldFile, task));
					return true;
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

	/** Closes async admission without interrupting native force IO; a flush already publishing finishes before the lease goes. */
	void close() {
		synchronized (flushLock) {
			synchronized (admission) {
				closed = true;
				releaseLease();
			}
		}
		closeForceAdmission();
	}

	/**
	 * Forces every remaining file before publishing any, then persists namespace barriers and cache records. An interrupt
	 * alone does not abandon an already verified batch: the wait finishes uninterruptibly and restores the flag.
	 */
	List<QueuedDownload> flush() {
		synchronized (flushLock) {
			List<Held> pending;
			synchronized (admission) {
				closed = true;
				pending = new ArrayList<>(held);
				held.clear();
			}
			closeForceAdmission();
			boolean interrupted = awaitForces();
			try {
				try {
					return pending.isEmpty() ? List.of() : publish(pending);
				} finally {
					for (Held next : pending) owned.remove(next.file);
				}
			} finally {
				if (interrupted) Thread.currentThread().interrupt();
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

	/**
	 * The never-overlapped object and the retry of a failure that never reached the force share this path; a retry first
	 * clears the read-only policy its failed attempt may have applied.
	 */
	private void forceAtJoin(Held held) {
		if (held.forced || terminal(held.failure)) return;
		if (held.failure != null) {
			try {
				ImmutableFiles.unprotect(held.file);
			} catch (IOException failure) {
				held.failure = failure;
				return;
			}
		}
		held.failure = null;
		try {
			forceHeld(held.file);
			held.forced = true;
		} catch (IOException failure) {
			held.failure = failure;
		}
	}

	/** Appends without waiting; a failed start leaves the item on the join-time path. */
	private void submitForce(Held held) {
		synchronized (forceAdmission) {
			if (forcePoolClosed) return;
			if (forcePool == null) {
				if (forcePoolFailed) return;
				try {
					forcePool = Executors.newSingleThreadExecutor(Threads.daemon("AutoModpackObjectForce"));
				} catch (Throwable failure) {
					forcePoolFailed = true;
					LOGGER.warn("Could not start the object force daemon; held objects are forced at join", failure);
					return;
				}
			}
			try {
				forcePool.execute(() -> attemptForce(held));
			} catch (Throwable failure) {
				forcePoolFailed = true;
				forcePool.shutdown();
			}
		}
	}

	/** A pump attempt fails only its own item: the failure is logged where it is captured because a cancelled run never reads it. */
	private void attemptForce(Held held) {
		try {
			forceAtJoin(held);
			if (held.failure != null) LOGGER.warn("Force of {} failed", held.file, held.failure);
		} catch (Throwable failure) {
			LOGGER.warn("Force of {} failed", held.file, failure);
			held.failure = failure;
		}
	}

	private void closeForceAdmission() {
		synchronized (forceAdmission) {
			forcePoolClosed = true;
			if (forcePool != null) forcePool.shutdown();
		}
	}

	/** Waits for every admitted force with the caller's interrupt flag restored afterwards. */
	private boolean awaitForces() {
		boolean interrupted = Thread.interrupted();
		ExecutorService pool;
		synchronized (forceAdmission) {
			pool = forcePool;
		}
		if (pool == null) return interrupted;
		while (!pool.isTerminated()) {
			try {
				pool.awaitTermination(1, TimeUnit.DAYS);
			} catch (InterruptedException ignored) {
				interrupted = true;
			}
		}
		return interrupted;
	}

	/** A force or close that reported failure cannot be proven durable by a second attempt, not even one with a fresh descriptor. */
	private static boolean terminal(Throwable failure) {
		if (failure == null) return false;
		if (failure instanceof ImmutableFiles.ForceFailedException) return true;
		// A close barrier error can be suppressed behind a preceding protection failure.
		for (Throwable suppressed : failure.getSuppressed()) {
			if (suppressed instanceof ImmutableFiles.ForceFailedException) return true;
		}
		return false;
	}

	private List<QueuedDownload> publish(List<Held> pending) {
		List<QueuedDownload> failed = new ArrayList<>();
		try {
			pin(pending);
		} catch (IOException e) {
			for (Held object : pending) {
				fail(object, failed, e);
				discard(object);
			}
			return failed;
		}
		List<Held> forced = new ArrayList<>(pending.size());
		List<Held> unforced = new ArrayList<>();
		for (Held next : pending) {
			if (!next.forced && !terminal(next.failure)) unforced.add(next);
		}
		forceUnforcedAtJoin(unforced);
		for (Held next : pending) {
			if (next.forced) forced.add(next);
			else fail(next, failed, next.failure);
		}

		Map<Path, List<Held>> byDirectory = new LinkedHashMap<>();
		for (Held object : forced) {
			try {
				probe.reached(Step.BEFORE_PUBLISH, object.file);
				Path parent = VerifiedFileTransfer
						.publish(
								VerifiedFileTransfer.Request.of(
										object.file, dataLayout.objectFile(object.sha1), object.size, object.sha1,
										VerifiedFileTransfer.How.MOVE, VerifiedFileTransfer.Collision.ALWAYS_REPLACE,
										VerifiedFileTransfer.Protection.IMMUTABLE).deferred().sealedSource())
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
			}
			FileCache cache = Identity.of(dataLayout.root()).files;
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

	/** Forces remaining unforced objects at join; fans out across a small pool on non-rotational stores when multiple objects remain. */
	private void forceUnforcedAtJoin(List<Held> unforced) {
		if (unforced.isEmpty()) return;
		if (!overlapsForces()) {
			for (Held next : unforced) forceAtJoin(next);
			return;
		}
		List<Held> remaining = unforced.stream().filter(held -> !held.forced && !terminal(held.failure)).toList();
		if (remaining.isEmpty()) return;
		// Seed enforcementWorks on this thread before workers read it so each worker sees the same verdict without racing.
		if (enforcementWorks == null) forceAtJoin(remaining.get(0));
		fanOut("AutoModpackJoinForce", remaining, this::forceAtJoin);
	}

	private <T> void fanOut(String name, List<T> items, Consumer<T> action) {
		if (items.isEmpty()) return;
		if (!overlapsForces()) {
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

	private boolean overlapsForces() {
		return asynchronous && Boolean.TRUE.equals(overlapForces);
	}

	private static int parallelForces() {
		return Math.min(MAX_PARALLEL_FORCES, Runtime.getRuntime().availableProcessors());
	}

	/** A held object whose own publication failed is still a success when the store already has its verified bytes. */
	private void fail(Held object, List<QueuedDownload> failed, Throwable cause) {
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
