package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Shared fixtures and helpers for the {@link UpdateCommit} crash and recovery tests.
 */
abstract class CommitCrashFixtures {

	@TempDir
	Path temporaryDirectory;

	static final String PACK = "abc1234";
	static final String MOD = "mods/m.jar";
	static final String MANAGED = "config/managed.toml";
	static final String EDITABLE = "config/editable.toml";
	static final String CONFIG = "config/jeed-client.toml";
	static final byte[] OLD_JAR = "old jar".getBytes(StandardCharsets.UTF_8);
	static final byte[] LF = "a = 1\nb = 2\n".getBytes(StandardCharsets.UTF_8);
	static final byte[] CRLF = "a = 1\r\nb = 2\r\n".getBytes(StandardCharsets.UTF_8);

	ClientStorage storage() throws Exception {
		return UpdateTestFixtures.storage(temporaryDirectory);
	}

	static byte[] bytes(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}

	static UpdatePlan projectionPlan(SelectedModpackTarget target, String path, byte[] content) throws Exception {
		String hash = HashUtils.sha1(content);
		return UpdateTestFixtures.plan(
				target,
				List.of(
						PlanRows.operation(
								Root.PROJECTION, path, OperationType.INSTALL_OBJECT, hash, content.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, path, true, hash, content.length)));
	}

	static UpdatePlan gamePlan(SelectedModpackTarget target, String path, byte[] content, String expectedExisting)
			throws Exception {
		String hash = HashUtils.sha1(content);
		return UpdateTestFixtures.plan(
				target,
				List.of(
						PlanRows.operation(
								Root.PROJECTION, path, OperationType.INSTALL_OBJECT, hash, content.length, null),
						PlanRows.operation(
								Root.GAME_DIR, path, OperationType.INSTALL_OBJECT, hash, content.length,
								expectedExisting)),
				List.of(
						PlanRows.projected(Root.PROJECTION, path, true, hash, content.length),
						PlanRows.projected(Root.GAME_DIR, path, true, hash, content.length)));
	}

	static UpdateTransaction persistedTransaction(ClientStorage storage) throws IOException {
		return new UpdateJournal(storage).read().transaction();
	}

	static UpdateCommit.Outcome commit(ClientStorage storage, UpdatePlan plan, SelectedModpackTarget target)
			throws IOException {
		return commit(storage, plan, target, null);
	}

	static UpdateCommit.Outcome commit(
			ClientStorage storage,
			UpdatePlan plan,
			SelectedModpackTarget target,
			String supersedes) throws IOException {
		return commits(storage).run(
				new UpdateCommit.Fresh(
						() -> new UpdateCommit.Built(
								UpdateTestFixtures.createTransaction(storage, plan, target), target),
						supersedes, null));
	}

	static UpdateCommit.Outcome commit(
			ClientStorage storage,
			UpdateTransaction transaction,
			SelectedModpackTarget target) throws IOException {
		return commits(storage).run(new UpdateCommit.Fresh(() -> new UpdateCommit.Built(transaction, target), null));
	}

	static UpdateCommit commits(ClientStorage storage) {
		return new UpdateCommit(storage);
	}

	static PlanInputs planInputs() {
		return new PlanInputs();
	}

	/** Changes a setting the plan reads the way the settings screens save one: in memory and on disk. */
	static void changePlanInputs(ClientStorage storage) {
		storage.clientConfig().commit(current -> {
			ClientConfigJsons.ClientConfigFieldsV3 changed = new ClientConfigJsons.ClientConfigFieldsV3(current);
			changed.syncVersions = !changed.syncVersions;
			return changed;
		});
	}

	static String store(ClientStorage storage, byte[] bytes) throws Exception {
		Path temporary = Files.createTempFile(storage.objectsDirectory(), ".object-", ".tmp");
		Files.write(temporary, bytes);
		String hash = HashUtils.getHash(temporary);
		Path destination = storage.objectFile(hash);
		Files.createDirectories(destination.getParent());
		if (Files.exists(destination)) {
			assertTrue(FileIntegrity.matches(destination, bytes.length, hash));
			Files.delete(temporary);
		} else Files.move(temporary, destination);
		return hash;
	}

	static SelectedModpackTarget twoFileTarget(
			ClientStorage storage,
			String pathA,
			String pathB,
			String hashA,
			long sizeA,
			String hashB,
			long sizeB) throws IOException {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
		fields.modpackName = "Test";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = Map.of(pathA, file(pathA, hashA, sizeA), pathB, file(pathB, hashB, sizeB));
		fields.groups = Map.of("main", group);
		PackDocument document = TestPacks.document(GroupManifestValidator.validate(fields));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget
				.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
	}

	static ModpackJsons.CompleteModpackContentFields.GroupFileFields file(String path, String hash, long size) {
		ModpackJsons.CompleteModpackContentFields.GroupFileFields file = new ModpackJsons.CompleteModpackContentFields.GroupFileFields();
		file.size = String.valueOf(size);
		file.editable = false;
		file.sha1 = hash;
		file.murmur = "0";
		return file;
	}

	static SelectedModpackTarget nextTarget(
			ClientStorage storage,
			SelectedModpackTarget parent,
			String path,
			String hash,
			long size,
			Instant createdAt) throws IOException {
		GroupManifest manifest = GroupManifestValidator
				.validate(UpdateTestFixtures.fields(path, "mod", false, hash, size));
		PackDocument document = PackDocument
				.create(manifest, TestPacks.policySha1(manifest), createdAt, parent.document().ownershipLedger());
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget
				.prepare(document, parent.selection().intent(), parent.selection().intent(), ClientPlatform.LINUX);
	}
}
