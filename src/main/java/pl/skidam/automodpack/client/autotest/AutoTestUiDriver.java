package pl.skidam.automodpack.client.autotest;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
/*? if >=1.21.6 {*/
import net.minecraft.client.gui.screens.GenericMessageScreen;
/*?}*/
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.multiplayer.ServerData;
import pl.skidam.automodpack.client.ClientConnections;
import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.screen.MessageScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack.client.ui.widget.DropdownWidget;
import pl.skidam.automodpack.client.ui.widget.GroupSelectionList;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack.client.ui.widget.UniformList;
import pl.skidam.automodpack.client.ui.widget.UnverifiedJarList;
import pl.skidam.automodpack_core.screen.Prompt;
import pl.skidam.automodpack_core.text.L10n;
/*? if >= 1.21.10 {*/
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
/*?}*/
import net.minecraft.network.chat.Component;
/*? if >= 1.19.2 {*/
import net.minecraft.network.chat.contents.TranslatableContents;
/*?} else {*/
/*import net.minecraft.network.chat.TranslatableComponent;
*//*?}*/

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

/** Drives the Minecraft screens: inspecting widgets, clicking, typing, scrolling and moving between screens. */
final class AutoTestUiDriver {
	private AutoTestUiDriver() {
	}

	static Screen currentScreen() {
		return ScreenImpl.currentScreen();
	}

	static String normalizedScreenName(Screen screen) {
		if (screen == null) return null;
		if (screen instanceof TitleScreen) return "TitleScreen";
		if (screen instanceof ConnectScreen) return "ConnectScreen";
		if (screen instanceof DisconnectedScreen) return "DisconnectedScreen";
		if (screen instanceof JoinMultiplayerScreen) return "JoinMultiplayerScreen";
		/*? if >=1.21.6 {*/
		if (screen instanceof GenericMessageScreen) return "GenericMessageScreen";
		/*?}*/
		if (screen instanceof MessageScreen message) {
			if (message.promptKind() == Prompt.Kind.VALIDATION) return "FingerprintVerificationScreen";
			if (message.promptKind() == Prompt.Kind.RESTART) return "Restart";
			return "MessageScreen";
		}
		return screen.getClass().getSimpleName();
	}

	static String click(JsonObject req) {
		Screen s = currentScreen();
		if (s == null) return AutoTestTransport.err("no screen");
		if (screenRevision(s) != AutoTestTransport.optLong(req, "screenRevision", -1)) return AutoTestTransport.err("stale_screen", "GUI screen changed before click");

		int button = AutoTestTransport.optInt(req, "button", 0);
		int x;
		int y;
		if (AutoTestTransport.has(req, "id")) {
			GuiElement e = elements(s).byId(AutoTestTransport.optInt(req, "id", -1));
			if (e == null) return AutoTestTransport.err("no gui element with id " + AutoTestTransport.optInt(req, "id", -1));
			if (AutoTestTransport.has(req, "enable") && req.get("enable").getAsBoolean() && e.widget() instanceof Button) {
				e.widget().active = true;
			}
			int[] point = e.clickPoint();
			x = point[0];
			y = point[1];
		} else {
			x = AutoTestTransport.optInt(req, "x", -1);
			y = AutoTestTransport.optInt(req, "y", -1);
			if (x < 0 || y < 0) return AutoTestTransport.err("click needs either id or x/y");
		}

		s.mouseMoved(x, y);
		/*? if >= 26.3 {*/
		if (button == 0) button = 1;
		/*?}*/
		/*? if >= 1.21.10 {*/
		MouseButtonEvent event = new MouseButtonEvent(x, y, new MouseButtonInfo(button, 0));
		s.mouseClicked(event, false);
		s.mouseReleased(event);
		/*?} else {*/
		/*s.mouseClicked(x, y, button);
		s.mouseReleased(x, y, button);
		*//*?}*/
		return AutoTestTransport.ok();
	}

	static String text(JsonObject req) {
		Screen s = currentScreen();
		if (s == null) return AutoTestTransport.err("no screen");
		if (screenRevision(s) != AutoTestTransport.optLong(req, "screenRevision", -1)) return AutoTestTransport.err("stale_screen", "GUI screen changed before text input");

		int id = AutoTestTransport.optInt(req, "id", -1);
		GuiElement e = elements(s).byId(id);
		if (e == null || !(e.widget() instanceof EditBox editBox)) {
			return AutoTestTransport.err("no text field with id " + id);
		}

		editBox.setValue(AutoTestTransport.optString(req, "text"));
		return AutoTestTransport.ok();
	}

