package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.E;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.F;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.G;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.files;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Group selection is leaving and re-claiming a path: the player's original comes back when a group is deselected. */
class ApplyGroupSelectionTest {
	private static Environment previousEnvironment;

	@TempDir
	Path temporaryDirectory;

	@BeforeAll
	static void installEnvironment() {
		previousEnvironment = ApplyScenariosFixtures.installEnvironment();
	}

	@AfterAll
	static void restoreEnvironment() {
		ApplyScenariosFixtures.restoreEnvironment(previousEnvironment);
	}

	private record GroupSpec(
			boolean required,
			Set<String> platforms,
			Map<String, String> files,
			Set<String> editable) {}

	private static GroupSpec group(
			boolean required,
			Set<String> platforms,
			Map<String, String> files,
			String... editable) {
		return new GroupSpec(required, platforms, files, Set.of(editable));
	}

	@Test
	void deselectingTheGroupGivesThePlayersFileBack() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(F, "player");
		SelectedModpackTarget both = grouped(
				client.storage, null,
				Map.of("main", group(true, Set.of(), files(G, "g")), "extra", group(false, Set.of(), files(F, "a"))), 0,
				Set.of("main", "extra"));
		client.apply(both);
		assertEquals("a", client.read(F));

		client.apply(
				grouped(
						client.storage, both,
						Map.of(
								"main", group(true, Set.of(), files(G, "g")), "extra",
								group(false, Set.of(), files(F, "a"))),
						1, Set.of("main")));

