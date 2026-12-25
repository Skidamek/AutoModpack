package pl.skidam.automodpack_core.client;

import java.util.Set;
import java.util.concurrent.CountDownLatch;

import pl.skidam.automodpack_core.loader.ModpackLoadRequest;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;

/** Holds the approved plan inside observation so a test can act between approval and the commit gate. */
final class PlanningGateLoader implements ModpackLoaderService {
	final CountDownLatch planning = new CountDownLatch(1);
	final CountDownLatch release = new CountDownLatch(1);

	@Override
	public void loadModpack(ModpackLoadRequest request) {}

	@Override
	public Set<String> forceCopyServices() {
		planning.countDown();
		try {
			release.await();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		return Set.of();
	}
}
