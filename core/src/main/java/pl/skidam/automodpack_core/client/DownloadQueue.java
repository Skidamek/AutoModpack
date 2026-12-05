package pl.skidam.automodpack_core.client;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * The run's dispatch queue and in-flight ledger, guarded by the manager's monitor. One platform task occupies a worker
 * for its whole attempt, a host task for the moment it submits its take; the host order keeps a saturated platform pool
 * from rescans over host-capable work, and a task dispatched through one order leaves a stale entry the other skips.
 */
public final class DownloadQueue {

	private final Set<String> queued = new HashSet<>();
	private final Map<String, QueuedDownload> inFlight = new ConcurrentHashMap<>();
	// Tracks only platform-routed in-flight tasks so platformTasks(), rescueReroutes(), and probeHost() stay O(PLATFORM_WORKERS).
	private final Map<String, QueuedDownload> platformInFlight = new ConcurrentHashMap<>();
	private static final Comparator<QueuedDownload> LARGEST_FIRST = Comparator.comparingLong((QueuedDownload task) -> task.fileSize).reversed().thenComparingInt(task -> task.seq);
	private final PriorityQueue<QueuedDownload> dispatchOrder = new PriorityQueue<>(LARGEST_FIRST);
	private final PriorityQueue<QueuedDownload> hostOrder = new PriorityQueue<>(LARGEST_FIRST);

	public boolean queued(String sha1) {
		return queued.contains(sha1);
	}

	public void enqueue(QueuedDownload task) {
		queued.add(task.sha1);
		dispatchOrder.add(task);
		if (task.hostRouteAvailable()) hostOrder.add(task);
	}

	public QueuedDownload pollDispatchable(Predicate<QueuedDownload> dispatchable) {
		List<QueuedDownload> skipped = new ArrayList<>();
		QueuedDownload chosen = null;
		for (QueuedDownload candidate; (candidate = dispatchOrder.poll()) != null;) {
			if (!queued.contains(candidate.sha1)) continue; // already dispatched through the host order
			if (dispatchable.test(candidate)) {
				chosen = candidate;
				break;
			}
			skipped.add(candidate);
		}
		dispatchOrder.addAll(skipped);
		if (chosen != null) queued.remove(chosen.sha1);
		return chosen;
	}

	public QueuedDownload pollHostDispatchable(boolean hostAvailable) {
		if (!hostAvailable) return null;
		while (true) {
			QueuedDownload candidate = hostOrder.poll();
			if (candidate == null) return null;
			if (!queued.contains(candidate.sha1)) continue; // already dispatched through the main order
			if (!candidate.hostRouteAvailable()) continue; // the host budget is spent; it will never be dispatchable here
			queued.remove(candidate.sha1);
			return candidate;
		}
	}

	public void start(QueuedDownload task) {
		inFlight.put(task.sha1, task);
		if (task.route == QueuedDownload.Route.PLATFORM) platformInFlight.put(task.sha1, task);
		else platformInFlight.remove(task.sha1);
	}

	/** Records that a running task moved from a platform worker onto the host wire. */
	public void moveToHost(String sha1) {
		platformInFlight.remove(sha1);
	}

	public QueuedDownload finish(String sha1) {
		platformInFlight.remove(sha1);
		return inFlight.remove(sha1);
	}

	public int platformTasks() {
		return platformInFlight.size();
	}

	public List<QueuedDownload> platformInFlightTasks() {
		return platformInFlight.isEmpty() ? List.of() : List.copyOf(platformInFlight.values());
	}

	public boolean isIdle() {
		return inFlight.isEmpty() && queued.isEmpty();
	}

	public int queuedCount() {
		return queued.size();
	}

	public int inFlightCount() {
		return inFlight.size();
	}

	public List<String> downloadingNames() {
		return inFlight.values().stream().map(task -> task.name).toList();
	}

	/** Bytes still owed by every in-flight task, per domain; the scheduler's backlog input. */
	public Map<String, Long> inFlightBacklog() {
		Map<String, Long> backlog = new HashMap<>();
		for (QueuedDownload task : inFlight.values()) backlog.merge(task.bookedDomain(), Math.max(0, task.remainingBytes.get()), Long::sum);
		return backlog;
	}

	public void clearQueued() {
		queued.clear();
		dispatchOrder.clear();
		hostOrder.clear();
	}
}
