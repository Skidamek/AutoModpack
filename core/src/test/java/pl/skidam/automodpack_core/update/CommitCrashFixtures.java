package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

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

import org.junit.jupiter.api.io.TempDir;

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
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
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

	/** Installs a pack of one mod and returns it. */
	static SelectedModpackTarget installMod(ClientStorage storage, String path, byte[] content) throws Exception {
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, path, "mod", false, store(storage, content), content.length);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, projectionPlan(target, path, content), target));
		return target;
	}

	record KeepAndGone(SelectedModpackTarget target, UpdateCommit.Applied applied) {}

	/** Installs a pack of {@code mods/keep.jar} and {@code mods/gone.jar}, the one the next version drops. */
	static KeepAndGone installKeepAndGone(ClientStorage storage, byte[] keep, byte[] gone) throws Exception {
		String keepHash = store(storage, keep);
		String goneHash = store(storage, gone);
		SelectedModpackTarget target = twoFileTarget(
				storage, "mods/keep.jar", "mods/gone.jar", keepHash, keep.length, goneHash, gone.length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				List.of(
						PlanRows.operation(
								Root.PROJECTION, "mods/gone.jar", OperationType.INSTALL_OBJECT, goneHash, gone.length,
								null),
						PlanRows.operation(
								Root.PROJECTION, "mods/keep.jar", OperationType.INSTALL_OBJECT, keepHash, keep.length,
								null)),
				List.of(
						PlanRows.projected(Root.PROJECTION, "mods/gone.jar", true, goneHash, gone.length),
						PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, keepHash, keep.length)));
		return new KeepAndGone(target, assertInstanceOf(UpdateCommit.Applied.class, commit(storage, plan, target)));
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
		return commits(storage).run(
				new UpdateCommit.Fresh(
						() -> new UpdateCommit.Built(
								UpdateTestFixtures.createTransaction(storage, plan, target), target),
						null));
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
		group.files = Map.of(pathA, file(hashA, sizeA), pathB, file(hashB, sizeB));
		fields.groups = Map.of("main", group);
		PackDocument document = TestPacks.document(GroupManifestValidator.validate(fields));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget
				.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
	}

	static ModpackJsons.CompleteModpackContentFields.GroupFileFields file(String hash, long size) {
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

	record ServerGeneration(SelectedModpackTarget target, Map<String, byte[]> files) {}

	/** Stages one server version that ships {@code files}, following {@code parent} when there is one. */
	static ServerGeneration generation(
			ClientStorage storage,
			ServerGeneration parent,
			Map<String, byte[]> files,
			int version) throws Exception {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
		fields.modpackName = "Test";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
		for (var entry : files.entrySet()) {
			String hash = UpdateTestFixtures.store(storage, entry.getValue());
			groupFiles.put(
					entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
							String.valueOf(entry.getValue().length), entry.getKey().equals(EDITABLE), hash, "0"));
		}
		group.files = groupFiles;
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		SelectionIntent main = SelectionIntent.ofEnabled(Set.of("main"));
		PackDocument document = parent == null ? TestPacks.document(manifest)
				: PackDocument.create(
						manifest, TestPacks.policySha1(manifest),
						Instant.parse("2026-01-01T00:00:00Z").plusSeconds(version),
						parent.target.document().ownershipLedger());
		TestPacks.stageGeneration(storage, document);
		return new ServerGeneration(
				SelectedModpackTarget.prepare(document, parent == null ? null : main, main, ClientPlatform.LINUX),
				files);
	}

	/** The plan from {@code previous}, or from nothing, to {@code next} over what the game directory holds now. */
	static UpdatePlan stackedPlan(ClientStorage storage, ServerGeneration previous, ServerGeneration next)
			throws Exception {
		List<FileEdit> operations = new ArrayList<>();
		List<FileEdit> finalState = new ArrayList<>();
		for (var entry : next.files.entrySet()) {
			String path = entry.getKey();
			String hash = HashUtils.sha1(entry.getValue());
			long size = entry.getValue().length;
			finalState.add(PlanRows.projected(Root.PROJECTION, path, true, hash, size));
			if (previous == null || !Arrays.equals(previous.files.get(path), entry.getValue())) {
				operations
						.add(PlanRows.operation(Root.PROJECTION, path, OperationType.INSTALL_OBJECT, hash, size, null));
			}
			if (path.startsWith("mods/")) continue;
			finalState.add(PlanRows.projected(Root.GAME_DIR, path, true, hash, size));
			Path live = storage.gamePath(path);
			byte[] observed = Files.exists(live) ? Files.readAllBytes(live) : null;
			boolean shipped = previous != null && Arrays.equals(previous.files.get(path), entry.getValue());
			if (shipped || Arrays.equals(observed, entry.getValue())) continue;
			operations.add(
					PlanRows.operation(
							Root.GAME_DIR, path, OperationType.INSTALL_OBJECT, hash, size,
							observed == null ? null : HashUtils.sha1(observed)));
		}
		operations.sort(FileEdit.ORDER);
		finalState.sort(
				Comparator.comparing((FileEdit row) -> row.root().ordinal()).thenComparing(FileEdit::relativePath));
		return UpdateTestFixtures.plan(next.target, operations, finalState);
	}
}
