package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.DataRootResolver;

/** The pure source policy and the host probe that feeds it: when a platform source is worth measuring, and what the host may take. */
class RoutePolicyTest extends DownloadManagerFixtures {

	private RoutePolicy policy() {
		return new RoutePolicy();
	}

	private void measure(RoutePolicy policy, String domain, double bytesPerSecond) {
		policy.report(domain, Math.round(bytesPerSecond), SECOND);
	}

	@Test
	void eligibilityIsOneTableOverTheConditionsThatGateTheProbe() {
		RoutePolicy policy = policy();
		QueuedDownload unmeasured = task("mod.jar", 8 * MiB, List.of("cdn.example.com"));
		assertFalse(
				policy.worthProbing(unmeasured.domains),
				"an unmeasured candidate means the source may still be the fast one");

		QueuedDownload slow = task("mod.jar", 8 * MiB, List.of("cdn.example.com"));
		measure(policy, "cdn.example.com", 100 * 1024);
		assertTrue(
				policy.worthProbing(slow.domains), "a measured candidate under the bar is the probe's reason to exist");

		measure(policy, "cdn.example.com", 50 * MiB);
		assertFalse(
				policy.worthProbing(task("mod.jar", 8 * MiB, List.of("cdn.example.com")).domains),
				"a platform at the bar needs no rescue");

		measure(policy, "cdn.example.com", 100 * 1024);
		QueuedDownload dual = task("mod.jar", 8 * MiB, List.of("cdn.example.com", "other.example.com"));
		assertFalse(
				policy.worthProbing(dual.domains),
				"a second unmeasured candidate on the same file must be tried before moving traffic off the first");

		measure(policy, "other.example.com", 100 * 1024);
		assertTrue(
				policy.worthProbing(dual.domains),
				"every candidate measured and under the bar is the probe's reason to exist");

		measure(policy, RoutePolicy.HOST_DOMAIN, 50 * MiB);
		assertFalse(
				policy.worthProbing(task("mod.jar", 8 * MiB, List.of("cdn.example.com")).domains),
				"a measured host is decided by verdicts, not by another probe");
	}

	@Test
	void hostBytesAreBookedAgainstTheHostAfterTheAttemptStartFlip() {
		QueuedDownload task = task("mod.jar", 5 * MiB, List.of("cdn.example.com"));
		task.activeDomain = "cdn.example.com";
		assertEquals(
				"cdn.example.com", DownloadManager.bookedDomain(task), "a platform attempt books against the platform");
		task.route = QueuedDownload.Route.HOST;
		assertEquals(
				RoutePolicy.HOST_DOMAIN, DownloadManager.bookedDomain(task),
				"an attempt the burned-budget fallback moved to the host must book its bytes against the host, or the platform it stopped using reads as faster than it is");
	}

	@Test
	void aProbeFillsTheFarEndAndLeavesThePrefixAlone() throws Exception {
		RoutePolicy policy = policy();
		DownloadManager.HostProbe probe = new DownloadManager.HostProbe(policy);
		DataRootResolver.Layout layout = layout();
		QueuedDownload task = task("mod.jar", 8 * MiB, List.of("cdn.example.com"));
		Path directory = PartialResume.directory(layout.stagingDirectory(), task.sha1);
		byte[] served = new byte[(int) NetUtils.WIRE_CHUNK_BYTES];
		AtomicLong requested = new AtomicLong();
		long tileStart = HostProbePolicy.tileToProbe(directory, task.fileSize);
		assertEquals(
				4 * MiB, tileStart,
				"the far end is where the platform has not reached, so neither side sends the same bytes");
		assertEquals(
				0, PartialResume.nextByte(directory, task.fileSize), "the platform is still at the front of the file");
		var settled = new ArrayBlockingQueue<DownloadManager.HostProbe.Outcome>(1);
		probe.probe(new StubTransport(served, requested), directory, task, tileStart, settled::offer);
		assertEquals(DownloadManager.HostProbe.Outcome.MEASURED, settled.poll(5, TimeUnit.SECONDS));
		assertEquals(4 * MiB, requested.get(), "the probe asks for one tile, never the whole file");

		assertEquals(
				0, PartialResume.nextByte(directory, task.fileSize),
				"the far end is not a prefix, so the platform still resumes from zero and never sees the probe's bytes");
		assertTrue(
				PartialResume.scan(directory, task.fileSize).whole(tileStart),
				"a filled tile is committed by its marker");
		assertEquals(
				tileStart + served.length, Files.size(PartialResume.dataFile(directory)),
				"the probe wrote its tile at its absolute offset in the one data file");
		assertEquals(1, countTiles(directory, task.fileSize), "one tile is whole, the rest are untouched");
		assertEquals(
				0, HostProbePolicy.tileToProbe(directory, task.fileSize),
				"the far end is now whole, so the only thing left to take is the last tile the platform has not reached, and it is not in reach of the same probe");
	}

