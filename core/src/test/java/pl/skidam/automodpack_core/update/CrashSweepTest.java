package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;
import static pl.skidam.automodpack_core.update.ProjectionTestFixtures.tree;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.UpdatePlan.Operation;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.ProjectedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.ForceProfilePin;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * A crash at every durable step and before every single write of the real commit path, on both the sequential and the
 * parallel install paths. Whatever lands, a reboot sees either the complete old projection or a refused marker, and the
 * replay converges on the complete new one; a projection mixing the two is never loadable.
 */
class CrashSweepTest {
	private static final String PACK = "abc1234";
	private static final List<String> MODS = List.of("mods/alpha.jar", "mods/beta.jar", "mods/gamma.jar", "mods/delta.jar", "mods/epsilon.jar");
	private static final List<String> CONFIGS = List.of("config/one.toml", "config/two.toml");

	@TempDir
	Path temporaryDirectory;

	private static final class Crash extends Error {}

	private record Generation(SelectedModpackTarget target, Map<String, byte[]> files) {}

	private record Fixture(ClientStorage storage, Generation oldGeneration, UpdatePlan plan, Generation newGeneration) {}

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
	Stream<DynamicTest> aCrashBeforeEveryWriteLandsOldOrNewNeverMixed() throws Exception {
		int sequentialWrites = countWrites(temporaryDirectory.resolve("count-sequential"), false);
		int parallelWrites = countWrites(temporaryDirectory.resolve("count-parallel"), true);
		return Stream.concat(
				IntStream.range(0, sequentialWrites).mapToObj(write -> dynamicTest("sequential write " + write, () -> assertCrashAtWrite(write, false))),
				IntStream.range(0, parallelWrites).mapToObj(write -> dynamicTest("parallel write " + write, () -> assertCrashAtWrite(write, true))));
	}

	private void assertCrashAtStep(UpdateCommit.Step step, boolean parallel) throws Exception {
		ForceProfilePin.pinRotational(!parallel);
		try {
			assertCrashAtStep(step, parallel, fixture(temporaryDirectory.resolve(step.name() + "-" + parallel)));
		} finally {
			ForceProfilePin.pinRotational(false);
		}
	}

	private void assertCrashAtStep(UpdateCommit.Step step, boolean parallel, Fixture fixture) throws Exception {
		UpdateCommit crashes = new UpdateCommit(fixture.storage, new UpdateCommit.Probe() {
			@Override
			public void reached(UpdateCommit.Step reached) {
				if (reached == step) throw new Crash();
			}

			@Override
			public boolean parallelSafe() {
				return parallel;
			}
		});

		assertThrows(Crash.class, () -> crashes.run(new UpdateCommit.Fresh(() -> built(fixture), null)));
		assertOldOrRefused(fixture);
		assertReplayConverges(fixture);
	}

	private void assertCrashAtWrite(int crashAt, boolean parallel) throws Exception {
		ForceProfilePin.pinRotational(!parallel);
		try {
			assertCrashAtWrite(crashAt, parallel, fixture(temporaryDirectory.resolve("write-" + parallel + "-" + crashAt)));
		} finally {
			ForceProfilePin.pinRotational(false);
		}
	}

