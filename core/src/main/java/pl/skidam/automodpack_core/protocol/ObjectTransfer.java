package pl.skidam.automodpack_core.protocol;

import static pl.skidam.automodpack_core.protocol.DownloadClient.LANES;
import static pl.skidam.automodpack_core.protocol.DownloadClient.RETRY_SCHEDULER;
import static pl.skidam.automodpack_core.protocol.NetUtils.TAKE_RATE_FLOOR_BYTES_PER_SECOND;
import static pl.skidam.automodpack_core.protocol.NetUtils.TRANSFER_WRITE_STALL_TIMEOUT;
import static pl.skidam.automodpack_core.protocol.NetUtils.WIRE_CHUNK_BYTES;
import static pl.skidam.automodpack_core.protocol.NetUtils.closeQuietly;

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
import java.util.function.IntSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.protocol.Connection.ObjectTake;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.RateFuse;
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
	private final IntSupplier epoch;
	private final DownloadClient client;
	private final CompletableFuture<Path> future = new CompletableFuture<>();
	private final Object lock = new Object();
	private final ArrayDeque<long[]> remaining;
	private int pendingItems;
	private Throwable error;
	private final boolean openEnded;
	private final int submittedEpoch;

	ObjectTransfer(byte[] sha1Hex, Path directory, long fileSize, IntConsumer progress, LanePool lanes, IntSupplier epoch, DownloadClient client) throws IOException {
		this.sha1Hex = sha1Hex;
		this.directory = directory;
		this.fileSize = fileSize;
		this.progress = progress;
		this.lanes = lanes;
		this.epoch = epoch;
		this.client = client;
		this.openEnded = client.rangeIgnoredHost();
		this.submittedEpoch = epoch.getAsInt();
		this.remaining = new ArrayDeque<>(PartialResume.remaining(directory, fileSize));
	}

	CompletableFuture<Path> start() {
		if (remaining.isEmpty()) {
			future.complete(directory);
			return future;
		}
		synchronized (lock) {
			pendingItems = 1;
		}
		if (openEnded) {
			submitOpenEnded(1);
			return future;
		}
		long[] head = remaining.pollFirst();
		int lane = laneIndex();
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
				take = new Take(range[0], range[1], laneIndex(), 1, 0);
			}
			LOGGER.debug("[download] lane {} takes bytes {}..{} of {}", take.lane(), take.start(), take.end(), objectName());
			submitTake(take, new AtomicLong());
		}
	}

	private int laneIndex() {
		return Math.floorMod(client.nextLane.getAndIncrement(), LANES);
	}

	private void submitTake(Take take, AtomicLong takeBytes) {
		client.takesSubmitted.incrementAndGet();
		AtomicReference<Connection> lane = new AtomicReference<>();
		// Decoded counts past the retried attempt's watermark, so already-counted bytes never re-fire. The rate fuse
		// closes the lane asynchronously, never from the reader's stack, so the retry ladder can recover the take.
		long budgetNanos = takeBudgetNanos(sliceBytes(take));
		RateFuse trickleFuse = new RateFuse(TAKE_RATE_FLOOR_BYTES_PER_SECOND, budgetNanos, 1, System::nanoTime, () -> {
			WireTrace.log("TAKE_FUSED", "object", objectName(), "item", take.start() + "-" + take.end(), "budget", budgetNanos);
			LOGGER.warn("Take of {} on {} drained {} under the {} B/s floor across its {} s budget; fusing the lane and letting the retry ladder recover it",
					objectName(), client.endpointHost, ByteFormat.formatSize(sliceBytes(take)), TAKE_RATE_FLOOR_BYTES_PER_SECOND, budgetNanos / 1_000_000_000L);
			Connection fusedLane = lane.get();
			if (fusedLane != null) DownloadClient.NET_EXECUTOR.execute(() -> closeQuietly(fusedLane));
		});
		IntConsumer chunkCallback = bytes -> {
			takeBytes.addAndGet(bytes);
			long counted = Math.min(bytes, Math.max(0, takeBytes.get() - take.progressBase()));
			if (progress != null && counted > 0) progress.accept((int) counted);
			trickleFuse.onBytes(bytes);
		};
		CompletableFuture<Path> result;
		try {
			long sliceStart = PartialResume.sliceStart(take.start());
			Path slice = PartialResume.sliceTemp(directory, sliceStart);
			long writeAt = take.start() - sliceStart;
			long debit = ObjectTake.debit(take.start(), take.end());
			result = lanes.withSlot(take.lane(), debit, connection -> {
				lane.set(connection);
				return connection.sendDownloadFile(sha1Hex, ObjectTake.rangedSlice(slice, chunkCallback, take.start(), take.end(), fileSize, writeAt));
			}, submittedEpoch);
		} catch (Throwable submitFailure) {
			WireTrace.log("TAKE_FAIL", "object", objectName(), "item", take.start() + "-" + take.end(), "error", submitFailure);
			onTakeSettled(take, takeBytes, submitFailure);
			return;
		}
		result.whenComplete((path, takeError) -> onTakeSettled(take, takeBytes, takeError));
	}

	/** A bounded take's exact range, or the open-ended tail behind its start. */
	private long sliceBytes(Take take) {
		return take.end() >= 0 ? take.end() - take.start() + 1 : fileSize - take.start();
	}

	/** The provider's Retry-After, else a jittered 1-2 s default so a stampede does not retry in lockstep. */
	static long retryDelayMillis(Throwable takeError) {
		if (!(takeError instanceof HostThrottleException throttled)) return 0;
		if (throttled.retryAfterMillis() > 0) return throttled.retryAfterMillis();
		return 1000 + ThreadLocalRandom.current().nextLong(1000);
	}

	/** A 4 MiB slice gets ~1024 s at the 4 KiB/s floor, never below the 90 s stall window. */
	static long takeBudgetNanos(long sliceBytes) {
		if (sliceBytes > Long.MAX_VALUE / 1_000_000_000L) return Long.MAX_VALUE; // the honest budget for a >8.6 GiB slice saturates instead of overflowing negative
		return Math.max(TRANSFER_WRITE_STALL_TIMEOUT.toNanos(), sliceBytes * 1_000_000_000L / TAKE_RATE_FLOOR_BYTES_PER_SECOND);
	}

	/** Halves the bound on a wire failure, never below one take per lane. */
	static int reduceOutstandingCap(int outstandingCap) {
		return Math.max(MIN_OUTSTANDING_TAKES, outstandingCap / 2);
	}

	private void onTakeSettled(Take take, AtomicLong takeBytes, Throwable takeError) {
		if (takeError == null) {
			try {
				PartialResume.promoteSlice(directory, PartialResume.sliceStart(take.start()), fileSize);
			} catch (IOException e) {
				takeError = new LocalStorageException("Failed to promote downloaded object slice", e);
			}
		}
		if (takeError instanceof RangeIgnoredException) client.markRangeIgnoredHost();
		boolean retried = takeError != null && take.attempt() < MAX_TAKE_ATTEMPTS && retryWorth(takeError);
		if (retried) {
			client.takeRetries.incrementAndGet();
			synchronized (lock) {
				// The wire proved the current bound buys re-downloads; shrink it before the retry.
				if (outstandingCap > MIN_OUTSTANDING_TAKES) {
					outstandingCap = reduceOutstandingCap(outstandingCap);
					WireTrace.log("TAKE_WINDOW_DOWN", "object", objectName(), "cap", outstandingCap);
				}
				cleanSettles = 0;
			}
			// The retried range stays charged. A throttle waits on the retry clock, never parking a lane's reader.
			long delayMillis = retryDelayMillis(takeError);
			boolean keepLane = takeError instanceof HostThrottleException;
			Runnable retry = () -> {
				if (submittedEpoch != epoch.getAsInt()) {
					onTakeSettled(take, takeBytes, new IOException("Download aborted"));
					return;
				}
				try {
					if (take.end() < 0) {
						submitOpenEnded(take.attempt() + 1);
						return;
					}
					Take next = retryTake(take, takeBytes.get(), keepLane);
					if (next.start() > next.end()) onTakeSettled(take, takeBytes, null);
					else submitTake(next, takeBytes);
				} catch (IOException e) {
					onTakeSettled(take, takeBytes, e);
				}
			};
			if (delayMillis > 0) RETRY_SCHEDULER.schedule(retry, delayMillis, TimeUnit.MILLISECONDS);
			else retry.run();
			WireTrace.log("TAKE_RETRY", "object", objectName(), "item", take.start() + "-" + take.end(), "attempt", take.attempt(), "delay", delayMillis + "ms", "error", takeError);
			return;
		}
		client.bytesDownloaded.addAndGet(takeBytes.get());
		boolean done;
		Throwable failure;
		synchronized (lock) {
			if (takeError == null && ++cleanSettles >= Math.max(MIN_OUTSTANDING_TAKES, outstandingCap)) {
				cleanSettles = 0;
				if (outstandingCap < MAX_OUTSTANDING_TAKES) {
					outstandingCap = Math.min(MAX_OUTSTANDING_TAKES, outstandingCap * 2);
					WireTrace.log("TAKE_WINDOW_UP", "object", objectName(), "cap", outstandingCap);
				}
			}
			if (takeError != null && error == null) error = Throwables.unwrap(takeError);
			done = --pendingItems == 0 && (error != null || remaining.isEmpty() || openEnded);
			failure = error;
		}
		if (done) finish(failure);
		else pump();
	}

	private Take retryTake(Take take, long progressBase, boolean keepLane) throws IOException {
		long sliceStart = PartialResume.sliceStart(take.start());
		long expected = PartialResume.sliceLength(sliceStart, fileSize);
		long present = PartialResume.presentLength(PartialResume.sliceFile(directory, sliceStart), expected);
		if (present >= expected) return new Take(take.end() + 1, take.end(), take.lane(), take.attempt() + 1, progressBase);
		return new Take(sliceStart + present, sliceStart + expected - 1, keepLane ? take.lane() : laneIndex(), take.attempt() + 1, progressBase);
	}

	private void submitOpenEnded(int attempt) {
		client.takesSubmitted.incrementAndGet();
		OutputStream writer;
		try {
			writer = PartialResume.writer(directory, fileSize, 0);
		} catch (IOException e) {
			onTakeSettled(new Take(0, -1, 0, attempt, 0), new AtomicLong(), e);
			return;
		}
		AtomicLong takeBytes = new AtomicLong();
		IntConsumer chunkCallback = bytes -> {
			takeBytes.addAndGet(bytes);
			if (progress != null) progress.accept(bytes);
		};
		Take take = new Take(0, -1, 0, attempt, 0);
		lanes.withSlot(0, WIRE_CHUNK_BYTES, connection -> connection.sendDownloadFile(sha1Hex, ObjectTake.openEnded(writer, chunkCallback, 0, fileSize)), submittedEpoch).whenComplete((path, takeError) -> {
			try {
				writer.close();
			} catch (IOException ignored) {
			}
			onTakeSettled(take, takeBytes, takeError);
		});
	}

	/** Pack-hygiene verdicts and the player's no are final; a lost lane or timeout is worth another attempt. */
	private static boolean permanentFailure(Throwable error) {
		return error instanceof MissingObjectException || error instanceof UnauthorizedException || error instanceof StaleRangeException || error instanceof LocalStorageException
				|| error instanceof RangeIgnoredException || error instanceof CertificateRejectedException || error instanceof ObjectSizeMismatchException;
	}

	private boolean retryWorth(Throwable error) {
		return !permanentFailure(error) && submittedEpoch == epoch.getAsInt();
	}

	private void finish(Throwable failure) {
		if (failure == null) {
			try {
				if (!PartialResume.complete(directory, fileSize)) failure = new IOException("Incomplete slices for " + objectName());
			} catch (IOException e) {
				failure = e;
			}
		}
		if (failure != null) {
			WireTrace.log("DONE", "object", objectName(), "status", "fail:" + Throwables.detail(failure));
			future.completeExceptionally(failure);
			return;
		}
		WireTrace.log("DONE", "object", objectName(), "status", "promote");
		future.complete(directory);
	}

	private String objectName() {
		return directory.getFileName().toString();
	}

	private record Take(long start, long end, int lane, int attempt, long progressBase) {}
}
