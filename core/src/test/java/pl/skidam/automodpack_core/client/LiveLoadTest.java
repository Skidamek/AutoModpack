package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePlan.Content;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

class LiveLoadTest {
	private static final String OLD_SODIUM = "1111111111111111111111111111111111111111";
	private static final String NEW_SODIUM = "2222222222222222222222222222222222222222";
	private static final String ZOOMIFY = "3333333333333333333333333333333333333333";
	private static final String LOADER_SERVICE = "4444444444444444444444444444444444444444";
	private static final String CONFIG = "5555555555555555555555555555555555555555";

	@TempDir
	Path objects;

	@AfterEach
	void forgetTheGame() {
		RunningMods.reset();
	}

	private final Map<String, JarFacts> facts = new HashMap<>();
	private final Set<String> shadowedIds = new HashSet<>();

	@Test
	void aJarReplacedByTheSameModIsAnUpdateNotAnOff() throws IOException {
		mod(OLD_SODIUM, "sodium", Set.of());
		mod(NEW_SODIUM, "sodium", Set.of());

		LiveLoad.ModChange change = change(
				new FileEdit(Root.PROJECTION, "mods/sodium-0.5.jar", content(OLD_SODIUM), null),
				new FileEdit(Root.PROJECTION, "mods/sodium-0.6.jar", null, content(NEW_SODIUM)));

		assertEquals(List.of(), change.off());
		assertEquals(List.of(objects.resolve(NEW_SODIUM)), change.jars(), "the new bytes come from the object store");
		assertEquals("", change.refusal());
	}

	@Test
	void aJarMovedToAnotherPathChangesNothingInTheGame() throws IOException {
		mod(ZOOMIFY, "zoomify", Set.of());

		LiveLoad.ModChange change = change(
				new FileEdit(Root.PROJECTION, "mods/zoomify.jar", content(ZOOMIFY), null),
				new FileEdit(Root.PROJECTION, "mods/client/zoomify.jar", null, content(ZOOMIFY)));

		assertTrue(change.empty(), "Hotwire refuses a jar it already runs, so a move must not reach it");
	}

	@Test
	void aDroppedModGoesOffAndConfigsAreNotMods() throws IOException {
		mod(ZOOMIFY, "zoomify", Set.of());

		LiveLoad.ModChange change = change(
				new FileEdit(Root.PROJECTION, "mods/zoomify.jar", content(ZOOMIFY), null),
				new FileEdit(Root.GAME_DIR, "config/zoomify.json", null, content(CONFIG)));

		assertEquals(List.of("zoomify"), change.off());
		assertEquals(List.of(), change.jars());
	}

	@Test
	void aLoaderServiceJarIsStillPassedToHotwire() throws IOException {
		mod(LOADER_SERVICE, "connector", Set.of("cpw.mods.modlauncher.api.ITransformationService"));

		LiveLoad.ModChange change = change(
				new FileEdit(Root.PROJECTION, "mods/connector.jar", null, content(LOADER_SERVICE)));

		assertEquals("", change.refusal(), "no local rule replaces Hotwire's own blockers");
		assertEquals(List.of(objects.resolve(LOADER_SERVICE)), change.jars());
	}

	@Test
	void aStandardModsFolderJarIsLeftToTheRestartPolicy() throws IOException {
		mod(ZOOMIFY, "zoomify", Set.of());

		LiveLoad.ModChange change = change(new FileEdit(Root.GAME_DIR, "mods/zoomify.jar", null, content(ZOOMIFY)));

		assertTrue(change.empty());
		assertTrue(change.handledPaths().isEmpty());
	}

	@Test
	void anIncomingJarMissingFromTheObjectStoreCannotGoLive() {
		LiveLoad.ModChange change = change(new FileEdit(Root.PROJECTION, "mods/zoomify.jar", null, content(ZOOMIFY)));

		assertEquals("mods/zoomify.jar", change.refusal());
		assertTrue(change.jars().isEmpty());
	}

