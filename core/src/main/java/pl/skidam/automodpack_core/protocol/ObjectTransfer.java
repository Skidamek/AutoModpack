package pl.skidam.automodpack_core.protocol;

import static pl.skidam.automodpack_core.protocol.DownloadClient.LANES;
import static pl.skidam.automodpack_core.protocol.DownloadClient.RETRY_SCHEDULER;
import static pl.skidam.automodpack_core.protocol.NetUtils.WIRE_CHUNK_BYTES;
import static pl.skidam.automodpack_core.protocol.NetUtils.closeQuietly;
import static pl.skidam.automodpack_core.protocol.NetworkTimings.TAKE_RATE_FLOOR_BYTES_PER_SECOND;
import static pl.skidam.automodpack_core.protocol.NetworkTimings.TRANSFER_WRITE_STALL_TIMEOUT;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.net.RateFuse;
import pl.skidam.automodpack_core.protocol.Connection.ObjectTake;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * One object transfer into the slice directory: the lowest gap is taken first, further takes steal from the highest,
 * and a failed take retries a bounded number of times. All bookkeeping runs inside the transfer lock.
 */
final class ObjectTransfer {
	private static final Logger LOGGER = LogManager.getLogger(ObjectTransfer.class);

	// Survives two consecutive lane deaths (each retry picks a fresh lane via laneCounter); a third failure means the server, not a lane, is gone.
	private static final int MAX_TAKE_ATTEMPTS = 3;
	// The physical flow-control bound, receipted: 5 lanes x 16 MiB / the 4 MiB take = 20 unsettled takes (the loss
	// bench cut the lane window from 64 MiB). A transfer's settles always re-pump it, so it cannot go dormant.
	private static final int MAX_OUTSTANDING_TAKES = (int) (LANES * NetUtils.PIPELINE_WINDOW_BYTES / WIRE_CHUNK_BYTES);
	// The AIMD floor: one take per lane. Under loss the cap may fall this low, because a refused window costs
	// waiting while an oversized one costs re-downloading everything queued behind a dropped segment.
	private static final int MIN_OUTSTANDING_TAKES = LANES;

	private final byte[] sha1Hex;
	private final Path directory;
	private final long fileSize;
	private final IntConsumer progress;
	private final LanePool lanes;
	private final DownloadClient client;
	private final CompletableFuture<Path> future = new CompletableFuture<>();
	private final Object lock = new Object();
	private final ArrayDeque<long[]> remaining;
	// A retry may re-deliver bytes a failed attempt already counted (a partial tile is rewritten from its start), so the
	// aggregate, never one take's watermark alone, is what keeps the reported progress at or below the object's size.
	private final AtomicLong progressed = new AtomicLong();
	private int pendingItems;
	private Throwable error;
	private final long stored;
	/** Written under the lock; a transfer turns whole at most once. */
	private volatile boolean whole;
	private final int submittedEpoch;

	ObjectTransfer(byte[] sha1Hex, Path directory, long fileSize, IntConsumer progress, LanePool lanes,
			DownloadClient client) throws IOException {
		this.sha1Hex = sha1Hex;
		this.directory = directory;
		this.fileSize = fileSize;
		this.progress = progress;
		this.lanes = lanes;
		this.client = client;
		this.submittedEpoch = lanes.epoch();
		this.remaining = new ArrayDeque<>(PartialResume.remaining(directory, fileSize));
		this.stored = PartialResume.presentBytes(directory, fileSize);
		this.whole = client.host().takesWhole(fileSize, stored);
	}

	CompletableFuture<Path> start() {
		if (remaining.isEmpty()) {
			future.complete(directory);
			return future;
		}
		synchronized (lock) {
			pendingItems = 1;
		}
		if (whole) {
			submitWhole(1, new AtomicLong());
			return future;
		}
		long[] head = remaining.pollFirst();
		int lane = Math.floorMod(client.nextLane.getAndIncrement(), LANES);
		LOGGER.debug("[download] lane {} takes bytes {}..{} of {}", lane, head[0], head[1], objectName());
		submitTake(new Take(head[0], head[1], lane, 1, 0), new AtomicLong());
		pump();
		return future;
	}

	// The adaptive bound halves per wire failure and doubles back per window of clean settles.
	private int outstandingCap = MAX_OUTSTANDING_TAKES;
	private int cleanSettles;

