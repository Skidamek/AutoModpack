package pl.skidam.automodpack.client.autotest;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.Screenshot;
import net.minecraft.client.resources.language.LanguageManager;
import net.minecraft.client.gui.components.AbstractSelectionList;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import javax.imageio.ImageIO;

import pl.skidam.automodpack_core.screen.ScreenshotSettler;

/** Captures state dumps and screenshots of the running client. */
final class AutoTestCapture {
	private static final long SCREENSHOT_SETTLE_TIMEOUT_SECONDS = 30;
	private static final AtomicReference<PendingScreenshot> PENDING_SCREENSHOT = new AtomicReference<>();
	private static final List<Shown> TOASTS = new ArrayList<>();
	private static final Map<VersionedScreen, List<String>> CUT_HEADERS = Collections.synchronizedMap(new WeakHashMap<>());

	private AutoTestCapture() {
	}

	static void recordToast(String title, String description) {
		synchronized (TOASTS) {
			TOASTS.add(new Shown(title, description));
		}
	}

	static void recordHeaderCut(VersionedScreen screen, List<String> cut) {
		CUT_HEADERS.put(screen, cut);
	}

	private static List<Shown> toasts() {
		synchronized (TOASTS) {
			return List.copyOf(TOASTS);
		}
	}

	private static List<String> cutHeaderText(Screen screen) {
		if (!(screen instanceof VersionedScreen versioned)) return List.of();
		List<String> cut = CUT_HEADERS.get(versioned);
		return cut == null ? List.of() : cut;
	}

	static JsonObject state() {
		Minecraft minecraft = Minecraft.getInstance();
		Screen s = AutoTestUiDriver.currentScreen();
		JsonObject o = AutoTestTransport.base();
		o.addProperty("ready", AutoTestBridge.clientReady());
		o.addProperty("reloadFinished", AutoTestBridge.reloadFinished());
		o.addProperty("reloadCount", AutoTestBridge.reloadCount());
		o.addProperty("loading", overlayVisible(minecraft));
		o.addProperty("inWorld", minecraft.level != null);
		o.addProperty("screenName", AutoTestUiDriver.normalizedScreenName(s));
		o.addProperty("screenClass", s == null ? null : s.getClass().getName());
		o.addProperty("title", s == null ? null : s.getTitle().getString());
		o.addProperty("screenRevision", AutoTestUiDriver.screenRevision(s));
		o.addProperty("guiScale", guiScale(minecraft.options));
		o.addProperty("windowWidth", minecraft.getWindow().getWidth());
		o.addProperty("guiScaledWidth", minecraft.getWindow().getGuiScaledWidth());
		o.addProperty("mipmapLevels", mipmapLevels(minecraft.options));
		o.addProperty("languageSelected", languageSelected(minecraft.getLanguageManager()));
		o.addProperty("jumpKey", keyBind(minecraft.options, "key.jump"));
		return o;
	}

	private static int guiScale(Options options) {
		/*? if >=1.19.2 {*/
		return options.guiScale().get();
		/*?} else {*/
		/*return options.guiScale;
		*//*?}*/
	}

	private static int mipmapLevels(Options options) {
		/*? if >=1.19.2 {*/
		return options.mipmapLevels().get();
		/*?} else {*/
		/*return options.mipmapLevels;
		*//*?}*/
	}

	private static String languageSelected(LanguageManager languages) {
		/*? if >=1.20.1 {*/
		return languages.getSelected();
		/*?} else {*/
		/*var selected = languages.getSelected();
		return selected == null ? "" : selected.getCode();
		*//*?}*/
	}

	private static boolean overlayVisible(Minecraft minecraft) {
		/*? if >=26.2 {*/
		return minecraft.gui.overlay() != null;
		/*?} else {*/
		/*return minecraft.getOverlay() != null;
		*//*?}*/
	}

	private static String keyBind(Options options, String name) {
		for (KeyMapping mapping : options.keyMappings) {
			if (name.equals(mapping.getName())) return mapping.saveString();
		}
		return "";
	}

