package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.F;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.G;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.files;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.StateHistory.CleanUpChoice;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.PlatformUtils;

/** Plan refusals that protect the player's filesystem: directories, symbolic links, junctions and case-distinct paths. */
class ApplyPathSafetyTest {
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

	/** A Linux-only pack may ship two names that differ only in case; equal bytes make both rows one store object, not one file. */
	@Test
	void twoCaseDistinctPackFilesWithEqualBytesStayTwoFilesAcrossAnUpdate() throws Exception {
		Assumptions.assumeTrue(ClientPlatform.LINUX.equals(ClientPlatform.current()));
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		Files.createDirectories(client.storage.gamePath("config"));
		Assumptions.assumeFalse(Files.exists(client.storage.gamePath("CONFIG")), "needs a case-sensitive filesystem");
		SelectedModpackTarget first = linuxOnlyGeneration(
				client.storage, null, files("config/Dup.toml", "x", "config/dup.toml", "x"), 0);
		client.apply(first);
		assertEquals("x", client.read("config/Dup.toml"));
		assertEquals("x", client.read("config/dup.toml"));

		client.apply(
				linuxOnlyGeneration(
						client.storage, first, files("config/Dup.toml", "x", "config/dup.toml", "x", G, "g"), 1));

		assertEquals("x", client.read("config/Dup.toml"));
		assertEquals("x", client.read("config/dup.toml"));
		assertEquals("g", client.read(G));
	}

