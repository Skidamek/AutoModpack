package pl.skidam.automodpack_core.protocol;

import static pl.skidam.automodpack_core.protocol.DownloadClient.LANES;
import static pl.skidam.automodpack_core.protocol.DownloadClient.RETRY_SCHEDULER;
import static pl.skidam.automodpack_core.protocol.NetUtils.closeQuietly;
import static pl.skidam.automodpack_core.protocol.NetworkTimings.LANE_OPEN_COOLDOWN_BASE_MILLIS;
import static pl.skidam.automodpack_core.protocol.NetworkTimings.LANE_OPEN_COOLDOWN_CAP_MILLIS;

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
	private final List<Connection> pendingCloses = new ArrayList<>();
	private final Deque<SlotWaiter<?>> slotWaiters = new ArrayDeque<>();
	private final Object lock = new Object();
	private int openingConnections;
	private int failedLaneOpens;
	private boolean cooldownArmed;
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

	private void addLane(Connection connection) {
		lanes.add(connection);
		client.lanesHighWater.accumulateAndGet(lanes.size(), Math::max);
	}

	/** Queues a submit of {@code debit} window bytes on a lane with room, opening one when all are full. */
	<T> CompletableFuture<T> withSlot(int lane, long debit, Function<Connection, CompletableFuture<T>> operation) {
		return withSlot(lane, debit, operation, transferEpoch);
	}

	<T> CompletableFuture<T> withSlot(
			int lane,
			long debit,
			Function<Connection, CompletableFuture<T>> operation,
			int epoch) {
		CompletableFuture<T> future = new CompletableFuture<>();
		synchronized (lock) {
			if (closed || epoch != transferEpoch) {
				future.completeExceptionally(deadClientError());
				return future;
			}
			slotWaiters.add(new SlotWaiter<>(lane, debit, operation, future, epoch));
			pump();
		}
		closeReapedLanes();
		return future;
	}

	/** Hands the waiter to a lane, and queues it again when that lane ended without answering it: every caller's request outlives the lane. */
	private <T> void dispatch(SlotWaiter<T> waiter, Connection connection) {
		CompletableFuture<T> result;
		try {
			result = waiter.operation().apply(connection);
		} catch (Throwable e) {
			result = CompletableFuture.failedFuture(e);
		}
		result.whenComplete((value, error) -> {
			if (error == null) {
				waiter.future().complete(value);
			} else if (Throwables.unwrap(error) instanceof UnansweredException) {
				requeue(waiter);
			} else {
				waiter.future().completeExceptionally(error);
			}
		});
	}

	private void requeue(SlotWaiter<?> waiter) {
		IOException dead = null;
		synchronized (lock) {
			if (closed || waiter.epoch() != transferEpoch) {
				dead = deadClientError();
			} else {
				slotWaiters.add(waiter);
				pump();
			}
		}
		if (dead != null) waiter.future().completeExceptionally(dead);
		closeReapedLanes();
	}

	private void pump() {
		reapLanes();
		while (!slotWaiters.isEmpty()) {
			SlotWaiter<?> waiter = slotWaiters.peek();
			Connection connection = pick(waiter.lane(), waiter.debit());
			if (connection == null) break;
			dispatch(slotWaiters.remove(), connection);
		}
		while (!closed && !slotWaiters.isEmpty() && lanes.size() + openingConnections < LANES) {
			if (trustRejection != null) {
				// The player distrusted this endpoint: live lanes serve, and the queue fails rather than hangs once none can.
				if (lanes.isEmpty()) failQueuedWaiters(trustRejection);
				break;
			}
			long cooldownNanos = cooldownRemainingNanos(cooldownArmed, laneOpenCooldownUntilNanos, System.nanoTime());
			if (cooldownNanos > 0) {
				// Backed off: waiters stay queued (they burn nothing) and one re-pump is armed for the remaining delay.
				armLaneCooldownRePump(cooldownNanos);
				break;
			}
			cooldownArmed = false;
			SlotWaiter<?> waiter = slotWaiters.remove();
			openingConnections++;
			connector.open(secret, hostHeader, this::slotFreed).whenComplete((connection, error) -> {
				synchronized (lock) {
					openingConnections--;
					if (closed || waiter.epoch() != transferEpoch) {
						if (connection != null) pendingCloses.add(connection);
						waiter.future().completeExceptionally(deadClientError());
					} else if (error != null) {
						onLaneOpenFailed(waiter, Throwables.unwrap(error));
					} else {
						failedLaneOpens = 0;
						cooldownArmed = false;
						addLane(connection);
						dispatch(waiter, connection);
					}
					pump();
				}
				closeReapedLanes();
			});
		}
	}

	/** A refused certificate ends every future open; anything else buys a jittered exponential cooldown. */
	private void onLaneOpenFailed(SlotWaiter<?> waiter, Throwable failure) {
		if (failure instanceof CertificateRejectedException rejection) {
			if (trustRejection == null) {
				trustRejection = rejection;
				LOGGER.error(
						"Host {} failed to open a download connection because {}; this client will never connect to it again and every pending transfer on it fails",
						client.endpointHost,
						rejection.reason() == CertificateRejectedException.Reason.CA_REVOCATION
								? "the CA revoked the server's certificate"
								: "the certificate was rejected, and accepting the server's certificate is the only way back");
			}
			waiter.future().completeExceptionally(rejection);
			failQueuedWaiters(trustRejection);
			return;
		}
		// The streak counts time-separated failures: siblings of one blip land inside the cooldown it bought.
		long now = System.nanoTime();
		if (cooldownRemainingNanos(cooldownArmed, laneOpenCooldownUntilNanos, now) <= 0) failedLaneOpens++;
		long delayMillis = laneOpenCooldownMillis();
		long untilNanos = now + TimeUnit.MILLISECONDS.toNanos(delayMillis);
		if (!cooldownArmed || untilNanos - laneOpenCooldownUntilNanos > 0) laneOpenCooldownUntilNanos = untilNanos;
		cooldownArmed = true;
		waiter.future().completeExceptionally(failure);
		// The rest of the queue keeps waiting: the cooldown is the ladder, and a queued waiter burns nothing.
	}

	/** Exponential in consecutive failures, jittered in [0.5, 1.5)x so refused endpoints are not probed in lockstep. */
	private long laneOpenCooldownMillis() {
		long delay = LANE_OPEN_COOLDOWN_BASE_MILLIS << cooldownShift(failedLaneOpens);
		return Math
				.min(LANE_OPEN_COOLDOWN_CAP_MILLIS, (long) (delay * ThreadLocalRandom.current().nextDouble(0.5, 1.5)));
	}

	/** The shift never goes negative, so an unarmed or zero streak still yields the base delay. */
	static int cooldownShift(int failedLaneOpens) {
		return Math.min(Math.max(0, failedLaneOpens - 1), 30);
	}

	/** Remaining cooldown nanos; an unarmed cooldown has none regardless of the nanoTime origin (it may start negative). */
	static long cooldownRemainingNanos(boolean armed, long untilNanos, long nowNanos) {
		return armed ? untilNanos - nowNanos : 0L;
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
			closeReapedLanes();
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
		if (lane >= lanes.size() && lanes.size() + openingConnections < LANES && trustRejection == null
				&& cooldownRemainingNanos(cooldownArmed, laneOpenCooldownUntilNanos, System.nanoTime()) <= 0
				&& allLanesCarryOneTile()) {
			return null;
		}
		for (int i = 0; i < lanes.size(); i++) {
			Connection connection = lanes.get(i);
			if (connection.hasRoom(debit)) return connection;
		}
		return null;
	}

	private boolean allLanesCarryOneTile() {
		for (int i = 0; i < lanes.size(); i++) {
			if (lanes.get(i).unsettledBytes() < NetUtils.WIRE_CHUNK_BYTES) return false;
		}
		return true;
	}

	private void reapLanes() {
		for (int i = lanes.size() - 1; i >= 0; i--) {
			Connection connection = lanes.get(i);
			if (!connection.isActive()) {
				lanes.remove(i);
				pendingCloses.add(connection);
			}
		}
	}

	/** Closes reaped lanes outside the pool lock: Connection.close re-enters the pool and takes its own gate. */
	private void closeReapedLanes() {
		List<Connection> dead;
		synchronized (lock) {
			if (pendingCloses.isEmpty()) return;
			dead = new ArrayList<>(pendingCloses);
			pendingCloses.clear();
		}
		for (Connection connection : dead) closeQuietly(connection);
	}

	/** A response completed; queued waiters get their chance. */
	private void slotFreed() {
		synchronized (lock) {
			if (!closed) pump();
		}
		closeReapedLanes();
	}

	/** A stale epoch names the abort, every other death reads as closed. */
	private IOException deadClientError() {
		return new IOException(closed ? "Download client is closed" : "Download aborted");
	}

	/** Drops every pooled and in-flight transfer connection so a cancelled run cannot poison the next one. */
	void abortTransfers() {
		detach(new IOException("Download aborted"), false);
	}

	/** Closes the pool for good. */
	void close() {
		detach(new IOException("Download client is closed"), true);
	}

	private void detach(IOException error, boolean forGood) {
		// The epoch advances before the lanes close, so a take failing on the close cannot retry onto the reopened pool.
		List<Connection> connections;
		List<SlotWaiter<?>> waiters;
		synchronized (lock) {
			if (closed) return;
			if (forGood) closed = true;
			else transferEpoch++;
			connections = new ArrayList<>(lanes);
			connections.addAll(pendingCloses);
			pendingCloses.clear();
			waiters = new ArrayList<>(slotWaiters);
			lanes.clear();
			slotWaiters.clear();
		}
		for (Connection connection : connections) closeQuietly(connection);
		// Queued waiters never reach a lane; later submits carry the new epoch and may reopen lanes.
		for (SlotWaiter<?> waiter : waiters) waiter.future().completeExceptionally(error);
	}

	private record SlotWaiter<T>(
			int lane,
			long debit,
			Function<Connection, CompletableFuture<T>> operation,
			CompletableFuture<T> future,
			int epoch) {}
}
