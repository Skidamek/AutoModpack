package pl.skidam.automodpack_core.protocol;

import static pl.skidam.automodpack_core.protocol.DownloadClient.LANES;
import static pl.skidam.automodpack_core.protocol.DownloadClient.LANE_OPEN_COOLDOWN_BASE_MILLIS;
import static pl.skidam.automodpack_core.protocol.DownloadClient.LANE_OPEN_COOLDOWN_CAP_MILLIS;
import static pl.skidam.automodpack_core.protocol.DownloadClient.RETRY_SCHEDULER;
import static pl.skidam.automodpack_core.protocol.NetUtils.closeQuietly;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.utils.Throwables;

/** The pooled lanes of one endpoint: waiters, lane choice, reaping and the refused-connect backoff. The trust verdict and cooldown are per endpoint and survive abort epoch bumps and close. */
final class LanePool {
	private static final Logger LOGGER = LogManager.getLogger(LanePool.class);

	private final DownloadClient client;
	private final LaneConnector connector;
	private final String secret;
	private final String hostHeader;
	// Lanes in creation order: big files spread over distinct lanes, small files fill one lane's byte window.
	private final List<Connection> lanes = new ArrayList<>();
	private final Deque<SlotWaiter<?>> slotWaiters = new ArrayDeque<>();
	private final Object lock = new Object();
	private int openingConnections;
	private int failedLaneOpens;
	private long laneOpenCooldownUntilNanos;
	private boolean laneCooldownRePumpArmed;
	/** The sticky trust verdict, kept as the exception itself. */
	private CertificateRejectedException trustRejection;
	// abortTransfers() advances this before closing lanes; a settle on a stale epoch is an abort and never retried.
	private volatile int transferEpoch;
	private volatile boolean closed;

	LanePool(DownloadClient client, LaneConnector connector, String secret, String hostHeader) {
		this.client = client;
		this.connector = connector;
		this.secret = secret;
		this.hostHeader = hostHeader;
	}

	/** A transfer captures the epoch once and re-reads it per retry. */
	int epoch() {
		return transferEpoch;
	}

	/** Opens one lane and puts it in the pool. */
	CompletableFuture<Connection> openLane() {
		return connector.open(secret, hostHeader, this::slotFreed).thenApply(connection -> {
			synchronized (lock) {
				lanes.add(connection);
				client.lanesHighWater.accumulateAndGet(lanes.size(), Math::max);
			}
			return connection;
		});
	}

	/** Queues a submit of {@code debit} window bytes on a lane with room, opening one when all are full. */
	<T> CompletableFuture<T> withSlot(int lane, long debit, Function<Connection, CompletableFuture<T>> operation) {
		return withSlot(lane, debit, operation, transferEpoch);
	}

	<T> CompletableFuture<T> withSlot(int lane, long debit, Function<Connection, CompletableFuture<T>> operation, int epoch) {
		CompletableFuture<T> future = new CompletableFuture<>();
		synchronized (lock) {
			if (closed || epoch != transferEpoch) {
				future.completeExceptionally(deadClientError());
				return future;
			}
			slotWaiters.add(new SlotWaiter<>(lane, debit, operation, future, epoch));
			pump();
		}
		return future;
	}

