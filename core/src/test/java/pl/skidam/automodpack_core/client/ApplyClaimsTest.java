package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.PackMirror;
import pl.skidam.automodpack_core.update.ProjectionOwnership;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateJournal;
import pl.skidam.automodpack_core.update.UpdateTransaction;

/** Which pack the player has, with which groups and whether it syncs, changes together with the active pack or not at all. */
class ApplyClaimsTest {
	private static final String PACK = "abc1234";
	private static final String FILE = "config/a.txt";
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
	void aRefusedInstallClaimsNothing() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		try (ModpackApply apply = open(client, client.pack(PACK, Map.of(FILE, "v1")))) {
			ModpackApply.Prepared plan = apply.planReturn(false);
			Files.createDirectories(client.storage.gamePath(FILE));
			assertThrows(IOException.class, () -> apply.apply(plan));
		}
		assertEquals(Optional.empty(), client.storage.selections().get(PACK));
		assertNull(client.storage.activePointer());
	}

	@Test
	void aRefusedRemovalKeepsTheGroupChoice() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget installed = client.apply(client.pack(PACK, Map.of(FILE, "v1")));
		try (ModpackApply apply = open(client, null)) {
			ModpackApply.Prepared plan = apply.planRemoval(ModpackApply.RemovalKind.REMOVAL, "test");
			client.write(FILE, "changed after the review");
			FileTrees.delete(client.storage.historyPackDirectory(PACK));
			FileTrees.delete(client.storage.objectsDirectory());
			assertThrows(IOException.class, () -> apply.apply(plan));
		}
		assertEquals(Optional.of(installed.selection().intent()), client.storage.selections().get(PACK));
		assertEquals(PACK, client.storage.activePointer().modpackId());
	}

	@Test
	void aRollbackDetachesThePackOnlyWhenItHappens() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget first = client.apply(client.pack(PACK, Map.of(FILE, "v1")));
		client.apply(client.next(first, Map.of(FILE, "v2")));
		SelectedModpackTarget back = new ClientGenerationStore(client.storage)
				.rollbackTarget(PACK, new PackMirror(client.storage).journalEntries(PACK).get(0));

		try (ModpackApply apply = open(client, back)) {
			ModpackApply.Prepared plan = apply.planRollback().orElseThrow();
			client.delete(FILE);
			Files.createDirectories(client.storage.gamePath(FILE));
			assertThrows(IOException.class, () -> apply.apply(plan));
			assertFalse(client.storage.isDetached(PACK), "a rollback that was refused leaves the pack syncing");
			Files.delete(client.storage.gamePath(FILE));
			client.write(FILE, "v2");
			apply.apply(apply.planRollback().orElseThrow());
		}
		assertEquals("v1", client.read(FILE));
		assertTrue(client.storage.isDetached(PACK));
	}

	/** Groups the player picked but never applied say nothing about the files that go, so they do not stop a deactivation. */
	@Test
	void aSavedChoiceThatWasNeverAppliedDoesNotStopADeactivation() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.apply(client.pack(PACK, Map.of(FILE, "v1")));
		SelectionIntent saved = new SelectionIntent(Set.of(), Set.of("later"));
		client.storage.selections().put(PACK, saved);
		try (ModpackApply apply = open(client, null)) {
			apply.apply(apply.planRemoval(ModpackApply.RemovalKind.DEACTIVATION, "test"));
		}
		assertNull(client.storage.activePointer());
		assertEquals(Optional.of(saved), client.storage.selections().get(PACK));
	}

	@Test
	void anInstallACrashInterruptedSavesTheExactChoiceWhenItIsFinished() throws Exception {
		ClientPlatform another = ClientPlatform.current() == ClientPlatform.MACOS ? ClientPlatform.LINUX
				: ClientPlatform.MACOS;
		for (ClientPlatform platform : new ClientPlatform[]{null, another}) {
			ClientScenario client = ClientScenario.open(temporaryDirectory.resolve("platform-" + platform));
			SelectedModpackTarget pack = client.pack(PACK, Map.of(FILE, "v1"));
			SelectionIntent chosen = pack.selection().intent().withPlatform(platform);
			SelectedModpackTarget target = SelectedModpackTarget
					.prepare(pack.document(), null, chosen, ClientPlatform.effective(chosen));
			UpdateTransaction transaction = TestApplyPath
					.updateTransaction(client.storage, target, ExistingMods.NONE, client.loader, "fabric");
			new UpdateJournal(client.storage).write(transaction, UpdateTransaction.Phase.PREPARING);
			new UpdateCommit(client.storage).run(new UpdateCommit.Recover());

			SelectionIntent saved = client.storage.selections().get(PACK).orElseThrow();
			assertEquals(chosen, saved);
			assertEquals(platform, saved.platform(), "a platform the player did not pick stays the computer's own");
			assertEquals("v1", client.read(FILE));
		}
	}

	@Test
	void aSyncThatAttachesThePackSavesThatTogetherWithTheChange() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget installed = client.apply(client.pack(PACK, Map.of(FILE, "v1")));
		new ProjectionOwnership(client.storage).declareDetached(PACK);
		SelectedModpackTarget next = client.next(installed, Map.of(FILE, "v2"));
		client.apply(next);
		assertTrue(client.storage.isDetached(PACK), "an update nobody asked to attach leaves the pack detached");

		SelectedModpackTarget wanted = client.next(next, Map.of(FILE, "v3"));
		try (ModpackApply apply = open(client, wanted)) {
			apply.requestAttach();
			apply.apply(
					apply.planReturn(false),
					() -> assertFalse(assertDoesNotThrow(() -> client.storage.isDetached(PACK))));
		}
		assertEquals("v3", client.read(FILE));
		assertFalse(client.storage.isDetached(PACK));
	}

	private static ModpackApply open(ClientScenario client, SelectedModpackTarget target) {
		return ModpackApply.open(target, client.storage, null, null, null, false, client.loader);
	}
}
