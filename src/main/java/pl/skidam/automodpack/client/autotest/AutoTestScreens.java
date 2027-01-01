package pl.skidam.automodpack.client.autotest;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.screen.ChangeBrowserScreen;
import pl.skidam.automodpack.client.ui.screen.DownloadScreen;
import pl.skidam.automodpack.client.ui.screen.LeavingScreen;
import pl.skidam.automodpack.client.ui.screen.ManualDownloadScreen;
import pl.skidam.automodpack.client.ui.screen.WorldModpackWarningScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.change.ChangeBrowserProjection;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.FileDetails;
import pl.skidam.automodpack_core.protocol.HttpStatusException;
import pl.skidam.automodpack_core.protocol.PackUpdatingException;
import pl.skidam.automodpack_core.screen.DownloadView;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ManualDownloadView;
import pl.skidam.automodpack_core.screen.Prompts;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Opens screens whose whole input is plain data, so the UI atlas can capture them without staging the network or
 * storage state that normally leads there. Prompts go through {@link ScreenManager#show} like the real callers; screens
 * fed by live engine state are reached through real flows instead.
 */
final class AutoTestScreens {
	private static final String FINGERPRINT = "3f9a1c7be2d84f6a9b0c5e7d1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d";
	private static final String OTHER_FINGERPRINT = "a17c3e9f00b2d4e6f8a0c2e4f6a8b0d2e4f6a8c0e2a4c6e8f0a2b4c6d8e0f2a4";
	private static final Map<String, Runnable> FIXTURES = fixtures();

	private AutoTestScreens() {}

	static String show(JsonObject req) {
		String name = AutoTestTransport.optString(req, "name");
		Runnable fixture = FIXTURES.get(name);
		if (fixture == null) return AutoTestTransport.err("unknown screen fixture: " + name);
		fixture.run();
		return AutoTestTransport.ok();
	}

	static String list() {
		JsonArray names = new JsonArray();
		FIXTURES.keySet().forEach(names::add);
		JsonObject o = new JsonObject();
		o.addProperty("ok", true);
		o.add("fixtures", names);
		return o.toString();
	}

	/**
	 * Resizes the game window in pixels; the GUI-scaled size follows from the scale in options.txt. Minecraft 26.x
	 * drives its SDL window through {@code Window.setWindowed}; older versions resize the GLFW window, whose
	 * framebuffer-size callback re-lays out the GUI. Both are reached reflectively: the methods only exist unobfuscated
	 * on 26.x, and not every loader's compile classpath carries LWJGL.
	 */
	static String window(JsonObject req) throws ReflectiveOperationException {
		int width = AutoTestTransport.optInt(req, "width", 0);
		int height = AutoTestTransport.optInt(req, "height", 0);
		if (width <= 0 || height <= 0) return AutoTestTransport.err("window needs a positive width and height");
		Object window = Minecraft.getInstance().getWindow();
		try {
			window.getClass().getMethod("setWindowed", int.class, int.class).invoke(window, width, height);
			// SDL (26.3+) reports the new window size and the new pixel size as two events, and a frame can render
			// between them: the old layout in the new window, where a scrolling label past the right edge gets a
			// zero-width scissor and crashes. Apply both now, in order; the late events repeat the same size. Xvfb
			// draws at pixel density 1, so the pixel size is the window size. The GLFW builds (26.1, 26.2) keep other
			// callback signatures and never hit the gap in the atlas.
			applyResizeNow(window, width, height);
			return AutoTestTransport.ok();
		} catch (NoSuchMethodException sdlAbsent) {
			Class<?> glfw = Class.forName("org.lwjgl.glfw.GLFW", true, Minecraft.class.getClassLoader());
			long handle = (long) glfw.getMethod("glfwGetCurrentContext").invoke(null);
			if (handle == 0L) return AutoTestTransport.err("no current GLFW context on the client thread");
			glfw.getMethod("glfwSetWindowSize", long.class, int.class, int.class).invoke(null, handle, width, height);
			return AutoTestTransport.ok();
		}
	}

	private static void applyResizeNow(Object window, int width, int height) throws ReflectiveOperationException {
		Method onResize;
		Method onFramebufferResize;
		try {
			onResize = window.getClass().getDeclaredMethod("onResize", int.class, int.class);
			onFramebufferResize = window.getClass().getDeclaredMethod("onFramebufferResize", int.class, int.class);
		} catch (NoSuchMethodException glfwCallbacks) {
			return;
		}
		onResize.setAccessible(true);
		onResize.invoke(window, width, height);
		onFramebufferResize.setAccessible(true);
		onFramebufferResize.invoke(window, width, height);
	}

	private static Map<String, Runnable> fixtures() {
		Map<String, Runnable> f = new LinkedHashMap<>();
		f.put("prompt.offer", () -> ScreenManager.show(Prompts.offer("play.example.com:25565")));
		f.put("prompt.versionOffer.update", () -> ScreenManager.show(Prompts.versionOffer("5.0.0", "4.0.2", true)));
		f.put(
				"prompt.versionOffer.cannotUpdate",
				() -> ScreenManager.show(Prompts.versionOffer("5.0.0", "4.0.2", false)));
		f.put(
				"prompt.requires.update", () -> ScreenManager
						.show(Prompts.requiresNewerMod("5.1.0", "5.0.0", true, FailureDestination.CURRENT_SCREEN)));
		f.put(
				"prompt.requires.manual", () -> ScreenManager
						.show(Prompts.requiresNewerMod("5.1.0", "5.0.0", false, FailureDestination.CURRENT_SCREEN)));
		f.put(
				"prompt.collision",
				() -> ScreenManager.show(
						Prompts.collision(
								"mods/example-mod-1.0.0.jar", List.of("instance-alpha", "instance-beta"),
								FailureDestination.CURRENT_SCREEN)));
		f.put(
				"prompt.backwards.lowerHead",
				() -> ScreenManager.show(
						Prompts.packBackwards(
								"All The Chaos", 12, 4, false, true, true, FailureDestination.CURRENT_SCREEN)));
		f.put(
				"prompt.backwards.lostSha512",
				() -> ScreenManager.show(
						Prompts.packBackwards(
								"All The Chaos", 12, 12, true, true, false, FailureDestination.CURRENT_SCREEN)));
		f.put(
				"prompt.backwards.both",
				() -> ScreenManager.show(
						Prompts.packBackwards(
								"All The Chaos", 12, 4, true, true, true, FailureDestination.CURRENT_SCREEN)));
		f.put(
				"prompt.originChange", () -> ScreenManager.show(
						Prompts.originChange("All The Chaos", "play.example.com:25565", "backup.example.org:25565")));
		f.put("prompt.detachedJoin.same", () -> ScreenManager.show(Prompts.detachedJoin("All The Chaos", true)));
		f.put("prompt.detachedJoin.risk", () -> ScreenManager.show(Prompts.detachedJoin("All The Chaos", false)));
		f.put("prompt.error.noRetry", () -> ScreenManager.show(Prompts.failure(failure(null))));
		f.put("prompt.error.retry", () -> ScreenManager.show(Prompts.failure(failure(() -> {}))));
		f.put(
				"prompt.pinMismatch", () -> ScreenManager
						.show(Prompts.pinMismatch("play.example.com:25565", FINGERPRINT, OTHER_FINGERPRINT)));
		f.put(
				"prompt.identityMismatch",
				() -> ScreenManager.show(
						Prompts.identityMismatch(
								"play.example.com:25565", FINGERPRINT, OTHER_FINGERPRINT,
								FailureDestination.CURRENT_SCREEN)));
		f.put(
				"prompt.identityMismatch.unsigned",
				() -> ScreenManager.show(
						Prompts.identityMismatch(
								"play.example.com:25565", FINGERPRINT, null, FailureDestination.CURRENT_SCREEN)));
		f.put(
				"prompt.fingerprint",
				() -> ScreenManager.show(Prompts.fingerprintVerification(FINGERPRINT, "play.example.com:25565")));
		f.put(
				"prompt.fingerprint.server",
				() -> ScreenManager.show(
						Prompts.fingerprintVerification(
								FINGERPRINT, FINGERPRINT + "\n" + OTHER_FINGERPRINT, true, "play.example.com:25565")));
		f.put(
				"prompt.error.hostContent",
				() -> ScreenManager.show(
						Prompts.failure(
								FailureRequest.of(
										new IOException(
												"Fetched head document cannot be pinned",
												new IllegalArgumentException(
														"Content token does not match the policy document's files")),
										"automodpack.error.hostContent", FailureCategory.HOST,
										FailureDestination.CURRENT_SCREEN, null))));
		f.put(
				"prompt.error.downloadRefused",
				() -> ScreenManager.show(
						Prompts.failure(
								FailureRequest.of(
										HttpStatusException.of(401, false, -1), "automodpack.error.hostContent",
										FailureCategory.HOST, FailureDestination.CURRENT_SCREEN, null))));
		f.put(
				"prompt.error.packUpdating",
				() -> ScreenManager.show(
						Prompts.failure(
								FailureRequest.of(
										new PackUpdatingException("play.example.com:25565"),
										"automodpack.error.connection", FailureCategory.CONNECTION,
										FailureDestination.CURRENT_SCREEN, () -> {}))));
		f.put("prompt.skipVerification", () -> ScreenManager.show(Prompts.skipVerification("play.example.com:25565")));
		f.put("prompt.crossVersion.switch", () -> crossVersion(false, true, false));
		f.put("prompt.crossVersion.installAnyway", () -> crossVersion(false, false, true));
		f.put("prompt.crossVersion.manual", () -> crossVersion(false, false, false));
		f.put("prompt.crossVersion.loaderSwitch", () -> crossVersion(true, true, false));
		f.put("prompt.crossVersion.loaderInstallAnyway", () -> crossVersion(true, false, true));
		f.put(
				"prompt.crossVersion.contract",
				() -> ScreenManager.show(
						Prompts.crossVersion(
								"automodpack.crossVersion.contractMismatchTitle",
								List.of(VersionedText.str("automodpack.crossVersion.contractMismatch", 2, "5.1.0")),
								false)));
		for (UpdateType type : UpdateType.values()) {
			f.put("prompt.restart." + type.name().toLowerCase(Locale.ROOT), () -> ScreenManager.restart(type, null));
		}
		f.put(
				"download.progress",
				() -> ScreenImpl.setScreen(new DownloadScreen(new FakeDownload(), "All The Chaos", () -> {})));
		f.put(
				"leaving",
				() -> ScreenImpl.setScreen(new LeavingScreen(ScreenImpl.currentScreen(), "All The Chaos", () -> true)));
		f.put("download.waiting", ScreenManager::waiting);
		f.put("manualDownload", () -> manualDownload(new FakeManualDownload(3, 1, true, false)));
		f.put("manualDownload.many", () -> manualDownload(new FakeManualDownload(24, 5, true, false)));
		f.put("manualDownload.unreadable", () -> manualDownload(new FakeManualDownload(3, 0, false, false)));
		f.put("manualDownload.linksFailed", () -> manualDownload(new FakeManualDownload(3, 1, true, true)));
		f.put("browser.links", AutoTestScreens::browserLinks);
		for (WorldModpackWarningScreen.Reason reason : WorldModpackWarningScreen.Reason.values()) {
			for (boolean switchAvailable : new boolean[]{false, true}) {
				f.put(
						"worldGuard." + reason.name().toLowerCase(Locale.ROOT) + (switchAvailable ? ".switch" : ""),
						() -> worldGuard(reason, switchAvailable));
			}
		}
		return f;
	}

	/** A timeline file browser over a small pack: files on Modrinth, CurseForge, both, neither, and nested configs. */
	private static void browserLinks() {
		List<ChangeSet.Change> changes = List.of(
				change(
						"mods/sodium-fabric-0.6.13.jar", ChangeSet.Kind.MODIFIED, 1_284_311L, "main",
						"https://modrinth.com/mod/sodium", "https://www.curseforge.com/minecraft/mc-mods/sodium"),
				change(
						"mods/iris-1.8.8.jar", ChangeSet.Kind.ADDED, 2_811_004L, "complementary",
						"https://modrinth.com/mod/iris"),
				change(
						"mods/jei-19.21.0.247.jar", ChangeSet.Kind.ADDED, 1_502_377L, "extras",
						"https://www.curseforge.com/minecraft/mc-mods/jei"),
				change("mods/chaos-tweaks-1.0.jar", ChangeSet.Kind.ADDED, 48_211L, "main"),
				change(
						"mods/lithium-0.14.3.jar", ChangeSet.Kind.REMOVED, 702_118L, "main",
						"https://modrinth.com/mod/lithium", "https://www.curseforge.com/minecraft/mc-mods/lithium"),
				change("config/sodium-options.json", ChangeSet.Kind.MODIFIED, 1_204L, "main"),
				change(
						"config/fancymenu/customization/title_screen_layout_for_the_spring_season.txt",
						ChangeSet.Kind.REMOVED, 9_120L, "extras"),
				change(
						"config/extras/quark_delight_1.0.0_forge_1.20.1.jar", ChangeSet.Kind.ADDED, 72_089L, "main",
						"https://www.curseforge.com/minecraft/mc-mods/quark-delight"),
				change(
						"resourcepacks/FreshAnimations.zip", ChangeSet.Kind.ADDED, 9_806_441L, "extras",
						"https://modrinth.com/resourcepack/fresh-animations"),
				change("resourcepacks/ChaosIcons.zip", ChangeSet.Kind.ADDED, 512_004L, "main"));
		Map<String, String> groups = Map
				.of("main", "main", "complementary", "Complementary Reimagined", "extras", "Extras");
		ChangeBrowserScreen browser = new ChangeBrowserScreen(
				ScreenImpl.currentScreen(), VersionedText.literal("All The Chaos files at #12"),
				VersionedText.text("automodpack.stateHistory.filesDescription"), ChangeSet.of(changes), groups, null,
				"", 0, "");
		ChangeBrowserScreen.BrowserFileAction restore = new ChangeBrowserScreen.BrowserFileAction(
				VersionedText.text("automodpack.browser.restoreFile"), path -> true, null, path -> {});
		ChangeBrowserScreen.BrowserFileAction save = new ChangeBrowserScreen.BrowserFileAction(
				VersionedText.text("automodpack.browser.saveCopy"), path -> true, null, path -> {});
		ScreenImpl.setScreen(browser.withFileActions(restore, save).withReader(AutoTestScreens::sampleFile));
	}

	/** A mod and a config with their older versions, written out so the screen reads real files; every other one is missing. */
	private static FileDetails sampleFile(ChangeBrowserProjection.FileRow file, String beforeHash) throws IOException {
		Path folder = Files.createTempDirectory("automodpack-sample");
		Path now = folder.resolve("now");
		Path before = folder.resolve("before");
		if (file.path().equals("mods/sodium-fabric-0.6.13.jar")) {
			writeMod(now, "0.6.13", "CloudRenderer", "clouds.png");
			writeMod(before, "0.6.12", "ChunkSorter", "old_clouds.png");
		} else if (file.path().equals("config/sodium-options.json")) {
			String options = """
					{
					  "quality": {
					    "weather_quality": "%s",
					    "leaves_quality": "DEFAULT",
					    "enable_vignette": true
					  },
					  "performance": {
					    "chunk_threads": %s,
					    "use_fog_occlusion": true
					  }
					}
					""";
			Files.writeString(now, options.formatted("FAST", 4));
			Files.writeString(before, options.formatted("FANCY", 0));
		} else {
			return null;
		}
		return FileDetails.read(file.path(), now, before);
	}

	private static void writeMod(Path jar, String version, String... changing) throws IOException {
		String metadata = """
				{"schemaVersion": 1, "id": "sodium", "name": "Sodium", "version": "%s", "environment": "client",
				"authors": ["JellySquid", {"name": "IMS212"}], "depends": {"minecraft": "*", "fabric-api": "*"},
				"description": "Sodium is a powerful rendering engine that improves frame rates and reduces stutter."}
				""";
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			writeEntry(zip, "fabric.mod.json", metadata.formatted(version));
			writeEntry(
					zip, "net/caffeinemc/mods/sodium/client/render/chunk/compile/executor/ChunkBuilder.class", version);
			writeEntry(zip, "net/caffeinemc/mods/sodium/client/render/" + changing[0] + ".class", "");
			writeEntry(zip, "assets/sodium/textures/" + changing[1], "");
			for (int index = 1; index <= 24; index++) {
				writeEntry(zip, "net/caffeinemc/mods/sodium/mixin/Mixin" + index + ".class", "");
			}
		}
	}

	private static void writeEntry(ZipOutputStream zip, String name, String content) throws IOException {
		zip.putNextEntry(new ZipEntry(name));
		zip.write(content.getBytes(StandardCharsets.UTF_8));
		zip.closeEntry();
	}

	private static ChangeSet.Change change(
			String path,
			ChangeSet.Kind kind,
			long size,
			String group,
			String... references) {
		String hash = HashUtils.sha1(path);
		String before = kind == ChangeSet.Kind.ADDED ? null : hash;
		String after = kind == ChangeSet.Kind.REMOVED ? null : hash;
		Long beforeSize = kind == ChangeSet.Kind.MODIFIED ? size - size / 10 : null;
		return new ChangeSet.Change(
				path, kind,
				List.of(
						new ChangeSet.Occurrence(
								"catalogue", path, size, beforeSize, before, after, null, List.of(group),
								List.of(references))));
	}

	private static FailureRequest failure(Runnable retry) {
		IOException cause = new IOException("Connection reset by peer");
		return FailureRequest.of(
				cause, "automodpack.error.update", FailureCategory.CONNECTION, FailureDestination.CURRENT_SCREEN,
				retry);
	}

	private static void crossVersion(boolean loader, boolean canSwitch, boolean installAnyway) {
		String target = loader ? "Minecraft 26.3 / neoforge 26.3.0.76" : "Minecraft 1.21.1 / fabric 0.16.10";
		String current = "Minecraft 26.3 / fabric 0.18.4";
		List<String> paragraphs = new ArrayList<>();
		if (loader) {
			paragraphs.add(VersionedText.str("automodpack.crossVersion.loaderMismatch"));
		} else {
			paragraphs.add(VersionedText.str("automodpack.crossVersion.pack", "All The Chaos", "214", "1.2 GiB"));
		}
		paragraphs.add(VersionedText.str("automodpack.crossVersion.versions", target, current));
		if (canSwitch) {
			paragraphs.add(VersionedText.str("automodpack.crossVersion.instanceWarning"));
		} else if (installAnyway) {
			paragraphs.add(VersionedText.str("automodpack.crossVersion.manualInstall", target));
		} else {
			paragraphs.add(VersionedText.str("automodpack.crossVersion.manual", target));
		}
		String title = loader ? "automodpack.crossVersion.loaderTitle" : "automodpack.crossVersion.title";
		ScreenManager.show(Prompts.crossVersion(title, paragraphs, canSwitch, installAnyway));
	}

	private static void worldGuard(WorldModpackWarningScreen.Reason reason, boolean switchAvailable) {
		String current = reason == WorldModpackWarningScreen.Reason.NO_ACTIVE_PACK ? "" : "All The Chaos";
		String expected = reason == WorldModpackWarningScreen.Reason.DIFFERENT_PACK ? "Alpha Pack" : "All The Chaos";
		WorldModpackWarningScreen.Model model = new WorldModpackWarningScreen.Model(
				"New World", expected, "2026-12-08 19:53", current, reason, switchAvailable);
		ScreenImpl.setScreen(
				new WorldModpackWarningScreen(
						ScreenImpl.currentScreen(), model, () -> {}, () -> {}, () -> {}, () -> {}));
	}

	private static void manualDownload(ManualDownloadView view) {
		ScreenImpl.setScreen(new ManualDownloadScreen(ScreenImpl.currentScreen(), view, "All The Chaos", () -> {}));
	}

	/** Browser downloads of which the first {@code ready} have arrived; one name is longer than any row. */
	private record FakeManualDownload(int totalCount, int resolvedCount, boolean watchReadable, boolean linksFailed)
			implements ManualDownloadView {
		@Override
		public List<Item> items() {
			List<Item> items = new ArrayList<>();
			for (int i = 0; i < totalCount; i++) {
				String name = i == 1
						? "[1.21.1-1.21.8] a-rather-long-optional-tweaks-addon-name-for-fabric-and-neoforge-2.14.0+build.77.jar"
						: "farmers-delight-refabricated-" + (i + 1) + ".4.2.jar";
				items.add(
						new Item(
								"mods/" + name, name, HashUtils.sha1(name), 2_811_004L + i * 91_000L,
								"https://example.org"));
			}
			return items;
		}

		@Override
		public boolean isResolved(String sha1) {
			return items().stream().limit(resolvedCount).anyMatch(item -> item.sha1().equals(sha1));
		}

		@Override
		public Path watchDirectory() {
			return Path.of("/home/player/Downloads");
		}

		@Override
		public void offer(Collection<Path> files) {}

		@Override
		public void openItemUrl(Item item) {}

		@Override
		public void openAllUrls() {}

		@Override
		public void openWatchDirectory() {}

		@Override
		public boolean isCancelled() {
			return false;
		}
	}

	/** A download frozen mid-transfer: two files in flight, one failure, about a third done. */
	private static final class FakeDownload implements DownloadView {
		@Override
		public boolean isRunning() {
			return true;
		}

		@Override
		public boolean isCancelled() {
			return false;
		}

		@Override
		public String getStage() {
			return "81/214";
		}

		@Override
		public double getPrecisePercentage() {
			return 37.4;
		}

		@Override
		public long getDownloadSpeed() {
			return 4_718_592L;
		}

		@Override
		public long getETA() {
			return 42L;
		}

		@Override
		public long acquired() {
			return 81L;
		}

		@Override
		public long failed() {
			return 1L;
		}

		@Override
		public List<String> downloadingNames() {
			return List.of("sodium-fabric-0.6.13+mc26.3.jar", "complementary-reimagined-r5.5.1.zip");
		}

		@Override
		public void cancelAllAndShutdown() {}
	}
}
