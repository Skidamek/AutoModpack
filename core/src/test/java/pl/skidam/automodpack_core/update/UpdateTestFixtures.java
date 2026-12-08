package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.fs.ForceProfile;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The fixture layer shared by the update transaction tests; helpers here must stay behavior-identical for every user. */
final class UpdateTestFixtures {
	private UpdateTestFixtures() {}

	/**
	 * A game directory under {@value #GAME_ROOT_ENVIRONMENT} when set, so the projection suites run on another filesystem
	 * (a case-insensitive mount); the data root and its CAS stay in the temporary directory, as on a separate volume.
	 */
	static final String GAME_ROOT_ENVIRONMENT = "AUTOMODPACK_TEST_GAME_ROOT";

	static Path gameDirectory(Path temporaryDirectory) throws Exception {
		String root = System.getenv(GAME_ROOT_ENVIRONMENT);
		if (root == null || root.isBlank()) return temporaryDirectory.resolve("game");
		return Files.createTempDirectory(Path.of(root), "game");
	}

	static ClientStorage storage(Path temporaryDirectory) throws Exception {
		ClientStorage storage = TestDataRoot
				.open(gameDirectory(temporaryDirectory), temporaryDirectory.resolve("data"));
		Files.createDirectories(storage.modsDirectory());
		return storage;
	}

	static ModpackJsons.ModpackContentFields installed(ClientStorage storage) throws IOException {
		PendingUpdateView pending = PendingUpdateView.observe(storage);
		ModpackJsons.ModpackContentFields committed = new ClientGenerationStore(storage).readActiveTarget()
				.map(SelectedModpackTarget::flatTarget)
				.orElse(null);
		return pending.installed(committed);
	}

	/** Stores {@code bytes} as a CAS object and returns its SHA-1. */
	static String store(ClientStorage storage, byte[] bytes) throws Exception {
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		return hash;
	}

	static UpdateCommit commits(ClientStorage storage) {
		return new UpdateCommit(storage);
	}

	static UpdateCommit commits(ClientStorage storage, ForceProfile.Check forceProfile) {
		return new UpdateCommit(storage, UpdateCommit.Probe.NONE, forceProfile);
	}

	/** The id of the journal a stacked test commit replaces, or null when none is pending. */
	static String pendingId(ClientStorage storage) throws IOException {
		UpdateJournal.Cursor pending = new UpdateJournal(storage).observe();
		return pending == null ? null : pending.transaction().transactionId;
	}

	static UpdateCommit.Outcome commit(ClientStorage storage, UpdatePlan plan, SelectedModpackTarget target)
			throws IOException {
		return commits(storage).run(
				new UpdateCommit.Fresh(
						() -> new UpdateCommit.Built(createTransaction(storage, plan, target), target), null));
	}

