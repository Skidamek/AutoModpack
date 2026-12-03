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

import pl.skidam.automodpack_core.client.DownloadData.Route;

/**
 * The run's dispatch queue and its in-flight ledger, and nothing else: which queued file goes out next, and which files
 * are out. Both live here so the worker budget is one count over one map - a platform task occupies a worker for its whole
 * attempt, a host task for the moment it submits its take - instead of a hand-kept counter beside the data it counts.
 * Guarded by the manager's monitor, like the manager that pumps it.
 */
public final class DownloadQueue {

	// One object is one queue entry, because a CAS object is addressed by its hash alone.
	private final Set<String> queued = new HashSet<>();
	private final Map<String, DownloadData> inFlight = new ConcurrentHashMap<>();
	// Tracks only platform-routed in-flight tasks so platformTasks(), rescueReroutes(), and probeHost() stay O(PLATFORM_WORKERS)
	// even when hundreds of host-routed files are in flight simultaneously.
	private final Map<String, DownloadData> platformInFlight = new ConcurrentHashMap<>();
	private static final Comparator<QueuedDownload> LARGEST_FIRST = Comparator.comparingLong((QueuedDownload task) -> task.fileSize).reversed().thenComparingInt(task -> task.seq);
	// Largest file first, enqueue order breaks ties. A scan re-queues only the tasks ahead of the one it picked, so the
	// usual dispatch is one insert or one poll. Largest-first governs enqueue order only: past it the pool's waiter queue
	// is FIFO, so a tiny file can wait one pipeline generation behind big first-takes - no starvation, every settle
	// re-pumps the queue.
	private final PriorityQueue<QueuedDownload> dispatchOrder = new PriorityQueue<>(LARGEST_FIRST);
	// Host-capable tasks stay in their own order so a saturated platform worker pool never rescans the whole backlog.
	// Entries are lazily deleted: a task dispatched through the main order is skipped here when its key leaves queued.
	private final PriorityQueue<QueuedDownload> hostOrder = new PriorityQueue<>(LARGEST_FIRST);

	public boolean queued(String sha1) {
		return queued.contains(sha1);
	}

	public void enqueue(QueuedDownload task) {
		queued.add(task.sha1);
		dispatchOrder.add(task);
		if (task.hostRouteAvailable()) hostOrder.add(task);
	}

	/** The largest queued file {@code dispatchable} accepts, or null when none of them can run now; the rest stay queued in order. */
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

	/** The largest queued file the host wire can take, without touching platform-only tasks; null when none is available. */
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

	public void start(String sha1, DownloadData data) {
		inFlight.put(sha1, data);
		if (data.route == Route.PLATFORM) platformInFlight.put(sha1, data);
		else platformInFlight.remove(sha1);
	}

	/** Records that a running task moved from a platform worker onto the host wire. */
	public void moveToHost(String sha1) {
		platformInFlight.remove(sha1);
	}

	public DownloadData finish(String sha1) {
		platformInFlight.remove(sha1);
		return inFlight.remove(sha1);
	}

	/** How many in-flight tasks occupy a platform worker right now. */
	public int platformTasks() {
		return platformInFlight.size();
	}

	/** Snapshot of only the platform-routed in-flight tasks (bounded by PLATFORM_WORKERS). */
	public List<DownloadData> platformInFlightTasks() {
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

	public List<DownloadData> inFlightTasks() {
		return List.copyOf(inFlight.values());
	}

	public List<String> downloadingNames() {
		return inFlight.values().stream().map(data -> data.name).toList();
	}

	/** Bytes still owed by every in-flight task, per domain; the scheduler's backlog input. */
	public Map<String, Long> inFlightBacklog() {
		Map<String, Long> backlog = new HashMap<>();
		for (DownloadData data : inFlight.values()) backlog.merge(data.bookedDomain(), Math.max(0, data.remainingBytes.get()), Long::sum);
		return backlog;
	}

	/** Empties the queue without dispatching it; a cancelled run leaves nothing behind to pick up. */
	public void clearQueued() {
		queued.clear();
		dispatchOrder.clear();
		hostOrder.clear();
	}
}
