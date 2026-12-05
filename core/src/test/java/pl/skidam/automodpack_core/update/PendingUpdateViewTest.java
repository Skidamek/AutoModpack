package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.UpdatePlan.BaselineCapture;
import pl.skidam.automodpack_core.update.UpdatePlan.Operation;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.ProjectedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/** The pending view carries the journal, the staged target, the live states it owns, and what it still owes. */
class PendingUpdateViewTest {
	private static final String MOD = "mods/pending.jar";
	private static final String CONFIG = "config/pending.toml";

	@TempDir
	Path temporaryDirectory;

	@Test
	void noJournalReadsAsNothingPending() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		PendingUpdateView view = PendingUpdateView.observe(storage);

		assertNull(view.journal());
		assertFalse(view.started());
		assertFalse(view.published());
		assertTrue(view.stagedProjectionFiles().isEmpty());
		assertTrue(view.pendingGameStates().isEmpty());
		assertTrue(view.gamePaths().isEmpty());
		assertTrue(view.owed().operations().isEmpty());
	}

	@Test
	void aStartedJournalOwnsItsStagedTargetAndGameStates() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] mod = "pending mod".getBytes(StandardCharsets.UTF_8);
		byte[] config = "pending config".getBytes(StandardCharsets.UTF_8);
		String modHash = UpdateTestFixtures.store(storage, mod);
		String configHash = UpdateTestFixtures.store(storage, config);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, MOD, "mod", false, modHash, mod.length);
		UpdatePlan plan = new UpdatePlan(target.manifest().modpackId(), target.packTarget(), List.of(
				new Operation(Root.PROJECTION, MOD, OperationType.INSTALL_OBJECT, modHash, mod.length, null),
				new Operation(Root.GAME_DIR, CONFIG, OperationType.INSTALL_OBJECT, configHash, config.length, null)),
				List.of(new ProjectedFile(Root.PROJECTION, MOD, true, modHash, mod.length), new ProjectedFile(Root.GAME_DIR, CONFIG, true, configHash, config.length)),
				new ClientConfigJsons.ClientConfigFieldsV3(), Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), List.of(), List.of(new BaselineCapture(Root.GAME_DIR, CONFIG, configHash, config.length, false)),
				List.of(), List.of(), ChangeSet.empty());
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, plan, target);
		UpdateJournal journal = new UpdateJournal(storage);
		journal.write(transaction);

		PendingUpdateView written = PendingUpdateView.observe(storage);
		assertFalse(written.started());
		assertEquals(target.packTarget().contentToken(), written.installed(target.flatTarget()).contentToken);

		journal.advance(transaction, UpdateTransaction.Phase.PREPARING);
		PendingUpdateView preparing = PendingUpdateView.observe(storage);
		assertTrue(preparing.started());
		assertFalse(preparing.published());
		assertEquals(2, preparing.owed().operations().size());
		assertNotNull(preparing.stagedTarget());
		assertEquals(target.packTarget().contentToken(), preparing.stagedTarget().contentToken);
		assertEquals(target.packTarget().contentToken(), preparing.installed(target.flatTarget()).contentToken);
		assertEquals(new UpdatePlan.FileState(modHash, mod.length, true), preparing.stagedProjectionFiles().get(MOD));
		assertTrue(preparing.gamePaths().contains(CONFIG));
		assertTrue(preparing.matchesPendingGameState(CONFIG, new UpdatePlan.FileState(configHash, config.length, true)));
		assertTrue(preparing.pendingGameStates().get(CONFIG).contains(new UpdatePlan.FileState(configHash, config.length, true)));

		journal.advance(transaction, UpdateTransaction.Phase.PROJECTED);
		PendingUpdateView published = PendingUpdateView.observe(storage);
		assertTrue(published.published());
		assertTrue(published.owed().operations().isEmpty());
	}

	@Test
	void theLogicalConfigRebasesOnlySettingsThePlayerDidNotChange() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] mod = "logical mod".getBytes(StandardCharsets.UTF_8);
		String hash = UpdateTestFixtures.store(storage, mod);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, MOD, "mod", false, hash, mod.length);
		ClientConfigJsons.ClientConfigFieldsV3 current = new ClientConfigJsons.ClientConfigFieldsV3();
		UpdatePlan plan = UpdateTestFixtures.plan(target, current, List.of(
				new Operation(Root.PROJECTION, MOD, OperationType.INSTALL_OBJECT, hash, mod.length, null)),
				List.of(new ProjectedFile(Root.PROJECTION, MOD, true, hash, mod.length)));
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, plan, target);
		transaction.plan().plannedClientConfig().syncVersions = false;
		transaction.expectedClientConfig = new ClientConfigJsons.ClientConfigFieldsV3(current);
		current.playMusic = false;
		TomlConfigs.save(storage.clientConfigFile(), current, ClientConfigJsons.ClientConfigFieldsV3.class, ClientConfigJsons.ClientConfigFieldsV3::new);
		new UpdateJournal(storage).write(transaction);

		ClientConfigJsons.ClientConfigFieldsV3 logical = PendingUpdateView.observe(storage).logicalConfig(current);

		assertFalse(logical.syncVersions, "the planned value wins while its precondition still matches");
		assertFalse(logical.playMusic, "the player's later edit wins over the stale plan");
	}
}
