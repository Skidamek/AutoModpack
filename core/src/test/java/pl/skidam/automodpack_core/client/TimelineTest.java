package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.FreeableFile;
import pl.skidam.automodpack_core.update.InstanceChanges;
import pl.skidam.automodpack_core.update.StateRecorder;
import pl.skidam.automodpack_core.update.StateRestore;
import pl.skidam.automodpack_core.update.StorageCleanUp;
import pl.skidam.automodpack_core.update.StorageCleanUp.CleanUpChoice;
import pl.skidam.automodpack_core.update.Timeline;
import pl.skidam.automodpack_core.update.TimelinePoint;
import pl.skidam.automodpack_core.utils.HashUtils;

/** What the timeline screen says about a player's life with packs and their own mods. */
class TimelineTest {
	@TempDir
	Path temporaryDirectory;

	private Environment previousEnvironment;

	@BeforeEach
	void fabricClient() {
		previousEnvironment = TestEnvironment
				.swap(EnvironmentType.CLIENT, ModPlatform.FABRIC, "fabric", "1.21.1", "0.16.10", "test", null);
	}

	@AfterEach
	void restoreEnvironment() {
		TestEnvironment.restore(previousEnvironment);
	}

	@Test
	void rowsNameWhatThePlayerAndThePackChanged() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		mod(client, "sodium-1.jar", "sodium", "Sodium", "1");
		client.apply(client.pack("packaa1", Map.of("config/pack.txt", "a", "resourcepacks/pack.zip", "zip")));

		List<TimelinePoint> points = timeline(client);
		assertEquals(List.of(Kind.INSTALL, Kind.LIVE), kinds(points));
		TimelinePoint before = points.get(1);
		assertTrue(before.start());
		assertTrue(before.beforeInstall());
		assertEquals(new InstanceChanges(List.of("Sodium"), List.of(), List.of(), List.of(), List.of()), before.made());
		assertEquals(
				new InstanceChanges(
						List.of(), List.of(), List.of(), List.of("config/pack.txt"), List.of("resourcepacks/pack.zip")),
				points.get(0).made());

		mod(client, "jade.jar", "jade", "Jade", "1");
		mod(client, "MouseTweaks.jar", "mousetweaks", "Mouse Tweaks", "1");
		points = timeline(client);
		assertEquals(List.of("Jade", "Mouse Tweaks"), points.get(0).made().modsAdded());
		assertFalse(points.get(0).beforeInstall());
		assertEquals(Timeline.Restorability.CURRENT, points.get(0).view().restorability());
		assertEquals(List.of("Jade", "Mouse Tweaks"), points.get(1).goingBack().modsRemoved());

		client.delete("mods/sodium-1.jar");
		mod(client, "sodium-2.jar", "sodium", "Sodium", "2");
		points = timeline(client);
		assertEquals(4, points.size());
		assertEquals(
				new InstanceChanges(List.of(), List.of("Sodium"), List.of(), List.of(), List.of()),
				points.get(0).made());