	/** Issues tail takes under the adaptive bound; every settle re-pumps. */
	private void pump() {
		while (true) {
			Take take;
			synchronized (lock) {
				if (error != null || pendingItems >= outstandingCap || remaining.isEmpty()) return;
				long[] range = remaining.pollLast();
				pendingItems++;
				take = new Take(range[0], range[1], Math.floorMod(client.nextLane.getAndIncrement(), LANES), 1, 0);
			}
			LOGGER.debug(
					"[download] lane {} takes bytes {}..{} of {}", take.lane(), take.start(), take.end(), objectName());
			submitTake(take, new AtomicLong());
		}
	}

	private void submitTake(Take take, AtomicLong takeBytes) {
		client.takesSubmitted.incrementAndGet();
		AtomicReference<Connection> lane = new AtomicReference<>();
		// Decoded counts past the retried attempt's watermark, so already-counted bytes never re-fire. The rate fuse
		// closes the lane asynchronously, never from the reader's stack, so the retry ladder can recover the take.
		long objectBytes = take.end() >= 0 ? take.end() - take.start() + 1 : fileSize - take.start();
		long budgetNanos = takeBudgetNanos(objectBytes);
		RateFuse trickleFuse = new RateFuse(TAKE_RATE_FLOOR_BYTES_PER_SECOND, budgetNanos, 1, System::nanoTime, () -> {
			LOGGER.warn(
					"Take of {} on {} drained {} under the {} B/s floor across its {} s budget; fusing the lane and letting the retry ladder recover it",
					objectName(), client.endpointHost, ByteFormat.formatSize(objectBytes),
					TAKE_RATE_FLOOR_BYTES_PER_SECOND, budgetNanos / 1_000_000_000L);
			Connection fusedLane = lane.get();
			if (fusedLane != null) DownloadClient.NET_EXECUTOR.execute(() -> closeQuietly(fusedLane));
		});
		IntConsumer chunkCallback = bytes -> {
			onChunk(take, takeBytes, bytes);
			trickleFuse.onBytes(bytes);
		};
		CompletableFuture<Path> result;
		try {
			long debit = ObjectTake.debit(take.start(), take.end());
			// Every tile lands at its absolute offset in the object's one data file, so nothing has to be stitched later.
			result = lanes.withSlot(take.lane(), debit, connection -> {
				lane.set(connection);
				return connection.sendDownloadFile(
						sha1Hex, ObjectTake.rangedSlice(
								PartialResume.dataFile(directory), chunkCallback, take.start(), take.end(), fileSize));
			}, submittedEpoch);
		} catch (Throwable submitFailure) {
			onTakeSettled(take, takeBytes, submitFailure);
			return;
		}
		result.whenComplete((path, takeError) -> onTakeSettled(take, takeBytes, takeError));
	}

	/** Keeps the bytes a failed take already landed, so the next attempt resumes inside its tile instead of re-fetching it. */
	private void noteTakeProgress(Take take, AtomicLong takeBytes, Throwable takeError) {
		// An open-ended take replays from zero, a host without usable ranges cannot be resumed at all, and a stale range is about to
		// be dropped: only a bounded take of a live partial leaves bytes worth resuming behind.
		if (take.end() < 0 || takeError instanceof RangeUnusableException) return;
		if (takeError instanceof HttpStatusException status
				&& status.verdict() == HttpStatusException.Verdict.STALE_RANGE) {
			return;
		}
		try {
			long sliceStart = PartialResume.sliceStart(take.start());
			PartialResume.noteProgress(
					directory, sliceStart, fileSize,
					take.start() - sliceStart + Math.max(0, takeBytes.get() - take.progressBase()));
		} catch (IOException ignored) {
			// A frontier we could not record only costs one tile of re-download; the take's own verdict stands.
		}
	}

	/** The provider's Retry-After, else a jittered 1-2 s default so a stampede does not retry in lockstep. */
	static long retryDelayMillis(Throwable takeError) {
		if (!(takeError instanceof HttpStatusException status)
				|| status.verdict() != HttpStatusException.Verdict.THROTTLED) {
			return 0;
		}
		if (status.retryAfterMillis() > 0) return status.retryAfterMillis();
		return NetworkTimings.THROTTLE_RETRY_FALLBACK_MIN_MILLIS
				+ ThreadLocalRandom.current().nextLong(NetworkTimings.THROTTLE_RETRY_FALLBACK_JITTER_MILLIS);
	}

