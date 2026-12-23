package pl.skidam.automodpack_core.modpack.generation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.update.ClientGenerationCatalog;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Shared fixture for tests: builds policy documents, pack documents, head document fields, and staged client history. */
public final class TestPacks {
	public static final Instant CREATED = Instant.parse("2026-01-01T00:00:00Z");

	private TestPacks() {}

	public static GroupManifest manifest(String description, String path, String content) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.description = description;
		String sha1 = HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8));
		group.files = new TreeMap<>(
				Map.of(
						path, new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
								String.valueOf(content.length()), false, sha1, null)));
		fields.groups = Map.of("main", group);
		return GroupManifestValidator.validate(fields);
	}

	public static String policySha1(GroupManifest manifest) {
		return HashUtils.sha1(ConfigTools.GSON.toJson(manifest.toFields()).getBytes(StandardCharsets.UTF_8));
	}

	public static PackDocument document(GroupManifest manifest) {
		return PackDocument.create(manifest, policySha1(manifest), CREATED, null);
	}

	public static PackDocument document(GroupManifest manifest, OwnershipLedger parent, Instant createdAt) {
		return PackDocument.create(manifest, policySha1(manifest), createdAt, parent);
	}

	public static GenerationJsons.HeadDocumentFields head(GroupManifest manifest) {
		PackDocument document = document(manifest);
		GenerationJsons.HeadDocumentFields fields = new GenerationJsons.HeadDocumentFields();
		fields.contentToken = document.contentToken();
		fields.policySha1 = document.policySha1();
		fields.createdAt = document.createdAt().toString();
		fields.ownershipLedger = document.ownershipLedger().toFields();
		fields.policy = manifest.toFields();
		return fields;
	}

	/**
	 * Stages one generation into the client's durable history the way a real sync leaves it: the policy document in
	 * the client CAS and a journal entry appended to the pack's mirror, with changes folded from the staged history.
	 */
	public static void stageGeneration(ClientStorage storage, PackDocument document) throws IOException {
		ClientObjectStore.storeObject(
				storage, document.policySha1(),
				ConfigTools.GSON.toJson(document.manifest().toFields()).getBytes(StandardCharsets.UTF_8));
		Path mirror = storage.historyJournalFile(document.manifest().modpackId());
		Journal journal = Journal.open(mirror);
		for (JournalEntry entry : journal.entries()) {
			if (entry.contentToken().equals(document.contentToken())
					&& entry.policySha1().equals(document.policySha1())) {
				new ClientGenerationCatalog(storage).record(document);
				return;
			}
		}
		ContentTree previous = journal.isEmpty() ? ContentTree.empty() : journal.treeAt(journal.head().seq());
		ContentTree next = ContentTree.fromManifest(document.manifest());
		journal.append(
				new JournalEntry(
						journal.isEmpty() ? 1 : journal.head().seq() + 1, document.contentToken(),
						document.policySha1(), document.createdAt(), "", JournalEntry.NO_RESTORE, previous.diff(next)));
		new ClientGenerationCatalog(storage).record(document);
	}

	/** One staged generation over one required {@code main} group, every object stored, ready to hand to the planner. */
	public static SelectedModpackTarget generation(
			ClientStorage storage,
			String modpackId,
			Map<String, String> files,
			Set<String> editable,
			SelectedModpackTarget parent,
			Instant created) throws Exception {
		return generation(storage, modpackId, "", "", "", files, editable, parent, created);
	}

	/**
	 * One staged generation with the loader triple a launch decision reads. A parent makes it the next generation of
	 * that pack and keeps its ledger; the policy-only publish appends the journal entry a real server would.
	 */
	public static SelectedModpackTarget generation(
			ClientStorage storage,
			String modpackId,
			String loader,
			String loaderVersion,
			String mcVersion,
			Map<String, String> files,
			Set<String> editable,
			SelectedModpackTarget parent,
			Instant created) throws Exception {
		return generation(storage, modpackId, loader, loaderVersion, mcVersion, files, editable, parent, created, null);
	}

	/** As above, with the main group's description: a policy field, so changing it alone keeps the content token. */
	public static SelectedModpackTarget generation(
			ClientStorage storage,
			String modpackId,
			String loader,
			String loaderVersion,
			String mcVersion,
			Map<String, String> files,
			Set<String> editable,
			SelectedModpackTarget parent,
			Instant created,
			String description) throws Exception {
		return generation(
				storage, modpackId, loader, loaderVersion, mcVersion, files, editable, Set.of(), parent, created,
				description);
	}

	/** As above, with the files the pack merges into the player's own instead of shipping them whole. */
	public static SelectedModpackTarget generation(
			ClientStorage storage,
			String modpackId,
			String loader,
			String loaderVersion,
			String mcVersion,
			Map<String, String> files,
			Set<String> editable,
			Set<String> merged,
			SelectedModpackTarget parent,
			Instant created,
			String description) throws Exception {
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> merges = new LinkedHashMap<>();
		for (var entry : files.entrySet()) {
			byte[] content = entry.getValue().getBytes(StandardCharsets.UTF_8);
			ClientObjectStore.storeObject(storage, HashUtils.sha1(content), content);
			(merged.contains(entry.getKey()) ? merges : groupFiles).put(
					entry.getKey(),
					new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
							String.valueOf(content.length), editable.contains(entry.getKey()), HashUtils.sha1(content),
							"0"));
		}
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = modpackId;
		fields.modpackName = modpackId;
		fields.loader = loader;
		fields.loaderVersion = loaderVersion;
		fields.mcVersion = mcVersion;
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = groupFiles;
		if (!merges.isEmpty()) group.merges = merges;
		if (description != null) group.description = description;
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		PackDocument document;
		if (parent == null) {
			document = document(manifest);
		} else {
			document = document(
					manifest, parent.document().ownershipLedger(), created == null ? CREATED.plusSeconds(1) : created);
		}
		stageGeneration(storage, document);
		if (parent != null && parent.document().contentToken().equals(document.contentToken())
				&& !parent.document().policySha1().equals(document.policySha1())) {
			Journal journal = Journal.open(storage.historyJournalFile(modpackId));
			journal.append(
					new JournalEntry(
							journal.head().seq() + 1, document.contentToken(), document.policySha1(),
							document.createdAt(), "", JournalEntry.NO_RESTORE, List.of()));
		}
		SelectionIntent intent = SelectionIntent.ofEnabled(Set.of("main"));
		SelectionIntent prior = parent == null || !parent.manifest().modpackId().equals(modpackId) ? null
				: parent.selection().intent();
		return SelectedModpackTarget.prepare(document, prior, intent, ClientPlatform.current());
	}
}