	static JsonObject gui() {
		Screen s = AutoTestUiDriver.currentScreen();
		JsonObject o = AutoTestTransport.base();
		o.addProperty("screenName", AutoTestUiDriver.normalizedScreenName(s));
		o.addProperty("screenClass", s == null ? null : s.getClass().getName());
		o.addProperty("title", s == null ? null : s.getTitle().getString());
		o.addProperty("screenWidth", s == null ? 0 : s.width);
		o.addProperty("screenHeight", s == null ? 0 : s.height);
		o.addProperty("screenRevision", AutoTestUiDriver.screenRevision(s));
		o.addProperty("language", Minecraft.getInstance().options.languageCode);
		JsonArray cut = new JsonArray();
		cutHeaderText(s).forEach(cut::add);
		o.add("cutText", cut);
		AutoTestUiDriver.GuiElements elements = AutoTestUiDriver.elements(s);
		// Label fit is our copy's rule; vanilla screens and their mod-added buttons are not ours to judge.
		boolean ours = s instanceof VersionedScreen;
		o.add("buttons", elementsJson(elements.buttons(), ours));
		o.add("textFields", elementsJson(elements.textFields(), ours));
		o.add("other", elementsJson(elements.other(), ours));
		JsonArray entries = new JsonArray();
		if (s != null) {
			for (GuiEventListener child : s.children()) listEntries(child, entries);
		}
		o.add("listEntries", entries);
		JsonArray toasts = new JsonArray();
		for (Shown toast : toasts()) {
			JsonObject shown = new JsonObject();
			shown.addProperty("title", toast.title());
			shown.addProperty("description", toast.description());
			toasts.add(shown);
		}
		o.add("toasts", toasts);
		return o;
	}

	/** Rows of other mods' selection lists (Mod Menu's mod list), by the text they narrate; rows are not widgets. */
	private static void listEntries(GuiEventListener listener, JsonArray entries) {
		if (listener instanceof AbstractSelectionList<?> list) {
			for (Object entry : list.children()) {
				if (entry instanceof ObjectSelectionList.Entry<?> row) entries.add(row.getNarration().getString());
			}
			return;
		}
		if (listener instanceof Screen || !(listener instanceof ContainerEventHandler container)) return;
		for (GuiEventListener child : container.children()) listEntries(child, entries);
	}

	private static JsonArray elementsJson(List<AutoTestUiDriver.GuiElement> elements, boolean measureLabels) {
		JsonArray a = new JsonArray();
		for (AutoTestUiDriver.GuiElement e : elements) {
			JsonObject o = new JsonObject();
			o.addProperty("id", e.id());
			o.addProperty("text", e.text());
			List<String> keys = e.translationKeys();
			if (keys.size() == 1) o.addProperty("key", keys.get(0));
			else if (keys.size() > 1) {
				// Several lang keys may share a rendered value (e.g. two "Download" labels); matching treats them as a set.
				JsonArray arr = new JsonArray();
				keys.forEach(arr::add);
				o.add("keys", arr);
			}
			o.addProperty("x", e.x());
			o.addProperty("y", e.y());
			o.addProperty("width", e.width());
			o.addProperty("height", e.height());
			int overflow = measureLabels ? e.labelOverflow() : 0;
			if (overflow > 0) o.addProperty("labelOverflow", overflow);
			o.addProperty("enabled", e.enabled());
			o.addProperty("visible", e.visible());
			Boolean checked = e.checked();
			if (checked != null) o.addProperty("checked", checked);
			o.addProperty("type", e.type());
			o.addProperty("class", e.className());
			a.add(o);
		}
		return a;
	}