		client.restore(points.get(1).view().snapshot().seq());
		assertTrue(client.exists("mods/sodium-1.jar"));
		assertFalse(client.exists("mods/sodium-2.jar"));
		points = timeline(client);
		assertEquals(4, points.size());
		assertEquals(Timeline.Restorability.CURRENT, points.get(1).view().restorability());
	}

	/** The point before the update never looked at the player's file, so it says nothing about it. */
	@Test
	void goingBackBeforeAPackTookOverThePlayersFileGivesItBack() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write("config/own.txt", "mine");
		var first = client.apply(client.pack("packaa1", Map.of("config/pack.txt", "a")));
		client.apply(
				client.next(first, Map.of("config/pack.txt", "b", "config/own.txt", "theirs", "config/new.txt", "n")));
		List<TimelinePoint> before = timeline(client);

		TimelinePoint install = before.get(1);
		assertEquals(Kind.INSTALL, install.event().kind());
		for (long seq : List.of(install.event().seq(), install.view().snapshot().seq())) {
			client.restore(before.get(0).view().snapshot().seq());
			client.restore(seq);
			assertEquals(Map.of("config/own.txt", "mine", "config/pack.txt", "a"), client.tree());
			List<TimelinePoint> after = timeline(client);
			assertEquals(events(before), events(after));
			assertEquals(Timeline.Restorability.CURRENT, after.get(1).view().restorability());
		}
	}

	private static List<Long> events(List<TimelinePoint> points) {
		return points.stream().map(point -> point.event().seq()).toList();
	}

	/** Playing on from an old point never forks or drops the timeline: the new point goes on top and says where it started. */
	@Test
	void playingOnAfterGoingBackKeepsEveryPoint() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		mod(client, "sodium.jar", "sodium", "Sodium", "1");
		client.apply(client.pack("packaa1", Map.of("config/pack.txt", "a")));
		mod(client, "jade.jar", "jade", "Jade", "1");
		List<TimelinePoint> before = timeline(client);
		assertEquals(List.of(Kind.LIVE, Kind.INSTALL, Kind.LIVE), kinds(before));

		client.restore(before.get(2).view().snapshot().seq());
		client.apply(client.pack("packbb2", Map.of("config/other.txt", "b")));

		List<TimelinePoint> points = timeline(client);
		assertEquals(4, points.size());
		assertEquals(seqs(before), seqs(points.subList(1, 4)));
		TimelinePoint other = points.get(0);
		assertEquals("packbb2", other.event().modpackId());
		assertEquals(Timeline.Restorability.CURRENT, other.view().restorability());
		assertEquals(
				new InstanceChanges(List.of(), List.of(), List.of(), List.of("config/other.txt"), List.of()),
				other.made());
		assertEquals(before.get(2).event().seq(), other.wentBackTo().seq());
		assertNull(points.get(1).wentBackTo());

		mod(client, "zoom.jar", "zoom", "Zoom", "1");
		assertNull(timeline(client).get(0).wentBackTo(), "it follows the point below it");

		client.restore(before.get(0).view().snapshot().seq());
		assertEquals("a", client.read("config/pack.txt"));
		assertTrue(client.exists("mods/jade.jar"));
		assertFalse(client.exists("config/other.txt"));
		assertFalse(client.exists("mods/zoom.jar"));
	}

	/** Windows and most macOS disks resolve both spellings to one file, so the newer name must not be deleted as a second file. */
	@Test
	void goingBackKeepsAFileThatOnlyChangedItsLetterCase() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		var first = client.apply(client.pack("packaa1", Map.of("config/Pack.txt", "a", "mods/Pack.jar", "jar a")));
		mod(client, "Jade.jar", "jade", "Jade", "1");
		long before = timeline(client).get(0).view().snapshot().seq();
		client.apply(client.next(first, Map.of("config/pack.txt", "b", "mods/pack.jar", "jar b")));
		Files.move(client.storage.gamePath("mods/Jade.jar"), client.storage.gamePath("mods/jade.jar"));
		long after = timeline(client).get(0).view().snapshot().seq();

		client.restore(before);
		assertEquals("a", client.read("config/Pack.txt"));
		assertEquals("jar a", Files.readString(client.storage.activePath("mods/Pack.jar")));
		assertTrue(client.exists("mods/Jade.jar"));

		client.restore(after);
		assertEquals("b", client.read("config/pack.txt"));
		assertEquals("jar b", Files.readString(client.storage.activePath("mods/pack.jar")));
		assertTrue(client.exists("mods/jade.jar"));
		for (TimelinePoint point : timeline(client)) {
			List<String> files = point.view()
					.snapshot()
					.tree()
					.files()
					.stream()
					.map(file -> file.root() + " " + PathFold.key(file.path()))
					.toList();
			assertEquals(Set.copyOf(files).size(), files.size(), "one file is recorded under one name: " + files);
		}
	}

	/** The pack's jar keeps its bytes, so only the name on the disk says whether the update landed. */
	@Test
	void anUpdateThatOnlyRespellsAModLandsUnderTheNewName() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		var first = client.apply(client.pack("packaa1", Map.of("mods/Pack.jar", "jar", "mods/Old.jar", "old")));
		client.apply(client.next(first, Map.of("mods/pack.jar", "jar", "mods/old.jar", "new")));

		try (Stream<Path> mods = Files.list(client.storage.activePath("mods"))) {
			assertEquals(
					Set.of("pack.jar", "old.jar"),
					mods.map(mod -> mod.getFileName().toString()).collect(Collectors.toSet()));
		}
		assertEquals("new", Files.readString(client.storage.activePath("mods/old.jar")));
	}

	/** After Forget older nothing says what came before, so the one row left says what the game holds. */
	@Test
	void theOldestRowSaysWhatItHolds() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.apply(client.pack("packaa1", Map.of("config/pack.txt", "a")));
		mod(client, "jade.jar", "jade", "Jade", "1");
		StorageCleanUp.cleanUp(client.storage, new CleanUpChoice(timeline(client).get(0).event().seq(), Set.of()));

		List<TimelinePoint> points = timeline(client);
		assertEquals(1, points.size());
		assertTrue(points.get(0).start());
		assertEquals(List.of("Jade"), points.get(0).made().modsAdded());
		assertEquals(List.of("config/pack.txt"), points.get(0).made().configs());
	}

	/** The player sees what Clean up deletes, by mod id when nothing else names a jar, and can keep a copy of any of it. */
	@Test
	void whatCleanUpDeletesCanBeSavedFirst() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.apply(client.pack("packaa1", Map.of("config/pack.txt", "a")));
		byte[] jar = modJar("sodium", "Sodium", "1");
		for (byte[] orphan : List.of(jar, "loose".getBytes(StandardCharsets.UTF_8))) {
			Path object = client.storage.objectFile(HashUtils.sha1(orphan));
			Files.createDirectories(object.getParent());
			Files.write(object, orphan);
		}

		List<FreeableFile> files = StorageCleanUp.cleanUpFiles(client.storage, CleanUpChoice.ONLY_UNNEEDED);
		assertEquals(
				Set.of("unknown/sodium.jar", "unknown/" + HashUtils.sha1("loose".getBytes(StandardCharsets.UTF_8))),
				Set.copyOf(files.stream().map(FreeableFile::path).toList()));

		FreeableFile sodium = files.stream().filter(file -> file.path().endsWith(".jar")).findFirst().orElseThrow();
		Path saved = StateRestore.saveFileCopy(client.storage, sodium);
		StorageCleanUp.cleanUp(client.storage, CleanUpChoice.ONLY_UNNEEDED);
		assertFalse(Files.exists(client.storage.objectFile(sodium.sha1())));
		assertTrue(saved.startsWith(client.storage.recoveredDirectory()));
		assertArrayEquals(jar, Files.readAllBytes(saved));
	}

	private static List<TimelinePoint> timeline(ClientScenario client) throws Exception {
		StateRecorder.recordNow(client.storage);
		return Timeline.points(client.storage);
	}

	private static List<Long> seqs(List<TimelinePoint> points) {
		return points.stream().map(point -> point.event().seq()).toList();
	}

	private static List<Kind> kinds(List<TimelinePoint> points) {
		return points.stream().map(point -> point.event().kind()).toList();
	}

	private static void mod(ClientScenario client, String file, String id, String name, String version)
			throws Exception {
		Files.createDirectories(client.storage.modsDirectory());
		Files.write(client.storage.gamePath("mods/" + file), modJar(id, name, version));
	}

	private static byte[] modJar(String id, String name, String version) throws Exception {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream jar = new ZipOutputStream(bytes)) {
			jar.putNextEntry(new ZipEntry("fabric.mod.json"));
			jar.write(
					("{\"schemaVersion\":1,\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"version\":\"" + version
							+ "\"}").getBytes(StandardCharsets.UTF_8));
			jar.closeEntry();
		}
		return bytes.toByteArray();
	}
}