	@Test
	void aPackCopyOfAPinnedModNeverRanSoItsLeavingTurnsNothingOff() throws IOException {
		mod(ZOOMIFY, "zoomify", Set.of());
		shadowedIds.add("zoomify");

		LiveLoad.ModChange change = change(new FileEdit(Root.PROJECTION, "mods/zoomify.jar", content(ZOOMIFY), null));

		assertTrue(change.empty(), "the player's pinned copy runs and stays, so Hotwire is never asked to turn it off");
	}

	@Test
	void aPackJarTheModsFolderShadowsAddsNothing() throws IOException {
		mod(OLD_SODIUM, "sodium", Set.of());
		mod(ZOOMIFY, "zoomify", Set.of());
		shadowedIds.add("sodium");

		LiveLoad.ModChange change = change(
				new FileEdit(Root.PROJECTION, "mods/sodium.jar", null, content(OLD_SODIUM)),
				new FileEdit(Root.PROJECTION, "mods/zoomify.jar", null, content(ZOOMIFY)));

		assertEquals(List.of(objects.resolve(ZOOMIFY)), change.jars(), "only the jar the next start loads goes live");
	}

	@Test
	void aChangeTheGameNeverLoadedIsNotTakenAsRunning() throws IOException {
		// The game runs amp 2.0.0; a rollback to 1.0.0 was written but not loaded; the next update keeps 2.0.0 and adds zoomify.
		mod(NEW_SODIUM, "amp", Set.of());
		mod(OLD_SODIUM, "amp", Set.of());
		mod(ZOOMIFY, "zoomify", Set.of());

		LiveLoad.ModChange change = change(
				List.of(running("mods/amp-2.jar", NEW_SODIUM, "amp")),
				new FileEdit(Root.PROJECTION, "mods/amp-1.jar", content(OLD_SODIUM), null),
				new FileEdit(Root.PROJECTION, "mods/amp-2.jar", null, content(NEW_SODIUM)),
				new FileEdit(Root.PROJECTION, "mods/zoomify.jar", null, content(ZOOMIFY)));

		assertEquals(List.of(), change.off());
		assertEquals(List.of(objects.resolve(ZOOMIFY)), change.jars(), "amp 2.0.0 runs already; only zoomify is new");
		assertEquals(
				Set.of(NEW_SODIUM, ZOOMIFY), Set.copyOf(change.after().stream().map(RunningMods.Jar::sha1).toList()));
	}

	@Test
	void walkingBackToWhatRunsChangesNothingInTheGame() throws IOException {
		mod(OLD_SODIUM, "amp", Set.of());
		mod(NEW_SODIUM, "amp", Set.of());

		LiveLoad.ModChange change = change(
				List.of(running("mods/amp-1.jar", OLD_SODIUM, "amp")),
				new FileEdit(Root.PROJECTION, "mods/amp-2.jar", content(NEW_SODIUM), null),
				new FileEdit(Root.PROJECTION, "mods/amp-1.jar", null, content(OLD_SODIUM)));

		assertTrue(change.empty(), "the game runs amp 1.0.0, which is what the files say again");
		assertFalse(change.handledPaths().isEmpty(), "so the restart demand can skip the mod paths");
	}

	@Test
	void aJarAlreadyOnDiskButNotRunningIsLoadedFromThere() throws IOException {
		// A skipped restart left zoomify in the projection; a config-only update now catches the game up.
		mod(ZOOMIFY, "zoomify", Set.of());
		Files.createDirectories(objects.resolve("active/mods"));
		Files.writeString(objects.resolve("active/mods/zoomify.jar"), "zoomify");
		Files.delete(objects.resolve(ZOOMIFY));

		LiveLoad.ModChange change = change(
				Map.of("mods/zoomify.jar", ZOOMIFY), List.of(),
				new FileEdit(Root.GAME_DIR, "config/zoomify.json", null, content(CONFIG)));

		assertEquals(List.of(objects.resolve("active/mods/zoomify.jar")), change.jars());
		assertTrue(change.handledPaths().isEmpty(), "this update wrote no mod");
	}

