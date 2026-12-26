package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.client.QueuedDownload.Route;

class BaseRebuildTest extends DownloadManagerFixtures {
	private static final String PLATFORM = "cdn.example.com";
	private static final long ROUND_TRIP = SECOND / 20;

	@Test
	void aFileMovedToAFastHostArrivesWholeEvenWhenItsPlatformWasSlow() throws Exception {
		assertEquals(1, rebuildRequests(Route.PLATFORM), "4 MiB take 40 s from the platform, so a rebuild pays there");
		assertEquals(0, rebuildRequests(Route.HOST), "the host sends them in 40 ms, less than a rebuild's round trips");
	}

	private int rebuildRequests(Route route) throws Exception {
		RoutePolicy policy = new RoutePolicy();
		policy.report(PLATFORM, 4 * MiB, 40 * SECOND, 1);
		policy.report(RoutePolicy.HOST_DOMAIN, 100 * MiB, SECOND, 1);
		QueuedDownload task = task("mod.jar", 4 * MiB, List.of(PLATFORM));
		task.activeDomain = PLATFORM;
		task.route = route;
		task.deltaBase = installedJar(route);
		Path partial = Files.createDirectories(temporaryDirectory.resolve("partial-" + route));
		SpeedSampler sampler = new SpeedSampler(policy, task, bytes -> {}, 0, domain -> 1, () -> {}, SECOND);
		AtomicInteger requests = new AtomicInteger();
		new BaseRebuild(policy, new Speedometer()).run(task, partial, sampler, ROUND_TRIP, (file, ranges, progress) -> {
			requests.incrementAndGet();
			throw new IOException("only the first request counts here");
		});
		return requests.get();
	}

	private Path installedJar(Route route) throws IOException {
		Path jar = temporaryDirectory.resolve("installed-" + route + ".jar");
		try (OutputStream out = Files.newOutputStream(jar); ZipOutputStream zip = new ZipOutputStream(out)) {
			zip.putNextEntry(new ZipEntry("data"));
			zip.write(bytes(4096, 1));
			zip.closeEntry();
		}
		return jar;
	}
}
