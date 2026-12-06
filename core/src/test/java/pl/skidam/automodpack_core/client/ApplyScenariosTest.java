package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.HeldFiles;
import pl.skidam.automodpack_core.update.OfflineRepair;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.PlatformUtils;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * Cross-pack, dirty-instance and in-game transitions end to end through the real planner and commit: after every action
 * the game directory holds exactly what the active pack, the player's own files and the player's edits say, never what an
 * earlier pack left behind. Ownership, editable-state reconciliation, pinned repair and unowned local mods are the same
 * state seen from the other side and live here with it.
 */
class ApplyScenariosTest {
	private static final String F = "config/shared.toml";
	private static final String E = "config/editable.toml";
	private static final String G = "config/other.toml";

	@TempDir
	Path temporaryDirectory;

	private static Environment previousEnvironment;

	@BeforeAll
	static void installEnvironment() {
		previousEnvironment = TestEnvironment.swap("fabric", "1.20.1", "test", "0.16.0");
	}

	@AfterAll
	static void restoreEnvironment() {
		TestEnvironment.restore(previousEnvironment);
	}

	private enum Kind {
		PACK, NEXT, SWITCH, WRITE, DELETE, REMOVE, DEACTIVATE
	}

	private record Step(Kind kind, String id, Map<String, String> files, Set<String> editable, String path, String content) {}

	private record Row(String name, List<Step> steps, Map<String, String> expected) {}

	private static Step pack(String id, Map<String, String> files, String... editable) {
		return new Step(Kind.PACK, id, files, Set.of(editable), null, null);
	}

	private static Step next(Map<String, String> files, String... editable) {
		return new Step(Kind.NEXT, null, files, Set.of(editable), null, null);
	}

	private static Step switchTo(String id) {
		return new Step(Kind.SWITCH, id, Map.of(), Set.of(), null, null);
	}

	private static Step write(String path, String content) {
		return new Step(Kind.WRITE, null, Map.of(), Set.of(), path, content);
	}

	private static Step delete(String path) {
		return new Step(Kind.DELETE, null, Map.of(), Set.of(), path, null);
	}

	private static Step remove() {
		return new Step(Kind.REMOVE, null, Map.of(), Set.of(), null, null);
	}

	private static Step deactivate() {
		return new Step(Kind.DEACTIVATE, null, Map.of(), Set.of(), null, null);
	}

	private static Map<String, String> files(String... pairs) {
		Map<String, String> files = new LinkedHashMap<>();
		for (int index = 0; index < pairs.length; index += 2) files.put(pairs[index], pairs[index + 1]);
		return files;
	}

	private static Row row(String name, List<Step> steps, Map<String, String> expected) {
		return new Row(name, steps, expected);
	}

