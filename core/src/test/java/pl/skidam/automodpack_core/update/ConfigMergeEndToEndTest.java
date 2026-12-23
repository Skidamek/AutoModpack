package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.loader.LiveReloader;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.utils.HashUtils;

class ConfigMergeEndToEndTest {

	@Test
	void serverConfigRoundTripsMergeRulesInToml(@TempDir Path tempDir) throws Exception {
		Path file = tempDir.resolve("server.toml");
		ServerConfigJsons.ServerConfigFieldsV3 config = new ServerConfigJsons.ServerConfigFieldsV3();
		config.modpack.merge = Set.of("options.txt", "config/iris.properties");
		config.modpack.groups.get("main").merge = Set.of("config/fml.toml");

		TomlConfigs.save(file, config, ServerConfigJsons.ServerConfigFieldsV3.class);
		ServerConfigJsons.ServerConfigFieldsV3 loaded = TomlConfigs
				.read(file, ServerConfigJsons.ServerConfigFieldsV3.class)
				.orElseThrow();

		assertEquals(Set.of("options.txt", "config/iris.properties"), loaded.modpack.merge);
		assertEquals(Set.of("config/fml.toml"), loaded.modpack.groups.get("main").merge);
	}

	@Test
	void multiGroupMergeInstallsRespectsEditableEnforcesNonEditableAndRevertsOnRemoval(@TempDir Path tempDir)
			throws Exception {
		Path gameDir = tempDir.resolve("client");
		Files.createDirectories(gameDir.resolve("config"));
		String initialOptions = "fov:0.5\nresourcePacks:[\"vanilla\",\"file/MyPack.zip\"]\n";
		String initialIris = "# Iris\nshaderPack=(disabled)\nenableShaders=false\n";
		String initialFml = "# FML\nearlyWindowControl = true\n";
		Files.writeString(gameDir.resolve("options.txt"), initialOptions, StandardCharsets.UTF_8);
		Files.writeString(gameDir.resolve("config/iris.properties"), initialIris, StandardCharsets.UTF_8);
		Files.writeString(gameDir.resolve("config/fml.toml"), initialFml, StandardCharsets.UTF_8);

		ClientStorage storage = ClientStorage.open(gameDir);

		// Two co-selectable groups both merge options.txt (editable); main also merges iris.properties (editable) and fml.toml (enforced).
		byte[] mainOptionsPatch = "resourcePacks:[\"...\",\"file/PackA.zip\"]\n".getBytes(StandardCharsets.UTF_8);
		byte[] visualsOptionsPatch = "resourcePacks:[\"...\",\"file/PackB.zip\"]\n".getBytes(StandardCharsets.UTF_8);
		byte[] irisPatch = "shaderPack=Complementary.zip\nenableShaders=true\n".getBytes(StandardCharsets.UTF_8);
		byte[] fmlPatch = "[dependencyOverrides]\nsable = [\"...\", \"-littletiles\"]\n"
				.getBytes(StandardCharsets.UTF_8);

		storeCas(storage, mainOptionsPatch);
		storeCas(storage, visualsOptionsPatch);
		storeCas(storage, irisPatch);
		storeCas(storage, fmlPatch);

		GroupManifest.Group mainGroup = new GroupManifest.Group(
				"Main", "", "", GroupSelectionMode.REQUIRED, Set.of(), Set.of(),
				Map.of(
						"options.txt", groupFile(mainOptionsPatch, true, true), "config/iris.properties",
						groupFile(irisPatch, true, true), "config/fml.toml", groupFile(fmlPatch, false, true)));
		GroupManifest.Group visualsGroup = new GroupManifest.Group(
				"Visuals", "", "", GroupSelectionMode.REQUIRED, Set.of(), Set.of(),
				Map.of("options.txt", groupFile(visualsOptionsPatch, true, true)));

		Map<String, GroupManifest.Group> groups = new LinkedHashMap<>();
		groups.put("main", mainGroup);
		groups.put("visuals", visualsGroup);

		String packId = ModpackId.generate();
		GroupManifest manifest = new GroupManifest(
				packId, "Merge Pack", "5.0.0", "fabric", "0.16.0", "1.21.1", Map.of(), groups);
		// Validator must accept two co-selectable groups both merging options.txt.
		GroupManifestValidator.validateForPublish(manifest.toFields());

		PackDocument doc = new PackDocument(
				manifest, ContentTree.fromManifest(manifest).token(), GenerationStore.policySha1(manifest),
				Instant.parse("2026-12-20T00:00:00Z"),
				OwnershipLedger.materialize(OwnershipLedger.empty(packId), manifest), "");
		SelectedModpackTarget target = SelectedModpackTarget.prepareDefault(doc, ClientPlatform.LINUX);

		AtomicInteger optionsReloads = new AtomicInteger();
		LoaderServices.setLiveReloaders(List.of(optionsOnlyReloader(optionsReloads)));
		try {
			// 1. Install
			commitUpdate(storage, target);
			assertEquals(1, optionsReloads.get(), "writing merged options.txt should trigger OptionsReload");
			assertEquals(
					"fov:0.5\nresourcePacks:[\"vanilla\",\"file/MyPack.zip\",\"file/PackA.zip\",\"file/PackB.zip\"]\n",
					Files.readString(gameDir.resolve("options.txt"), StandardCharsets.UTF_8));
			assertEquals(
					"# Iris\nshaderPack=Complementary.zip\nenableShaders=true\n",
					Files.readString(gameDir.resolve("config/iris.properties"), StandardCharsets.UTF_8));
			String mergedFml = Files.readString(gameDir.resolve("config/fml.toml"), StandardCharsets.UTF_8);
			assertTrue(mergedFml.contains("# FML") && mergedFml.contains("-littletiles"), mergedFml);
			assertEquals(3, storage.mergeReceipts().get(packId).size());

			// 2. Player disables PackA (editable) and wipes fml.toml override (enforced)
			Files.writeString(
					gameDir.resolve("options.txt"),
					"fov:0.5\nresourcePacks:[\"vanilla\",\"file/MyPack.zip\",\"file/PackB.zip\"]\n",
					StandardCharsets.UTF_8);
			Files.writeString(gameDir.resolve("config/fml.toml"), initialFml, StandardCharsets.UTF_8);

			// Re-syncing must detect work (fml.toml drifted), keep PackA disabled, and re-enforce fml.toml!
			ClientGenerationDiff.Result verdict = ClientGenerationVerdict
					.read(storage, target, storage.clientConfig().current());
			assertEquals(ClientGenerationDiff.Verdict.UPDATE, verdict.verdict());

			commitUpdate(storage, target);
			assertEquals(
					"fov:0.5\nresourcePacks:[\"vanilla\",\"file/MyPack.zip\",\"file/PackB.zip\"]\n",
					Files.readString(gameDir.resolve("options.txt"), StandardCharsets.UTF_8));
			String reEnforcedFml = Files.readString(gameDir.resolve("config/fml.toml"), StandardCharsets.UTF_8);
			assertTrue(reEnforcedFml.contains("-littletiles"), reEnforcedFml);

			// 3. Removal cleanly reverts all 3 files back to pre-pack state and clears merge receipts!
			commitRemoval(storage);
			assertEquals(initialOptions, Files.readString(gameDir.resolve("options.txt"), StandardCharsets.UTF_8));
			assertEquals(
					initialIris, Files.readString(gameDir.resolve("config/iris.properties"), StandardCharsets.UTF_8));
			String revertedFml = Files.readString(gameDir.resolve("config/fml.toml"), StandardCharsets.UTF_8);
			assertTrue(revertedFml.contains("# FML") && !revertedFml.contains("littletiles"), revertedFml);
			Map<String, MergeReceipt> left = storage.mergeReceipts().get(packId);
			assertEquals(Set.of("options.txt"), left.keySet(), "only the pack the player turned down is remembered");
			assertTrue(left.get("options.txt").settings.isEmpty() && left.get("options.txt").lists.isEmpty());
			assertEquals(2, optionsReloads.get(), "reverting options.txt should also trigger OptionsReload");
		} finally {
			LoaderServices.setLiveReloaders(List.of());
		}
	}