	static String screenshot(JsonObject req) throws Exception {
		if (!Boolean.getBoolean("automodpack.autotest.render")) {
			throw new IOException("screenshots require a scenario with renderClient: true");
		}
		Path dir = AutoTestBridge.bridgeDir();
		if (dir == null) throw new IOException("bridge directory is unavailable");
		String name = screenshotName(AutoTestTransport.optString(req, "name"));
		Path screenshots = dir.resolve("screenshots");
		Files.createDirectories(screenshots);
		Path path = screenshots.resolve(name + ".png");
		CompletableFuture<String> captured = new CompletableFuture<>();
		Minecraft minecraft = Minecraft.getInstance();
		minecraft.execute(() -> queueScreenshot(captured, path));
		try {
			return captured.get(SCREENSHOT_SETTLE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		} catch (TimeoutException e) {
			abandonScreenshot(captured, path);
			throw new IOException("screenshot did not settle within " + SCREENSHOT_SETTLE_TIMEOUT_SECONDS + " seconds", e);
		}
	}

	private static void abandonScreenshot(CompletableFuture<String> captured, Path path) {
		captured.completeExceptionally(new IOException("screenshot did not settle within " + SCREENSHOT_SETTLE_TIMEOUT_SECONDS + " seconds"));
		PendingScreenshot pending = PENDING_SCREENSHOT.get();
		if (pending != null && pending.captured() == captured && PENDING_SCREENSHOT.compareAndSet(pending, null)) pending.logTimeout();
		else AutoTestBridge.LOGGER.error("AutoModpack autotest screenshot {} did not settle: capture was not pending on the render thread", path.getFileName());
	}

	private static void queueScreenshot(CompletableFuture<String> captured, Path path) {
		if (captured.isDone()) return;
		Screen targetScreen = AutoTestUiDriver.currentScreen();
		if (targetScreen == null) {
			AutoTestBridge.LOGGER.error("AutoModpack autotest screenshot {} rejected: there is no active screen", path.getFileName());
			captured.completeExceptionally(new IOException("cannot capture a screenshot without an active screen"));
			return;
		}
		if (!claimPendingSlot(new PendingScreenshot(captured, path, targetScreen))) captured.completeExceptionally(new IOException("another screenshot is already pending"));
	}

	private static boolean claimPendingSlot(PendingScreenshot next) {
		CompletableFuture<String> captured = next.captured();
		while (!captured.isDone()) {
			PendingScreenshot existing = PENDING_SCREENSHOT.get();
			if (existing != null && !existing.captured().isDone()) return false;
			if (!PENDING_SCREENSHOT.compareAndSet(existing, next)) continue;
			if (captured.isDone()) PENDING_SCREENSHOT.compareAndSet(next, null);
			return true;
		}
		return true;
	}

	static void onFrameRendered() {
		PendingScreenshot pending = PENDING_SCREENSHOT.get();
		if (pending == null) return;
		if (pending.captured().isDone()) {
			PENDING_SCREENSHOT.compareAndSet(pending, null);
			return;
		}
		ScreenshotSettler.Frame frame = captureFrame();
		ScreenshotSettler.Observation observation = pending.observe(frame);
		if (observation == ScreenshotSettler.Observation.WAIT) return;
		if (!PENDING_SCREENSHOT.compareAndSet(pending, null)) return;
		if (observation == ScreenshotSettler.Observation.TARGET_GONE) {
			AutoTestBridge.LOGGER.info("AutoModpack autotest screenshot {} skipped: {}", pending.path().getFileName(), describe(pending.targetScreen(), frame));
			pending.captured().complete(pending.skippedResponse(frame).toString());
			return;
		}
		try {
			Minecraft minecraft = Minecraft.getInstance();
			/*? if >=26.2 {*/
			Screenshot.takeScreenshot(minecraft.gameRenderer.mainRenderTarget(), 1, image -> completeScreenshot(pending.captured(), pending.path(), image));
		/*?} else if >=1.21.6 {*/
			/*Screenshot.takeScreenshot(minecraft.getMainRenderTarget(), 1, image -> completeScreenshot(pending.captured(), pending.path(), image));
			*//*?} else if >=1.21.5 {*/
			/*Screenshot.takeScreenshot(minecraft.getMainRenderTarget(), image -> completeScreenshot(pending.captured(), pending.path(), image));
			*//*?} else {*/
			/*completeScreenshot(pending.captured(), pending.path(), Screenshot.takeScreenshot(minecraft.getMainRenderTarget()));
			*//*?}*/
		} catch (Exception e) {
			pending.captured().completeExceptionally(e);
		}
	}

	private record Shown(String title, String description) {}

	private static final class PendingScreenshot {
		private final CompletableFuture<String> captured;
		private final Path path;
		private final Screen targetScreen;
		private final ScreenshotSettler settler;
		private volatile ScreenshotSettler.Frame lastFrame;

		private PendingScreenshot(CompletableFuture<String> captured, Path path, Screen targetScreen) {
			this.captured = captured;
			this.path = path;
			this.targetScreen = targetScreen;
			this.settler = new ScreenshotSettler(targetScreen);
		}

		private ScreenshotSettler.Observation observe(ScreenshotSettler.Frame frame) {
			lastFrame = frame;
			return settler.observe(frame);
		}

		private JsonObject skippedResponse(ScreenshotSettler.Frame frame) {
			JsonObject response = AutoTestTransport.base();
			response.addProperty("skipped", true);
			response.addProperty("reason", describe(targetScreen, frame));
			return response;
		}

		private void logTimeout() {
			ScreenshotSettler.Frame frame = lastFrame;
			AutoTestBridge.LOGGER.error("AutoModpack autotest screenshot {} did not settle: {}", path.getFileName(), frame == null ? "no rendered frame observed" : describe(targetScreen, frame));
		}

		private CompletableFuture<String> captured() {
			return captured;
		}

		private Path path() {
			return path;
		}

		private Screen targetScreen() {
			return targetScreen;
		}
	}

	private static ScreenshotSettler.Frame captureFrame() {
		Minecraft minecraft = Minecraft.getInstance();
		/*? if >=26.2 {*/
		// Since 26.2 Gui owns the render overlay; sample it after GameRenderer rendered the frame.
		return new ScreenshotSettler.Frame(AutoTestUiDriver.currentScreen(), minecraft.gui.overlay() != null);
		/*?} else {*/
		/*return new ScreenshotSettler.Frame(AutoTestUiDriver.currentScreen(), minecraft.getOverlay() != null);
		*//*?}*/
	}

	private static String describe(Screen targetScreen, ScreenshotSettler.Frame frame) {
		return "targetScreen=" + targetScreen.getClass().getName() + ", renderedScreen=" + (frame.screen() == null ? "<none>" : frame.screen().getClass().getName()) + ", overlayVisible=" + frame.overlayVisible();
	}

	private static void completeScreenshot(CompletableFuture<String> captured, Path path, NativeImage source) {
		try (source) {
			if (captured.isDone()) return;
			BufferedImage image = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_ARGB);
			image.setRGB(0, 0, source.getWidth(), source.getHeight(), source.makePixelArray(), 0, source.getWidth());
			if (!ImageIO.write(image, "png", path.toFile())) throw new IOException("Java PNG encoder is unavailable");
			JsonObject response = AutoTestTransport.base();
			response.addProperty("path", AutoTestTransport.BRIDGE_DIR + "/screenshots/" + path.getFileName());
			response.addProperty("width", source.getWidth());
			response.addProperty("height", source.getHeight());
			captured.complete(response.toString());
		} catch (Exception e) {
			captured.completeExceptionally(e);
		}
	}

	private static String screenshotName(String requested) {
		String source = requested.isBlank() ? "screen" : requested;
		StringBuilder safe = new StringBuilder();
		for (int index = 0; index < source.length(); index++) {
			char character = source.charAt(index);
			if (Character.isLetterOrDigit(character) || character == '-' || character == '_') {
				safe.append(character);
			} else if (safe.length() > 0 && safe.charAt(safe.length() - 1) != '-') {
				safe.append('-');
			}
		}
		return safe.length() == 0 ? "screen" : safe.toString();
	}
}
