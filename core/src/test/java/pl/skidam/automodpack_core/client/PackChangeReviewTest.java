package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.update.ActivePointer;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The pack-change review only asks about the local mods the switch leaves behind. */
class PackChangeReviewTest {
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
	void aPackChangeListsLocalJarsItWouldLeaveBesideTheNewPack() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		byte[] local = "local-mod".getBytes(StandardCharsets.UTF_8);
		Files.write(client.storage.gamePath("mods/local.jar"), local);
		ClientObjectStore.storeObject(client.storage, HashUtils.sha1(local), local);

		PackDocument installed = TestPacks
				.document(TestPacks.manifest("installed", "config/installed.txt", "installed"));
		storeContent(client.storage, "installed");
		TestPacks.stageGeneration(client.storage, installed);
		client.storage.writeActiveState(new ActivePointer(installed, null));
		client.storage.selections().put(installed.manifest().modpackId(), SelectionIntent.ofEnabled(Set.of("main")));

		GroupManifest replacementManifest = pack("def5678", "config/replacement.txt", "replacement");
		PackDocument replacement = PackDocument
				.create(replacementManifest, TestPacks.policySha1(replacementManifest), TestPacks.CREATED, null);
		storeContent(client.storage, "replacement");
		TestPacks.stageGeneration(client.storage, replacement);

		try (FileCache cache = new FileCache(client.storage.fileCacheFile());
				ModFileCache modCache = new ModFileCache(client.storage.modCacheFile())) {
			SelectedModpackTarget target = SelectedModpackTarget
					.prepare(replacement, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
			ApplyPlan.PreparedPlan switchPlan = TestApplyPath
					.plan(client.storage, target, ExistingMods.NONE, client.loader, "fabric", cache, modCache, false);
			assertEquals(List.of("mods/local.jar"), List.copyOf(switchPlan.unownedLocalMods().keySet()));

			SelectedModpackTarget samePack = SelectedModpackTarget
					.prepare(installed, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
			ApplyPlan.PreparedPlan updatePlan = TestApplyPath
					.plan(client.storage, samePack, ExistingMods.NONE, client.loader, "fabric", cache, modCache, false);
			assertTrue(updatePlan.unownedLocalMods().isEmpty());
		}
	}

	private static void storeContent(ClientStorage storage, String content) throws Exception {
		byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
		ClientObjectStore.storeObject(storage, HashUtils.sha1(bytes), bytes);
	}

	private static GroupManifest pack(String modpackId, String path, String content) {
		byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
		GroupManifest.GroupFile file = new GroupManifest.GroupFile(bytes.length, false, HashUtils.sha1(bytes), null);
		GroupManifest.Group group = new GroupManifest.Group(
				"", modpackId, "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of(path, file));
		return new GroupManifest(modpackId, modpackId, "", "", "", "", Map.of(), Map.of("main", group));
	}
}
