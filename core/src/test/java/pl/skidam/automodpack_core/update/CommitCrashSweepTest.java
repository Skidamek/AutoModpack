package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import pl.skidam.automodpack_core.fs.ForceProfile;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;

/**
 * Crash sweep over every durable step and every write, sequential and parallel, then replay to convergence.
 */
class CommitCrashSweepTest extends CommitCrashFixtures {
	private static final class Crash extends Error {}

	// ---- crash sweep: every durable step and every write, sequential and parallel ----

	@ParameterizedTest
	@EnumSource(UpdateCommit.Step.class)
	void aSequentialCrashAtEveryDurableStepReplaysToTheCompleteNewProjection(UpdateCommit.Step step) throws Exception {
		assertCrashAtStep(step, false);
	}

	@ParameterizedTest
	@EnumSource(UpdateCommit.Step.class)
	void aParallelCrashAtEveryDurableStepReplaysToTheCompleteNewProjection(UpdateCommit.Step step) throws Exception {
		assertCrashAtStep(step, true);
	}

	@TestFactory
	Stream<DynamicTest> aCrashBeforeEveryWriteIsRefusedUntilTheReplayConverges() throws Exception {
		int sequentialWrites = countWrites(temporaryDirectory.resolve("count-sequential"), false);
		int parallelWrites = countWrites(temporaryDirectory.resolve("count-parallel"), true);
		return Stream.concat(
				IntStream.range(0, sequentialWrites)
						.mapToObj(
								write -> dynamicTest(
										"sequential write " + write, () -> assertCrashAtWrite(write, false))),
				IntStream.range(0, parallelWrites)
						.mapToObj(
								write -> dynamicTest(
										"parallel write " + write, () -> assertCrashAtWrite(write, true))));
	}

	private void assertCrashAtStep(UpdateCommit.Step step, boolean parallel) throws Exception {
		SweepFixture fixture = sweepFixture(temporaryDirectory.resolve(step.name() + "-" + parallel), parallel);
		UpdateCommit crashes = new UpdateCommit(fixture.storage, new UpdateCommit.Probe() {
			@Override
			public void reached(UpdateCommit.Step reached) {
				if (reached == step) throw new Crash();
			}

			@Override
			public boolean parallelSafe() {
				return parallel;
			}
		}, forceProfile(parallel));
		assertThrows(Crash.class, () -> crashes.run(new UpdateCommit.Fresh(() -> sweepBuilt(fixture), null)));
		assertPendingOrNew(fixture);
		assertReplayConverges(fixture, parallel);
	}

	private void assertCrashAtWrite(int crashAt, boolean parallel) throws Exception {
		SweepFixture fixture = sweepFixture(temporaryDirectory.resolve("write-" + parallel + "-" + crashAt), parallel);
		AtomicInteger seen = new AtomicInteger();
		UpdateCommit crashes = new UpdateCommit(fixture.storage, new UpdateCommit.Probe() {
			@Override
			public void beforeWrite(Path target) {
				if (seen.getAndIncrement() == crashAt) throw new Crash();
			}

			@Override
			public boolean parallelSafe() {
				return parallel;
			}
		}, forceProfile(parallel));
		assertThrows(
				Crash.class, () -> crashes.run(new UpdateCommit.Fresh(() -> sweepBuilt(fixture), null)),
				"write " + crashAt + " of " + seen.get());
		// Every generated index is below the counted write total, so it must have been reached. The parallel
		// probe may be called concurrently, so the counter can legitimately pass the index before the throw.
		assertTrue(seen.get() > crashAt, "the sweep never reached write " + crashAt);
		assertPendingOrNew(fixture);
		assertReplayConverges(fixture, parallel);
	}

	private static ForceProfile.Check forceProfile(boolean parallel) {
		return directory -> parallel;
	}

	/**
	 * An in-place convergence may stop part-way, so the tree after a crash is old, new, or a mixture. A mixture is
	 * allowed only while the durable journal still exists to refuse every loader until the replay finishes it, and
	 * every file that is present must still be one of the two generations' bytes for that path.
	 */
	private static void assertPendingOrNew(SweepFixture fixture) throws Exception {
		Map<String, String> active = ProjectionTestFixtures.tree(fixture.storage);
		Map<String, String> oldTree = sweepTree(fixture.oldGeneration);
		Map<String, String> newTree = sweepTree(fixture.newGeneration);
		for (Map.Entry<String, String> entry : active.entrySet()) {
			assertTrue(
					entry.getValue().equals(oldTree.get(entry.getKey()))
							|| entry.getValue().equals(newTree.get(entry.getKey())),
					"a crashed projection holds bytes from neither generation at " + entry.getKey());
		}
		if (active.equals(oldTree) || active.equals(newTree)) return;
		assertTrue(
				UpdateCommit.transactionPending(fixture.storage),
				"a partial projection must keep its durable transaction: " + active.keySet());
		assertEquals(
				"an update transaction is still pending",
				ProjectionAvailability.stateStanding(fixture.storage.gameDirectory()).reason());
	}

