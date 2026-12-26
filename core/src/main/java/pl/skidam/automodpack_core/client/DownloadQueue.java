package pl.skidam.automodpack_core.client;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import pl.skidam.automodpack_core.client.QueuedDownload.Route;

/**
 * A run's dispatch queue and in-flight ledger. The pending order is guarded by the manager's monitor; the in-flight
 * maps are concurrent because a worker finishes its task without taking that monitor. hostQueued keeps a saturated
 * platform pool from rescanning a wave of platform-only work every time a host-capable task might be available.
 */
final class DownloadQueue {
	private final Set<String> queued = new HashSet<>();
	private final Map<String, QueuedDownload> inFlight = new ConcurrentHashMap<>();
	private final Map<String, QueuedDownload> platformInFlight = new ConcurrentHashMap<>();
	private static final Comparator<QueuedDownload> LARGEST_FIRST = Comparator
			.comparingLong((QueuedDownload task) -> task.fileSize)
			.reversed()
			.thenComparingInt(task -> task.seq);
	private final PriorityQueue<QueuedDownload> order = new PriorityQueue<>(LARGEST_FIRST);
	private int hostQueued;

	void enqueue(QueuedDownload task) {
		queued.add(task.sha1);
		order.add(task);
		if (task.hostRouteAvailable()) hostQueued++;
	}

	QueuedDownload pollHostDispatchable(boolean hostAvailable) {
		return hostAvailable && hostQueued > 0 ? poll(QueuedDownload::hostRouteAvailable) : null;
	}

	/** Hands out the largest queued task that passes the predicate; skipped entries return to the order untouched. */
	QueuedDownload poll(Predicate<QueuedDownload> dispatchable) {
		List<QueuedDownload> skipped = new ArrayList<>();
		QueuedDownload chosen = null;
		for (QueuedDownload candidate; (candidate = order.poll()) != null;) {
			if (dispatchable.test(candidate)) {
				chosen = candidate;
				break;
			}
			skipped.add(candidate);
		}
		order.addAll(skipped);
		if (chosen == null) return null;
		queued.remove(chosen.sha1);
		if (chosen.hostRouteAvailable()) hostQueued--;
		return chosen;
	}

	void start(QueuedDownload task) {
		inFlight.put(task.sha1, task);
		if (task.route == Route.PLATFORM) platformInFlight.put(task.sha1, task);
		else platformInFlight.remove(task.sha1);
	}

	void finish(String sha1) {
		platformInFlight.remove(sha1);
		inFlight.remove(sha1);
	}

	boolean contains(String sha1) {
		return queued.contains(sha1);
	}

	boolean hasQueued() {
		return !queued.isEmpty();
	}

	/** Whether nothing waits and nothing runs. */
	boolean isDrained() {
		return inFlight.isEmpty() && queued.isEmpty();
	}

	/** Frees the platform worker of a task whose bytes come from the host wire now. */
	void moveToHost(QueuedDownload task) {
		task.route = Route.HOST;
		platformInFlight.remove(task.sha1);
	}

	Collection<QueuedDownload> inFlight() {
		return inFlight.values();
	}

	int queuedCount() {
		return queued.size();
	}

	int platformAttempts() {
		return platformInFlight.size();
	}

	List<QueuedDownload> platformInFlightTasks() {
		return platformInFlight.isEmpty() ? List.of() : List.copyOf(platformInFlight.values());
	}

	/** How many running attempts share {@code domain}, at least the one that asks. */
	int attemptsOn(String domain) {
		int attempts = 0;
		for (QueuedDownload task : inFlight.values()) {
			if (domain.equals(task.bookedDomain())) attempts++;
		}
		return Math.max(1, attempts);
	}

	/** Bytes still owed by every in-flight task, per domain; the scheduler's backlog input. */
	Map<String, Long> inFlightBacklog() {
		Map<String, Long> backlog = new HashMap<>();
		for (QueuedDownload task : inFlight.values()) {
			backlog.merge(task.bookedDomain(), Math.max(0, task.remainingBytes.get()), Long::sum);
		}
		return backlog;
	}

	void clearQueued() {
		queued.clear();
		order.clear();
		hostQueued = 0;
	}
}