	static boolean permanent(Throwable takeError) {
		if (takeError instanceof HttpStatusException status) return status.verdict().finalForSource();
		return takeError instanceof LocalStorageException || takeError instanceof RangeUnusableException
				|| takeError instanceof CertificateRejectedException
				|| takeError instanceof ObjectSizeMismatchException;
	}

	/** A 4 MiB slice gets ~1024 s at the 4 KiB/s floor, never below the 90 s stall window. */
	static long takeBudgetNanos(long sliceBytes) {
		if (sliceBytes > Long.MAX_VALUE / 1_000_000_000L) return Long.MAX_VALUE; // the honest budget for a >8.6 GiB slice saturates instead of overflowing negative
		return Math.max(
				TRANSFER_WRITE_STALL_TIMEOUT.toNanos(), sliceBytes * 1_000_000_000L / TAKE_RATE_FLOOR_BYTES_PER_SECOND);
	}

	/** Halves the bound on a wire failure, never below one take per lane. */
	static int reduceOutstandingCap(int outstandingCap) {
		return Math.max(MIN_OUTSTANDING_TAKES, outstandingCap / 2);
	}

	private void onTakeSettled(Take take, AtomicLong takeBytes, Throwable takeError) {
		// A whenComplete callback hands over a CompletionException; unwrap it before any verdict reads the failure type.
		if (takeError != null) {
			takeError = Throwables.unwrap(takeError);
			noteTakeProgress(take, takeBytes, takeError);
		} else {
			try {
				PartialResume.commit(directory, PartialResume.sliceStart(take.start()), fileSize);
			} catch (IOException e) {
				takeError = new LocalStorageException("Failed to promote downloaded object slice", e);
			}
		}
		// What tiles of this host fail with is no longer about the take: the transfer turns whole once they all settled.
		if (takeError != null && !whole && client.host().rangesUnusable()
				&& (takeError instanceof RangeUnusableException || !permanent(takeError))) {
			client.bytesDownloaded.addAndGet(takeBytes.get());
			settleTile(new TurnWhole(takeError));
			return;
		}
		// Pack-hygiene verdicts and the player's no are final; a lost lane or timeout is worth another attempt.
		boolean retried = takeError != null && !permanent(takeError) && take.attempt() < MAX_TAKE_ATTEMPTS
				&& submittedEpoch == lanes.epoch();
		if (retried) {
			client.takeRetries.incrementAndGet();
			synchronized (lock) {
				// The wire proved the current bound buys re-downloads; shrink it before the retry.
				if (outstandingCap > MIN_OUTSTANDING_TAKES) {
					outstandingCap = reduceOutstandingCap(outstandingCap);
				}
				cleanSettles = 0;
			}
			// The retried range stays charged. A throttle waits on the retry clock, never parking a lane's reader.
			long delayMillis = retryDelayMillis(takeError);
			boolean keepLane = HttpStatusException.verdictOf(takeError) == HttpStatusException.Verdict.THROTTLED;
			Runnable retry = () -> retryTake(take, takeBytes, keepLane);
			if (delayMillis > 0) RETRY_SCHEDULER.schedule(retry, delayMillis, TimeUnit.MILLISECONDS);
			else retry.run();
			return;
		}
		client.bytesDownloaded.addAndGet(takeBytes.get());
		settleTile(takeError);
	}

	/** Every tile that reached its end settles here once; the last one finishes the transfer or starts it whole. */
	private void settleTile(Throwable takeError) {
		boolean done;
		boolean turn;
		Throwable failure;
		synchronized (lock) {
			if (takeError == null && ++cleanSettles >= Math.max(MIN_OUTSTANDING_TAKES, outstandingCap)) {
				cleanSettles = 0;
				if (outstandingCap < MAX_OUTSTANDING_TAKES) {
					outstandingCap = Math.min(MAX_OUTSTANDING_TAKES, outstandingCap * 2);
				}
			}
			if (takeError != null && error == null) error = takeError;
			done = --pendingItems == 0 && (error != null || remaining.isEmpty() || whole);
			turn = done && error instanceof TurnWhole && submittedEpoch == lanes.epoch();
			if (turn) {
				whole = true;
				error = null;
				remaining.clear();
				pendingItems = 1;
			}
			failure = error instanceof TurnWhole abandoned ? abandoned.getCause() : error;
		}
		if (turn) {
			submitWhole(1, new AtomicLong());
		} else if (done) {
			finish(failure);
		} else {
			pump();
		}
	}