	private void assertCrashAtWrite(int crashAt, boolean parallel, Fixture fixture) throws Exception {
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
		});

		assertThrows(Crash.class, () -> crashes.run(new UpdateCommit.Fresh(() -> built(fixture), null)), "write " + crashAt + " of " + seen.get());
		assertOldOrRefused(fixture);
		assertReplayConverges(fixture);
	}

	private static void assertOldOrRefused(Fixture fixture) throws Exception {
		boolean loadable = ProjectionAvailability.stateStanding(fixture.storage.gameDirectory()).none();
		if (!loadable) {
			assertNotNull(ProjectionAvailability.stateStanding(fixture.storage.gameDirectory()).reason(), "a mixed projection is refused");
			return;
		}
		assertEquals(oldTree(fixture.oldGeneration), tree(fixture.storage), "a loadable projection is the complete old one");
	}

	private static void assertReplayConverges(Fixture fixture) throws Exception {
		UpdateCommit.Outcome recovered = UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null));

		assertInstanceOf(UpdateCommit.Applied.class, recovered, String.valueOf(recovered));
		assertFalse(ProjectionMarker.read(fixture.storage).dirty());
		assertNull(ProjectionAvailability.stateStanding(fixture.storage.gameDirectory()).reason());
		assertEquals(newTree(fixture.newGeneration), tree(fixture.storage), "one complete projection, never a mix");
		for (String path : CONFIGS) assertEquals(new String(fixture.newGeneration.files.get(path), StandardCharsets.UTF_8), Files.readString(fixture.storage.gamePath(path)));
		assertFalse(Files.exists(fixture.storage.transactionFile()));
		assertInstanceOf(UpdateCommit.Idle.class, UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null)));
	}

	private int countWrites(Path directory, boolean parallel) throws Exception {
		ForceProfilePin.pinRotational(!parallel);
		try {
			return countWrites(fixture(directory), parallel);
		} finally {
			ForceProfilePin.pinRotational(false);
		}
	}

	private int countWrites(Fixture fixture, boolean parallel) throws Exception {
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
		});
		assertInstanceOf(UpdateCommit.Applied.class, counting.run(new UpdateCommit.Fresh(() -> built(fixture), null)));
		assertEquals(newTree(fixture.newGeneration), tree(fixture.storage));
		return seen.get();
	}

	private Fixture fixture(Path directory) throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(directory);
		Generation oldGeneration = generation(storage, null, 0);
		UpdatePlan oldPlan = plan(storage, oldGeneration, null);
		assertInstanceOf(UpdateCommit.Applied.class, UpdateTestFixtures.commits(storage).run(new UpdateCommit.Fresh(() -> built(storage, oldPlan, oldGeneration.target), null)));
		Generation newGeneration = generation(storage, oldGeneration, 1);
		UpdatePlan newPlan = plan(storage, newGeneration, oldGeneration);
		return new Fixture(storage, oldGeneration, newPlan, newGeneration);
	}

	private static UpdateCommit.Built built(Fixture fixture) throws IOException {
		return built(fixture.storage, fixture.plan, fixture.newGeneration.target);
	}

	private static UpdateCommit.Built built(ClientStorage storage, UpdatePlan plan, SelectedModpackTarget target) throws IOException {
		return new UpdateCommit.Built(UpdateTestFixtures.createTransaction(storage, plan, target), target);
	}

	private static Map<String, String> oldTree(Generation generation) {
		Map<String, String> tree = new TreeMap<>();
		generation.files.forEach((path, bytes) -> tree.put(path, new String(bytes, StandardCharsets.UTF_8)));
		return tree;
	}

	private static Map<String, String> newTree(Generation generation) {
		return oldTree(generation);
	}

	private static Generation generation(ClientStorage storage, Generation parent, int version) throws Exception {
		Map<String, byte[]> files = new LinkedHashMap<>();
		for (String path : MODS) files.put(path, bytes(path, version));
		for (String path : CONFIGS) files.put(path, bytes(path, version));
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
		fields.modpackName = "Crash sweep";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
		for (var entry : files.entrySet()) {
			String hash = UpdateTestFixtures.store(storage, entry.getValue());
			groupFiles.put(entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(entry.getValue().length), false, hash, "0"));
		}
		group.files = groupFiles;
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		SelectionIntent intent = SelectionIntent.ofEnabled(Set.of("main"));
		PackDocument document = parent == null
				? TestPacks.document(manifest)
				: PackDocument.create(manifest, TestPacks.policySha1(manifest), Instant.parse("2026-01-01T00:00:00Z").plusSeconds(version), parent.target.document().ownershipLedger());
		TestPacks.stageGeneration(storage, document);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(document, parent == null ? null : intent, intent, ClientPlatform.LINUX);
		return new Generation(target, files);
	}

	private static UpdatePlan plan(ClientStorage storage, Generation generation, Generation previous) throws Exception {
		List<Operation> operations = new ArrayList<>();
		List<ProjectedFile> finalState = new ArrayList<>();
		for (var entry : generation.files.entrySet()) {
			String path = entry.getKey();
			byte[] content = entry.getValue();
			String hash = HashUtils.sha1(content);
			long size = content.length;
			finalState.add(new ProjectedFile(Root.PROJECTION, path, true, hash, size));
			boolean projectionChanged = previous == null || !Arrays.equals(previous.files.get(path), content);
			if (projectionChanged) operations.add(new Operation(Root.PROJECTION, path, OperationType.INSTALL_OBJECT, hash, size, null));
			if (!CONFIGS.contains(path)) continue;
			finalState.add(new ProjectedFile(Root.GAME_DIR, path, true, hash, size));
			Path live = storage.gamePath(path);
			byte[] observed = Files.exists(live) ? Files.readAllBytes(live) : null;
			if (observed != null && Arrays.equals(observed, content)) continue;
			operations.add(new Operation(Root.GAME_DIR, path, OperationType.INSTALL_OBJECT, hash, size, observed == null ? null : HashUtils.sha1(observed)));
		}
		operations.sort(Operation.ORDER);
		finalState.sort(Comparator.comparing((ProjectedFile row) -> row.root().ordinal()).thenComparing(ProjectedFile::relativePath));
		return UpdateTestFixtures.plan(generation.target, operations, finalState);
	}

	private static byte[] bytes(String path, int version) {
		return (path + " v" + version).getBytes(StandardCharsets.UTF_8);
	}

}
