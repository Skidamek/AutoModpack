package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Every projection commit leaves rows with the ownership the active pointer declares, on every path that writes them. */
class ProjectionOwnershipCommitTest {
	private static final String PACK = "abc1234";

	@TempDir
	Path temporaryDirectory;

	@Test
	void aRollbackOnADetachedPackLeavesNewProjectionRowsPrivate() throws Exception {
		ClientStorage storage = ProjectionTestFixtures.storage(temporaryDirectory);
		Map<String, String> first = Map.of("mods/one.jar", "first mod", "config/two.toml", "first config");
		Map<String, String> second = Map.of("mods/one.jar", "second mod", "config/two.toml", "second config");
		SelectedModpackTarget firstTarget = TestPacks.generation(storage, PACK, first, Set.of(), null, null);
		SelectedModpackTarget secondTarget = TestPacks.generation(storage, PACK, second, Set.of(), firstTarget, null);
		assertInstanceOf(
				UpdateCommit.Applied.class,
				UpdateTestFixtures.commit(storage, plan(firstTarget, first, null), firstTarget));
		assertInstanceOf(
				UpdateCommit.Applied.class,
				UpdateTestFixtures.commit(storage, plan(secondTarget, second, first), secondTarget));
		new ProjectionOwnership(storage).declareDetached(PACK);

		assertInstanceOf(
				UpdateCommit.Applied.class,
				UpdateTestFixtures.commit(storage, plan(firstTarget, first, second), firstTarget));

		assertTrue(storage.activePointer().detached());
		for (var row : first.entrySet()) assertPrivateProjectionRow(storage, row.getKey(), row.getValue());
	}

	@Test
	void aSameIdentityDetachedTimelineRestoreLeavesRestoredRowsPrivate() throws Exception {
		ClientStorage storage = ProjectionTestFixtures.storage(temporaryDirectory);
		Map<String, String> files = new LinkedHashMap<>();
		files.put("mods/one.jar", "first mod");
		files.put("config/two.toml", "first config");
		SelectedModpackTarget target = TestPacks.generation(storage, PACK, files, Set.of(), null, null);
		UpdatePlan installed = plan(target, files, null);
		assertInstanceOf(UpdateCommit.Applied.class, UpdateTestFixtures.commit(storage, installed, target));
		new ProjectionOwnership(storage).declareDetached(PACK);
		StateRecorder.snapshotApplied(storage, installed, ClientStateJournal.Kind.UPDATE, PACK, "detached-install");
		long detachedSeq = ClientStateJournal.open(storage).head().seq();
		Files.delete(storage.activePath("mods/one.jar"));
		Files.writeString(storage.activePath("config/two.toml"), "player edit", StandardCharsets.UTF_8);

		UpdateTestFixtures.restore(storage, detachedSeq);

		assertTrue(storage.activePointer().detached());
		for (var row : files.entrySet()) assertPrivateProjectionRow(storage, row.getKey(), row.getValue());
	}

	@Test
	void aCrashAfterProjectionConvergenceReconcilesOwnershipOnReplay() throws Exception {
		ClientStorage storage = ProjectionTestFixtures.storage(temporaryDirectory);
		Map<String, String> first = Map.of("mods/one.jar", "first mod");
		Map<String, String> second = Map.of("mods/one.jar", "second mod");
		SelectedModpackTarget firstTarget = TestPacks.generation(storage, PACK, first, Set.of(), null, null);
		SelectedModpackTarget secondTarget = TestPacks.generation(storage, PACK, second, Set.of(), firstTarget, null);
		assertInstanceOf(
				UpdateCommit.Applied.class,
				UpdateTestFixtures.commit(storage, plan(firstTarget, first, null), firstTarget));
		assertInstanceOf(
				UpdateCommit.Applied.class,
				UpdateTestFixtures.commit(storage, plan(secondTarget, second, first), secondTarget));
		new ProjectionOwnership(storage).declareDetached(PACK);
		UpdateCommit crashing = new UpdateCommit(storage, new UpdateCommit.Probe() {
			@Override
			public void reached(UpdateCommit.Step step) {
				if (step == UpdateCommit.Step.PROJECTION_CONVERGED) throw new IllegalStateException("crash");
			}
		});
		UpdatePlan rollback = plan(firstTarget, first, second);

		assertThrows(
				IllegalStateException.class,
				() -> crashing.run(
						new UpdateCommit.Fresh(
								() -> new UpdateCommit.Built(
										UpdateTestFixtures.createTransaction(storage, rollback, firstTarget),
										firstTarget),
								null)));
		assertTrue(
				FileIntegrity.sameInode(
						storage.activePath("mods/one.jar"),
						storage.objectFile(HashUtils.sha1(first.get("mods/one.jar").getBytes(StandardCharsets.UTF_8)))),
				"the crash landed the projection rows before their ownership would reconcile");
		assertInstanceOf(
				UpdateCommit.Applied.class, UpdateTestFixtures.commits(storage).run(new UpdateCommit.Recover()));
		assertPrivateProjectionRow(storage, "mods/one.jar", first.get("mods/one.jar"));
	}

