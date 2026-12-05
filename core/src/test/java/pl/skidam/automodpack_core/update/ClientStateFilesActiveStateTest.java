package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.Rc7ClientSelectionMigration;
import pl.skidam.automodpack_core.modpack.group.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;

class ClientStateFilesActiveStateTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void readsTheActiveStateV5Rc7LeftBehind() throws Exception {
		Path stateFile = temporaryDirectory.resolve("active-state.json");
		Files.writeString(stateFile, RC7_ACTIVE_STATE, StandardCharsets.UTF_8);

		Rc7ClientSelectionMigration.migrateActiveState(stateFile, new Rc7ClientSelectionMigration.PolicyLookup() {
			@Override
			public GroupManifest generation(String modpackId, String contentToken) {
				throw new AssertionError("The pointer embeds its catalogue");
			}

			@Override
			public GroupManifest latest(String modpackId) {
				throw new AssertionError("Active state migration does not read the desire store");
			}
		});

		ClientStorageJsons.ClientGenerationStateFields state = ConfigTools.readUnique(stateFile, ClientStorageJsons.ClientGenerationStateFields.class, "Client active state",
				ClientStateFiles::validatedActive).orElse(null);

		assertNotNull(state);
		assertEquals("abc1234", state.modpackId);
		assertEquals("b2f90cbc7787346c7ab724cc916237c306bf5cb5", state.contentToken);
		assertEquals("ACTIVE", state.status);

		ModpackJsons.CompleteModpackContentFields manifest = state.manifest;
		assertEquals("5.0.0-rc.7", manifest.automodpackVersion);
		assertEquals(Set.of("core", "extras"), manifest.categories.keySet(), "rc.7 category names became current category IDs");
		assertEquals("Core", manifest.categories.get("core").name);
		assertEquals(CategoryPickMode.ANY, manifest.categories.get("core").pick);
		assertEquals(Set.of("main", "shaders", "lowspec"), manifest.groups.keySet());

		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields main = manifest.groups.get("main");
		assertEquals("Core", main.name);
		assertEquals("core", main.category);
		assertEquals(GroupSelectionMode.REQUIRED, main.selection);
		assertEquals(Set.of("mods/core.jar"), main.files.keySet());

		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields shaders = manifest.groups.get("shaders");
		assertEquals("Shaders", shaders.name);
		assertEquals("extras", shaders.category);
		assertEquals(GroupSelectionMode.OPTIONAL, shaders.selection);
		assertEquals(Set.of("windows"), shaders.compatiblePlatforms);
		assertEquals(Set.of("lowspec"), shaders.conflicts, "rc.7 breaksWith became conflicts");

		assertEquals(List.of("lowspec", "shaders"), state.selection.enabled, "the saved enable and the subscribed category's members both survive as picks");
		assertEquals(List.of(), state.selection.disabled);
		assertEquals("linux", state.selection.platform);

		String converged = Files.readString(stateFile, StandardCharsets.UTF_8);
		assertFalse(converged.contains("selectedGroups"), converged);
		assertEquals(state.manifest.groups.keySet(),
				ConfigTools.readUnique(stateFile, ClientStorageJsons.ClientGenerationStateFields.class, "Client active state", ClientStateFiles::validatedActive).orElseThrow().manifest.groups.keySet());
	}

	/**
	 * One v5.0.0-rc.7 active state: groups nested inside {@code categories}, and the applied selection as flat fields.
	 * The content token and the ledger digest are the ones rc.7 wrote for exactly these files.
	 */
	static final String RC7_ACTIVE_STATE = """
			{
			  "modpackId": "abc1234",
			  "contentToken": "b2f90cbc7787346c7ab724cc916237c306bf5cb5",
			  "status": "ACTIVE",
			  "ownershipLedger": {
			    "modpackId": "abc1234",
			    "entries": [],
			    "digest": "fda88dc787178ee1fa60f880e82e0cf65faeaf24"
			  },
			  "manifest": {
			    "modpackId": "abc1234",
			    "modpackName": "Test Pack",
			    "automodpackVersion": "5.0.0-rc.7",
			    "loader": "fabric",
			    "loaderVersion": "0.16.9",
			    "mcVersion": "1.21.1",
			    "categories": {
			      "Core": {
			        "main": {
			          "displayName": "Core",
			          "description": "Always installed",
			          "required": true,
			          "defaultSelected": true,
			          "breaksWith": [],
			          "requires": [],
			          "compatiblePlatforms": [],
			          "files": {
			            "mods/core.jar": {
			              "size": "4",
			              "editable": false,
			              "sha1": "94a0426e8d3203da5468ccf0c624f93cb37601e2",
			              "murmur": null
			            }
			          }
			        }
			      },
			      "Extras": {
			        "shaders": {
			          "displayName": "Shaders",
			          "description": "Optional visuals",
			          "required": false,
			          "defaultSelected": false,
			          "breaksWith": ["lowspec"],
			          "requires": [],
			          "compatiblePlatforms": ["windows"],
			          "files": {
			            "shaderpacks/extra.zip": {
			              "size": "7",
			              "editable": false,
			              "sha1": "68477749788526fe4e350828be11ee864ef26548",
			              "murmur": null
			            }
			          }
			        },
			        "lowspec": {
			          "displayName": "Low Spec",
			          "description": "",
			          "required": false,
			          "defaultSelected": false,
			          "breaksWith": [],
			          "requires": [],
			          "compatiblePlatforms": [],
			          "files": {}
			        }
			      }
			    }
			  },
			  "manifestSha1": "",
			  "createdAt": "2026-01-02T03:04:05Z",
			  "selectedGroups": ["shaders"],
			  "selectedCategories": ["Extras"],
			  "excludedGroups": [],
			  "selectedPlatform": "linux",
			  "detached": false
			}
			""";
}