		assertEquals("player", client.read(F));
	}

	@Test
	void deselectingTheGroupInTheUpdateThatRespellsThePathGivesThePlayersFileBack() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		String lower = "config/respell.toml";
		String upper = "config/Respell.toml";
		client.write(lower, "player");
		SelectedModpackTarget both = grouped(
				client.storage, null,
				Map.of(
						"main", group(true, Set.of(), files(G, "g")), "extra",
						group(false, Set.of(), files(lower, "a"))),
				0, Set.of("main", "extra"));
		client.apply(both);
		assertEquals("a", client.read(lower));

		client.apply(
				grouped(
						client.storage, both,
						Map.of(
								"main", group(true, Set.of(), files(G, "g")), "extra",
								group(false, Set.of(), files(upper, "a"))),
						1, Set.of("main")));

		assertEquals(
				"player", client.read(lower),
				"leaving the group must give the original back whatever the server now calls the path");
	}

	@Test
	void deselectingTheGroupGivesThePlayersFileBackOverEdits() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(E, "player");
		SelectedModpackTarget both = grouped(
				client.storage, null,
				Map.of("main", group(true, Set.of(), files(G, "g")), "extra", group(false, Set.of(), files(E, "a"), E)),
				0, Set.of("main", "extra"));
		client.apply(both);
		client.write(E, "edited");

		client.apply(
				grouped(
						client.storage, both,
						Map.of(
								"main", group(true, Set.of(), files(G, "g")), "extra",
								group(false, Set.of(), files(E, "a"), E)),
						1, Set.of("main")));

		assertEquals("player", client.read(E));
	}

	@Test
	void reselectingAGroupBringsBackTheEditOfItsEditableFile() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		Map<String, GroupSpec> groups = Map
				.of("main", group(true, Set.of(), files(G, "g")), "extra", group(false, Set.of(), files(E, "a"), E));
		SelectedModpackTarget both = grouped(client.storage, null, groups, 0, Set.of("main", "extra"));
		client.apply(both);
		client.write(E, "edited");
		SelectedModpackTarget main = grouped(client.storage, both, groups, 1, Set.of("main"));
		client.apply(main);
		assertFalse(client.exists(E));

		client.apply(grouped(client.storage, main, groups, 2, Set.of("main", "extra")));

		assertEquals("edited", client.read(E), "leaving a group and coming back is not a one-way door for edits");
	}

	@Test
	void aPathTheServerMovesIntoAnUnpickedGroupIsDeletedAndStaysGoneOnRemoval() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(F, "player");
		SelectedModpackTarget first = grouped(
				client.storage, null, Map.of("main", group(true, Set.of(), files(G, "g", F, "a"))), 0, Set.of("main"));
		client.apply(first);
		assertEquals("a", client.read(F));

		client.apply(
				grouped(
						client.storage, first,
						Map.of(
								"main", group(true, Set.of(), files(G, "g")), "extra",
								group(false, Set.of(), files(F, "a"))),
						1, Set.of("main")));
		assertNull(client.read(F));

		client.remove();
		assertNull(client.read(F));
	}

	@Test
	void reselectingAGroupAndDeselectingAgainGivesBackTheLatestOriginal() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(F, "player");
		Map<String, GroupSpec> groups = Map
				.of("main", group(true, Set.of(), files(G, "g")), "extra", group(false, Set.of(), files(F, "a")));
		SelectedModpackTarget both = grouped(client.storage, null, groups, 0, Set.of("main", "extra"));
		client.apply(both);
		SelectedModpackTarget main = grouped(client.storage, both, groups, 1, Set.of("main"));
		client.apply(main);
		client.write(F, "edited");
		SelectedModpackTarget again = grouped(client.storage, main, groups, 2, Set.of("main", "extra"));
		client.apply(again);
		assertEquals("a", client.read(F));

		client.apply(grouped(client.storage, again, groups, 3, Set.of("main")));

		assertEquals("edited", client.read(F));
	}

	@Test
	void reselectingAGroupReviewsTheNewSelectionsUnverifiedJars() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		Map<String, GroupSpec> groups = Map.of(
				"main", group(true, Set.of(), files(G, "g")), "extra",
				group(false, Set.of(), files("mods/extra.jar", "jar")));
		SelectedModpackTarget mainOnly = grouped(client.storage, null, groups, 0, Set.of("main"));
		try (ModpackApply apply = ModpackApply
				.open(mainOnly, client.storage, null, null, null, false, TestEnvironment.noopLoader())) {
			assertEquals(List.of(), apply.unverifiedSelectedJarPaths());
			apply.reselectTarget(SelectionIntent.ofEnabled(Set.of("main", "extra")));
			assertEquals(List.of("mods/extra.jar"), apply.unverifiedSelectedJarPaths());
		}
	}

	private static SelectedModpackTarget grouped(
			ClientStorage storage,
			SelectedModpackTarget parent,
			Map<String, GroupSpec> groups,
			int version,
			Set<String> requested) throws Exception {
		Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> groupFields = new LinkedHashMap<>();
		for (var groupEntry : groups.entrySet()) {
			Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
			for (var entry : groupEntry.getValue().files().entrySet()) {
				byte[] content = entry.getValue().getBytes(StandardCharsets.UTF_8);
				ClientObjectStore.storeObject(storage, HashUtils.sha1(content), content);
				groupFiles.put(
						entry.getKey(),
						new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
								String.valueOf(content.length),
								groupEntry.getValue().editable().contains(entry.getKey()), HashUtils.sha1(content),
								"0"));
			}
			ModpackJsons.CompleteModpackContentFields.ModpackGroupFields fields = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
			fields.selection = groupEntry.getValue().required() ? GroupSelectionMode.REQUIRED
					: GroupSelectionMode.OPTIONAL;
			fields.compatiblePlatforms = groupEntry.getValue().platforms();
			fields.files = groupFiles;
			groupFields.put(groupEntry.getKey(), fields);
		}
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "packaa1";
		fields.modpackName = "packaa1";
		fields.loader = "";
		fields.loaderVersion = "";
		fields.mcVersion = "";
		fields.groups = groupFields;
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		PackDocument document = parent == null ? TestPacks.document(manifest)
				: TestPacks.document(
						manifest, parent.document().ownershipLedger(), TestPacks.CREATED.plusSeconds(version));
		TestPacks.stageGeneration(storage, document);
		SelectionIntent intent = SelectionIntent.ofEnabled(requested);
		return SelectedModpackTarget.prepare(
				document, parent == null ? null : parent.selection().intent(), intent, ClientPlatform.current());
	}
}
