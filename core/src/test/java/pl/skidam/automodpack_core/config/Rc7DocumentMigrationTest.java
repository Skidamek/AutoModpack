package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;

class Rc7DocumentMigrationTest {
	@Test
	void migratesThePolicyOfALegacyHeadDocument() {
		GenerationJsons.HeadDocumentFields head = ConfigTools.parse(RC7_HEAD_DOCUMENT, GenerationJsons.HeadDocumentFields.class, Rc7DocumentMigration::headDocument);

		GroupManifest policy = GroupManifestValidator.validate(head.policy);

		assertEquals("7fb5edcecc0e281ea399d9e17fa6e8078af05e57", head.contentToken);
		assertEquals(GroupSelectionMode.REQUIRED, policy.groups().get("main").selection());
		assertEquals("Core", policy.categories().get("core").name());
	}

	@Test
	void aCurrentHeadDocumentPassesThroughUnchanged() {
		GenerationJsons.HeadDocumentFields head = ConfigTools.parse(CURRENT_HEAD_DOCUMENT, GenerationJsons.HeadDocumentFields.class, Rc7DocumentMigration::headDocument);

		assertEquals("core", head.policy.groups.get("main").category);
		assertEquals(GroupSelectionMode.REQUIRED, head.policy.groups.get("main").selection);
	}

	@Test
	void migratesALegacyPolicyDocument() {
		ModpackJsons.CompleteModpackContentFields policy = ConfigTools.parse(RC7_POLICY_DOCUMENT, ModpackJsons.CompleteModpackContentFields.class, Rc7DocumentMigration::policyDocument);

		GroupManifest manifest = GroupManifestValidator.validate(policy);

		assertEquals(GroupSelectionMode.OPTIONAL, manifest.groups().get("extras").selection());
		assertEquals("Visuals", manifest.categories().get("visuals").name());
	}

	@Test
	void convergesTheProjectionInPlace(@TempDir Path temporaryDirectory) throws Exception {
		Path projection = temporaryDirectory.resolve("generation-projection.json");
		Files.writeString(projection, RC7_HEAD_DOCUMENT, StandardCharsets.UTF_8);

		Rc7DocumentMigration.migrateProjection(projection);

		GenerationJsons.HeadDocumentFields head = ConfigTools.read(projection, GenerationJsons.HeadDocumentFields.class).orElseThrow();
		assertEquals("core", head.policy.groups.get("main").category);
		assertFalse(Files.readString(projection, StandardCharsets.UTF_8).contains("displayName"), Files.readString(projection, StandardCharsets.UTF_8));
	}

	@Test
	void leavesACurrentProjectionUnchanged(@TempDir Path temporaryDirectory) throws Exception {
		Path projection = temporaryDirectory.resolve("generation-projection.json");
		Files.writeString(projection, CURRENT_HEAD_DOCUMENT, StandardCharsets.UTF_8);

		Rc7DocumentMigration.migrateProjection(projection);

		assertEquals(CURRENT_HEAD_DOCUMENT.strip(), Files.readString(projection, StandardCharsets.UTF_8).strip());
	}

	@Test
	void expandsCategorySubscriptionsIntoTheGroupPicksTheyStoodFor(@TempDir Path temporaryDirectory) throws Exception {
		Path state = temporaryDirectory.resolve("active-state.json");
		Files.writeString(state, RC7_ACTIVE_STATE_WITH_CATEGORY, StandardCharsets.UTF_8);

		Rc7DocumentMigration.migrateActiveState(state, lookup(null));

		ClientStorageJsons.ClientGenerationStateFields migrated = ConfigTools.read(state, ClientStorageJsons.ClientGenerationStateFields.class).orElseThrow();
		// The subscription stood for every group in "Visuals": the plain optional one joins the explicit pick, the
		// windows-only one stays out on this linux pointer, and the always-installed one needs no pick.
		assertEquals(List.of("optional", "picked"), migrated.selection.enabled);
		assertEquals(List.of(), migrated.selection.disabled);
		assertEquals("linux", migrated.selection.platform);
		assertFalse(Files.readString(state, StandardCharsets.UTF_8).contains("selectedCategories"));
	}

	@Test
	void resolvesAnOldPointerWithoutAnEmbeddedManifestFromItsGeneration(@TempDir Path temporaryDirectory) throws Exception {
		Path state = temporaryDirectory.resolve("active-state.json");
		String oldState = """
				{
				  "modpackId": "abc1234",
				  "contentToken": "b2f90cbc7787346c7ab724cc916237c306bf5cb5",
				  "status": "ACTIVE",
				  "ownershipLedger": {"modpackId": "abc1234", "entries": [], "digest": "fda88dc787178ee1fa60f880e82e0cf65faeaf24"},
				  "selectedCategories": ["Visuals"],
				  "selectedPlatform": "linux"
				}
				""";
		Files.writeString(state, oldState, StandardCharsets.UTF_8);

		Rc7DocumentMigration.migrateActiveState(state, lookup(policyManifest()));

		ClientStorageJsons.ClientGenerationStateFields migrated = ConfigTools.read(state, ClientStorageJsons.ClientGenerationStateFields.class).orElseThrow();
		assertEquals(List.of("extras"), migrated.selection.enabled);
		assertEquals("linux", migrated.selection.platform);
	}