	@Test
	void validatorRejectsMixedMergeAndWholeFileOnSamePath() {
		byte[] bytes = "fov:0.5\n".getBytes(StandardCharsets.UTF_8);
		GroupManifest.Group g1 = new GroupManifest.Group(
				"G1", "", "", GroupSelectionMode.REQUIRED, Set.of(), Set.of(),
				Map.of("options.txt", groupFile(bytes, true, true)));
		GroupManifest.Group g2 = new GroupManifest.Group(
				"G2", "", "", GroupSelectionMode.REQUIRED, Set.of(), Set.of(),
				Map.of("options.txt", groupFile(bytes, true, false)));
		GroupManifest manifest = new GroupManifest(
				ModpackId.generate(), "Conflict", "5.0.0", "fabric", "0.16.0", "1.21.1", Map.of(),
				Map.of("g1", g1, "g2", g2));
		assertThrows(
				IllegalArgumentException.class, () -> GroupManifestValidator.validateForPublish(manifest.toFields()));
	}

	@Test
	void groupDeclarationOrderWinsAndDisablingGroupRevertsOnlyItsMergedEntries(@TempDir Path tempDir) throws Exception {
		Path gameDir = tempDir.resolve("client-groups");
		Files.createDirectories(gameDir);
		String initial = "fov:0.5\nresourcePacks:[\"vanilla\",\"file/PlayerPack.zip\"]\n";
		Files.writeString(gameDir.resolve("options.txt"), initial, StandardCharsets.UTF_8);

		ClientStorage storage = ClientStorage.open(gameDir);
		byte[] mainPatch = "fov:0.8\nresourcePacks:[\"...\",\"file/MainPack.zip\"]\n".getBytes(StandardCharsets.UTF_8);
		// Named "alpha" (alphabetically before "main"), declared AFTER "main" so it layers on top of "main".
		byte[] alphaPatch = "fov:0.9\nresourcePacks:[\"...\",\"file/AlphaPack.zip\"]\n"
				.getBytes(StandardCharsets.UTF_8);
		storeCas(storage, mainPatch);
		storeCas(storage, alphaPatch);

		Map<String, GroupManifest.Group> groups = new LinkedHashMap<>();
		groups.put(
				"main",
				new GroupManifest.Group(
						"Main", "", "", GroupSelectionMode.REQUIRED, Set.of(), Set.of(),
						Map.of("options.txt", groupFile(mainPatch, true, true))));
		groups.put(
				"alpha",
				new GroupManifest.Group(
						"Alpha", "", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(),
						Map.of("options.txt", groupFile(alphaPatch, true, true))));

		String packId = ModpackId.generate();
		GroupManifest manifest = new GroupManifest(
				packId, "Order Pack", "5.0.0", "fabric", "0.16.0", "1.21.1", Map.of(), groups);
		PackDocument doc = new PackDocument(
				manifest, ContentTree.fromManifest(manifest).token(), GenerationStore.policySha1(manifest),
				Instant.parse("2026-12-20T00:00:00Z"),
				OwnershipLedger.materialize(OwnershipLedger.empty(packId), manifest), "");

		// 1. Install with both "main" and "alpha" enabled: alpha overrides main's fov and layers AlphaPack on top.
		SelectedModpackTarget both = SelectedModpackTarget.resolve(
				doc, new SelectionIntent(Set.of("main", "alpha"), Set.of(), ClientPlatform.LINUX), null,
				ClientPlatform.LINUX);
		commitUpdate(storage, both);
		assertEquals(
				"fov:0.9\nresourcePacks:[\"vanilla\",\"file/PlayerPack.zip\",\"file/MainPack.zip\",\"file/AlphaPack.zip\"]\n",
				Files.readString(gameDir.resolve("options.txt"), StandardCharsets.UTF_8));

		// 2. Disable "alpha": AlphaPack is removed and fov returns to main's 0.8; PlayerPack and MainPack stay.
		SelectedModpackTarget mainOnly = SelectedModpackTarget.resolve(
				doc, new SelectionIntent(Set.of("main"), Set.of("alpha"), ClientPlatform.LINUX), null,
				ClientPlatform.LINUX);
		commitUpdate(storage, mainOnly);
		assertEquals(
				"fov:0.8\nresourcePacks:[\"vanilla\",\"file/PlayerPack.zip\",\"file/MainPack.zip\"]\n",
				Files.readString(gameDir.resolve("options.txt"), StandardCharsets.UTF_8));
	}