	@Test
	void smallPlatformFilesStillOfferABoundedProbeWhenThePlatformIsSlow() throws Exception {
		RoutePolicy policy = policy();
		measure(policy, "cdn.example.com", 100 * 1024);
		DataRootResolver.Layout layout = layout();
		QueuedDownload task = task("small.jar", 1 * MiB, List.of("cdn.example.com"));
		task.route = QueuedDownload.Route.PLATFORM;
		Path directory = PartialResume.directory(layout.stagingDirectory(), task.sha1);
		Files.createDirectories(directory);
		HostProbePolicy.Candidate candidate = new HostProbePolicy(policy, layout.stagingDirectory())
				.choose(List.of(task))
				.orElseThrow();
		assertEquals(task, candidate.task());
		assertEquals(0, candidate.tileStart(), "the one-tile file is probed from its first tile");
		byte[] served = new byte[(int) task.fileSize];
		var settled = new ArrayBlockingQueue<DownloadManager.HostProbe.Outcome>(1);
		new DownloadManager.HostProbe(policy)
				.probe(new StubTransport(served, new AtomicLong()), directory, task, 0, settled::offer);
		assertEquals(DownloadManager.HostProbe.Outcome.MEASURED, settled.poll(5, TimeUnit.SECONDS));
		assertEquals(
				List.of(RoutePolicy.HOST_DOMAIN, "cdn.example.com"), policy.offer(List.of("cdn.example.com")),
				"the measured LAN host rescues a platform running below the adequacy bar");
	}

	@Test
	void aTinyFarTailUsesAFullTileInsteadOfLoopingOnTooLittle() throws Exception {
		long fileSize = NetUtils.WIRE_CHUNK_BYTES + 100;
		Path directory = PartialResume.directory(layout().stagingDirectory(), "b".repeat(40));
		Files.createDirectories(directory);
		long tile = HostProbePolicy.tileToProbe(directory, fileSize);
		assertEquals(
				0, tile, "the 100-byte far tail is below MIN_SAMPLE_BYTES, so the probe takes the full 4 MiB tile");
		RoutePolicy policy = policy();
		measure(policy, "cdn.example.com", 100 * 1024);
		QueuedDownload task = task("tiny-tail.jar", fileSize, List.of("cdn.example.com"));
		task.route = QueuedDownload.Route.PLATFORM;
		byte[] served = new byte[(int) NetUtils.WIRE_CHUNK_BYTES];
		var settled = new ArrayBlockingQueue<DownloadManager.HostProbe.Outcome>(1);
		new DownloadManager.HostProbe(policy)
				.probe(new StubTransport(served, new AtomicLong()), directory, task, tile, settled::offer);
		assertEquals(
				DownloadManager.HostProbe.Outcome.MEASURED, settled.poll(5, TimeUnit.SECONDS),
				"a full tile gives a real sample, never TOO_LITTLE");
		assertEquals(
				-1, HostProbePolicy.tileToProbe(directory, fileSize),
				"only the unmeasurable tail remains, so probing stops instead of retrying the tiny tile");
	}