	/** Opens the pause menu the way Escape does in a world, where no screen is open to take a key press. */
	static String pause() {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft.level == null) return AutoTestTransport.err("not in a world");
		minecraft.pauseGame(false);
		return AutoTestTransport.ok();
	}

	static String clipboard() {
		JsonObject answer = AutoTestTransport.base();
		answer.addProperty("text", Minecraft.getInstance().keyboardHandler.getClipboard());
		return answer.toString();
	}

	/** Autotest accounts are offline, and a world opened to LAN otherwise asks Mojang about every joiner. */
	static String allowOfflineLan() {
		var world = Minecraft.getInstance().getSingleplayerServer();
		if (world == null) return AutoTestTransport.err("not in a singleplayer world");
		world.setUsesAuthentication(false);
		return AutoTestTransport.ok();
	}

	/** Opens the chat input in a world, optionally prefilled with {@code text}. */
	static String openChat(JsonObject req) {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft.level == null) return AutoTestTransport.err("not in a world");
		String text = AutoTestTransport.optString(req, "text");
		/*? if >= 1.21.9 {*/
		ScreenImpl.setScreen(new ChatScreen(text, false));
		/*?} else {*/
		/*ScreenImpl.setScreen(new ChatScreen(text));
		*//*?}*/
		return AutoTestTransport.ok();
	}

	static String key(JsonObject req) {
		Screen s = currentScreen();
		if (s == null) return AutoTestTransport.err("no screen");
		if (AutoTestTransport.has(req, "screenRevision") && screenRevision(s) != AutoTestTransport.optLong(req, "screenRevision", -1)) return AutoTestTransport.err("stale_screen", "GUI screen changed before key input");
		int keyCode = AutoTestTransport.optInt(req, "keyCode", -1);
		if (keyCode < 0) return AutoTestTransport.err("keyCode is required");
		int scanCode = AutoTestTransport.optInt(req, "scanCode", 0);
		if (keyCode == 256) {
			keyCode = InputConstants.KEY_ESCAPE;
		} else if (keyCode == 257) {
			keyCode = InputConstants.KEY_RETURN;
		} else if (keyCode == 258) {
			keyCode = InputConstants.KEY_TAB;
			/*? if >=26.4 {*/
			// 26.4 navigates by the second value.
			scanCode = InputConstants.KEYCODE_TAB;
			/*?}*/
		} else if (keyCode == 264) {
			keyCode = InputConstants.KEY_DOWN;
			/*? if >=26.4 {*/
			scanCode = InputConstants.KEYCODE_DOWN;
			/*?}*/
		} else if (keyCode == 335) {
			keyCode = InputConstants.KEY_NUMPADENTER;
		}
		int modifiers = AutoTestTransport.optInt(req, "modifiers", 0);
		/*? if >= 1.21.9 {*/
		s.keyPressed(VersionedControl.keyEvent(keyCode, scanCode, modifiers));
		/*?} else {*/
		/*s.keyPressed(keyCode, scanCode, modifiers);
		*//*?}*/
		return AutoTestTransport.ok();
	}

	static String scroll(JsonObject req) {
		Screen s = currentScreen();
		if (s == null) return AutoTestTransport.err("no screen");
		if (AutoTestTransport.has(req, "screenRevision") && screenRevision(s) != AutoTestTransport.optLong(req, "screenRevision", -1)) return AutoTestTransport.err("stale_screen", "GUI screen changed before scroll");
		double x;
		double y;
		if (AutoTestTransport.has(req, "id")) {
			GuiElement e = elements(s).byId(AutoTestTransport.optInt(req, "id", -1));
			if (e == null) return AutoTestTransport.err("no gui element with id " + AutoTestTransport.optInt(req, "id", -1));
			x = e.x() + e.width() / 2.0;
			y = e.y() + e.height() / 2.0;
		} else {
			x = AutoTestTransport.optDouble(req, "x", s.width / 2.0);
			y = AutoTestTransport.optDouble(req, "y", s.height / 2.0);
		}
		double dx = AutoTestTransport.optDouble(req, "dx", 0.0);
		double dy = AutoTestTransport.optDouble(req, "dy", 0.0);
		/*? if >= 1.20.2 {*/
		s.mouseScrolled(x, y, dx, dy);
		/*?} else {*/
		/*s.mouseScrolled(x, y, dy);
		*//*?}*/
		return AutoTestTransport.ok();
	}

	static String connect(JsonObject req) {
		String host = AutoTestTransport.optString(req, "host");
		if (host.isBlank()) return AutoTestTransport.err("host is required");

		ServerData serverData = new ServerData("AutoTest", host
				/*? if >= 1.20.4 {*/, ServerData.Type.OTHER/*?} else {*//*, false*//*?}*/);
		ClientConnections.connect(serverData, new TitleScreen());
		return AutoTestTransport.ok();
	}

	static String disconnect() {
		ClientConnections.leaveWorld(new TitleScreen());
		return AutoTestTransport.ok();
	}

	static String quit() {
		Minecraft.getInstance().stop();
		return AutoTestTransport.ok();
	}

	static GuiElements elements(Screen screen) {
		if (screen == null) return new GuiElements(List.of());

		// children() (and nested ContainerEventHandler children) is what rebuildWidgets replaces.
		// Never scrape fields: that also picks up Screen.focused, which keeps the pre-rebuild widget with
		// stale text and visible=true - a ghost that could satisfy wait_for/no_element.
		LinkedHashSet<AbstractWidget> widgets = new LinkedHashSet<>();
		List<UniformList<?>> rowViewports = new ArrayList<>();
		for (GuiEventListener child : screen.children()) collectAttachedWidgets(child, widgets, rowViewports);
		// Dropdown menus are not screen children (the frame renders them in its overlay pass), so their rows are
		// collected through the screen itself.
		if (screen instanceof VersionedScreen versioned) {
			for (RowListWidget menu : versioned.openMenus()) rowViewports.add(menu);
		}

		List<GuiElement> result = new ArrayList<>();
		int id = 0;
		for (AbstractWidget widget : widgets) result.add(GuiElement.of(id++, widget));
		// Scrollable lists are represented by one clickable element per row; the row's
		// text, enabled and checked state covers the controls inside it. Row collection must not
		// depend on the list being an AbstractWidget: older Minecraft lists are only GuiEventListeners.
		for (UniformList<?> viewport : rowViewports) {
			for (int index = 0; index < viewport.rowCount(); index++) {
				if (viewport.rowView(index) != null) result.add(GuiElement.ofRow(id++, viewport, index));
			}
		}
		return new GuiElements(result);
	}

	private static void collectAttachedWidgets(GuiEventListener listener, LinkedHashSet<AbstractWidget> widgets, List<UniformList<?>> rowViewports) {
		if (listener instanceof AbstractWidget widget) widgets.add(widget);
		// Row viewport lists are emitted as one element per row carrying the row's text and
		// checkbox state; buttons inside rows (a row's help control) stay individually addressable.
		if (listener instanceof UniformList<?> viewport && !(listener instanceof UnverifiedJarList)) {
			rowViewports.add(viewport);
			if (listener instanceof ContainerEventHandler container) {
				viewport.syncLayout();
				int top = viewport.viewportTop();
				int bottom = viewport.viewportBottom();
				for (GuiEventListener child : container.children()) collectRowButtons(child, widgets, top, bottom);
			}
			return;
		}
		if (listener instanceof Screen || !(listener instanceof ContainerEventHandler container)) return;
		for (GuiEventListener child : container.children()) collectAttachedWidgets(child, widgets, rowViewports);
	}

	private static void collectRowButtons(GuiEventListener listener, LinkedHashSet<AbstractWidget> widgets, int viewportTop, int viewportBottom) {
		if (listener instanceof ContainerEventHandler container) {
			for (GuiEventListener child : container.children()) collectRowButtons(child, widgets, viewportTop, viewportBottom);
			return;
		}
		if (!(listener instanceof AbstractWidget widget)) return;
		// The row element stands for its primary control; a bare widget would duplicate the row.
		if (listener instanceof CheckboxWidget || listener instanceof GroupSelectionList.RowPrimaryControl) return;
		int y = VersionedScreen.widgetY(widget);
		if (y < viewportTop || y + widget.getHeight() > viewportBottom) return;
		widgets.add(widget);
	}

	static List<String> translationKeys(Component component) {
		if (component == null) return List.of();
		/*? if >= 1.19.2 {*/
		if (component.getContents() instanceof TranslatableContents translatable) return List.of(translatable.getKey());
		/*?} else {*/
		/*if (component instanceof TranslatableComponent translatable) return List.of(translatable.getKey());
		*//*?}*/
		for (Component sibling : component.getSiblings()) {
			List<String> keys = translationKeys(sibling);
			if (!keys.isEmpty()) return keys;
		}
		// Our own keys render as plain L10n literals (never vanilla translatables, so a server pack cannot
		// puppeteer our UI), so the translation key is recovered from the rendered text for stable matching.
		return L10n.keysFor(component.getString());
	}

	static long screenRevision(Screen screen) {
		if (screen == null) return 0;
		long revision = System.identityHashCode(screen);
		for (GuiEventListener child : screen.children()) {
			revision = hashListener(revision, child);
		}
		if (screen instanceof VersionedScreen versioned) {
			for (RowListWidget menu : versioned.openMenus()) {
				revision = revision * 31 + System.identityHashCode(menu);
				revision = revision * 31 + menu.rowCount();
			}
		}
		return revision;
	}

	private static long hashListener(long revision, GuiEventListener listener) {
		revision = revision * 31 + System.identityHashCode(listener);
		if (listener instanceof UniformList<?> viewport && !(listener instanceof UnverifiedJarList)) {
			revision = revision * 31 + viewport.rowCount();
		}
		if (!(listener instanceof Screen) && listener instanceof ContainerEventHandler container) {
			for (GuiEventListener child : container.children()) {
				revision = hashListener(revision, child);
			}
		}
		return revision;
	}

	record GuiElements(List<GuiElement> all) {
		GuiElement byId(int id) {
			for (GuiElement element : all) {
				if (element.id() == id) return element;
			}
			return null;
		}

		List<GuiElement> buttons() {
			return all.stream().filter(e -> e.widget() instanceof Button).toList();
		}

		List<GuiElement> textFields() {
			return all.stream().filter(e -> e.widget() instanceof EditBox).toList();
		}

		List<GuiElement> other() {
			return all.stream().filter(e -> !(e.widget() instanceof Button) && !(e.widget() instanceof EditBox)).toList();
		}
	}

	/** One clickable GUI thing: a regular widget, or one row of a scrollable list. */
	record GuiElement(int id, AbstractWidget widget, UniformList<?> rows, int rowIndex, String rowText, boolean rowEnabled, Boolean rowChecked) {
		static GuiElement of(int id, AbstractWidget widget) {
			return new GuiElement(id, widget, null, -1, "", false, null);
		}

		static GuiElement ofRow(int id, UniformList<?> rows, int rowIndex) {
			UniformList.RowView view = rows.rowView(rowIndex);
			return new GuiElement(id, null, rows, rowIndex, view.text(), view.enabled(), view.checked());
		}

		String text() {
			if (rows != null) return rowText;
			return widget instanceof EditBox editBox ? editBox.getValue() : widget.getMessage().getString();
		}

		List<String> translationKeys() {
			return rows != null ? List.of() : AutoTestUiDriver.translationKeys(widget.getMessage());
		}

		int x() {
			if (rows != null) return rows.rowLeft();
			/*? if >= 1.19.4 {*/
			return widget.getX();
			/*?} else {*/
			/*return widget.x;
			*//*?}*/
		}

		int y() {
			if (rows != null) return rows.rowTop(rowIndex);
			/*? if >= 1.19.4 {*/
			return widget.getY();
			/*?} else {*/
			/*return widget.y;
			*//*?}*/
		}

		int width() {
			return rows != null ? rows.rowWidth() : widget.getWidth();
		}

		int height() {
			return rows != null ? rows.rowHeight() : widget.getHeight();
		}

		/** Center of the element's current bounds; list rows are scrolled into view first so scrolled-out rows still receive the click. */
		int[] clickPoint() {
			if (rows != null) {
				rows.revealRow(rowIndex);
				return new int[] { rows.rowLeft() + rows.rowWidth() / 2, rows.rowTop(rowIndex) + rows.rowHeight() / 2 };
			}
			return new int[] { x() + width() / 2, y() + height() / 2 };
		}

		boolean enabled() {
			return rows != null ? rowEnabled : widget.active;
		}

		boolean visible() {
			return rows != null || VersionedControl.isVisible(widget);
		}

		/** Selected state of a real checkbox or checkbox-like row, or null when there is none. */
		Boolean checked() {
			if (rows != null) return rowChecked;
			return widget instanceof CheckboxWidget checkbox ? checkbox.selected() : null;
		}

		/**
		 * How far the label runs past the room a vanilla-drawn label gets (the button less 2px a side), where it starts
		 * to scroll; 0 for list rows and for controls that draw their own content in place of the label. A running
		 * countdown may scroll, so this measures the label it settles on.
		 */
		int labelOverflow() {
			if (rows != null || !(widget instanceof Button)) return 0;
			if (widget instanceof VersionedControl && !(widget instanceof DropdownWidget)) return 0;
			String label = settledLabel(widget.getMessage().getString());
			return Math.max(0, Minecraft.getInstance().font.width(label) - (widget.getWidth() - 4));
		}

		String type() {
			if (rows != null) return "ListRow";
			if (widget instanceof Button) return "Button";
			if (widget instanceof EditBox) return "TextField";
			return widget.getClass().getSimpleName();
		}

		String className() {
			return rows != null ? rows.getClass().getName() : widget.getClass().getName();
		}
	}

	private static final Pattern COUNTDOWN_SUFFIX = Pattern.compile(" \\(\\d+s\\)$");

	/** A button label without its running countdown suffix: what it settles on once the countdown ends. */
	private static String settledLabel(String label) {
		return COUNTDOWN_SUFFIX.matcher(label).replaceFirst("");
	}
}