	@Test
	void resolveUpdateStaysPureUntilMaterializedToCas(@TempDir Path tempDir) throws Exception {
		Path gameDir = tempDir.resolve("client-pure");
		Files.createDirectories(gameDir);
		Files.writeString(gameDir.resolve("options.txt"), "lang:en_us\nfov:0.5\n", StandardCharsets.UTF_8);

		ClientStorage storage = ClientStorage.open(gameDir);
		byte[] patch = "fov:0.8\n".getBytes(StandardCharsets.UTF_8);
		storeCas(storage, patch);

		String packId = ModpackId.generate();
		GroupManifest manifest = new GroupManifest(
				packId, "Pure Pack", "5.0.0", "fabric", "0.16.0", "1.21.1", Map.of(),
				Map.of(
						"main",
						new GroupManifest.Group(
								"Main", "", "", GroupSelectionMode.REQUIRED, Set.of(), Set.of(),
								Map.of("options.txt", groupFile(patch, true, true)))));
		PackDocument doc = new PackDocument(
				manifest, ContentTree.fromManifest(manifest).token(), GenerationStore.policySha1(manifest),
				Instant.parse("2026-12-20T00:00:00Z"),
				OwnershipLedger.materialize(OwnershipLedger.empty(packId), manifest), "");
		SelectedModpackTarget target = SelectedModpackTarget.prepareDefault(doc, ClientPlatform.LINUX);

		ClientMergeResolver.Resolution resolution = ClientMergeResolver.resolve(storage, target.flatTarget());
		ClientMergeResolver.ResolvedEdit edit = resolution.edits().get("options.txt");
		assertEquals(ClientMergeResolver.Action.INSTALL, edit.action());
		assertTrue(resolution.hasDerivedObject(edit.sha1()));
		assertFalse(
				Files.exists(storage.objectFile(edit.sha1())),
				"planning/preview must not write derived merged bytes to CAS before commit");

		ClientMergeResolver.materializeToCas(storage, resolution);
		assertTrue(Files.isRegularFile(storage.objectFile(edit.sha1())));
	}

