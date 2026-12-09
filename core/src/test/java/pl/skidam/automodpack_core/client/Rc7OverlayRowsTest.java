package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.E;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.G;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.files;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientOverlaySnapshot;
import pl.skidam.automodpack_core.update.OverlayRows;
import pl.skidam.automodpack_core.utils.HashUtils;

/** An rc.7 row never recorded its version; the timeline knows which version its pack last had installed. */
class Rc7OverlayRowsTest {
	private static final String PACK = "packaa1";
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
	void anRc7EditOfAPackSwitchedAwayFromAnswersOnlyTheVersionItLastHad() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget a1 = client.apply(client.pack(PACK, files(E, "a1", G, "g"), E));
		client.write(E, "edited");
		client.apply(client.pack("packbb1", files(G, "gb")));
		asRc7Imported(client);

		SelectedModpackTarget a2 = client.apply(client.next(a1, files(E, "a2", G, "g"), E));

		assertEquals("a2", client.read(E), "the server changed the file the rc.7 edit was made against");
		assertNull(OverlayRows.row(client.storage, PACK, E, "", -1), "the rc.7 row now names its version");
		client.apply(a1);
		assertEquals("edited", client.read(E), "the edit still answers the version it was made against");
		client.apply(a2);
		assertEquals("a2", client.read(E));
	}

	@Test
	void anRc7RowWithoutAnyTimelineKeepsAnsweringEveryVersion() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget a1 = client.pack(PACK, files(E, "a1", G, "g"), E);
		byte[] edited = "edited".getBytes(StandardCharsets.UTF_8);
		ClientObjectStore.storeObject(client.storage, HashUtils.sha1(edited), edited);
		OverlayRows.putLegacy(client.storage, PACK, E, HashUtils.sha1(edited), edited.length);

		client.apply(client.next(a1, files(E, "a2", G, "g"), E));

		assertEquals("edited", client.read(E), "with nothing to tell its version, the row behaves as it did in rc.7");
	}

	/** Puts the pack's rows back into the shape the rc.7 import leaves: no version on any row. */
	private static void asRc7Imported(ClientScenario client) throws Exception {
		List<ClientOverlaySnapshot.Row> rows = client.storage.readOverlayRows(PACK);
		client.storage.applyOverlayRows(
				PACK, rows.stream().map(row -> new ClientOverlaySnapshot.Row(row.path(), "", -1, row.state())).toList(),
				rows.stream().map(ClientOverlaySnapshot.Row::key).collect(Collectors.toSet()));
		assertEquals(Set.of(E), OverlayRows.edits(client.storage, PACK).keySet());
		assertEquals(
				HashUtils.sha1("edited".getBytes(StandardCharsets.UTF_8)),
				OverlayRows.row(client.storage, PACK, E, "", -1).state().sha1());
	}
}
