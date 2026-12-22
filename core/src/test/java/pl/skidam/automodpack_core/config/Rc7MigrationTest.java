package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionJsons;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.LegacyGroupSelectionMigration;
import pl.skidam.automodpack_core.modpack.group.LegacyPolicyMigration;
import pl.skidam.automodpack_core.storage.RetentionPolicy;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientOverlaySnapshot;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ClientStorageJsons;
import pl.skidam.automodpack_core.update.OverlayRows;
import pl.skidam.automodpack_core.utils.HashUtils;

class Rc7MigrationTest {
	@Test
	void migratesThePolicyOfALegacyHeadDocument() {
		GenerationJsons.HeadDocumentFields head = ConfigTools.parse(
				RC7_HEAD_DOCUMENT, GenerationJsons.HeadDocumentFields.class, LegacyPolicyMigration::headDocument);

		GroupManifest policy = GroupManifestValidator.validate(head.policy);

		assertEquals("7fb5edcecc0e281ea399d9e17fa6e8078af05e57", head.contentToken);
		assertEquals(GroupSelectionMode.REQUIRED, policy.groups().get("main").selection());
		assertEquals("Core", policy.categories().get("core").name());
	}

	@Test
	void aCurrentHeadDocumentPassesThroughUnchanged() {
		GenerationJsons.HeadDocumentFields head = ConfigTools.parse(
				CURRENT_HEAD_DOCUMENT, GenerationJsons.HeadDocumentFields.class, LegacyPolicyMigration::headDocument);

		assertEquals("core", head.policy.groups.get("main").category);
		assertEquals(GroupSelectionMode.REQUIRED, head.policy.groups.get("main").selection);
	}

	@Test
	void migratesALegacyPolicyDocument() {
		ModpackJsons.CompleteModpackContentFields policy = ConfigTools.parse(
				RC7_POLICY_DOCUMENT, ModpackJsons.CompleteModpackContentFields.class,
				LegacyPolicyMigration::policyDocument);

		GroupManifest manifest = GroupManifestValidator.validate(policy);

		assertEquals(GroupSelectionMode.OPTIONAL, manifest.groups().get("extras").selection());
		assertEquals("Visuals", manifest.categories().get("visuals").name());
	}

	@Test
	void convergesTheProjectionInPlace(@TempDir Path temporaryDirectory) throws Exception {
		Path projection = temporaryDirectory.resolve("generation-projection.json");
		Files.writeString(projection, RC7_HEAD_DOCUMENT, StandardCharsets.UTF_8);

		LegacyPolicyMigration.migrateProjection(projection);

		GenerationJsons.HeadDocumentFields head = ConfigTools.read(projection, GenerationJsons.HeadDocumentFields.class)
				.orElseThrow();
		assertEquals("core", head.policy.groups.get("main").category);
		assertFalse(
				Files.readString(projection, StandardCharsets.UTF_8).contains("displayName"),
				Files.readString(projection, StandardCharsets.UTF_8));
	}

	@Test
	void leavesACurrentProjectionUnchanged(@TempDir Path temporaryDirectory) throws Exception {
		Path projection = temporaryDirectory.resolve("generation-projection.json");
		Files.writeString(projection, CURRENT_HEAD_DOCUMENT, StandardCharsets.UTF_8);

		LegacyPolicyMigration.migrateProjection(projection);

		assertEquals(CURRENT_HEAD_DOCUMENT.strip(), Files.readString(projection, StandardCharsets.UTF_8).strip());
	}

	@Test
	void expandsCategorySubscriptionsIntoTheGroupPicksTheyStoodFor(@TempDir Path temporaryDirectory) throws Exception {
		Path state = temporaryDirectory.resolve("active-state.json");
		Files.writeString(state, RC7_ACTIVE_STATE_WITH_CATEGORY, StandardCharsets.UTF_8);

		LegacyGroupSelectionMigration.migrateActiveState(state, lookup(null));

		ClientStorageJsons.ClientGenerationStateFields migrated = ConfigTools
				.read(state, ClientStorageJsons.ClientGenerationStateFields.class)
				.orElseThrow();
		assertEquals(List.of("optional", "picked"), migrated.selection.enabled);
		assertEquals(List.of(), migrated.selection.disabled);
		assertEquals("linux", migrated.selection.platform);
		assertFalse(Files.readString(state, StandardCharsets.UTF_8).contains("selectedCategories"));
	}

	@Test
	void resolvesAnOldPointerWithoutAnEmbeddedManifestFromItsGeneration(@TempDir Path temporaryDirectory)
			throws Exception {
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

		LegacyGroupSelectionMigration.migrateActiveState(state, lookup(policyManifest()));

		ClientStorageJsons.ClientGenerationStateFields migrated = ConfigTools
				.read(state, ClientStorageJsons.ClientGenerationStateFields.class)
				.orElseThrow();
		assertEquals(List.of("extras"), migrated.selection.enabled);
		assertEquals("linux", migrated.selection.platform);
	}