	@Test
	void inGameMergeAndRevertSurviveExitOverwriteWithoutPollutingOverlay(@TempDir Path tempDir) throws Exception {
		Path gameDir = tempDir.resolve("client-ingame");
		Files.createDirectories(gameDir.resolve("config"));
		String initialOptions = "fov:0.5\nresourcePacks:[\"vanilla\"]\n";
		String initialIris = "shaderPack=(disabled)\nenableShaders=false\n";
		String initialSodium = "{\n  \"quality\": {\n    \"weather_quality\": \"FANCY\"\n  }\n}\n";
		Files.writeString(gameDir.resolve("options.txt"), initialOptions, StandardCharsets.UTF_8);
		Files.writeString(gameDir.resolve("config/iris.properties"), initialIris, StandardCharsets.UTF_8);
		Files.writeString(gameDir.resolve("config/sodium-options.json"), initialSodium, StandardCharsets.UTF_8);

		ClientStorage storage = ClientStorage.open(gameDir);
		byte[] optionsPatch = "resourcePacks:[\"...\",\"file/Pack.zip\"]\n".getBytes(StandardCharsets.UTF_8);
		byte[] irisPatch = "shaderPack=Complementary.zip\nenableShaders=true\n".getBytes(StandardCharsets.UTF_8);
		byte[] sodiumPatch = "{\"quality\":{\"weather_quality\":\"FAST\"}}\n".getBytes(StandardCharsets.UTF_8);
		storeCas(storage, optionsPatch);
		storeCas(storage, irisPatch);
		storeCas(storage, sodiumPatch);

		String packId = ModpackId.generate();
		GroupManifest manifest = new GroupManifest(
				packId, "InGame Merge", "5.0.0", "fabric", "0.16.0", "1.21.1", Map.of(),
				Map.of(
						"main",
						new GroupManifest.Group(
								"Main", "", "", GroupSelectionMode.REQUIRED, Set.of(), Set.of(),
								Map.of(
										"options.txt", groupFile(optionsPatch, true, true), "config/iris.properties",
										groupFile(irisPatch, false, true), "config/sodium-options.json",
										groupFile(sodiumPatch, true, true)))));
		PackDocument doc = new PackDocument(
				manifest, ContentTree.fromManifest(manifest).token(), GenerationStore.policySha1(manifest),
				Instant.parse("2026-12-20T00:00:00Z"),
				OwnershipLedger.materialize(OwnershipLedger.empty(packId), manifest), "");
		SelectedModpackTarget target = SelectedModpackTarget.prepareDefault(doc, ClientPlatform.LINUX);

		LoaderServices.setLiveReloaders(List.of(optionsOnlyReloader(new AtomicInteger())));
		try {
			// 1. In-game install: options.txt reloads live; iris.properties (enforced) and sodium-options.json (editable) do not.
			commitUpdate(storage, target, true);
			String mergedIris = Files.readString(gameDir.resolve("config/iris.properties"), StandardCharsets.UTF_8);
			String mergedSodium = Files
					.readString(gameDir.resolve("config/sodium-options.json"), StandardCharsets.UTF_8);
			assertTrue(mergedIris.contains("shaderPack=Complementary.zip"), mergedIris);
			assertTrue(mergedSodium.contains("FAST"), mergedSodium);

			// Running game exits: Iris & Sodium overwrite disk with their launch-time state; player also edited options.txt after live reload.
			Files.writeString(gameDir.resolve("config/iris.properties"), initialIris, StandardCharsets.UTF_8);
			Files.writeString(gameDir.resolve("config/sodium-options.json"), initialSodium, StandardCharsets.UTF_8);
			String playerEditedOptions = "fov:0.9\nresourcePacks:[\"vanilla\",\"file/Pack.zip\"]\n";
			Files.writeString(gameDir.resolve("options.txt"), playerEditedOptions, StandardCharsets.UTF_8);

			// Next boot settles session writes: non-reloaded merges are restored, live-reloaded options.txt stays the player's, and no overlay rows are polluted.
			InGameSession.settle(storage);
			assertEquals(
					mergedIris, Files.readString(gameDir.resolve("config/iris.properties"), StandardCharsets.UTF_8));
			assertEquals(
					mergedSodium,
					Files.readString(gameDir.resolve("config/sodium-options.json"), StandardCharsets.UTF_8));
			assertEquals(playerEditedOptions, Files.readString(gameDir.resolve("options.txt"), StandardCharsets.UTF_8));
			assertTrue(
					storage.overlaySnapshot(packId).rows().isEmpty(),
					"merged files must not record whole-file overlay rows during session settle");

			// 2. In-game removal reverts iris.properties; Iris overwrites disk with Complementary.zip on exit; next boot restores the revert.
			commitRemoval(storage, true);
			assertEquals(
					initialIris, Files.readString(gameDir.resolve("config/iris.properties"), StandardCharsets.UTF_8));
			Files.writeString(gameDir.resolve("config/iris.properties"), mergedIris, StandardCharsets.UTF_8);
			InGameSession.settle(storage);
			assertEquals(
					initialIris, Files.readString(gameDir.resolve("config/iris.properties"), StandardCharsets.UTF_8));
		} finally {
			LoaderServices.setLiveReloaders(List.of());
		}
	}