	@Test
	void switchingPacksTurnsOffWhatRunsAndAddsTheOther() throws IOException {
		mod(ZOOMIFY, "zoomify", Set.of());

		LiveLoad.ModChange change = change(
				Map.of(), List.of(running("mods/sodium.jar", OLD_SODIUM, "sodium")),
				new FileEdit(Root.PROJECTION, "mods/zoomify.jar", null, content(ZOOMIFY)));

		assertEquals(List.of("sodium"), change.off());
		assertEquals(List.of(objects.resolve(ZOOMIFY)), change.jars());
	}

	@Test
	void aRunningLoaderServiceJarCanStillBeAskedToLeave() {
		LiveLoad.ModChange change = change(
				Map.of(), List.of(running("mods/connector.jar", LOADER_SERVICE, "connector")));

		assertEquals(List.of("connector"), change.off());
		assertEquals("", change.refusal());
	}

	@Test
	void aModFollowsTheLibraryItNeedsWhateverTheFileNames() throws IOException {
		// AmbientSounds 1.21.11 depends on creativecore, whose file name sorts after it.
		library(ZOOMIFY, "ambientsounds", Set.of("creativecore", "minecraft"));
		library(NEW_SODIUM, "creativecore", Set.of("minecraft"));

		LiveLoad.ModChange change = change(
				new FileEdit(Root.PROJECTION, "mods/AmbientSounds.jar", null, content(ZOOMIFY)),
				new FileEdit(Root.PROJECTION, "mods/CreativeCore.jar", null, content(NEW_SODIUM)));

		assertEquals(List.of(objects.resolve(NEW_SODIUM), objects.resolve(ZOOMIFY)), change.jars());
	}

	@Test
	void aJarGoesInBeforeTheJarsThatNestACopyOfItsMod() throws IOException {
		// Almanac 1.6.2 nests Cloth Config 20, BetterF3 nests 21.11.153, and the pack ships 21.11.169.
		library(ZOOMIFY, "almanac", Set.of(), nested("cloth-config"));
		library(OLD_SODIUM, "betterf3", Set.of(), nested("betterf3-core", nested("cloth-config")));
		library(NEW_SODIUM, "cloth-config", Set.of());

		LiveLoad.ModChange change = change(
				new FileEdit(Root.PROJECTION, "mods/almanac.jar", null, content(ZOOMIFY)),
				new FileEdit(Root.PROJECTION, "mods/betterf3.jar", null, content(OLD_SODIUM)),
				new FileEdit(Root.PROJECTION, "mods/cloth-config.jar", null, content(NEW_SODIUM)));

		assertEquals(
				List.of(objects.resolve(NEW_SODIUM), objects.resolve(ZOOMIFY), objects.resolve(OLD_SODIUM)),
				change.jars());
	}

	@Test
	void aModFollowsTheJarThatNestsTheLibraryItNeeds() throws IOException {
		library(ZOOMIFY, "addon", Set.of("shared-lib"));
		library(NEW_SODIUM, "main", Set.of(), nested("shared-lib"));

		LiveLoad.ModChange change = change(
				new FileEdit(Root.PROJECTION, "mods/addon.jar", null, content(ZOOMIFY)),
				new FileEdit(Root.PROJECTION, "mods/main.jar", null, content(NEW_SODIUM)));

		assertEquals(List.of(objects.resolve(NEW_SODIUM), objects.resolve(ZOOMIFY)), change.jars());
	}

	@Test
	void modsThatNeedEachOtherAllStillArrive() throws IOException {
		library(ZOOMIFY, "a", Set.of("b"));
		library(NEW_SODIUM, "b", Set.of("a"));

		LiveLoad.ModChange change = change(
				new FileEdit(Root.PROJECTION, "mods/a.jar", null, content(ZOOMIFY)),
				new FileEdit(Root.PROJECTION, "mods/b.jar", null, content(NEW_SODIUM)));

		assertEquals(Set.of(objects.resolve(ZOOMIFY), objects.resolve(NEW_SODIUM)), Set.copyOf(change.jars()));
		assertEquals(2, change.jars().size());
	}