	/** The next attempt of a failed take, resumed behind the bytes its tile already holds. */
	private void retryTake(Take take, AtomicLong takeBytes, boolean keepLane) {
		if (submittedEpoch != lanes.epoch()) {
			onTakeSettled(take, takeBytes, new IOException("Download aborted"));
			return;
		}
		if (take.end() < 0) {
			submitWhole(take.attempt() + 1, takeBytes);
			return;
		}
		Take next;
		try {
			long sliceStart = PartialResume.sliceStart(take.start());
			long expected = PartialResume.sliceLength(sliceStart, fileSize);
			long present = PartialResume.present(directory, sliceStart, fileSize);
			if (present >= expected) {
				onTakeSettled(take, takeBytes, null);
				return;
			}
			int lane = keepLane ? take.lane() : Math.floorMod(client.nextLane.getAndIncrement(), LANES);
			next = new Take(sliceStart + present, sliceStart + expected - 1, lane, take.attempt() + 1, takeBytes.get());
		} catch (IOException e) {
			// Preparing the retry failed; another immediate retry would recurse on the same broken state forever.
			onTakeSettled(
					take, takeBytes, new LocalStorageException("Failed to prepare the retry for " + objectName(), e));
			return;
		}
		submitTake(next, takeBytes);
	}

	/**
	 * One plain GET of the whole object. The body starts at zero whatever is stored, so the bytes stored and counted
	 * before gate its progress; the shared counter still receipts every byte an attempt puts on the wire.
	 */
	private void submitWhole(int attempt, AtomicLong takeBytes) {
		client.takesSubmitted.incrementAndGet();
		Take take = new Take(0, -1, 0, attempt, stored + takeBytes.get() + progressed.get());
		OutputStream writer;
		try {
			writer = PartialResume.writer(directory, fileSize, 0);
		} catch (IOException e) {
			onTakeSettled(take, takeBytes, e);
			return;
		}
		IntConsumer chunkCallback = bytes -> onChunk(take, takeBytes, bytes);
		lanes.withSlot(
				0, WIRE_CHUNK_BYTES,
				connection -> connection
						.sendDownloadFile(sha1Hex, ObjectTake.openEnded(writer, chunkCallback, 0, fileSize)),
				submittedEpoch).whenComplete((path, takeError) -> {
					closeQuietly(writer); // onTakeSettled reports the take's real outcome
					onTakeSettled(take, takeBytes, takeError);
				});
	}

	/** Wire bytes always count toward the take; only those past what an earlier attempt already reported are progress. */
	private void onChunk(Take take, AtomicLong takeBytes, int bytes) {
		long counted = Math.min(bytes, Math.max(0, takeBytes.addAndGet(bytes) - take.progressBase()));
		if (counted > 0) reportProgress(counted);
	}

	/** Reports a progress delta, but never more than the object still owes: a retry may replay bytes already counted. */
	private void reportProgress(long bytes) {
		if (progress == null || bytes <= 0) return;
		int granted = 0;
		while (true) {
			long already = progressed.get();
			long room = fileSize - already;
			if (room <= 0) break;
			granted = (int) Math.min(bytes, room);
			if (progressed.compareAndSet(already, already + granted)) break;
		}
		if (granted > 0) progress.accept(granted);
	}

	private void finish(Throwable failure) {
		if (failure == null) {
			try {
				if (!PartialResume.complete(directory, fileSize)) {
					failure = new IOException("Incomplete slices for " + objectName());
				}
			} catch (IOException e) {
				failure = e;
			}
		}
		if (failure == null) future.complete(directory);
		else future.completeExceptionally(failure);
	}

	private String objectName() {
		return directory.getFileName().toString();
	}

	/** Ends the tiles of a host whose ranges are unusable, so the last one starts the object whole. */
	private static final class TurnWhole extends Exception {
		private TurnWhole(Throwable cause) {
			super(cause);
		}
	}

	private record Take(long start, long end, int lane, int attempt, long progressBase) {}
}