	static Stream<Row> rows() {
		return Stream.of(
				row("a file two earlier packs shipped is gone after switching to a third", List.of(pack("packaa1", files(F, "a")), pack("packbb1", files(F, "b")),
						pack("packcc1", files(G, "g"))), files(G, "g")),
				row("removing the second pack leaves no file of the first", List.of(pack("packaa1", files(F, "a")), pack("packbb1", files(F, "b")), remove()), files()),
				row("the player's original comes back after two packs held the path", List.of(write(F, "player"), pack("packaa1", files(F, "a")), pack("packbb1", files(F, "b")),
						pack("packcc1", files(G, "g"))), files(F, "player", G, "g")),
				row("a file the player made after removing a pack comes back when the reinstalled pack lets go",
						List.of(pack("packaa1", files(G, "g")), remove(), write(F, "player"), next(files(G, "g", F, "a")), remove()), files(F, "player")),
				row("the player's original comes back when the only pack lets go", List.of(write(F, "player"), pack("packaa1", files(F, "a")), pack("packbb1", files(G, "g"))),
						files(F, "player", G, "g")),
				row("an updated pack does not restore its own older bytes", List.of(pack("packaa1", files(F, "a1")), next(files(F, "a2")), pack("packbb1", files(G, "g"))),
						files(G, "g")),
				row("an edited editable file leaves with its pack and comes back with it",
						List.of(pack("packaa1", files(E, "a"), E), write(E, "edited"), pack("packbb1", files(G, "g")), switchTo("packaa1")), files(E, "edited")),
				row("an edited editable file gives way to the next pack's immutable version and comes back",
						List.of(pack("packaa1", files(E, "a"), E), write(E, "edited"), pack("packbb1", files(E, "b")), switchTo("packaa1")), files(E, "edited")),
				row("edits of the same path stay with their pack", List.of(pack("packaa1", files(E, "a"), E), write(E, "edited-in-a"), pack("packbb1", files(E, "b"), E),
						write(E, "edited-in-b"), switchTo("packaa1"), switchTo("packbb1")), files(E, "edited-in-b")),
				row("removal discards edits to the pack's editable copy", List.of(pack("packaa1", files(E, "a", F, "a"), E), write(E, "edited"), remove()), files()),
				row("removal restores the player's original over any edits", List.of(write(E, "player"), pack("packaa1", files(E, "a"), E), write(E, "edited"), remove()), files(E, "player")),
				row("the player's original survives remove, reinstall, update and remove", List.of(write(F, "player"), pack("packaa1", files(F, "a")), remove(), pack("packaa1", files(F, "a")),
						next(files(F, "a2")), next(files(F, "a3", G, "g")), remove()), files(F, "player")),
				row("the player's original survives switching through a pack that drops it and back",
						List.of(write(F, "player"), pack("packaa1", files(F, "a")), pack("packbb1", files(G, "g")), write(F, "player2"), switchTo("packaa1"), remove()), files(F, "player2")),
				row("a deleted editable file stays deleted across an unrelated update", List.of(pack("packaa1", files(E, "a", F, "f1"), E), delete(E), next(files(E, "a", F, "f2"), E)),
						files(F, "f2")),
				row("a drifted pack file is brought back in sync", List.of(pack("packaa1", files(F, "a")), write(F, "drift"), next(files(F, "a", G, "g"))), files(F, "a", G, "g")),
				row("an unrelated player file survives everything", List.of(write("config/mine.toml", "mine"), pack("packaa1", files(F, "a")), pack("packbb1", files(G, "g")), remove()),
						files("config/mine.toml", "mine")),
				row("the player's original comes back when the pack is removed", List.of(write(F, "player"), pack("packaa1", files(F, "a")), remove()), files(F, "player")),
				row("identical bytes two packs shipped are gone after switching to a third", List.of(pack("packaa1", files(F, "same")), pack("packbb1", files(F, "same")),
						pack("packcc1", files(G, "g"))), files(G, "g")),
				row("an editable file turned immutable gets the pack version", List.of(pack("packaa1", files(E, "a"), E), write(E, "edited"), next(files(E, "a"))), files(E, "a")),
				row("an immutable file turned editable keeps later edits", List.of(pack("packaa1", files(E, "a")), next(files(E, "a"), E), write(E, "edited"), next(files(E, "a", G, "g"), E)),
						files(E, "edited", G, "g")),
				row("a removal of an editable file stays with its pack", List.of(pack("packaa1", files(E, "a"), E), delete(E), pack("packbb1", files(E, "b"), E), switchTo("packaa1")), files()),
				row("edits after a server replacement are kept", List.of(pack("packaa1", files(E, "a1"), E), write(E, "edit-1"), next(files(E, "a2"), E), write(E, "edit-2"),
						next(files(E, "a2", G, "g"), E)), files(E, "edit-2", G, "g")),
				row("an update dropping an edited editable file deletes it", List.of(pack("packaa1", files(E, "a", F, "f"), E), write(E, "edited"), next(files(F, "f"))), files(F, "f")),
				row("an update dropping a path does not give the player's file back now or on removal",
						List.of(write(E, "player e"), write(F, "player f"), pack("packaa1", files(E, "a", F, "f", G, "g"), E), write(E, "edited"), next(files(G, "g")), remove()), files()),
				row("a path the pack dropped and ships again leaves nothing on removal",
						List.of(write(E, "player"), pack("packaa1", files(E, "a", G, "g"), E), next(files(G, "g")), next(files(E, "a3", G, "g"), E), remove()), files()),
				row("a moved pack file leaves its old path", List.of(pack("packaa1", files(F, "f")), next(files("config/sub/shared.toml", "f"))), files("config/sub/shared.toml", "f")),
				row("switching away from an edited editable file gives the player's own file back",
						List.of(write(E, "player"), pack("packaa1", files(E, "a"), E), write(E, "edited"), pack("packbb1", files(G, "g"))), files(E, "player", G, "g")),
				row("first install over a player's editable file takes the pack version and removal restores the player's",
						List.of(write(E, "player"), pack("packaa1", files(E, "a"), E), remove()), files(E, "player")),
				row("the player's editable file comes back after switching to another editable pack and removing it",
						List.of(write(E, "player"), pack("packaa1", files(E, "a"), E), pack("packbb1", files(E, "b"), E), remove()), files(E, "player")),
				row("the player's editable file comes back after switching away and back and removing",
						List.of(write(E, "player"), pack("packaa1", files(E, "a"), E), pack("packbb1", files(E, "b"), E), switchTo("packaa1"), remove()), files(E, "player")),
				row("the player's editable file comes back when switching to a pack without it and stays through its removal",
						List.of(write(E, "player"), pack("packaa1", files(E, "a"), E), pack("packbb1", files(G, "g")), remove()), files(E, "player")),
				row("the player's editable file comes back after several updates of the pack",
						List.of(write(E, "player"), pack("packaa1", files(E, "a1"), E), next(files(E, "a2"), E), next(files(E, "a3", G, "g"), E), remove()), files(E, "player")),
				row("removal after switches restores the player's file over edits made in the pack",
						List.of(write(E, "player"), pack("packaa1", files(E, "a"), E), write(E, "edited"), pack("packbb1", files(E, "b"), E), switchTo("packaa1"), remove()), files(E, "player")),
				row("edits made while deactivated come back when the pack is deactivated again",
						List.of(write(F, "player"), pack("packaa1", files(F, "a")), deactivate(), write(F, "edited"), switchTo("packaa1"), deactivate()), files(F, "edited")),
				row("the player's original comes back after switching away and back then removing",
						List.of(write(F, "player"), pack("packaa1", files(F, "a")), pack("packbb1", files(F, "b")), switchTo("packaa1"), remove()), files(F, "player")),
				row("edits made while unmanaged come back after a switch and removal",
						List.of(write(F, "player"), pack("packaa1", files(F, "a")), deactivate(), write(F, "edited"), pack("packbb1", files(G, "g")), pack("packcc1", files(F, "c")), remove()),
						files(F, "edited")),
				row("an original the player deleted while deactivated stays gone",
						List.of(write(F, "player"), pack("packaa1", files(F, "a")), deactivate(), delete(F), switchTo("packaa1"), deactivate()), files()),
				row("a file only the pack had is gone on deactivation", List.of(pack("packaa1", files(F, "a")), deactivate()), files()));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("rows")
	void transition(Row row) throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget last = null;
		for (Step step : row.steps()) {
			switch (step.kind()) {
				case PACK -> last = client.apply(client.pack(step.id(), step.files(), step.editable().toArray(String[]::new)));
				case NEXT -> last = client.apply(client.next(last, step.files(), step.editable()));
				case SWITCH -> last = client.apply(client.target(step.id()));
				case WRITE -> client.write(step.path(), step.content());
				case DELETE -> client.delete(step.path());
				case REMOVE -> client.remove();
				case DEACTIVATE -> client.deactivate();
			}
		}
		assertEquals(row.expected(), client.tree(), row.name());
	}

	/** A Linux-only pack may ship two names that differ only in case; equal bytes make both rows one store object, not one file. */
	@Test
	void twoCaseDistinctPackFilesWithEqualBytesStayTwoFilesAcrossAnUpdate() throws Exception {
		Assumptions.assumeTrue(ClientPlatform.LINUX.equals(ClientPlatform.current()));
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		Files.createDirectories(client.storage.gamePath("config"));
		Assumptions.assumeFalse(Files.exists(client.storage.gamePath("CONFIG")), "needs a case-sensitive filesystem");
		SelectedModpackTarget first = linuxOnlyGeneration(client.storage, null, files("config/Dup.toml", "x", "config/dup.toml", "x"), 0);
		client.apply(first);
		assertEquals("x", client.read("config/Dup.toml"));
		assertEquals("x", client.read("config/dup.toml"));

		client.apply(linuxOnlyGeneration(client.storage, first, files("config/Dup.toml", "x", "config/dup.toml", "x", G, "g"), 1));

		assertEquals("x", client.read("config/Dup.toml"));
		assertEquals("x", client.read("config/dup.toml"));
		assertEquals("g", client.read(G));
	}