	@Test
	void aModThisGameTurnedOffComesBackOnInsteadOfBeingAddedAgain() throws IOException {
		mod(ZOOMIFY, "zoomify", Set.of());
		mod(OLD_SODIUM, "sodium", Set.of());
		RunningMods.loaded(
				List.of(),
				List.of(
						running("mods/zoomify.jar", ZOOMIFY, "zoomify"),
						running("mods/sodium.jar", OLD_SODIUM, "sodium")));

		mod(NEW_SODIUM, "sodium", Set.of());
		LiveLoad.ModChange rejoin = change(
				List.of(), new FileEdit(Root.PROJECTION, "mods/zoomify.jar", null, content(ZOOMIFY)),
				new FileEdit(Root.PROJECTION, "mods/sodium.jar", null, content(NEW_SODIUM)));

		assertEquals(List.of("zoomify"), rejoin.on());
		assertEquals(List.of(objects.resolve(NEW_SODIUM)), rejoin.jars(), "sodium changed since, so its jar goes in");
		assertFalse(rejoin.empty());

		RunningMods.loaded(rejoin.after(), rejoin.leaving());
		LiveLoad.ModChange next = change(
				List.of(), new FileEdit(Root.PROJECTION, "mods/zoomify.jar", null, content(ZOOMIFY)));
		assertEquals(List.of(), next.on(), "zoomify runs again, so the game no longer holds it as turned off");
	}

	private LiveLoad.ModChange change(FileEdit... edits) {
		return change(null, edits);
	}

	/** The change with the projection on disk taken from the edits' before sides, against {@code running}. */
	private LiveLoad.ModChange change(List<RunningMods.Jar> running, FileEdit... edits) {
		Map<String, String> projected = new LinkedHashMap<>();
		for (FileEdit edit : edits) {
			if (edit.root() == Root.PROJECTION && edit.before() != null) {
				projected.put(edit.relativePath(), edit.before().sha1());
			}
		}
		return change(projected, running, edits);
	}

	private LiveLoad.ModChange change(Map<String, String> projected, List<RunningMods.Jar> running, FileEdit... edits) {
		UpdatePlan plan = UpdatePlan.forTimelineRestore("", List.of(edits), Set.of(), ChangeSet.empty());
		return LiveLoad.modChange(
				plan, projected, running, objects::resolve, path -> objects.resolve("active").resolve(path),
				(file, sha1) -> facts.get(sha1), (path, sha1, ids) -> ids.stream().anyMatch(shadowedIds::contains));
	}

	private static RunningMods.Jar running(String path, String sha1, String id) {
		return new RunningMods.Jar(path, sha1, id, Set.of(id));
	}

	private void library(String sha1, String id, Set<String> deps, JarFacts... nested) throws IOException {
		Files.writeString(objects.resolve(sha1), id);
		facts.put(
				sha1,
				new JarFacts(
						true, Set.of(id), sha1, "1.0", objects.resolve(sha1), deps, Set.of(nested), id, null, null,
						Set.of(), Set.of(), List.of()));
	}

	private static JarFacts nested(String id, JarFacts... deeper) {
		return new JarFacts(Set.of(id), null, "1.0", null, Set.of(), Set.of(deeper));
	}

	private void mod(String sha1, String id, Set<String> services) throws IOException {
		Files.writeString(objects.resolve(sha1), id);
		facts.put(
				sha1,
				new JarFacts(
						true, Set.of(id), sha1, "1.0", objects.resolve(sha1), Set.of(), Set.of(), id, null, null,
						services, Set.of(), List.of()));
	}

	private static Content content(String sha1) {
		return new Content(sha1, 1);
	}
}