	@Test
	void aHostThatWillNotAnswerEndsProbingWithoutBurningAPlatformAttempt() throws Exception {
		RoutePolicy policy = policy();
		DownloadManager.HostProbe probe = new DownloadManager.HostProbe(policy);
		QueuedDownload task = task("mod.jar", 5 * MiB, List.of("cdn.example.com"));
		Path directory = PartialResume.directory(layout().stagingDirectory(), task.sha1);
		Files.createDirectories(directory);
		var settled = new ArrayBlockingQueue<DownloadManager.HostProbe.Outcome>(1);
		probe.probe(
				new StubTransport(null, new AtomicLong()), directory, task,
				HostProbePolicy.tileToProbe(directory, task.fileSize), settled::offer);
		assertEquals(DownloadManager.HostProbe.Outcome.UNREACHABLE, settled.poll(5, TimeUnit.SECONDS));
		assertEquals(
				task.fileSize, task.remainingBytes.get(),
				"a probe is not a download attempt, so the object's own progress never moves and the platform is not charged for host bytes");
	}

	@Test
	void aProbeThatOutranItsObjectIsNotAFaultOfTheHost() throws Exception {
		RoutePolicy policy = policy();
		DownloadManager.HostProbe probe = new DownloadManager.HostProbe(policy);
		QueuedDownload task = task("mod.jar", 5 * MiB, List.of("cdn.example.com"));
		Path directory = PartialResume.directory(layout().stagingDirectory(), task.sha1);
		Files.createDirectories(directory);
		Files.delete(directory);
		var settled = new ArrayBlockingQueue<DownloadManager.HostProbe.Outcome>(1);
		probe.probe(new StubTransport(null, new AtomicLong()), directory, task, 4 * MiB, settled::offer);
		assertEquals(
				DownloadManager.HostProbe.Outcome.OBJECT_FINISHED, settled.poll(5, TimeUnit.SECONDS),
				"a take the object finished under is not the host failing, so probing must continue");
	}

	private record RescueCase(
			String name,
			double hostMiB,
			List<String> domains,
			List<Double> speeds,
			List<String> offered,
			Map<String, Boolean> farFaster) {}

	static Stream<RescueCase> rescueCases() {
		return Stream.of(
				new RescueCase(
						"an adequate domain keeps its traffic at any ratio", 1050, List.of("cdn.example.com"),
						List.of(100.0), List.of("cdn.example.com"), Map.of("cdn.example.com", false)),
				new RescueCase(
						"an inadequate domain is rescued at tenfold", 55, List.of("cdn.example.com"), List.of(5.0),
						List.of(RoutePolicy.HOST_DOMAIN, "cdn.example.com"), Map.of("cdn.example.com", true)),
				new RescueCase(
						"just below tenfold stays platform-first", 40, List.of("cdn.example.com"), List.of(5.0),
						List.of("cdn.example.com"), Map.of("cdn.example.com", false)),
				new RescueCase(
						"a task engages only when the host outruns every candidate", 30,
						List.of("fast-cdn.example.com", "slow-cdn.example.com"), List.of(8.0, 1.0),
						List.of("fast-cdn.example.com", "slow-cdn.example.com"),
						Map.of("fast-cdn.example.com", false, "slow-cdn.example.com", true)),
				new RescueCase(
						"one adequate candidate keeps the platform first while the broken one reroutes", 1500,
						List.of("healthy.example.com", "broken.example.com"), List.of(100.0, 1.0),
						List.of("healthy.example.com", "broken.example.com"),
						Map.of("healthy.example.com", false, "broken.example.com", true)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("rescueCases")
	void rescuePolicy(RescueCase c) {
		RoutePolicy policy = policy();
		measure(policy, RoutePolicy.HOST_DOMAIN, c.hostMiB() * MiB);
		for (int index = 0; index < c.domains().size(); index++) {
			measure(policy, c.domains().get(index), c.speeds().get(index) * MiB);
		}
		assertEquals(c.offered(), policy.offer(c.domains()), c.name());
		for (var expectation : c.farFaster().entrySet()) {
			assertEquals(
					expectation.getValue(), policy.hostFarFaster(expectation.getKey()),
					c.name() + " " + expectation.getKey());
		}
	}
}