	@Test
	void aRepairOnADetachedPackLeavesItsRelinkedProjectionRowPrivate() throws Exception {
		ClientStorage storage = ProjectionTestFixtures.storage(temporaryDirectory);
		Map<String, String> files = Map.of("mods/one.jar", "first mod");
		SelectedModpackTarget target = TestPacks.generation(storage, PACK, files, Set.of(), null, null);
		assertInstanceOf(
				UpdateCommit.Applied.class, UpdateTestFixtures.commit(storage, plan(target, files, null), target));
		new ProjectionOwnership(storage).declareDetached(PACK);
		Files.writeString(storage.activePath("mods/one.jar"), "damaged", StandardCharsets.UTF_8);
		OfflineRepair repair = new OfflineRepair(storage);

		repair.apply(repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of())));

		assertPrivateProjectionRow(storage, "mods/one.jar", files.get("mods/one.jar"));
	}

	@Test
	void anAttachedCommitStillHardlinksProjectionRows() throws Exception {
		ClientStorage storage = ProjectionTestFixtures.storage(temporaryDirectory);
		Map<String, String> files = Map.of("mods/one.jar", "first mod", "config/two.toml", "first config");
		SelectedModpackTarget target = TestPacks.generation(storage, PACK, files, Set.of(), null, null);
		assertInstanceOf(
				UpdateCommit.Applied.class, UpdateTestFixtures.commit(storage, plan(target, files, null), target));

		assertFalse(storage.activePointer().detached());
		for (var row : files.entrySet()) {
			Path file = storage.activePath(row.getKey());
			String hash = HashUtils.sha1(row.getValue().getBytes(StandardCharsets.UTF_8));
			Path object = storage.objectFile(hash);
			assertTrue(FileIntegrity.sameInode(file, object), row.getKey() + " stays a CAS hard link while attached");
			assertTrue(ImmutableFiles.isProtected(file), row.getKey() + " stays sealed while attached");
			assertEquals(row.getValue(), Files.readString(file, StandardCharsets.UTF_8));
		}
	}

	/** Windows refuses to delete or replace a read-only name, which is what a crash or a linkless copy leaves here. */
	@Test
	void reattachingLinksASealedCopyPastALeftoverLink() throws Exception {
		ClientStorage storage = ProjectionTestFixtures.storage(temporaryDirectory);
		Map<String, String> files = Map.of("mods/one.jar", "first mod");
		SelectedModpackTarget target = TestPacks.generation(storage, PACK, files, Set.of(), null, null);
		assertInstanceOf(
				UpdateCommit.Applied.class, UpdateTestFixtures.commit(storage, plan(target, files, null), target));
		Path file = storage.activePath("mods/one.jar");
		Path object = storage.objectFile(HashUtils.sha1("first mod".getBytes(StandardCharsets.UTF_8)));
		ImmutableFiles.deleteIfExists(file);
		Files.writeString(file, "first mod", StandardCharsets.UTF_8);
		ImmutableFiles.protect(file);
		Path leftover = file.resolveSibling(".one.jar" + DurableFiles.TEMPORARY_SUFFIX);
		assertEquals(DurableFiles.LinkOutcome.LINKED, DurableFiles.tryHardLink(leftover, object));
		ImmutableFiles.protect(object);

		new ProjectionOwnership(storage).reconcile();

		assertTrue(FileIntegrity.sameInode(file, object));
		assertTrue(ImmutableFiles.isProtected(object));
		assertFalse(Files.exists(leftover));
	}

	private static void assertPrivateProjectionRow(ClientStorage storage, String path, String content)
			throws Exception {
		Path file = storage.activePath(path);
		Path object = storage.objectFile(HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8)));
		assertFalse(FileIntegrity.sameInode(file, object), path + " must not share its CAS object's inode");
		assertFalse(ImmutableFiles.isProtected(file), path + " must be writable");
		assertTrue(ImmutableFiles.isProtected(object), path + " CAS object stays sealed");
		assertEquals(content, Files.readString(file, StandardCharsets.UTF_8));
		String edited = "player edit of " + path;
		Files.writeString(file, edited, StandardCharsets.UTF_8);
		assertEquals(edited, Files.readString(file, StandardCharsets.UTF_8));
		assertEquals(content, Files.readString(object, StandardCharsets.UTF_8));
	}

	private static UpdatePlan plan(
			SelectedModpackTarget target,
			Map<String, String> files,
			Map<String, String> previous) throws Exception {
		List<UpdatePlan.FileEdit> operations = new ArrayList<>();
		List<UpdatePlan.FileEdit> finalState = new ArrayList<>();
		for (var entry : new TreeMap<>(files).entrySet()) {
			String content = entry.getValue();
			byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
			String hash = HashUtils.sha1(bytes);
			String existing = previous == null ? null : previous.get(entry.getKey());
			String existingHash = existing == null ? null : HashUtils.sha1(existing.getBytes(StandardCharsets.UTF_8));
			if (existingHash == null || !existingHash.equals(hash)) {
				operations.add(
						PlanRows.operation(
								Root.PROJECTION, entry.getKey(), OperationType.INSTALL_OBJECT, hash, bytes.length,
								existingHash));
			}
			finalState.add(PlanRows.projected(Root.PROJECTION, entry.getKey(), true, hash, bytes.length));
		}
		return UpdateTestFixtures.plan(target, operations, finalState);
	}
}
