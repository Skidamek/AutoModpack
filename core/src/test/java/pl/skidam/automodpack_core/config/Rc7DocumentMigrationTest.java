package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;

class Rc7DocumentMigrationTest {
	@Test
	void migratesThePolicyOfALegacyHeadDocument() {
		GenerationJsons.HeadDocumentFields head = ConfigTools.parse(RC7_HEAD_DOCUMENT, GenerationJsons.HeadDocumentFields.class);

		GroupManifest policy = GroupManifestValidator.validate(head.policy);

		assertEquals("7fb5edcecc0e281ea399d9e17fa6e8078af05e57", head.contentToken);
		assertEquals(GroupSelectionMode.REQUIRED, policy.groups().get("main").selection());
		assertEquals("Core", policy.categories().get("core").name());
	}

	@Test
	void aCurrentHeadDocumentPassesThroughUnchanged() {
		GenerationJsons.HeadDocumentFields head = ConfigTools.parse(CURRENT_HEAD_DOCUMENT, GenerationJsons.HeadDocumentFields.class);

		assertEquals("core", head.policy.groups.get("main").category);
		assertEquals(GroupSelectionMode.REQUIRED, head.policy.groups.get("main").selection);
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
}