	private static void assertReplayConverges(SweepFixture fixture, boolean parallel) throws Exception {
		UpdateCommit.Outcome recovered = UpdateTestFixtures.commits(fixture.storage, forceProfile(parallel))
				.run(new UpdateCommit.Recover());
		assertInstanceOf(UpdateCommit.Applied.class, recovered, String.valueOf(recovered));
		assertNull(ProjectionAvailability.stateStanding(fixture.storage.gameDirectory()).reason());
		assertEquals(sweepTree(fixture.newGeneration), ProjectionTestFixtures.tree(fixture.storage));
		for (String path : List.of("config/one.toml", "config/two.toml")) {
			assertEquals(
					new String(fixture.newGeneration.files().get(path), StandardCharsets.UTF_8),
					Files.readString(fixture.storage.gamePath(path)));
		}
		assertFalse(Files.exists(fixture.storage.transactionFile()));
		assertInstanceOf(
				UpdateCommit.Idle.class,
				UpdateTestFixtures.commits(fixture.storage, forceProfile(parallel)).run(new UpdateCommit.Recover()));
	}

	private int countWrites(Path directory, boolean parallel) throws Exception {
		SweepFixture fixture = sweepFixture(directory, parallel);
		AtomicInteger seen = new AtomicInteger();
		UpdateCommit counting = new UpdateCommit(fixture.storage, new UpdateCommit.Probe() {
			@Override
			public void beforeWrite(Path target) {
				seen.incrementAndGet();
			}

			@Override
			public boolean parallelSafe() {
				return parallel;
			}
		}, forceProfile(parallel));
		assertInstanceOf(
				UpdateCommit.Applied.class, counting.run(new UpdateCommit.Fresh(() -> sweepBuilt(fixture), null)));
		assertEquals(sweepTree(fixture.newGeneration), ProjectionTestFixtures.tree(fixture.storage));
		return seen.get();
	}

	private static final List<String> SWEEP_MODS = List
			.of("mods/alpha.jar", "mods/beta.jar", "mods/gamma.jar", "mods/delta.jar", "mods/epsilon.jar");
	private static final List<String> SWEEP_CONFIGS = List.of("config/one.toml", "config/two.toml");

	private record SweepFixture(
			ClientStorage storage,
			ServerGeneration oldGeneration,
			UpdatePlan plan,
			ServerGeneration newGeneration) {}

	private SweepFixture sweepFixture(Path directory, boolean parallel) throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(directory);
		ServerGeneration oldGeneration = sweepGeneration(storage, null, 0);
		UpdatePlan oldPlan = stackedPlan(storage, null, oldGeneration);
		assertInstanceOf(
				UpdateCommit.Applied.class, UpdateTestFixtures.commits(storage, forceProfile(parallel))
						.run(new UpdateCommit.Fresh(() -> sweepBuilt(storage, oldPlan, oldGeneration.target()), null)));
		ServerGeneration newGeneration = sweepGeneration(storage, oldGeneration, 1);
		return new SweepFixture(
				storage, oldGeneration, stackedPlan(storage, oldGeneration, newGeneration), newGeneration);
	}

	private static UpdateCommit.Built sweepBuilt(SweepFixture fixture) throws IOException {
		return sweepBuilt(fixture.storage, fixture.plan, fixture.newGeneration.target());
	}

	private static UpdateCommit.Built sweepBuilt(ClientStorage storage, UpdatePlan plan, SelectedModpackTarget target)
			throws IOException {
		return new UpdateCommit.Built(UpdateTestFixtures.createTransaction(storage, plan, target), target);
	}

	private static Map<String, String> sweepTree(ServerGeneration generation) {
		Map<String, String> tree = new TreeMap<>();
		generation.files().forEach((path, bytes) -> tree.put(path, new String(bytes, StandardCharsets.UTF_8)));
		return tree;
	}

	private static ServerGeneration sweepGeneration(ClientStorage storage, ServerGeneration parent, int version)
			throws Exception {
		Map<String, byte[]> files = new LinkedHashMap<>();
		for (String path : SWEEP_MODS) files.put(path, bytes(path + " v" + version));
		for (String path : SWEEP_CONFIGS) files.put(path, bytes(path + " v" + version));
		return generation(storage, parent, files, version);
	}
}