	static UpdatePlan plan(
			SelectedModpackTarget target,
			ClientConfigJsons.ClientConfigFieldsV3 config,
			List<? extends UpdatePlan.FileEdit> operations,
			List<? extends UpdatePlan.FileEdit> finalState) {
		return plan(
				target.manifest().modpackId(), target.packTarget(), operations, finalState, config,
				Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), List.of(), List.of(), List.of(), List.of(),
				ChangeSet.empty());
	}

	static UpdatePlan plan(
			SelectedModpackTarget target,
			List<? extends UpdatePlan.FileEdit> operations,
			List<? extends UpdatePlan.FileEdit> finalState) {
		return plan(target, new ClientConfigJsons.ClientConfigFieldsV3(), operations, finalState);
	}

	static UpdatePlan plan(
			SelectedModpackTarget target,
			List<? extends UpdatePlan.FileEdit> operations,
			List<? extends UpdatePlan.FileEdit> finalState,
			ClientConfigJsons.ClientConfigFieldsV3 config,
			Set<UpdatePlan.RestartReason> restartReasons,
			List<? extends UpdatePlan.FileEdit> preservations,
			List<? extends UpdatePlan.FileEdit> baselineCaptures,
			List<UpdatePlan.Conflict> conflicts,
			List<UpdatePlan.NestedCopy> generatedCopies,
			ChangeSet consequences) {
		return plan(
				target.manifest().modpackId(), target.packTarget(), operations, finalState, config, restartReasons,
				preservations, baselineCaptures, conflicts, generatedCopies, consequences);
	}

	static UpdatePlan plan(
			String modpackId,
			PackTarget packTarget,
			List<? extends UpdatePlan.FileEdit> operations,
			List<? extends UpdatePlan.FileEdit> finalState,
			ClientConfigJsons.ClientConfigFieldsV3 config,
			Set<UpdatePlan.RestartReason> restartReasons,
			List<? extends UpdatePlan.FileEdit> preservations,
			List<? extends UpdatePlan.FileEdit> baselineCaptures,
			List<UpdatePlan.Conflict> conflicts,
			List<UpdatePlan.NestedCopy> generatedCopies,
			ChangeSet consequences) {
		Map<UpdatePlan.FileKey, UpdatePlan.FileEdit> rows = new LinkedHashMap<>();
		for (UpdatePlan.FileEdit row : finalState) rows.put(row.key(), row);
		for (UpdatePlan.FileEdit operation : operations) {
			UpdatePlan.FileEdit existing = rows.get(operation.key());
			rows.put(
					operation.key(),
					new UpdatePlan.FileEdit(
							operation.root(), operation.overlayPackId(), operation.relativePath(), operation.before(),
							operation.after(), operation.beforeKnown(),
							existing == null ? null : existing.preservation(),
							existing == null ? null : existing.generatedCopy(), null));
		}
		for (UpdatePlan.FileEdit preservation : preservations) {
			UpdatePlan.FileEdit existing = rows.get(preservation.key());
			if (existing == null) rows.put(preservation.key(), preservation);
			else {
				rows.put(
						preservation.key(),
						new UpdatePlan.FileEdit(
								existing.root(), existing.overlayPackId(), existing.relativePath(), existing.before(),
								existing.after(), existing.beforeKnown(), preservation.preservation(),
								existing.generatedCopy(), null));
			}
		}
		for (UpdatePlan.NestedCopy copy : generatedCopies) {
			UpdatePlan.FileKey key = new UpdatePlan.FileKey(UpdatePlan.Root.GAME_DIR, copy.relativePath());
			UpdatePlan.FileEdit existing = rows.get(key);
			UpdatePlan.Content content = new UpdatePlan.Content(copy.sha1(), copy.size());
			rows.put(
					key,
					new UpdatePlan.FileEdit(
							key.root(), "", key.relativePath(), existing == null ? content : existing.before(), content,
							existing == null ? Boolean.TRUE : existing.beforeKnown(),
							existing == null ? null : existing.preservation(), Boolean.TRUE, null));
		}
		List<UpdatePlan.FileEdit> ordered = rows.values()
				.stream()
				.sorted(
						Comparator.comparingInt((UpdatePlan.FileEdit row) -> row.root().ordinal())
								.thenComparing(UpdatePlan.FileEdit::overlayPackId)
								.thenComparing(UpdatePlan.FileEdit::relativePath))
				.toList();
		return new UpdatePlan(modpackId, packTarget, ordered, config, restartReasons, conflicts, consequences);
	}

	static SelectedModpackTarget target(
			ClientStorage storage,
			String path,
			String type,
			boolean editable,
			String hash,
			long size) throws IOException {
		PackDocument document = TestPacks
				.document(GroupManifestValidator.validate(fields(path, type, editable, hash, size)));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget
				.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
	}

	static ModpackJsons.CompleteModpackContentFields fields(
			String path,
			String type,
			boolean editable,
			String hash,
			long size) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		fields.modpackName = "Test";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		ModpackJsons.CompleteModpackContentFields.GroupFileFields file = new ModpackJsons.CompleteModpackContentFields.GroupFileFields();
		file.size = String.valueOf(size);
		file.editable = editable;
		file.sha1 = hash;
		file.murmur = "0";
		group.files = Map.of(path, file);
		fields.groups = Map.of("main", group);
		return fields;
	}

	static UpdateTransaction createTransaction(ClientStorage storage, UpdatePlan plan, SelectedModpackTarget target)
			throws IOException {
		ModpackJsons.ModpackContentFields installed = installed(storage);
		return createTransaction(storage, plan, target, installed == null ? null : installed.ownershipLedger);
	}

	static UpdateTransaction createTransaction(
			ClientStorage storage,
			UpdatePlan plan,
			SelectedModpackTarget target,
			GenerationJsons.OwnershipLedgerFields installedLedger) throws IOException {
		ClientConfigJsons.ClientConfigFieldsV3 expected = TomlConfigs
				.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
				.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
		// Every real commit is a consent moment: the fixture records the desire the same way before the transaction.
		storage.selections().put(target.manifest().modpackId(), target.selection().intent());
		return UpdateTransaction.create(
				plan, target, storage.overlayDigest(target.manifest().modpackId()),
				new PlannedAgainst(expected, installedLedger));
	}
}