	private void pump() {
		reapLanes();
		while (!slotWaiters.isEmpty()) {
			SlotWaiter<?> waiter = slotWaiters.peek();
			if (waiter.epoch() != transferEpoch) {
				slotWaiters.remove().future().completeExceptionally(deadClientError());
				continue;
			}
			Connection connection = pick(waiter.lane(), waiter.debit());
			if (connection == null) break;
			slotWaiters.remove().dispatch(connection);
		}
		while (!closed && !slotWaiters.isEmpty() && lanes.size() + openingConnections < LANES) {
			if (trustRejection != null) {
				// The player distrusted this endpoint: live lanes serve, and the queue fails rather than hangs once none can.
				if (lanes.isEmpty()) failQueuedWaiters(trustRejection);
				break;
			}
			long cooldownRemainingNanos = laneOpenCooldownUntilNanos - System.nanoTime();
			if (cooldownRemainingNanos > 0) {
				// Backed off: waiters stay queued (they burn nothing) and one re-pump is armed for the remaining delay.
				armLaneCooldownRePump(cooldownRemainingNanos);
				break;
			}
			SlotWaiter<?> waiter = slotWaiters.remove();
			if (waiter.epoch() != transferEpoch) {
				waiter.future().completeExceptionally(deadClientError());
				continue;
			}
			openingConnections++;
			connector.open(secret, hostHeader, this::slotFreed).whenComplete((connection, error) -> {
				synchronized (lock) {
					openingConnections--;
					if (closed || waiter.epoch() != transferEpoch) {
						if (connection != null) closeQuietly(connection);
						waiter.future().completeExceptionally(deadClientError());
					} else if (error != null) {
						onLaneOpenFailed(waiter, Throwables.unwrap(error));
					} else {
						failedLaneOpens = 0;
						lanes.add(connection);
						client.lanesHighWater.accumulateAndGet(lanes.size(), Math::max);
						WireTrace.log("LANE_OPEN", "lanes", lanes.size(), "conn", connection.traceId());
						waiter.dispatch(connection);
					}
					pump();
				}
			});
		}
	}

