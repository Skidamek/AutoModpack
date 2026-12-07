package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.E;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.F;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.G;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.files;

import java.io.IOException;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;

/** What a client's own generation must leave out: the pack's exact bytes are never the player's, though anything else is. */
class ClientOwnedFilesTest {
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
	void anInstanceRunningAPackHasNoOwnedFiles() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.apply(client.pack("packaa1", files(F, "a")));

		assertThrows(IOException.class, () -> client.owned(F, "a"), "generation refuses while a pack runs here");
	}

	@Test
	void aPlayersFileAtAPathNoPackShipsStaysTheirs() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(G, "mine");
		client.apply(client.pack("packaa1", files(F, "a")));
		client.deactivate();

		assertFalse(client.owned(G, "mine"));
		assertTrue(client.owned(F, "a"));
	}

	@Test
	void aPlayersFileAfterAnUpdateDroppedThePathStaysTheirs() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(F, "player");
		SelectedModpackTarget first = client.pack("packaa1", files(F, "a", G, "g"));
		client.apply(first);
		client.apply(client.next(first, files(G, "g")));
		client.deactivate();
		client.write(F, "player");

		assertFalse(client.owned(F, "player"), "a file the player puts back is the player's, not a pack's");
		assertTrue(client.owned(F, "a"));
	}

	@Test
	void aPlayersOriginalADeactivationGaveBackShips() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(F, "player");
		client.apply(client.pack("packaa1", files(F, "a")));
		client.deactivate();

		assertEquals("player", client.read(F));
		assertFalse(client.owned(F, "player"), "the deactivated pack gave the player's original back");
		assertTrue(client.owned(F, "a"));
	}

	@Test
	void bytesAnEarlierPackLeftBehindStayOwnedAfterTwoSwitches() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.apply(client.pack("packaa1", files(F, "a")));
		client.apply(client.pack("packbb1", files(F, "b")));
		client.apply(client.pack("packcc1", files(G, "g")));
		client.deactivate();

		String left = client.read(F);
		if (left != null) assertTrue(client.owned(F, left), "whatever a switch leaves at a pack's path is a pack's");
		assertTrue(client.owned(F, "a"));
		assertTrue(client.owned(F, "b"));
	}

	@Test
	void thePlayersOwnCopyOfADeactivatedPacksEditableFileShips() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget first = client.pack("packaa1", files(E, "a"), E);
		client.apply(first);
		client.apply(client.next(first, files(E, "a", G, "g"), E));
		client.deactivate();
		client.write(E, "the player's own");

		assertFalse(client.owned(E, "the player's own"));
		assertTrue(client.owned(E, "a"), "the pack's exact bytes are never the player's");
	}

	@Test
	void afterItsPackIsRemovedOtherBytesAtAPathShipButThePacksOwnBytesStayOut() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.apply(client.pack("packaa1", files(E, "a"), E));
		client.remove();
		client.write(E, "the player's own");

		assertFalse(client.owned(E, "the player's own"));
		assertTrue(client.owned(E, "a"), "a removed pack's exact bytes are still never the player's");
	}

	@Test
	void aPlayersCopyTheFirstInstallReplacedShipsOnceThePackIsDeactivated() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(E, "player");
		client.apply(client.pack("packaa1", files(E, "a"), E));
		client.deactivate();

		assertEquals("player", client.read(E));
		assertFalse(client.owned(E, "player"));
	}

	@Test
	void aFileThePlayerMadeBetweenAppliesStaysTheirs() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget first = client.pack("packaa1", files(F, "a"));
		client.apply(first);
		client.write(G, "made-later");
		client.apply(client.next(first, files(F, "a2")));
		client.deactivate();

		assertFalse(client.owned(G, "made-later"));
		assertTrue(client.owned(F, "a"));
		assertTrue(client.owned(F, "a2"));
	}

	@Test
	void aRemovedPacksBytesStayOwned() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.apply(client.pack("packaa1", files(F, "a")));
		client.remove();

		assertTrue(client.owned(F, "a"));
	}
}
