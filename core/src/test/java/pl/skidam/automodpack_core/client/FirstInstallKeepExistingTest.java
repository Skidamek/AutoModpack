package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ExistingMods;

/** A first install of another pack over an installed one swaps its managed files and keeps only the player's mods. */
class FirstInstallKeepExistingTest {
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

	@Test
	void keepingExistingModsOnBFirstInstallOverAKeepsOnlyThePlayersMod() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory.resolve("world"));
		client.apply(
				client.pack(
						"packaa1", Map.of("mods/a-managed.jar", "a-managed-mod", "config/a.toml", "a-config"),
						"mods/a-managed.jar"));
		client.write("mods/user.jar", "user-mod");
		SelectedModpackTarget b = client.pack(
				"packbb1", Map.of("mods/b-managed.jar", "b-managed-mod", "config/b.toml", "b-config"),
				"mods/b-managed.jar");

		try (ModpackApply apply = ModpackApply.open(b, client.storage, null, null, null, false, client.loader)) {
			ModpackApply.Prepared prepared = apply
					.planUpdate(InstallKind.FIRST_INSTALL, ExistingMods.keep(), false, false);
			assertEquals(
					Set.of("mods/user.jar"), ExistingMods.scan(client.storage),
					"the first-install review lists only the player's own mods, not pack A's managed files");
			assertEquals(
					Set.of("mods/user.jar"), prepared.update().unownedLocalMods().keySet(),
					"the keep choice leaves only the player's own mod Unowned");
			apply.apply(apply.consent(prepared, ModpackApply.Consent.APPROVE));
		}

		assertEquals("b-managed-mod", client.read("mods/b-managed.jar"));
		assertEquals("b-config", client.read("config/b.toml"));
		assertFalse(client.exists("mods/a-managed.jar"), "pack A's managed mod leaves with pack A");
		assertFalse(client.exists("config/a.toml"), "pack A's managed config leaves with pack A");
		assertEquals("user-mod", client.read("mods/user.jar"), "the player's own mod stays");

		assertTrue(new ClientGenerationStore(client.storage).hasLocalState("packaa1"));
		client.apply(client.target("packaa1"));
		assertEquals("a-managed-mod", client.read("mods/a-managed.jar"), "pack A is still switchable from history");
		assertEquals("a-config", client.read("config/a.toml"));
	}
}