	/** A refused certificate ends every future open; anything else buys a jittered exponential cooldown. */
	private void onLaneOpenFailed(SlotWaiter<?> waiter, Throwable failure) {
		if (failure instanceof CertificateRejectedException rejection) {
			if (trustRejection == null) {
				trustRejection = rejection;
				LOGGER.error("Host {} failed to open a download connection because {}; this client will never connect to it again and every pending transfer on it fails", client.endpointHost,
						rejection.reason() == CertificateRejectedException.Reason.CA_REVOCATION
								? "the CA revoked the server's certificate"
								: "the certificate was rejected, and accepting the server's certificate is the only way back");
			}
			WireTrace.log("LANE_FAIL", "lane", waiter.lane(), "error", failure);
			waiter.future().completeExceptionally(rejection);
			failQueuedWaiters(trustRejection);
			return;
		}
		// The streak counts time-separated failures: siblings of one blip land inside the cooldown it bought.
		if (laneOpenCooldownUntilNanos <= System.nanoTime()) failedLaneOpens++;
		long delayMillis = laneOpenCooldownMillis();
		laneOpenCooldownUntilNanos = Math.max(laneOpenCooldownUntilNanos, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMillis));
		WireTrace.log("LANE_FAIL", "lane", waiter.lane(), "error", failure, "retryIn", delayMillis + "ms");
		waiter.future().completeExceptionally(failure);
		// The rest of the queue keeps waiting: the cooldown is the ladder, and a queued waiter burns nothing.
	}

	/** Exponential in consecutive failures, jittered in [0.5, 1.5)x so refused endpoints are not probed in lockstep. */
	private long laneOpenCooldownMillis() {
		long delay = LANE_OPEN_COOLDOWN_BASE_MILLIS << Math.min(failedLaneOpens - 1, 30);
		return Math.min(LANE_OPEN_COOLDOWN_CAP_MILLIS, (long) (delay * ThreadLocalRandom.current().nextDouble(0.5, 1.5)));
	}

	/** Schedules the one pending pump for the cooldown's expiry. */
	private void armLaneCooldownRePump(long remainingNanos) {
		if (laneCooldownRePumpArmed) return;
		laneCooldownRePumpArmed = true;
		RETRY_SCHEDULER.schedule(() -> {
			synchronized (lock) {
				laneCooldownRePumpArmed = false;
				if (!closed) pump();
			}
		}, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos)), TimeUnit.MILLISECONDS);
	}

	/** Fails every queued waiter; a stale epoch still reads as the abort it is. */
	private void failQueuedWaiters(Throwable error) {
		SlotWaiter<?> queued;
		while ((queued = slotWaiters.poll()) != null) {
			queued.future().completeExceptionally(queued.epoch() != transferEpoch ? deadClientError() : error);
		}
	}

	/**
	 * Lane i serves waiter i when it has room; an unopened lane waits until every open lane carries one full tile, so
	 * tiny updates do not pay extra TLS handshakes and packs ramp to all lanes at 4 MiB instead of 16 MiB.
	 */
	private Connection pick(int lane, long debit) {
		if (lanes.isEmpty()) return null;
		if (lane < lanes.size() && lanes.get(lane).hasRoom(debit)) return lanes.get(lane);
		if (lane >= lanes.size() && lanes.size() + openingConnections < LANES && trustRejection == null && laneOpenCooldownUntilNanos <= System.nanoTime()
				&& allLanesBusyAtLeast(NetUtils.WIRE_CHUNK_BYTES))
			return null;
		for (Connection connection : lanes) {
			if (connection.hasRoom(debit)) return connection;
		}
		return null;
	}

	private boolean allLanesBusyAtLeast(long minBytes) {
		return lanes.stream().allMatch(connection -> connection.unsettledBytes() >= minBytes);
	}

	private void reapLanes() {
		List<Connection> dead = lanes.stream().filter(connection -> !connection.isActive()).toList();
		if (dead.isEmpty()) return;
		// Removed before closing: a close fails takes synchronously and re-enters the pool on this thread.
		lanes.removeAll(dead);
		for (Connection connection : dead) {
			WireTrace.log("LANE_REAP", "conn", connection.traceId(), "lanes", lanes.size());
			closeQuietly(connection);
		}
	}

	/** A response completed; queued waiters get their chance. */
	private void slotFreed() {
		synchronized (lock) {
			if (!closed) pump();
		}
	}

	/** A stale epoch names the abort, every other death reads as closed. */
	private IOException deadClientError() {
		return new IOException(closed ? "Download client is closed" : "Download aborted");
	}

	/** Drops every pooled and in-flight transfer connection so a cancelled run cannot poison the next one. */
	void abortTransfers() {
		// The epoch advances before the lanes close, so a take failing on the close cannot retry onto the reopened pool.
		List<Connection> connections;
		List<SlotWaiter<?>> waiters;
		synchronized (lock) {
			if (closed) return;
			transferEpoch++;
			connections = new ArrayList<>(lanes);
			waiters = new ArrayList<>(slotWaiters);
			lanes.clear();
			slotWaiters.clear();
		}
		connections.forEach(NetUtils::closeQuietly);
		// Queued waiters never reach a lane; later submits carry the new epoch and may reopen lanes.
		IOException aborted = new IOException("Download aborted");
		waiters.forEach(waiter -> waiter.future().completeExceptionally(aborted));
	}

	/** Closes the pool for good. */
	void close() {
		List<Connection> connections;
		List<SlotWaiter<?>> waiters;
		synchronized (lock) {
			if (closed) return;
			closed = true;
			connections = new ArrayList<>(lanes);
			waiters = new ArrayList<>(slotWaiters);
			lanes.clear();
			slotWaiters.clear();
		}

		IOException closedError = new IOException("Download client is closed");
		waiters.forEach(waiter -> waiter.future().completeExceptionally(closedError));
		connections.forEach(NetUtils::closeQuietly);
	}

	private record SlotWaiter<T>(int lane, long debit, Function<Connection, CompletableFuture<T>> operation, CompletableFuture<T> future, int epoch) {
		void dispatch(Connection connection) {
			CompletableFuture<T> result;
			try {
				result = operation.apply(connection);
			} catch (Exception e) {
				result = CompletableFuture.failedFuture(e);
			}
			result.whenComplete((value, error) -> {
				if (error != null) future.completeExceptionally(error);
				else future.complete(value);
			});
		}
	}
}