	/** The Linux-only shape the validator demands for two names that differ only in case. */
	private static SelectedModpackTarget linuxOnlyGeneration(ClientStorage storage, SelectedModpackTarget parent, Map<String, String> fileContents, int version) throws Exception {
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
		for (var entry : fileContents.entrySet()) {
			byte[] content = entry.getValue().getBytes(StandardCharsets.UTF_8);
			ClientObjectStore.storeObject(storage, HashUtils.sha1(content), content);
			groupFiles.put(entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(content.length), false, HashUtils.sha1(content), "0"));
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
		PackDocument document = parent == null ? TestPacks.document(manifest) : TestPacks.document(manifest, parent.document().ownershipLedger(), TestPacks.CREATED.plusSeconds(version));
		TestPacks.stageGeneration(storage, document);
		SelectionIntent intent = SelectionIntent.ofEnabled(Set.of("main", "linux"));
		return SelectedModpackTarget.prepare(document, parent == null ? null : intent, intent, ClientPlatform.current());
	}

	@Test
	void aDirectoryAtAPackPathRefusesThePlanAndChangesNothing() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		Files.createDirectories(client.storage.gamePath(F).resolve("inside"));

		IOException refused = assertThrows(IOException.class, () -> client.apply(client.pack("packaa1", files(F, "a", G, "g"))));

		assertTrue(refused.getMessage().startsWith("Pack path is taken by a directory") && refused.getMessage().endsWith("shared.toml"), refused.getMessage());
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

		IOException refused = assertThrows(IOException.class, () -> client.apply(client.pack("packaa1", files(F, "a", G, "g"))));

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

		IOException refused = assertThrows(IOException.class, () -> client.apply(client.pack("packaa1", files(F, "a"))));