	static void storeCas(ClientStorage storage, byte[] bytes) throws Exception {
		ClientObjectStore.storeObject(storage, HashUtils.sha1(bytes), bytes);
	}

	static GroupManifest.GroupFile groupFile(byte[] bytes, boolean editable, boolean merge) {
		return new GroupManifest.GroupFile(bytes.length, editable, merge, HashUtils.sha1(bytes), null);
	}

	static void commitUpdate(ClientStorage storage, SelectedModpackTarget target) throws Exception {
		commitUpdate(storage, target, false);
	}

	static void commitUpdate(ClientStorage storage, SelectedModpackTarget target, boolean gameRunning)
			throws Exception {
		commitUpdate(storage, target, new UpdateCommit(storage).gameRunning(gameRunning));
	}

	static void commitUpdate(ClientStorage storage, SelectedModpackTarget target, UpdateCommit commits)
			throws Exception {
		ClientGenerationDiff.Result observed = ClientGenerationInventory
				.plan(storage, target, storage.clientConfig().current());
		observed = ClientGenerationReconcile.reconcile(storage, observed);
		ClientMergeResolver.Resolution merges = ClientMergeResolver.resolve(storage, target.flatTarget());
		UpdatePlan plan = UpdatePlanner.plan(observed.plannerInput(ExistingMods.NONE, merges.edits()));
		ClientMergeResolver.materializeToCas(storage, merges);
		UpdateTransaction tx = UpdateTransaction.create(
				plan, target, observed.overlay().digest(),
				new PlannedAgainst(
						observed.planInputs(),
						observed.installed() == null ? null : observed.installed().ownershipLedger,
						observed.pending().transactionId()));
		tx.setMergeReceiptChanges(merges.receiptPuts(), merges.receiptRemovals());
		commits.run(new UpdateCommit.Fresh(() -> new UpdateCommit.Built(tx, target), null)).requireApplied();
	}