	@Test
	void keepsAnUnmappableCategorySelectionUntouched(@TempDir Path temporaryDirectory) throws Exception {
		Path state = temporaryDirectory.resolve("active-state.json");
		String oldState = """
				{"modpackId":"abc1234","contentToken":"b2f90cbc7787346c7ab724cc916237c306bf5cb5","selectedCategories":["Visuals"]}
				""";
		Files.writeString(state, oldState, StandardCharsets.UTF_8);

		assertThrows(IOException.class, () -> Rc7DocumentMigration.migrateActiveState(state, new Rc7DocumentMigration.PolicyLookup() {
			@Override
			public GroupManifest generation(String modpackId, String contentToken) throws IOException {
				throw new IOException("No generation catalogue is available");
			}

			@Override
			public GroupManifest latest(String modpackId) {
				throw new AssertionError();
			}
		}));

		assertEquals(oldState, Files.readString(state, StandardCharsets.UTF_8));
	}

	private static Rc7DocumentMigration.PolicyLookup lookup(GroupManifest manifest) {
		return new Rc7DocumentMigration.PolicyLookup() {
			@Override
			public GroupManifest generation(String modpackId, String contentToken) {
				return manifest;
			}

			@Override
			public GroupManifest latest(String modpackId) {
				return manifest;
			}
		};
	}

	private static GroupManifest policyManifest() {
		return GroupManifestValidator.validate(ConfigTools.parse(RC7_POLICY_DOCUMENT, ModpackJsons.CompleteModpackContentFields.class, Rc7DocumentMigration::policyDocument));
	}

	/** The same policy in both shapes; the group carries no files, so both name the same (empty) content token. */
	private static final String RC7_HEAD_DOCUMENT = """
			{
			  "contentToken": "7fb5edcecc0e281ea399d9e17fa6e8078af05e57",
			  "policySha1": "8f2a4c0d1e6b3a5c7d9e0f1a2b3c4d5e6f7a8b9c",
			  "createdAt": "2026-01-02T03:04:05Z",
			  "journalHead": 7,
			  "ownershipLedger": {"modpackId": "abc1234", "entries": [], "digest": "fda88dc787178ee1fa60f880e82e0cf65faeaf24"},
			  "policy": {
			    "modpackId": "abc1234",
			    "modpackName": "Test Pack",
			    "automodpackVersion": "5.0.0-rc.7",
			    "loader": "fabric",
			    "loaderVersion": "0.16.9",
			    "mcVersion": "1.21.1",
			    "categories": {
			      "Core": {
			        "main": {"displayName": "Core", "description": "", "required": true, "defaultSelected": true, "breaksWith": [], "requires": [], "compatiblePlatforms": [], "files": {}}
			      }
			    }
			  }
			}
			""";

	private static final String CURRENT_HEAD_DOCUMENT = """
			{
			  "contentToken": "7fb5edcecc0e281ea399d9e17fa6e8078af05e57",
			  "policySha1": "8f2a4c0d1e6b3a5c7d9e0f1a2b3c4d5e6f7a8b9c",
			  "createdAt": "2026-01-02T03:04:05Z",
			  "journalHead": 7,
			  "ownershipLedger": {"modpackId": "abc1234", "entries": [], "digest": "fda88dc787178ee1fa60f880e82e0cf65faeaf24"},
			  "policy": {
			    "modpackId": "abc1234",
			    "modpackName": "Test Pack",
			    "automodpackVersion": "5.0.0-rc.7",
			    "loader": "fabric",
			    "loaderVersion": "0.16.9",
			    "mcVersion": "1.21.1",
			    "categories": {"core": {"name": "Core", "description": "", "pick": "ANY"}},
			    "groups": {"main": {"name": "Core", "description": "", "category": "core", "selection": "REQUIRED", "requires": [], "conflicts": [], "compatiblePlatforms": [], "files": {}}}
			  }
			}
			""";

	private static final String RC7_POLICY_DOCUMENT = """
			{
			  "modpackId": "abc1234",
			  "modpackName": "Test Pack",
			  "automodpackVersion": "5.0.0-rc.7",
			  "loader": "fabric",
			  "loaderVersion": "0.16.9",
			  "mcVersion": "1.21.1",
			  "categories": {
			    "Visuals": {
			      "extras": {"displayName": "Extras", "description": "", "required": false, "defaultSelected": false, "breaksWith": [], "requires": [], "compatiblePlatforms": [], "files": {}}
			    }
			  }
			}
			""";

	/** One rc.7 active state whose only record of a category-wide pick is {@code selectedCategories}. */
	private static final String RC7_ACTIVE_STATE_WITH_CATEGORY = """
			{
			  "modpackId": "abc1234",
			  "contentToken": "b2f90cbc7787346c7ab724cc916237c306bf5cb5",
			  "status": "ACTIVE",
			  "manifest": {
			    "modpackId": "abc1234",
			    "modpackName": "Test Pack",
			    "automodpackVersion": "5.0.0-rc.7",
			    "loader": "fabric",
			    "loaderVersion": "0.16.9",
			    "mcVersion": "1.21.1",
			    "categories": {
			      "Visuals": {
			        "core": {"required": true, "defaultSelected": true, "breaksWith": [], "requires": [], "compatiblePlatforms": [], "files": {}},
			        "optional": {"required": false, "defaultSelected": false, "breaksWith": [], "requires": [], "compatiblePlatforms": [], "files": {}},
			        "win_only": {"required": false, "defaultSelected": false, "breaksWith": [], "requires": [], "compatiblePlatforms": ["windows"], "files": {}}
			      }
			    }
			  },
			  "selectedGroups": ["picked"],
			  "selectedCategories": ["Visuals"],
			  "excludedGroups": [],
			  "selectedPlatform": "linux",
			  "detached": false
			}
			""";
}
