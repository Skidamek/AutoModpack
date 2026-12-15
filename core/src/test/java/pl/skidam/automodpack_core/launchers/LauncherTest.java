package pl.skidam.automodpack_core.launchers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper.Axis;
import pl.skidam.automodpack_core.protocol.NetUtils;

/** The launcher adapters: the switch decision table, each launcher's metadata convergence, and the versions a switch writes. */
class LauncherTest {
	@TempDir
	Path dir;

	private static Environment previousEnvironment;

	@BeforeAll
	static void installEnvironment() {
		previousEnvironment = TestEnvironment.swap("fabric", "1.21.1", "5.0.0", "0.16.14");
	}

	@AfterAll
	static void restoreEnvironment() {
		TestEnvironment.restore(previousEnvironment);
	}

	// --- the switch decision table ---

	private enum Known {
		ALL, MINECRAFT, NOT_MINECRAFT
	}

	private record SwitchCase(
			String name,
			String loader,
			String loaderVersion,
			String mcVersion,
			String currentLoader,
			String currentMc,
			boolean prism,
			Known known,
			boolean refused,
			Set<Axis> axes,
			boolean manual) {}

	static Stream<SwitchCase> switchCases() {
		return Stream.of(
				new SwitchCase(
						"no adapter goes manual on a game version change", "fabric", "0.16.14", "1.21.1", "fabric",
						"1.20.1", false, Known.ALL, false, Set.of(Axis.GAME_VERSION), true),
				new SwitchCase(
						"no adapter goes manual on a loader type change", "neoforge", "21.1.215", "1.20.1", "forge",
						"1.20.1", false, Known.ALL, false, Set.of(Axis.LOADER_TYPE), true),
				new SwitchCase(
						"no adapter ignores a loader version bump", "fabric", "0.17.0", "1.20.1", "fabric", "1.20.1",
						false, Known.ALL, false, Set.of(), false),
				new SwitchCase(
						"prism refuses an unknown Minecraft version", "fabric", "0.16.14", "1.21.1", "forge", "1.20.1",
						true, Known.NOT_MINECRAFT, true, Set.of(), false),
				new SwitchCase(
						"prism applies the pack without writing an unknown loader", "fabric", "0.16.14", "1.21.1",
						"forge", "1.21.1", true, Known.MINECRAFT, false, Set.of(), false),
				new SwitchCase(
						"prism keeps a known Minecraft switch", "fabric", "0.16.14", "1.21.1", "forge", "1.20.1", true,
						Known.MINECRAFT, false, Set.of(Axis.GAME_VERSION), false),
				new SwitchCase(
						"no advertised versions are files only", null, null, null, "forge", "1.20.1", true, Known.ALL,
						false, Set.of(), false),
				new SwitchCase(
						"blank advertised versions are files only too", "", "", "", "forge", "1.20.1", true, Known.ALL,
						false, Set.of(), false),
				new SwitchCase(
						"half advertised versions still refuse", "", "", "1.21.1", "forge", "1.20.1", true, Known.ALL,
						true, Set.of(), false));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("switchCases")
	void switchPlan(SwitchCase c) throws IOException {
		MultiMCMeta meta = null;
		if (c.prism()) {
			Path mmcPack = dir.resolve("mmc-pack.json");
			Files.writeString(mmcPack, mmcPack(c.currentMc(), "net.minecraftforge", "47.4.0"));
			meta = new MultiMCMeta(mmcPack);
		}
		MultiMCMeta launcher = meta;
		LauncherVersionSwapper.SwitchPlan plan = LauncherVersionSwapper.planSwitch(
				c.loader(), c.loaderVersion(), c.mcVersion(), true, c.currentLoader(), c.currentMc(), launcher,
				(uid, version) -> switch (c.known()) {
					case ALL -> LauncherVersionDirectory.KNOWN;
					case MINECRAFT ->
						"net.minecraft".equals(uid) ? LauncherVersionDirectory.KNOWN : LauncherVersionDirectory.UNKNOWN;
					case NOT_MINECRAFT -> !"net.minecraft".equals(uid) ? LauncherVersionDirectory.KNOWN
							: LauncherVersionDirectory.UNKNOWN;
				}, (loader, mcVersion) -> true);

		assertEquals(c.refused(), plan.refused(), c.name());
		if (!c.refused()) {
			assertEquals(c.axes(), plan.axes(), c.name());
			assertEquals(c.manual(), plan.manual(), c.name());
			assertEquals(!c.axes().isEmpty(), plan.required(), c.name());
		}
	}

	@Test
	void switchPlanRefusesUnavailableMetaWithoutClaimingItDoesNotKnowOrDroppingTheLoaderAxis() throws IOException {
		Path mmcPack = dir.resolve("mmc-pack.json");
		Files.writeString(mmcPack, mmcPack("1.20.1", "net.minecraftforge", "47.4.0"));
		MultiMCMeta prism = new MultiMCMeta(mmcPack);
		LauncherVersionDirectory loaderOutage = (uid, version) -> "net.minecraft".equals(uid)
				? LauncherVersionDirectory.KNOWN
				: LauncherVersionDirectory.UNAVAILABLE;

		LauncherVersionSwapper.SwitchPlan plan = LauncherVersionSwapper.planSwitch(
				"fabric", "0.16.14", "1.21.1", true, "forge", "1.20.1", prism, loaderOutage,
				(loader, mcVersion) -> true);

		assertTrue(plan.refused());
		assertTrue(plan.refusedReason().contains("unavailable"), plan.refusedReason());
		assertTrue(plan.refusedReason().contains("try again"), plan.refusedReason());
		assertFalse(plan.refusedReason().contains("does not know"), plan.refusedReason());
		assertTrue(plan.axes().contains(Axis.LOADER_TYPE), "an outage must not drop the loader axis");
	}

	@Test
	void switchToAGameThisJarCannotStartRefuses() throws IOException {
		Path mmcPack = dir.resolve("mmc-pack.json");
		Files.writeString(mmcPack, mmcPack("1.21.1", "net.fabricmc.fabric-loader", "0.16.14"));
		MultiMCMeta prism = new MultiMCMeta(mmcPack);
		List<String> asked = new ArrayList<>();
		LauncherVersionSwapper.Coverage only1211Fabric = (loader, mcVersion) -> {
			asked.add(mcVersion + "-" + loader);
			return "fabric".equals(loader) && "1.21.1".equals(mcVersion);
		};

		LauncherVersionSwapper.SwitchPlan automatic = LauncherVersionSwapper.planSwitch(
				"NeoForge", "21.11.45", "1.21.11", true, "fabric", "1.21.1", prism,
				(uid, version) -> LauncherVersionDirectory.KNOWN, only1211Fabric);
		assertTrue(automatic.refused());
		assertTrue(automatic.refusedReason().contains("1.21.11 on neoforge"), automatic.refusedReason());

		LauncherVersionSwapper.SwitchPlan manual = LauncherVersionSwapper.planSwitch(
				"fabric", "0.16.14", "26.4", true, "fabric", "1.21.1", null,
				(uid, version) -> LauncherVersionDirectory.KNOWN, only1211Fabric);
		assertTrue(manual.refused(), "a manual switch still leaves the player a jar that cannot start");

		LauncherVersionSwapper.SwitchPlan loaderOnly = LauncherVersionSwapper.planSwitch(
				"neoforge", "", "", true, "fabric", "1.21.1", null, (uid, version) -> LauncherVersionDirectory.KNOWN,
				only1211Fabric);
		assertTrue(loaderOnly.refused(), "a blank advertised version is the running one");
		assertEquals(List.of("1.21.11-neoforge", "26.4-fabric", "1.21.1-neoforge"), asked);

		LauncherVersionSwapper.SwitchPlan bump = LauncherVersionSwapper.planSwitch(
				"fabric", "0.17.0", "1.21.1", true, "fabric", "1.21.1", prism,
				(uid, version) -> LauncherVersionDirectory.KNOWN, (loader, mcVersion) -> {
					throw new AssertionError("a loader version bump keeps the impl and must not ask");
				});
		assertEquals(EnumSet.of(Axis.LOADER_VERSION), bump.axes());

		LauncherVersionSwapper.SwitchPlan unreadable = LauncherVersionSwapper.planSwitch(
				"fabric", "0.16.14", "26.4", true, "fabric", "1.21.1", prism,
				(uid, version) -> LauncherVersionDirectory.KNOWN, (loader, mcVersion) -> {
					throw new IOException("jar unreadable");
				});
		assertEquals("jar unreadable", unreadable.refusedReason());
	}

	// --- disabled version syncing behaves like a launcher without metadata ---

	private enum SupportedLauncher {
		PRISM, PANDORA
	}

	private record DisabledSyncCase(
			String name,
			SupportedLauncher launcher,
			String loader,
			String loaderVersion,
			String mcVersion,
			String currentLoader,
			String currentLoaderVersion,
			String currentMc,
			Set<Axis> axes,
			boolean manual) {}

	static Stream<DisabledSyncCase> disabledSyncCases() {
		List<DisabledSyncCase> cases = new ArrayList<>();
		for (SupportedLauncher launcher : SupportedLauncher.values()) {
			String prefix = launcher.name().toLowerCase(Locale.ROOT);
			cases.add(
					new DisabledSyncCase(
							prefix + " goes manual on a game version change without version syncing", launcher,
							"fabric", "0.16.14", "1.21.1", "fabric", "0.16.14", "1.20.1", Set.of(Axis.GAME_VERSION),
							true));
			cases.add(
					new DisabledSyncCase(
							prefix + " goes manual on a loader type change without version syncing", launcher,
							"neoforge", "21.1.215", "1.20.1", "fabric", "0.16.14", "1.20.1", Set.of(Axis.LOADER_TYPE),
							true));
			cases.add(
					new DisabledSyncCase(
							prefix + " ignores a loader version bump without version syncing", launcher, "fabric",
							"0.17.0", "1.20.1", "fabric", "0.16.14", "1.20.1", Set.of(), false));
		}
		return cases.stream();
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("disabledSyncCases")
	void disabledVersionSyncGoesManualOnlyOnFatalAxes(DisabledSyncCase c) throws IOException {
		Path instance = Files.createTempDirectory(dir, "disabled-sync");
		LauncherAdapter adapter;
		if (c.launcher() == SupportedLauncher.PRISM) {
			Path mmcPack = instance.resolve("mmc-pack.json");
			Files.writeString(
					mmcPack,
					mmcPack(
							c.currentMc(), LauncherVersionSwapper.LOADER_UIDS.get(c.currentLoader()),
							c.currentLoaderVersion()));
			adapter = new MultiMCMeta(mmcPack);
		} else {
			Path info = instance.resolve("info_v1.json");
			Files.writeString(
					info, "{\"minecraft_version\":\"" + c.currentMc() + "\",\"loader\":\"" + c.currentLoader()
							+ "\",\"preferred_loader_version\":\"" + c.currentLoaderVersion() + "\"}");
			adapter = new PandoraMeta(info);
		}

		LauncherVersionSwapper.SwitchPlan plan = LauncherVersionSwapper.planSwitch(
				c.loader(), c.loaderVersion(), c.mcVersion(), false, c.currentLoader(), c.currentMc(), adapter,
				(uid, version) -> LauncherVersionDirectory.KNOWN, (loader, mcVersion) -> true);

		assertFalse(plan.refused(), c.name());
		assertEquals(c.axes(), plan.axes(), c.name());
		assertEquals(c.manual(), plan.manual(), c.name());
		assertEquals(!c.axes().isEmpty(), plan.required(), c.name());
	}

	// --- MultiMC and Prism ---

	private static String mmcPack(String mcVersion, String loaderUid, String loaderVersion) {
		return "{\"formatVersion\":1,\"components\":[{\"uid\":\"net.minecraft\",\"version\":\"" + mcVersion
				+ "\"},{\"uid\":\"" + loaderUid + "\",\"version\":\"" + loaderVersion + "\",\"cachedVersion\":\""
				+ loaderVersion + "\"}]}";
	}

	@Test
	void multiMcDetectsAllThreeAxes() throws IOException {
		Path mmcPack = dir.resolve("mmc-pack.json");
		Files.writeString(mmcPack, mmcPack("1.20.1", "net.minecraftforge", "47.4.0"));
		MultiMCMeta meta = new MultiMCMeta(mmcPack);
		assertEquals(EnumSet.of(Axis.GAME_VERSION, Axis.LOADER_TYPE), meta.requiredAxes("fabric", "0.16.14", "1.21.1"));
		assertEquals(EnumSet.of(Axis.LOADER_VERSION), meta.requiredAxes("forge", "47.4.1", "1.20.1"));
		assertEquals(EnumSet.noneOf(Axis.class), meta.requiredAxes("forge", "47.4.0", "1.20.1"));
	}

	@Test
	void multiMcConvergesOnApply() throws IOException {
		Path mmcPack = dir.resolve("mmc-pack.json");
		Files.writeString(mmcPack, mmcPack("1.20.1", "net.minecraftforge", "47.4.0"));
		MultiMCMeta meta = new MultiMCMeta(mmcPack);
		meta.apply(EnumSet.allOf(Axis.class), "fabric", "0.16.14", "1.21.1");
		assertEquals(EnumSet.noneOf(Axis.class), meta.requiredAxes("fabric", "0.16.14", "1.21.1"));
	}

	@Test
	void multiMcStripsDependencyOnlyComponentsOnVersionOrLoaderSwitch() throws IOException {
		Path mmcPack = dir.resolve("mmc-pack.json");
		Files.writeString(
				mmcPack,
				"{\"formatVersion\":1,\"components\":["
						+ "{\"uid\":\"org.lwjgl3\",\"version\":\"3.3.3\",\"cachedVersion\":\"3.3.3\",\"dependencyOnly\":true,\"cachedVolatile\":true},"
						+ "{\"uid\":\"net.fabricmc.intermediary\",\"version\":\"1.21.1\",\"dependencyOnly\":true},"
						+ "{\"uid\":\"com.example.manual\",\"version\":\"1.0.0\"},"
						+ "{\"uid\":\"net.minecraft\",\"version\":\"1.21.1\",\"cachedVersion\":\"1.21.1\",\"important\":true},"
						+ "{\"uid\":\"net.neoforged\",\"version\":\"21.1.268\",\"cachedVersion\":\"21.1.268\"}" + "]}");
		MultiMCMeta meta = new MultiMCMeta(mmcPack);
		meta.apply(EnumSet.of(Axis.GAME_VERSION, Axis.LOADER_VERSION), "neoforge", "26.1.2.130", "26.1.2");
		JsonObject persisted = JsonParser.parseString(Files.readString(mmcPack)).getAsJsonObject();
		List<String> uids = new ArrayList<>();
		for (var element : persisted.getAsJsonArray("components")) {
			uids.add(element.getAsJsonObject().get("uid").getAsString());
		}
		assertFalse(uids.contains("org.lwjgl3"));
		assertFalse(uids.contains("net.fabricmc.intermediary"));
		assertTrue(uids.contains("com.example.manual"));
		assertTrue(uids.contains("net.minecraft"));
		assertTrue(uids.contains("net.neoforged"));
	}

	@Test
	void multiMcUnreadableMetadataThrowsInsteadOfLookingConverged() throws IOException {
		Path mmcPack = dir.resolve("mmc-pack.json");
		Files.writeString(mmcPack, "{");
		assertThrows(IOException.class, () -> new MultiMCMeta(mmcPack).requiredAxes("fabric", "0.16.14", "1.21.1"));
	}

	@Test
	void multiMcReplaceLoaderDoesNotDuplicateExistingUid() throws IOException {
		Path mmcPack = dir.resolve("mmc-pack.json");
		Files.writeString(
				mmcPack,
				"{\"formatVersion\":1,\"components\":[{\"uid\":\"net.minecraft\",\"version\":\"1.20.1\"},{\"uid\":\"net.fabricmc.fabric-loader\",\"version\":\"0.16.14\"},{\"uid\":\"net.minecraftforge\",\"version\":\"47.4.0\"}]}");
		new MultiMCMeta(mmcPack).apply(EnumSet.of(Axis.LOADER_TYPE), "fabric", "0.17.0", "1.20.1");
		JsonObject persisted = JsonParser.parseString(Files.readString(mmcPack)).getAsJsonObject();
		long fabricCount = 0;
		for (var element : persisted.getAsJsonArray("components")) {
			if ("net.fabricmc.fabric-loader".equals(element.getAsJsonObject().get("uid").getAsString())) fabricCount++;
		}
		assertEquals(1, fabricCount);
		assertEquals(EnumSet.noneOf(Axis.class), new MultiMCMeta(mmcPack).requiredAxes("fabric", "0.17.0", "1.20.1"));
	}

	@Test
	void multiMcApplyRewritesCachedVersion() throws IOException {
		Path mmcPack = dir.resolve("mmc-pack.json");
		Files.writeString(mmcPack, mmcPack("1.20.1", "net.fabricmc.fabric-loader", "0.16.14"));
		new MultiMCMeta(mmcPack).apply(EnumSet.of(Axis.LOADER_VERSION), "fabric", "0.17.0", "1.20.1");
		JsonObject persisted = JsonParser.parseString(Files.readString(mmcPack)).getAsJsonObject();
		JsonObject loader = null;
		for (var element : persisted.getAsJsonArray("components")) {
			JsonObject component = element.getAsJsonObject();
			if ("net.fabricmc.fabric-loader".equals(component.get("uid").getAsString())) {
				loader = component;
				break;
			}
		}
		assertNotNull(loader);
		assertEquals("0.17.0", loader.get("cachedVersion").getAsString());
	}

	// --- Pandora ---

	@Test
	void pandoraDetectsAxesAndNormalizesForge() throws IOException {
		Path info = dir.resolve("info_v1.json");
		Files.writeString(
				info,
				"{\"minecraft_version\":\"1.20.1\",\"loader\":\"Fabric\",\"preferred_loader_version\":\"0.16.14\"}");
		PandoraMeta meta = new PandoraMeta(info);
		assertEquals(EnumSet.of(Axis.LOADER_TYPE), meta.requiredAxes("forge", "47.4.0", "1.20.1"));
		assertEquals(
				EnumSet.of(Axis.GAME_VERSION, Axis.LOADER_VERSION), meta.requiredAxes("fabric", "0.17.0", "1.21.1"));
		assertEquals(EnumSet.noneOf(Axis.class), meta.requiredAxes("fabric", "0.16.14", "1.20.1"));
	}

	@Test
	void pandoraConvergesOnApplyWithForgePrefix() throws IOException {
		Path info = dir.resolve("info_v1.json");
		Files.writeString(
				info,
				"{\"minecraft_version\":\"1.20.1\",\"loader\":\"Fabric\",\"preferred_loader_version\":\"0.16.14\"}");
		PandoraMeta meta = new PandoraMeta(info);
		meta.apply(EnumSet.allOf(Axis.class), "forge", "47.4.0", "1.20.1");
		JsonObject persisted = JsonParser.parseString(Files.readString(info)).getAsJsonObject();
		assertEquals("forge", persisted.get("loader").getAsString());
		assertEquals("1.20.1-47.4.0", persisted.get("preferred_loader_version").getAsString());
		assertEquals(EnumSet.noneOf(Axis.class), meta.requiredAxes("forge", "47.4.0", "1.20.1"));
	}

	// --- the versions a planned switch writes ---

	@Test
	void versionsDecodeWhatTheyEncodeAndNothingFromAnEmptyOrMalformedValue() {
		LauncherVersionSwapper.Versions versions = new LauncherVersionSwapper.Versions("fabric", "0.16.5", "");
		assertEquals("loader=fabric loaderVersion=0.16.5", versions.encode());
		assertEquals(
				new LauncherVersionSwapper.Versions("fabric", "0.16.5", null),
				LauncherVersionSwapper.Versions.decode(versions.encode()));
		assertNull(LauncherVersionSwapper.Versions.decode(""));
		assertNull(LauncherVersionSwapper.Versions.decode("  junk =x  "));
		assertEquals(
				new LauncherVersionSwapper.Versions(null, null, "1.21.1"),
				LauncherVersionSwapper.Versions.decode("junk mcVersion=1.21.1"));
	}

	@Test
	void mergeFillsEachBlankPartAndALoaderVersionOnlyForItsOwnLoader() {
		LauncherVersionSwapper.Versions owed = new LauncherVersionSwapper.Versions("fabric", "0.16.5", "1.21.1");
		assertEquals(
				new LauncherVersionSwapper.Versions("Fabric", "0.16.5", "1.21.4"), LauncherVersionSwapper.Versions
						.merge(new LauncherVersionSwapper.Versions("Fabric", "", "1.21.4"), owed));
		assertEquals(
				new LauncherVersionSwapper.Versions("neoforge", "", "1.21.1"),
				LauncherVersionSwapper.Versions.merge(new LauncherVersionSwapper.Versions("neoforge", "", ""), owed));
		assertEquals(owed, LauncherVersionSwapper.Versions.merge(null, owed));
		assertNull(LauncherVersionSwapper.Versions.merge(null, null));
	}

	@Test
	void aPlannedSwitchVouchesOnlyForTheAxesItWrites() {
		LauncherVersionSwapper.Switch loaderOnly = new LauncherVersionSwapper.Switch(
				EnumSet.of(Axis.LOADER_VERSION), new LauncherVersionSwapper.Versions("fabric", "0.16.5", "1.21.4"));
		assertTrue(loaderOnly.vouchesFor("net.fabricmc.fabric-loader", "0.16.5"));
		assertFalse(loaderOnly.vouchesFor("net.minecraft", "1.21.4"), "the game version was never checked");
		assertFalse(loaderOnly.vouchesFor("net.fabricmc.fabric-loader", "0.17.0"));
	}

	// --- the launcher meta lookup against a local server ---

	private static HttpServer server;
	private static final List<String> USER_AGENTS = new ArrayList<>();
	private static final List<String> PATHS = new ArrayList<>();

	@BeforeAll
	static void startServer() throws IOException {
		USER_AGENTS.clear();
		PATHS.clear();
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/v1", exchange -> {
			synchronized (PATHS) {
				USER_AGENTS.add(exchange.getRequestHeaders().getFirst("User-Agent"));
				PATHS.add(exchange.getRequestURI().getPath());
			}
			exchange.sendResponseHeaders(exchange.getRequestURI().getPath().endsWith("/1.2.3.json") ? 200 : 404, -1);
			exchange.close();
		});
		server.start();
	}

	@AfterAll
	static void stopServer() {
		if (server != null) server.stop(0);
	}

	private static String url(String uid, String version) {
		return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/" + uid + "/" + version + ".json";
	}

	@Test
	void aKnownVersionResolves() {
		USER_AGENTS.clear();
		PATHS.clear();
		assertTrue(PrismMeta.isResolvable(url("net.minecraftforge", "1.2.3")));
		assertEquals(1, USER_AGENTS.size());
		assertEquals(NetUtils.userAgent(), USER_AGENTS.get(0));
	}

	@Test
	void anUnknownVersionIsAPlainMissWithoutARetry() {
		USER_AGENTS.clear();
		PATHS.clear();
		assertFalse(PrismMeta.isResolvable(url("net.minecraftforge", "9.9.9")));
		assertEquals(1, PATHS.size(), "a 404 verdict must not retry");
	}
}