	@Test
	void rc7OverlayFilesAndTombstonesSurviveIntoCasAndCollection(@TempDir Path temporaryDirectory) throws Exception {
		String pack = "abc1234";
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path overlays = Files.createDirectories(game.resolve(StoragePaths.CLIENT_OVERLAYS_DIR));
		Path legacyDir = Files.createDirectories(overlays.resolve(pack).resolve("config"));
		byte[] edited = "player edit".getBytes(StandardCharsets.UTF_8);
		Path legacyFile = Files.write(legacyDir.resolve("edited.txt"), edited);
		Path legacyTombstones = Files.writeString(
				overlays.resolve(pack + ".json"),
				"{\"modpackId\":\"abc1234\",\"deletedPaths\":[\"config/removed.txt\"]}", StandardCharsets.UTF_8);

		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));

		String hash = HashUtils.sha1(edited);
		// rc.7 never recorded which version an edit was made against, so its rows answer for any version.
		assertEquals(hash, OverlayRows.row(storage, pack, "config/edited.txt", "", -1).state().sha1());
		assertEquals(edited.length, OverlayRows.row(storage, pack, "config/edited.txt", "", -1).state().size());
		assertArrayEquals(edited, Files.readAllBytes(storage.objectFile(hash)));
		assertTrue(OverlayRows.row(storage, pack, "config/removed.txt", "", -1).removal());
		assertEquals(Set.of("config/removed.txt"), OverlayRows.removals(storage, pack));
		assertFalse(Files.exists(legacyFile));
		assertFalse(Files.exists(legacyTombstones));
		assertFalse(Files.exists(overlays.resolve(pack)));
		ClientOverlaySnapshot before = storage.overlaySnapshot(pack);

		ClientObjectStore.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));
		assertTrue(Files.exists(storage.objectFile(hash)));
		assertEquals(before, storage.overlaySnapshot(pack));
		assertEquals(before.digest(), storage.overlayDigest(pack));
	}

	@Test
	void keepsAnUnmappableCategorySelectionUntouched(@TempDir Path temporaryDirectory) throws Exception {
		Path state = temporaryDirectory.resolve("active-state.json");
		String oldState = """
				{"modpackId":"abc1234","contentToken":"b2f90cbc7787346c7ab724cc916237c306bf5cb5","selectedCategories":["Visuals"]}
				""";
		Files.writeString(state, oldState, StandardCharsets.UTF_8);

		assertThrows(
				IOException.class, () -> LegacyGroupSelectionMigration
						.migrateActiveState(state, new LegacyGroupSelectionMigration.PolicyLookup() {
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

	@Test
	void expandsTheCategoryPickOfALegacyTreeAndKeepsItsGroupPicks() {
		JsonObject document = JsonParser.parseString(
				"{\"activeModpackId\":\"abc1234\",\"contentToken\":\"b2f90cbc7787346c7ab724cc916237c306bf5cb5\",\"detached\":false,"
						+ "\"requestedGroups\":[\"picked\"],\"requestedCategories\":[\"Visuals\"],\"excludedGroups\":[\"off\"],\"tombstones\":[],\"files\":[]}")
				.getAsJsonObject();

		LegacyGroupSelectionMigration.instanceTree(document, lookup(policyManifest()));

		SelectionJsons.SelectionFields selection = ConfigTools
				.parse(document, ClientStorageJsons.InstanceTreeFields.class).selection;
		assertEquals(List.of("extras", "picked"), selection.enabled);
		assertEquals(List.of("off"), selection.disabled);
		assertFalse(document.has("requestedCategories"), document.toString());
	}

	@Test
	void aLegacyTreeWithoutAPackRecordsNoSelectionAtAll() {
		JsonObject document = JsonParser.parseString(
				"{\"activeModpackId\":\"\",\"contentToken\":\"\",\"detached\":false,\"requestedGroups\":[],\"requestedCategories\":[],"
						+ "\"excludedGroups\":[],\"tombstones\":[],\"files\":[]}")
				.getAsJsonObject();

		LegacyGroupSelectionMigration.instanceTree(document, lookup(null));

		assertNull(ConfigTools.parse(document, ClientStorageJsons.InstanceTreeFields.class).selection);
		assertFalse(document.has("requestedGroups"), document.toString());
	}

	private static LegacyGroupSelectionMigration.PolicyLookup lookup(GroupManifest manifest) {
		return new LegacyGroupSelectionMigration.PolicyLookup() {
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
		return GroupManifestValidator.validate(
				ConfigTools.parse(
						RC7_POLICY_DOCUMENT, ModpackJsons.CompleteModpackContentFields.class,
						LegacyPolicyMigration::policyDocument));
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
