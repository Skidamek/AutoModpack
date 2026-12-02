package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.BootstrapConfig;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.ModpackLoadRequest;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.ClientSelectionStore;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.PlannedAgainst;
import pl.skidam.automodpack_core.update.UpdateJournal;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.AddressHelpers;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Pins the clean-boot contract of the boot ordering: defaults out, and a stale stuck-transaction guard cleared. */
class BootRecoveryTest {

	@Test
	void emptyStorageRecoversToDefaultsAndClearsAStaleGuard(@TempDir Path temp) throws Exception {
		ClientStorage storage = TestDataRoot.open(temp.resolve("game"), temp.resolve("data"));
		UpdateRecovery.deferredGuard(storage).evaluateAndRecord("stale");
		Path guardFile = storage.stuckTransactionStateFile();
		assertTrue(Files.exists(guardFile));

		BootRecovery.BootDecision decision = new BootRecovery(storage, TestEnvironment.noopLoader()).recover();

		assertNotNull(storage.clientConfig().current());
		assertTrue(storage.activeModpackId().isBlank());
		assertTrue(storage.pendingInstallId().isBlank());
		assertFalse(decision.trustedBootstrapApply());
		assertFalse(decision.bootAsIs());
		assertFalse(Files.exists(guardFile));
	}

	@Test
	void installBootstrapWithoutSecretIsATrustedApply(@TempDir Path temp) throws Exception {
		ClientStorage storage = TestDataRoot.open(temp.resolve("game"), temp.resolve("data"));
		ConnectionJsons.KnownHostsBootstrapFields fields = BootstrapConfig.install(AddressHelpers.parseOrigin("play.example.com"), null, "abc1234",
				AddressHelpers.parseEndpoint("downloads.example.com:25564"), ModpackConnectionMode.HTTP, null);
		Files.createDirectories(storage.bootstrapFile().getParent());
		ConfigTools.writeAtomic(storage.bootstrapFile(), fields);

		BootRecovery.BootDecision decision = new BootRecovery(storage, TestEnvironment.noopLoader()).recover();

		assertTrue(decision.trustedBootstrapApply());
		assertEquals("abc1234", storage.pendingInstallId());
		assertFalse(Files.exists(storage.bootstrapFile()));
	}

	@Test
	void pinOnlyBootstrapIsNotATrustedApply(@TempDir Path temp) throws Exception {
		ClientStorage storage = TestDataRoot.open(temp.resolve("game"), temp.resolve("data"));
		ConnectionJsons.KnownHostsBootstrapFields fields = new ConnectionJsons.KnownHostsBootstrapFields();
		fields.origin = "play.example.com";
		Files.createDirectories(storage.bootstrapFile().getParent());
		ConfigTools.writeAtomic(storage.bootstrapFile(), fields);

		BootRecovery.BootDecision decision = new BootRecovery(storage, TestEnvironment.noopLoader()).recover();

		assertFalse(decision.trustedBootstrapApply());
		assertTrue(storage.pendingInstallId().isBlank());
	}

	@Test
	void aPendingUpdateWhoseReviewedGroupsChangedRevertsInsteadOfCrashingTheBoot(@TempDir Path temp) throws Exception {
		ModpackLoaderService previousLoader = LoaderServices.modpackLoaderOrNull();
		Environment previousEnvironment = TestEnvironment.swap("fabric", "test", "test", "test");
		if (LoaderServices.modpackLoaderOrNull() == null) {
			LoaderServices.installModpackLoader(new ModpackLoaderService() {
				@Override
				public void loadModpack(ModpackLoadRequest request) {}
			});
		}
		try {
			ClientStorage storage = TestDataRoot.open(temp.resolve("game"), temp.resolve("data"));
			GroupManifest manifest = TestPacks.manifest("test pack", "config/a.txt", "hello");
			String modpackId = manifest.modpackId();
			TestPacks.stageGeneration(storage, TestPacks.document(manifest));
			SelectionIntent selected = SelectionIntent.ofEnabled(Set.of("main"));
			new ClientSelectionStore(storage.selectionFile()).put(modpackId, selected);
			SelectedModpackTarget target = SelectedModpackTarget.prepare(TestPacks.document(manifest), selected, selected, ClientPlatform.LINUX);
			String hash = HashUtils.sha1("hello".getBytes(StandardCharsets.UTF_8));
			UpdatePlan plan = new UpdatePlan(modpackId, target.packTarget(), List.of(
					new UpdatePlan.Operation(UpdatePlan.Root.PROJECTION, "config/a.txt", UpdatePlan.OperationType.INSTALL_OBJECT, hash, 5L, null)),
					List.of(new UpdatePlan.ProjectedFile(UpdatePlan.Root.PROJECTION, "config/a.txt", true, hash, 5L)),
					new ClientConfigJsons.ClientConfigFieldsV3(), Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), List.of(), List.of(), List.of(), List.of(), ChangeSet.empty());
			ClientConfigJsons.ClientConfigFieldsV3 expectedConfig = TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
					.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
			new UpdateJournal(storage).write(UpdateTransaction.create(plan, target, storage.overlayDigest(modpackId), new PlannedAgainst(expectedConfig, null)));

			new ClientSelectionStore(storage.selectionFile()).remove(modpackId);
			BootRecovery.BootDecision decision = new BootRecovery(storage, TestEnvironment.noopLoader()).recover();

			assertTrue(decision.bootAsIs());
			assertFalse(Files.exists(storage.transactionFile()));
			try (Stream<Path> files = Files.list(storage.clientDirectory())) {
				assertTrue(files.anyMatch(path -> path.getFileName().toString().startsWith("update-transaction.stuck-")));
			}
		} finally {
			LoaderServices.installModpackLoader(previousLoader);
			TestEnvironment.restore(previousEnvironment);
		}
	}

	@Test
	void forgettingAnUnresolvableModpackTwiceLeavesExactlyOneAsideArtifactAndNoStateFile(@TempDir Path temp) throws Exception {
		ClientStorage storage = TestDataRoot.open(temp.resolve("game"), temp.resolve("data"));
		Files.createDirectories(storage.stateFile().getParent());
		Files.writeString(storage.stateFile(), "{}", StandardCharsets.UTF_8);
		MissingGenerationContentException cause = new MissingGenerationContentException("test");

		ClientLaunch.forgetUnresolvableModpack(storage, cause);
		ClientLaunch.forgetUnresolvableModpack(storage, cause);

		assertFalse(Files.exists(storage.stateFile()));
		try (Stream<Path> files = Files.list(storage.stateFile().getParent())) {
			assertEquals(1, files.filter(path -> path.getFileName().toString().contains(DurableFiles.CORRUPT_ASIDE_MARKER)).count());
		}
	}
}
