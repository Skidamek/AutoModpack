package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.utils.DownloadSource;

/** The queue's host order and main order: what each hands out and what it leaves behind. */
class DownloadQueueTest extends DownloadManagerFixtures {

	@Test
	void hostOrderSkipsPlatformOnlyTasksAndDoesNotRedispatchStaleEntries() {
		DownloadQueue queue = new DownloadQueue();
		QueuedDownload platform = queueTask("a".repeat(40), 10, "platform.jar", List.of(new DownloadSource("https://cdn.example/platform.jar", DownloadSource.Provider.MODRINTH)));
		QueuedDownload hostOnly = queueTask("b".repeat(40), 5, "host.jar", List.of());
		queue.enqueue(platform);
		queue.enqueue(hostOnly);

		assertNull(queue.pollHostDispatchable(false));
		assertEquals(hostOnly.sha1, queue.pollHostDispatchable(true).sha1);
		assertNull(queue.pollHostDispatchable(true), "a platform-only task is never handed to the host order");
		assertEquals(platform.sha1, queue.pollDispatchable(task -> true).sha1, "the host-dispatched task's stale main-order entry is skipped");
		assertNull(queue.pollDispatchable(task -> true));
	}

	@Test
	void hostOrderHonoursTheHostAttemptBudget() {
		DownloadQueue queue = new DownloadQueue();
		QueuedDownload task = queueTask("c".repeat(40), 5, "host.jar", List.of());
		task.domainFailures.put(RoutePolicy.HOST_DOMAIN, DownloadManager.MAX_DOWNLOAD_ATTEMPTS);
		queue.enqueue(task);

		assertNull(queue.pollHostDispatchable(true));
		assertNull(queue.pollDispatchable(candidate -> candidate.platformRouteAvailable()));
	}
}