		assertTrue(refused.getMessage().startsWith("Pack path contains a symbolic link"), refused.getMessage());
		try (var left = Files.list(shared)) {
			assertEquals(0, left.count());
		}
		assertNull(client.storage.readActiveState());
	}

	@Test
	void aSymbolicallyLinkedGameDirectorySyncs() throws Exception {
		Files.createSymbolicLink(temporaryDirectory.resolve("game"), Files.createDirectories(temporaryDirectory.resolve("real-game")));
		ClientScenario client = ClientScenario.open(temporaryDirectory);

		client.apply(client.pack("packaa1", files(F, "a")));

		assertEquals("a", client.read(F));
	}

	/** An original whose bytes the store no longer has cannot be given back, so the pack's copy stays rather than leaving nothing. */
	@Test
	void anOriginalMissingFromTheStoreLeavesThePacksCopy() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(F, "player");
		client.apply(client.pack("packaa1", files(F, "a")));
		ImmutableFiles.deleteIfExists(client.storage.objectFile(HashUtils.sha1("player".getBytes(StandardCharsets.UTF_8))));

		client.remove();

		assertEquals("a", client.read(F));
	}

	/** A relocated mods directory is the player's own root: a junction there must install like a real directory. */
	@Test
	void aJunctionedModsDirectoryIsATrustedPlayerRoot() throws Exception {
		Assumptions.assumeTrue(PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS, "junctions are a Windows reparse-point feature");
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path relocated = Files.createDirectories(temporaryDirectory.resolve("relocated-mods"));
		assertEquals(0, TestDataRoot.mklinkJunction(game.resolve("mods"), relocated), "mklink /J should succeed without elevation");
		ClientScenario client = ClientScenario.open(temporaryDirectory);

		SelectedModpackTarget first = client.pack("packmo1", files("mods/alpha.jar", "alpha"), "mods/alpha.jar");
		client.apply(first);
		assertEquals("alpha", Files.readString(relocated.resolve("alpha.jar")));

		client.apply(client.next(first, files("mods/alpha.jar", "alpha two"), "mods/alpha.jar"));
		assertEquals("alpha two", Files.readString(relocated.resolve("alpha.jar")), "an update through the relocated directory keeps working");
	}

	/** Trusting the mods root must not trust what is inside it: an inner junction is still refused. */
	@Test
	void anInnerJunctionInsideTheModsDirectoryIsRefused() throws Exception {
		Assumptions.assumeTrue(PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS, "junctions are a Windows reparse-point feature");
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path relocated = Files.createDirectories(temporaryDirectory.resolve("relocated-mods"));
		assertEquals(0, TestDataRoot.mklinkJunction(game.resolve("mods"), relocated), "mklink /J should succeed without elevation");
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Files.writeString(outside.resolve("nested.jar"), "outside");
		assertEquals(0, TestDataRoot.mklinkJunction(relocated.resolve("nested"), outside), "mklink /J should succeed without elevation");
		ClientScenario client = ClientScenario.open(temporaryDirectory);

		IOException refused = assertThrows(IOException.class, () -> client.apply(client.pack("packmo2", files("mods/nested/nested.jar", "nested"), "mods/nested/nested.jar")));

		assertTrue(refused.getMessage().contains("symbolic link"), refused.getMessage());
		assertEquals("outside", Files.readString(outside.resolve("nested.jar")), "the refused plan never writes through the inner junction");
	}

	// --- group selection is leaving and re-claiming a path ---

	private record GroupSpec(boolean required, Set<String> platforms, Map<String, String> files, Set<String> editable) {}

	private static GroupSpec group(boolean required, Set<String> platforms, Map<String, String> files, String... editable) {
		return new GroupSpec(required, platforms, files, Set.of(editable));
	}

	@Test
	void deselectingTheGroupGivesThePlayersFileBack() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(F, "player");
		SelectedModpackTarget both = grouped(client.storage, null, Map.of("main", group(true, Set.of(), files(G, "g")), "extra", group(false, Set.of(), files(F, "a"))), 0,
				Set.of("main", "extra"));
		client.apply(both);
		assertEquals("a", client.read(F));

		client.apply(grouped(client.storage, both, Map.of("main", group(true, Set.of(), files(G, "g")), "extra", group(false, Set.of(), files(F, "a"))), 1, Set.of("main")));

		assertEquals("player", client.read(F));
	}

	@Test
	void deselectingTheGroupInTheUpdateThatRespellsThePathGivesThePlayersFileBack() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		String lower = "config/respell.toml";
		String upper = "config/Respell.toml";
		client.write(lower, "player");
		SelectedModpackTarget both = grouped(client.storage, null,
				Map.of("main", group(true, Set.of(), files(G, "g")), "extra", group(false, Set.of(), files(lower, "a"))), 0, Set.of("main", "extra"));
		client.apply(both);
		assertEquals("a", client.read(lower));

		client.apply(grouped(client.storage, both, Map.of("main", group(true, Set.of(), files(G, "g")), "extra", group(false, Set.of(), files(upper, "a"))), 1, Set.of("main")));

		assertEquals("player", client.read(lower), "leaving the group must give the original back whatever the server now calls the path");
	}

	@Test
	void deselectingTheGroupGivesThePlayersFileBackOverEdits() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(E, "player");
		SelectedModpackTarget both = grouped(client.storage, null,
				Map.of("main", group(true, Set.of(), files(G, "g")), "extra", group(false, Set.of(), files(E, "a"), E)), 0, Set.of("main", "extra"));
		client.apply(both);
		client.write(E, "edited");

		client.apply(grouped(client.storage, both, Map.of("main", group(true, Set.of(), files(G, "g")), "extra", group(false, Set.of(), files(E, "a"), E)), 1, Set.of("main")));

		assertEquals("player", client.read(E));
	}

	@Test
	void aPathTheServerMovesIntoAnUnpickedGroupIsDeletedAndStaysGoneOnRemoval() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(F, "player");
		SelectedModpackTarget first = grouped(client.storage, null, Map.of("main", group(true, Set.of(), files(G, "g", F, "a"))), 0, Set.of("main"));
		client.apply(first);
		assertEquals("a", client.read(F));

		client.apply(grouped(client.storage, first, Map.of("main", group(true, Set.of(), files(G, "g")), "extra", group(false, Set.of(), files(F, "a"))), 1, Set.of("main")));
		assertNull(client.read(F));

		client.remove();
		assertNull(client.read(F));
	}

	@Test
	void reselectingAGroupAndDeselectingAgainGivesBackTheLatestOriginal() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write(F, "player");
		Map<String, GroupSpec> groups = Map.of("main", group(true, Set.of(), files(G, "g")), "extra", group(false, Set.of(), files(F, "a")));
		SelectedModpackTarget both = grouped(client.storage, null, groups, 0, Set.of("main", "extra"));
		client.apply(both);
		SelectedModpackTarget main = grouped(client.storage, both, groups, 1, Set.of("main"));
		client.apply(main);
		client.write(F, "edited");
		SelectedModpackTarget again = grouped(client.storage, main, groups, 2, Set.of("main", "extra"));
		client.apply(again);
		assertEquals("a", client.read(F));

		client.apply(grouped(client.storage, again, groups, 3, Set.of("main")));

		assertEquals("edited", client.read(F));
	}

	@Test
	void reselectingAGroupReviewsTheNewSelectionsUnverifiedJars() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		Map<String, GroupSpec> groups = Map.of("main", group(true, Set.of(), files(G, "g")), "extra", group(false, Set.of(), files("mods/extra.jar", "jar")));
		SelectedModpackTarget mainOnly = grouped(client.storage, null, groups, 0, Set.of("main"));
		try (ModpackApply apply = ModpackApply.open(mainOnly, client.storage, null, null, null, false, TestEnvironment.noopLoader())) {
			assertEquals(List.of(), apply.sources().unverifiedSelectedJarPaths());
			apply.reselectTarget(SelectionIntent.ofEnabled(Set.of("main", "extra")));
			assertEquals(List.of("mods/extra.jar"), apply.sources().unverifiedSelectedJarPaths());
		}
	}

	private static SelectedModpackTarget grouped(ClientStorage storage, SelectedModpackTarget parent, Map<String, GroupSpec> groups, int version, Set<String> requested) throws Exception {
		Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> groupFields = new LinkedHashMap<>();
		for (var groupEntry : groups.entrySet()) {
			Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
			for (var entry : groupEntry.getValue().files().entrySet()) {
				byte[] content = entry.getValue().getBytes(StandardCharsets.UTF_8);
				ClientObjectStore.storeObject(storage, HashUtils.sha1(content), content);
				groupFiles.put(entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(content.length),
						groupEntry.getValue().editable().contains(entry.getKey()), HashUtils.sha1(content), "0"));
			}
			ModpackJsons.CompleteModpackContentFields.ModpackGroupFields fields = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
			fields.selection = groupEntry.getValue().required() ? GroupSelectionMode.REQUIRED : GroupSelectionMode.OPTIONAL;
			fields.compatiblePlatforms = groupEntry.getValue().platforms();
			fields.files = groupFiles;
			groupFields.put(groupEntry.getKey(), fields);
		}
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "packaa1";
		fields.modpackName = "packaa1";
		fields.loader = "";
		fields.loaderVersion = "";
		fields.mcVersion = "";
		fields.groups = groupFields;
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		PackDocument document = parent == null ? TestPacks.document(manifest) : TestPacks.document(manifest, parent.document().ownershipLedger(), TestPacks.CREATED.plusSeconds(version));
		TestPacks.stageGeneration(storage, document);
		SelectionIntent intent = SelectionIntent.ofEnabled(requested);
		return SelectedModpackTarget.prepare(document, parent == null ? null : parent.selection().intent(), intent, ClientPlatform.current());
	}

	// --- a client's own generation: what it must leave out ---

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

	// --- the pack-change review only asks about the local mods the switch leaves behind ---

	@Test
	void aPackChangeListsLocalJarsItWouldLeaveBesideTheNewPack() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		byte[] local = "local-mod".getBytes(StandardCharsets.UTF_8);
		Files.write(client.storage.gamePath("mods/local.jar"), local);
		ClientObjectStore.storeObject(client.storage, HashUtils.sha1(local), local);

		PackDocument installed = TestPacks.document(TestPacks.manifest("installed", "config/installed.txt", "installed"));
		storeContent(client.storage, "installed");
		TestPacks.stageGeneration(client.storage, installed);
		client.storage.writeActiveState(installed);
		client.storage.selections().put(installed.manifest().modpackId(), SelectionIntent.ofEnabled(Set.of("main")));

		GroupManifest replacementManifest = pack("def5678", "config/replacement.txt", "replacement");
		PackDocument replacement = PackDocument.create(replacementManifest, TestPacks.policySha1(replacementManifest), TestPacks.CREATED, null);
		storeContent(client.storage, "replacement");
		TestPacks.stageGeneration(client.storage, replacement);

		try (FileCache cache = FileCache.open(client.storage.fileCacheFile()); ModFileCache modCache = ModFileCache.open(client.storage.modCacheFile())) {
			SelectedModpackTarget target = SelectedModpackTarget.prepare(replacement, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
			ApplyPlan.PreparedPlan switchPlan = TestApplyPath.plan(client.storage, target, ExistingMods.NONE, client.loader, "fabric", cache, modCache, false);
			assertEquals(List.of("mods/local.jar"), List.copyOf(switchPlan.unownedLocalMods().keySet()));

			SelectedModpackTarget samePack = SelectedModpackTarget.prepare(installed, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
			ApplyPlan.PreparedPlan updatePlan = TestApplyPath.plan(client.storage, samePack, ExistingMods.NONE, client.loader, "fabric", cache, modCache, false);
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
		GroupManifest.Group group = new GroupManifest.Group("", modpackId, "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of(path, file));
		return new GroupManifest(modpackId, modpackId, "", "", "", "", Map.of(), Map.of("main", group));
	}

	// --- pinned jars are the player's escape hatch from repair ---

	@Test
	void pinnedJarsSurviveRepairWhileUnpinnedStaleJarsAreArchived() throws Exception {
		ClientStorage storage = TestDataRoot.openWithMods(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		byte[] kept = "kept".getBytes(StandardCharsets.UTF_8);
		byte[] pinnedDeleted = jar("sodium");
		byte[] staleDeleted = jar("oldlib");
		Map<String, byte[]> earlier = new LinkedHashMap<>();
		earlier.put("config/kept.toml", kept);
		earlier.put("mods/sodium.jar", pinnedDeleted);
		earlier.put("mods/oldlib.jar", staleDeleted);
		OwnershipLedger parent = TestPacks.document(manifest(earlier)).ownershipLedger();
		PackDocument document = TestPacks.document(manifest(Map.of("config/kept.toml", kept)), parent, TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.current());
		storage.selections().put(document.manifest().modpackId(), target.selection().intent());
		storage.writeActiveState(document);
		write(storage.activePath("config/kept.toml"), kept);
		write(storage.gamePath("config/kept.toml"), kept);
		Path pinnedTombstoned = write(storage.gamePath("mods/sodium.jar"), pinnedDeleted);
		Path pinnedUnowned = write(storage.gamePath("mods/journeymap.jar"), jar("journeymap"));
		Path stale = write(storage.gamePath("mods/oldlib.jar"), staleDeleted);
		Path unpinned = write(storage.gamePath("mods/other.jar"), jar("other"));
		ClientConfigJsons.ClientConfigFieldsV3 config = new ClientConfigJsons.ClientConfigFieldsV3().withPinnedModIds(List.of("sodium", "journeymap"));
		TomlConfigs.save(storage.clientConfigFile(), config, ClientConfigJsons.ClientConfigFieldsV3.class, ClientConfigJsons.ClientConfigFieldsV3::new);
		ClientOfflineRepair repair = new ClientOfflineRepair(storage, request -> {}, temporaryDirectory.resolve("automodpack.jar"));

		OfflineRepair.Prepared before = repair.inspect();
		OfflineRepair.Receipt receipt = repair.apply(before, Set.of(), Set.copyOf(before.unownedModPaths()));

		assertEquals(List.of("mods/oldlib.jar", "mods/other.jar"), before.unownedModPaths());
		assertEquals(2, receipt.archivedUnownedMods());
		assertTrue(Files.exists(pinnedTombstoned), "a pinned jar the pack once shipped and deleted stays");
		assertTrue(Files.exists(pinnedUnowned), "a pinned unowned jar stays with the archive box on");
		assertFalse(Files.exists(stale));
		assertFalse(Files.exists(unpinned));
		assertTrue(Files.exists(storage.objectFile(HashUtils.sha1(staleDeleted))), "archived jars stay recoverable");
	}

	private static byte[] jar(String modId) throws Exception {
		Path file = Files.createTempFile("mod-", ".jar");
		try (OutputStream output = Files.newOutputStream(file); JarOutputStream jar = new JarOutputStream(output)) {
			jar.putNextEntry(new JarEntry("fabric.mod.json"));
			jar.write(("{\"schemaVersion\":1,\"id\":\"" + modId + "\",\"version\":\"1.0.0\"}").getBytes(StandardCharsets.UTF_8));
			jar.closeEntry();
		}
		byte[] bytes = Files.readAllBytes(file);
		Files.delete(file);
		return bytes;
	}

	private static GroupManifest manifest(Map<String, byte[]> contents) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		fields.modpackName = "Test";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
		contents.forEach((path, bytes) -> files.put(path, new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(bytes.length), false, HashUtils.sha1(bytes), "0")));
		group.files = files;
		fields.groups = Map.of("main", group);
		return GroupManifestValidator.validate(fields);
	}

	private static Path write(Path path, byte[] bytes) throws Exception {
		Files.createDirectories(path.getParent());
		return Files.write(path, bytes);
	}

	// --- reconciliation after an apply: edits and removals are the player's, pack drift is reset ---

	private static final String PACK_ID = "abc1234";
	private static final String EDITABLE_PATH = "config/settings.json";

	@Test
	void removedEditableFileStaysDeletedUntilThePackReplacesIt() throws Exception {
		ClientStorage storage = TestDataRoot.openWithMods(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		SelectedModpackTarget packTarget = install(storage, true);
		reconcile(storage, packTarget);
		assertEquals(List.of(EDITABLE_PATH), storage.readOverlayState(PACK_ID).deletedPaths);

		reconcile(storage, packTarget);
		assertEquals(List.of(EDITABLE_PATH), storage.readOverlayState(PACK_ID).deletedPaths);
		reconcile(storage, replaced(storage));
		assertTrue(storage.readOverlayState(PACK_ID).deletedPaths.isEmpty());
		assertFalse(Files.exists(storage.gamePath(EDITABLE_PATH)));
	}

	@Test
	void editedEditableFileIsCapturedAsOverlay() throws Exception {
		ClientStorage storage = TestDataRoot.openWithMods(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		SelectedModpackTarget packTarget = install(storage, true);
		byte[] edited = "player-edit".getBytes(StandardCharsets.UTF_8);
		write(storage.gamePath(EDITABLE_PATH), edited);
		reconcile(storage, packTarget);

		assertTrue(storage.readOverlayState(PACK_ID).deletedPaths.isEmpty());
		assertArrayEquals(edited, Files.readAllBytes(storage.overlayFile(PACK_ID, EDITABLE_PATH)));
		assertArrayEquals(edited, Files.readAllBytes(storage.gamePath(EDITABLE_PATH)));
	}

	@Test
	void reconciliationDropsTombstonesThePackNoLongerShipsAsEditable() throws Exception {
		ClientStorage storage = TestDataRoot.openWithMods(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		SelectedModpackTarget packTarget = install(storage, true);
		storage.writeOverlayState(PACK_ID, Set.of(EDITABLE_PATH, "config/removed-long-ago.toml"));
		reconcile(storage, packTarget);
		assertEquals(List.of(EDITABLE_PATH), storage.readOverlayState(PACK_ID).deletedPaths);
	}

	@Test
	void aPackOwnedFileAModRewroteAfterItsUpdateIsResetWhileAnEditableOneIsKept() throws Exception {
		ClientStorage storage = TestDataRoot.openWithMods(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		SelectedModpackTarget packTarget = install(storage, false);
		byte[] rewrite = "rewritten-by-mod".getBytes(StandardCharsets.UTF_8);
		write(storage.gamePath(EDITABLE_PATH), rewrite);
		reconcile(storage, packTarget);
		assertArrayEquals("server-default".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(storage.gamePath(EDITABLE_PATH)));
		assertTrue(Files.isRegularFile(storage.objectFile(HashUtils.sha1(rewrite))), "the rewrite is kept in the object store for history");

		ClientStorage editable = TestDataRoot.openWithMods(temporaryDirectory.resolve("editable-game"), temporaryDirectory.resolve("editable-data"));
		SelectedModpackTarget editableTarget = install(editable, true);
		write(editable.gamePath(EDITABLE_PATH), rewrite);
		reconcile(editable, editableTarget);
		assertArrayEquals(rewrite, Files.readAllBytes(editable.gamePath(EDITABLE_PATH)));
		assertArrayEquals(rewrite, Files.readAllBytes(editable.overlayFile(PACK_ID, EDITABLE_PATH)));
	}

	private static void reconcile(ClientStorage storage, SelectedModpackTarget target) throws Exception {
		try (FileCache cache = FileCache.open(storage.fileCacheFile()); ModFileCache mods = ModFileCache.open(storage.modCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(target, storage.clientConfig().current(), ClientGenerationDiff.Scope.PLAN), cache, mods, request -> {});
			ClientGenerationDiff.reconcile(storage, observed, cache);
		}
	}

	private static SelectedModpackTarget replaced(ClientStorage storage) throws Exception {
		byte[] replaced = "server-replaced".getBytes(StandardCharsets.UTF_8);
		ClientObjectStore.storeObject(storage, HashUtils.sha1(replaced), replaced);
		ModpackJsons.CompleteModpackContentFields fields = editableFields(replaced, true);
		PackDocument document = TestPacks.document(GroupManifestValidator.validate(fields));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
	}

	private static SelectedModpackTarget install(ClientStorage storage, boolean editable) throws Exception {
		byte[] packBytes = "server-default".getBytes(StandardCharsets.UTF_8);
		ClientObjectStore.storeObject(storage, HashUtils.sha1(packBytes), packBytes);
		ModpackJsons.CompleteModpackContentFields fields = editableFields(packBytes, editable);
		PackDocument document = TestPacks.document(GroupManifestValidator.validate(fields));
		TestPacks.stageGeneration(storage, document);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		storage.selections().put(document.manifest().modpackId(), target.selection().intent());
		storage.writeActiveState(document);
		return target;
	}

	private static ModpackJsons.CompleteModpackContentFields editableFields(byte[] content, boolean editable) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK_ID;
		fields.modpackName = "Test";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
		files.put(EDITABLE_PATH, new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(content.length), editable, HashUtils.sha1(content), "0"));
		group.files = files;
		fields.groups = Map.of("main", group);
		return fields;
	}

	// --- stacked in-game actions on a running game that holds pack files ---

	private static final String PACK = "abc1234";
	private static final String MANAGED = "config/managed.toml";
	private static final String KEPT = "config/kept.toml";
	private static final String DROPPED = "config/dropped.toml";
	private static final String ADDED = "config/added.toml";
	private static final String FABRIC = "net.fabricmc.fabric-loader";
	private static final String INSTALLED_LOADER = "0.16.0";

	@ParameterizedTest
	@ValueSource(ints = {2, 3})
	void stackedUpdatesConvergeOnTheLatestTarget(int actions) throws Exception {
		HeldInstance instance = install(temporaryDirectory);
		SelectedModpackTarget latest = instance.installed();
		for (int action = 1; action <= actions; action++) {
			latest = generation(instance.storage(), latest, action, INSTALLED_LOADER);
			assertHeld(instance, instance.update(latest));
			assertArrayEquals(bytes(KEPT, action), Files.readAllBytes(instance.storage().gamePath(KEPT)), "what is not held lands in-game");
		}

		instance.restart();

		assertArrayEquals(bytes(MANAGED, actions), Files.readAllBytes(instance.storage().gamePath(MANAGED)));
		assertArrayEquals(bytes(KEPT, actions), Files.readAllBytes(instance.storage().gamePath(KEPT)));
		assertFalse(Files.exists(instance.storage().gamePath(DROPPED)), "the first update's delete is never left behind");
		assertEquals(latest.packTarget().contentToken(), instance.storage().readActiveState().contentToken);
	}

	@Test
	void aFileAddedWhileAnotherWasHeldIsGoneOnceAStackedUpdateDropsIt() throws Exception {
		HeldInstance instance = install(temporaryDirectory);
		SelectedModpackTarget added = generation(instance.storage(), instance.installed(), 1, INSTALLED_LOADER, ADDED);
		assertHeld(instance, instance.update(added));
		assertArrayEquals(bytes(ADDED, 1), Files.readAllBytes(instance.storage().gamePath(ADDED)), "the added file lands in-game");
		SelectedModpackTarget dropped = generation(instance.storage(), added, 2, INSTALLED_LOADER);
		assertHeld(instance, instance.update(dropped));

		instance.restart();

		assertFalse(Files.exists(instance.storage().gamePath(ADDED)));
		assertArrayEquals(bytes(MANAGED, 2), Files.readAllBytes(instance.storage().gamePath(MANAGED)));
		assertEquals(dropped.packTarget().contentToken(), instance.storage().readActiveState().contentToken);
	}

	@ParameterizedTest
	@ValueSource(ints = {2, 3})
	void aRemovalStackedOnUpdatesRemovesEverythingTheyOwed(int actions) throws Exception {
		HeldInstance instance = install(temporaryDirectory);
		SelectedModpackTarget latest = instance.installed();
		for (int action = 1; action < actions; action++) {
			latest = generation(instance.storage(), latest, action, "0.16." + (4 + action));
			assertHeld(instance, instance.update(latest));
		}
		assertInstanceOf(UpdateCommit.Deferred.class, instance.remove());

		instance.restart();

		for (String path : List.of(MANAGED, KEPT, DROPPED)) assertFalse(Files.exists(instance.storage().gamePath(path)), path);
		assertNull(instance.storage().readActiveState());
		assertEquals("0.16." + (3 + actions), instance.launcherVersion(FABRIC));
	}

	@ParameterizedTest
	@CsvSource({"0.16.5 0.16.5, 0.16.5", "0.16.5 0.17.0, 0.17.0", "0.16.5 - 0.17.0, 0.17.0", "0.16.5 -, 0.16.5", "0.16.5 remove, 0.16.5", "0.16.5 - remove, 0.16.5", "0.16.5 @1.21.1, 0.16.5",
			"0.16.5 @1.21.1 remove, 0.16.5"})
	void stackedUpdatesEndOnTheLastLoaderSwitch(String actions, String loader) throws Exception {
		List<String> steps = Arrays.asList(actions.split(" "));
		assertEquals(loader, endLoader(install(temporaryDirectory.resolve("finished")).unheld(), steps, false), "every action finished in-game");
		assertEquals(loader, endLoader(install(temporaryDirectory.resolve("held")), steps, true), "every action stayed owed until the restart");
	}

	private static String endLoader(HeldInstance instance, List<String> steps, boolean held) throws Exception {
		SelectedModpackTarget latest = instance.installed();
		for (int action = 1; action <= steps.size(); action++) {
			String step = steps.get(action - 1);
			UpdateCommit.Outcome outcome;
			if (step.equals("remove")) {
				outcome = instance.remove();
			} else {
				latest = generation(instance.storage(), latest, action, step.equals("-") ? null : step);
				outcome = instance.update(latest);
			}
			assertEquals(held ? UpdateCommit.Deferred.class : UpdateCommit.Applied.class, outcome.getClass(), String.valueOf(outcome));
			if (held) assertEquals(INSTALLED_LOADER, instance.launcherVersion(FABRIC), "the switch waits for the held files");
		}
		if (held) assertTrue(instance.restart().scannedFilesChanged(), "a switch landing at boot relaunches the game");
		return instance.launcherVersion(FABRIC);
	}

	@ParameterizedTest
	@ValueSource(strings = {"remove", "-"})
	void anOfflineActionCarriesAnOwedSwitchOnAsPlanned(String step) throws Exception {
		HeldInstance instance = install(temporaryDirectory);
		SelectedModpackTarget switching = generation(instance.storage(), instance.installed(), 1, "0.16.5@1.21.4");
		assertHeld(instance, instance.update(switching));
		HeldInstance offline = instance.offline();

		assertInstanceOf(UpdateCommit.Deferred.class, step.equals("remove") ? offline.remove() : offline.update(generation(instance.storage(), switching, 2, null)));
		instance.restart();

		assertEquals("0.16.5", instance.launcherVersion(FABRIC));
		assertEquals("1.21.4", instance.launcherVersion("net.minecraft"));
		assertEquals(step.equals("remove"), instance.storage().readActiveState() == null);
	}

	@Test
	void aReplayThatStopsAfterChangingScannedFilesNamesThem() throws Exception {
		HeldInstance instance = install(temporaryDirectory, "mods/a.txt", "mods/old.txt", "mods/z.txt");
		assertHeld(instance, instance.update(generation(instance.storage(), instance.installed(), 1, INSTALLED_LOADER, "mods/a.txt", "mods/z.txt")));
		Path blocker = instance.storage().gamePath("mods/z.txt");
		Files.delete(blocker);
		Files.createDirectories(blocker.resolve("inside"));

		UpdateCommit boot = new UpdateCommit(instance.storage());
		assertInstanceOf(UpdateCommit.Deferred.class, boot.run(new UpdateCommit.Recover(null)));

		assertEquals(List.of("wrote mods/a.txt", "deleted mods/old.txt"), boot.scannedChanges());
		assertTrue(Files.exists(instance.storage().transactionFile()), "the started journal stays owed");
	}

	@Test
	void aStartedApplyNoReplayCanFinishStaysOwedUntilTheNextSyncConverges() throws Exception {
		HeldInstance instance = install(temporaryDirectory);
		SelectedModpackTarget first = generation(instance.storage(), instance.installed(), 1, INSTALLED_LOADER);
		assertHeld(instance, instance.update(first));
		ImmutableFiles.deleteIfExists(instance.storage().objectFile(HashUtils.sha1(bytes(MANAGED, 1))));

		for (int boot = 0; boot < 2; boot++) {
			assertFalse(new BootRecovery(instance.storage(), TestEnvironment.noopLoader()).recover().bootAsIs(), "the boot goes on to sync");
			assertTrue(Files.exists(instance.storage().transactionFile()), "the started journal stays owed");
		}
		assertArrayEquals(bytes(KEPT, 1), Files.readAllBytes(instance.storage().gamePath(KEPT)));

		SelectedModpackTarget second = generation(instance.storage(), first, 2, INSTALLED_LOADER);
		assertInstanceOf(UpdateCommit.Applied.class, instance.unheld().update(second));

		assertArrayEquals(bytes(MANAGED, 2), Files.readAllBytes(instance.storage().gamePath(MANAGED)));
		assertArrayEquals(bytes(KEPT, 2), Files.readAllBytes(instance.storage().gamePath(KEPT)));
		assertFalse(Files.exists(instance.storage().gamePath(DROPPED)));
		assertFalse(Files.exists(instance.storage().transactionFile()));
		assertEquals(second.packTarget().contentToken(), instance.storage().readActiveState().contentToken);
	}

	@Test
	void aSwitchWhoseLauncherVanishedAfterTheGateFinishesOnceItIsBack() throws Exception {
		HeldInstance instance = install(temporaryDirectory);
		SelectedModpackTarget switching = generation(instance.storage(), instance.installed(), 1, "0.16.5");
		assertHeld(instance, instance.update(switching));
		byte[] launcher = Files.readAllBytes(mmcPack(instance.storage()));
		Files.delete(mmcPack(instance.storage()));

		for (int boot = 0; boot < 2; boot++) {
			assertFalse(new BootRecovery(instance.storage(), TestEnvironment.noopLoader()).recover().bootAsIs());
			assertTrue(Files.exists(instance.storage().transactionFile()), "the started journal stays owed");
		}
		assertArrayEquals(bytes(MANAGED, 1), Files.readAllBytes(instance.storage().gamePath(MANAGED)), "the files landed");
		assertEquals(instance.installed().packTarget().contentToken(), instance.storage().readActiveState().contentToken, "but the update did not finalize");

		Files.write(mmcPack(instance.storage()), launcher);
		assertTrue(instance.restart().scannedFilesChanged());

		assertEquals("0.16.5", instance.launcherVersion(FABRIC));
		assertEquals(switching.packTarget().contentToken(), instance.storage().readActiveState().contentToken);
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void aSwitchWhoseLauncherIsUnusableBeforeTheFirstWriteTouchesNothing(boolean deleted) throws Exception {
		HeldInstance instance = install(temporaryDirectory).unheld();
		UpdateTransaction switching = instance.plan(generation(instance.storage(), instance.installed(), 1, "0.16.5"));
		if (deleted) Files.delete(mmcPack(instance.storage()));
		else Files.writeString(mmcPack(instance.storage()), "{");

		UpdateCommit.Outcome outcome = instance.inGame().run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(switching), null));

		assertInstanceOf(UpdateCommit.ReplanRequired.class, outcome, String.valueOf(outcome));
		for (String path : List.of(MANAGED, KEPT, DROPPED)) assertArrayEquals(bytes(path, 0), Files.readAllBytes(instance.storage().gamePath(path)), path);
		assertEquals(instance.installed().packTarget().contentToken(), instance.storage().readActiveState().contentToken);
	}

	private static void assertHeld(HeldInstance instance, UpdateCommit.Outcome outcome) throws Exception {
		assertInstanceOf(UpdateCommit.Deferred.class, outcome, String.valueOf(outcome));
		assertArrayEquals(bytes(MANAGED, 0), Files.readAllBytes(instance.storage().gamePath(MANAGED)), "the held file never moved");
		assertArrayEquals(bytes(DROPPED, 0), Files.readAllBytes(instance.storage().gamePath(DROPPED)), "the held file never moved");
	}

	private record HeldInstance(ClientScenario scenario, BiPredicate<String, String> launcherVersionKnown, UpdateCommit inGame, SelectedModpackTarget installed) {
		ClientStorage storage() {
			return scenario.storage;
		}

		UpdateCommit.Outcome update(SelectedModpackTarget target) throws Exception {
			UpdateTransaction transaction = plan(target);
			return inGame.run(new UpdateCommit.Fresh(() -> new UpdateCommit.Built(transaction, target), null));
		}

		UpdateTransaction plan(SelectedModpackTarget target) throws Exception {
			storage().selections().put(PACK, target.selection().intent());
			try (FileCache cache = FileCache.open(storage().fileCacheFile()); ModFileCache mods = ModFileCache.open(storage().modCacheFile())) {
				ApplyPlan.PreparedPlan prepared = TestApplyPath.plan(storage(), target, ExistingMods.NONE, scenario.loader, "fabric", cache, mods, true, launcherVersionKnown);
				return UpdateTransaction.create(prepared.plan(), target, prepared.overlayDigest(), prepared.plannedAgainst());
			}
		}

		HeldInstance unheld() {
			return new HeldInstance(scenario, launcherVersionKnown, new UpdateCommit(storage()), installed);
		}

		UpdateCommit.Outcome remove() throws Exception {
			UpdateTransaction transaction;
			try (FileCache cache = FileCache.open(storage().fileCacheFile())) {
				ApplyPlan.Removal prepared = TestApplyPath.removal(storage(), scenario.loader, "fabric", cache);
				storage().selections().remove(PACK);
				transaction = UpdateTransaction.createRemoval(prepared.plan(), ClientPlatform.current(), prepared.expectedPriorIntent(), storage().overlayDigest(PACK), prepared.plannedAgainst());
			}
			return inGame.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(transaction), null));
		}

		UpdateCommit.Applied restart() throws Exception {
			UpdateCommit boot = new UpdateCommit(storage());
			UpdateCommit.Outcome outcome = boot.run(new UpdateCommit.Recover(cause -> {
				throw new AssertionError("a started journal never replans: " + cause.message());
			}));
			assertInstanceOf(UpdateCommit.Applied.class, outcome, String.valueOf(outcome));
			assertFalse(Files.exists(storage().transactionFile()));
			assertFalse(Files.exists(storage().legacyIncomingDirectory()));
			assertFalse(Files.exists(storage().legacyBackupDirectory()));
			assertInstanceOf(UpdateCommit.Idle.class, boot.run(new UpdateCommit.Recover(null)));
			return (UpdateCommit.Applied) outcome;
		}

		String launcherVersion(String uid) throws Exception {
			for (JsonElement component : JsonParser.parseString(Files.readString(mmcPack(storage()))).getAsJsonObject().getAsJsonArray("components")) {
				JsonObject object = component.getAsJsonObject();
				if (object.get("uid").getAsString().equals(uid)) return object.get("version").getAsString();
			}
			return null;
		}

		HeldInstance offline() {
			return new HeldInstance(scenario, (uid, version) -> {
				throw new AssertionError("no network: " + uid + " " + version);
			}, inGame, installed);
		}
	}

	private static HeldInstance install(Path root, String... extra) throws Exception {
		ClientScenario scenario = ClientScenario.open(root);
		Files.writeString(mmcPack(scenario.storage), "{\"formatVersion\":1,\"components\":[{\"uid\":\"net.minecraft\",\"version\":\"1.21.1\"},{\"uid\":\"" + FABRIC + "\",\"version\":\""
				+ INSTALLED_LOADER + "\",\"cachedVersion\":\"" + INSTALLED_LOADER + "\"}]}");
		BiPredicate<String, String> versionKnown = (uid, version) -> true;
		SelectedModpackTarget installed = generation(scenario.storage, null, 0, INSTALLED_LOADER, extra);
		HeldInstance outOfGame = new HeldInstance(scenario, versionKnown, new UpdateCommit(scenario.storage), installed);
		assertInstanceOf(UpdateCommit.Applied.class, outOfGame.update(installed));
		Set<Path> held = Set.of(scenario.storage.gamePath(MANAGED), scenario.storage.gamePath(DROPPED));
		return new HeldInstance(scenario, versionKnown, HeldFiles.inGame(scenario.storage, path -> held.contains(path) || path.startsWith(scenario.storage.modsDirectory())), installed);
	}

	private static Path mmcPack(ClientStorage storage) {
		return storage.gameDirectory().toAbsolutePath().getParent().resolve("mmc-pack.json");
	}

	private static byte[] bytes(String path, int version) {
		return (path + " v" + version).getBytes(StandardCharsets.UTF_8);
	}

	private static SelectedModpackTarget generation(ClientStorage storage, SelectedModpackTarget parent, int version, String versions, String... extra) throws Exception {
		List<String> paths = new ArrayList<>(List.of(MANAGED, KEPT));
		paths.addAll(List.of(extra));
		if (version == 0) paths.add(DROPPED);
		Map<String, String> files = new LinkedHashMap<>();
		for (String path : paths) files.put(path, new String(bytes(path, version), StandardCharsets.UTF_8));
		String[] parts = versions == null ? new String[]{"", ""} : (versions.contains("@") ? versions : versions + "@1.21.1").split("@", -1);
		return TestPacks.generation(storage, PACK, versions == null ? "" : "fabric", parts[0], parts[1], files, Set.of(), parent, TestPacks.CREATED.plusSeconds(version));
	}
}