	static void commitRemoval(ClientStorage storage) throws Exception {
		commitRemoval(storage, false);
	}

	static void commitRemoval(ClientStorage storage, boolean gameRunning) throws Exception {
		ClientGenerationDiff.Result observed = ClientGenerationInventory
				.removal(storage, storage.clientConfig().current());
		observed = ClientGenerationReconcile.reconcile(storage, observed);
		ClientMergeResolver.Resolution merges = ClientMergeResolver.resolve(storage, null);
		UpdatePlan plan = UpdatePlanner.planRemoval(observed.removalInput(merges.edits()));
		ClientMergeResolver.materializeToCas(storage, merges);
		ModpackJsons.ModpackContentFields installed = observed.installed();
		SelectionIntent prior = new ClientGenerationStore(storage).appliedSelection(installed.modpackId).orElse(null);
		UpdateTransaction tx = UpdateTransaction.createRemoval(
				plan, ClientPlatform.LINUX, prior, storage.overlayDigest(installed.modpackId), new PlannedAgainst(
						observed.planInputs(), installed.ownershipLedger, observed.pending().transactionId()));
		tx.setMergeReceiptChanges(merges.receiptPuts(), merges.receiptRemovals());
		new UpdateCommit(storage).gameRunning(gameRunning)
				.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(tx), null))
				.requireApplied();
	}

	static LiveReloader optionsOnlyReloader(AtomicInteger counter) {
		return new LiveReloader() {
			@Override
			public Phase phase() {
				return Phase.OPTIONS_AND_RESOURCES;
			}

			@Override
			public Set<String> claim(Path gameDirectory, Map<String, ChangeKind> changes) {
				return changes.containsKey("options.txt") ? Set.of("options.txt") : Set.of();
			}

			@Override
			public Set<String> reload(Path gameDirectory, Map<String, ChangeKind> changes) {
				if (!changes.containsKey("options.txt")) return Set.of();
				counter.incrementAndGet();
				return Set.of("options.txt");
			}
		};
	}
}