	/** The Linux-only shape the validator demands for two names that differ only in case. */
	private static SelectedModpackTarget linuxOnlyGeneration(
			ClientStorage storage,
			SelectedModpackTarget parent,
			Map<String, String> fileContents,
			int version) throws Exception {
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
		for (var entry : fileContents.entrySet()) {
			byte[] content = entry.getValue().getBytes(StandardCharsets.UTF_8);
			ClientObjectStore.storeObject(storage, HashUtils.sha1(content), content);
			groupFiles.put(
					entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
							String.valueOf(content.length), false, HashUtils.sha1(content), "0"));
		}
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "packaa1";
		fields.modpackName = "packaa1";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields main = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		main.selection = GroupSelectionMode.REQUIRED;
		main.files = Map.of();
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields linux = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		linux.selection = GroupSelectionMode.RECOMMENDED;
		linux.compatiblePlatforms = Set.of(ClientPlatform.LINUX.id());
		linux.files = groupFiles;
		fields.groups = Map.of("main", main, "linux", linux);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		PackDocument document = parent == null ? TestPacks.document(manifest)
				: TestPacks.document(
						manifest, parent.document().ownershipLedger(), TestPacks.CREATED.plusSeconds(version));
		TestPacks.stageGeneration(storage, document);
		SelectionIntent intent = SelectionIntent.ofEnabled(Set.of("main", "linux"));
		return SelectedModpackTarget
				.prepare(document, parent == null ? null : intent, intent, ClientPlatform.current());
	}

	@Test
	void aDirectoryAtAPackPathRefusesThePlanAndChangesNothing() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		Files.createDirectories(client.storage.gamePath(F).resolve("inside"));

		IOException refused = assertThrows(
				IOException.class, () -> client.apply(client.pack("packaa1", files(F, "a", G, "g"))));

		assertTrue(
				refused.getMessage().startsWith("Pack path is taken by a directory")
						&& refused.getMessage().endsWith("shared.toml"),
				refused.getMessage());
		assertTrue(Files.isDirectory(client.storage.gamePath(F).resolve("inside")));
		assertNull(client.read(G));
		assertNull(client.storage.readActiveState());
	}

	@Test
	void aSymbolicLinkAtAPackPathRefusesThePlanAndLeavesItsTargetAlone() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		Path elsewhere = Files.writeString(temporaryDirectory.resolve("dotfiles.toml"), "mine");
		Files.createDirectories(client.storage.gamePath("config"));
		Files.createSymbolicLink(client.storage.gamePath(F), elsewhere);

		IOException refused = assertThrows(
				IOException.class, () -> client.apply(client.pack("packaa1", files(F, "a", G, "g"))));

		assertTrue(refused.getMessage().startsWith("Pack path contains a symbolic link"), refused.getMessage());
		assertTrue(Files.isSymbolicLink(client.storage.gamePath(F)));
		assertEquals("mine", Files.readString(elsewhere));
		assertNull(client.read(G));
	}

	@Test
	void aSymbolicallyLinkedPackDirectoryRefusesThePlanAndLeavesItsTargetAlone() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		Path shared = Files.createDirectories(temporaryDirectory.resolve("shared-config"));
		Files.createSymbolicLink(client.storage.gamePath("config"), shared);

		IOException refused = assertThrows(
				IOException.class, () -> client.apply(client.pack("packaa1", files(F, "a"))));

		assertTrue(refused.getMessage().startsWith("Pack path contains a symbolic link"), refused.getMessage());
		try (var left = Files.list(shared)) {
			assertEquals(0, left.count());
		}
		assertNull(client.storage.readActiveState());
	}

	@Test
	void aSymbolicallyLinkedGameDirectorySyncs() throws Exception {
		Files.createSymbolicLink(
				temporaryDirectory.resolve("game"), Files.createDirectories(temporaryDirectory.resolve("real-game")));
		ClientScenario client = ClientScenario.open(temporaryDirectory);

		client.apply(client.pack("packaa1", files(F, "a")));

		assertEquals("a", client.read(F));
	}

	/** The replaced original is the player's, not history: however little of the timeline is kept, a removal still gives it back. */
	@Test
	void anOriginalComesBackAfterTheSnapshotsBeforeThePackAreForgotten() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(F, "player");
		SelectedModpackTarget first = client.pack("packaa1", files(F, "a"));
		client.apply(first);
		client.apply(client.next(first, files(F, "b")));

		StateHistory.cleanUp(
				client.storage, new CleanUpChoice(ClientStateJournal.open(client.storage).head().seq(), Set.of()));
		assertEquals(1, ClientStateJournal.open(client.storage).entries().size());
		client.remove();

		assertEquals("player", client.read(F));
	}

	/** An original whose bytes the store no longer has cannot be given back, so the pack's copy stays rather than leaving nothing. */
	@Test
	void anOriginalMissingFromTheStoreLeavesThePacksCopy() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(F, "player");
		client.apply(client.pack("packaa1", files(F, "a")));
		ImmutableFiles
				.deleteIfExists(client.storage.objectFile(HashUtils.sha1("player".getBytes(StandardCharsets.UTF_8))));

		client.remove();

		assertEquals("a", client.read(F));
	}

	/** A relocated mods directory is the player's own root: a junction there must install like a real directory. */
	@Test
	void aJunctionedModsDirectoryIsATrustedPlayerRoot() throws Exception {
		Assumptions.assumeTrue(
				PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS,
				"junctions are a Windows reparse-point feature");
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path relocated = Files.createDirectories(temporaryDirectory.resolve("relocated-mods"));
		assertEquals(
				0, TestDataRoot.mklinkJunction(game.resolve("mods"), relocated),
				"mklink /J should succeed without elevation");
		ClientScenario client = ClientScenario.open(temporaryDirectory);

		SelectedModpackTarget first = client.pack("packmo1", files("mods/alpha.jar", "alpha"), "mods/alpha.jar");
		client.apply(first);
		assertEquals("alpha", Files.readString(relocated.resolve("alpha.jar")));

		client.apply(client.next(first, files("mods/alpha.jar", "alpha two"), "mods/alpha.jar"));
		assertEquals(
				"alpha two", Files.readString(relocated.resolve("alpha.jar")),
				"an update through the relocated directory keeps working");
	}

	/** Trusting the mods root must not trust what is inside it: an inner junction is still refused. */
	@Test
	void anInnerJunctionInsideTheModsDirectoryIsRefused() throws Exception {
		Assumptions.assumeTrue(
				PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS,
				"junctions are a Windows reparse-point feature");
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path relocated = Files.createDirectories(temporaryDirectory.resolve("relocated-mods"));
		assertEquals(
				0, TestDataRoot.mklinkJunction(game.resolve("mods"), relocated),
				"mklink /J should succeed without elevation");
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Files.writeString(outside.resolve("nested.jar"), "outside");
		assertEquals(
				0, TestDataRoot.mklinkJunction(relocated.resolve("nested"), outside),
				"mklink /J should succeed without elevation");
		ClientScenario client = ClientScenario.open(temporaryDirectory);

		IOException refused = assertThrows(
				IOException.class, () -> client.apply(
						client.pack("packmo2", files("mods/nested/nested.jar", "nested"), "mods/nested/nested.jar")));

		assertTrue(refused.getMessage().contains("symbolic link"), refused.getMessage());
		assertEquals(
				"outside", Files.readString(outside.resolve("nested.jar")),
				"the refused plan never writes through the inner junction");
	}
}
