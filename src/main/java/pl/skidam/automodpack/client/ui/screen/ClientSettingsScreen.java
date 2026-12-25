package pl.skidam.automodpack.client.ui.screen;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.UiText;
import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedIconButton;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.UniformList;
import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.net.UriOpener;

/**
 * Instance-wide settings backed by {@code client.toml}. Every toggle commits only the config field on the serialized
 * write lane with no side effects (for example, live waiting music is toggled only from the download screen).
 */
public final class ClientSettingsScreen extends WorkspaceScreen {
	private static final int ROW_HEIGHT = 28;
	private static final int CONTROL_WIDTH = 64;
	private static final int RESET_SIZE = 20;
	private static final int CONTROL_GAP = 4;
	private static final int RIGHT_PAD = 6;
	private static final int LEFT_PAD = 8;
	private static final ClientConfigFieldsV3 DEFAULTS = new ClientConfigFieldsV3();

	private final InstalledModpackController controller;
	private ClientConfigFieldsV3 config = new ClientConfigFieldsV3();
	private SettingsList settingsList;
	private EditBox daysField;
	private String daysDraft = "";
	private boolean daysDirty;
	private boolean daysFocusedLastTick;

	public ClientSettingsScreen(Screen parent) {
		this(parent, new InstalledModpackController());
	}

	ClientSettingsScreen(Screen parent, InstalledModpackController controller) {
		super(parent, null, VersionedText.text("automodpack.clientSettings.title"));
		this.controller = Objects.requireNonNull(controller, "controller");
	}

	@Override
	protected void init() {
		super.init();
		config = controller.workspace().clientConfig();
		if (!daysDirty) daysDraft = Integer.toString(Math.max(0, config.autoPruneDays));

		ActionRow footer = row(backAction(), action("automodpack.clientSettings.openFile", this::openConfigFile));
		ActionRow[] rail = {footer};

		double scroll = settingsList == null ? 0 : settingsList.preservedScrollAmount();
		List<SettingRow> rows = buildRows();
		settingsList = this.addRenderableWidget(
				new SettingsList(
						this.minecraft, this.width, this.height, pageWidth(), PAGE_TOP, railTop(rail) - 8, rows));
		settingsList.restoreScrollAmount(scroll);
		rail(rail);
	}

	private List<SettingRow> buildRows() {
		List<SettingRow> rows = new ArrayList<>(10);
		rows.add(
				toggleRow(
						"updateOnLaunch", c -> c.updateSelectedModpackOnLaunch,
						(c, on) -> c.updateSelectedModpackOnLaunch = on, null));
		rows.add(
				toggleRow(
						"loadPacksOnlyOnTheirServer", c -> c.loadPacksOnlyOnTheirServer,
						(c, on) -> c.loadPacksOnlyOnTheirServer = on, null));
		rows.add(toggleRow("syncVersions", c -> c.syncVersions, (c, on) -> c.syncVersions = on, null));
		rows.add(
				toggleRow(
						"syncAutoModpackVersion", c -> c.syncAutoModpackVersion,
						(c, on) -> c.syncAutoModpackVersion = on, null));
		rows.add(toggleRow("selfUpdater", c -> c.selfUpdater, (c, on) -> c.selfUpdater = on, null));
		rows.add(toggleRow("playMusic", c -> c.playMusic, (c, on) -> c.playMusic = on, null));
		rows.add(
				toggleRow(
						"showModpacksButton", c -> c.showModpackSettingsButton,
						(c, on) -> c.showModpackSettingsButton = on,
						VersionedText.text("automodpack.clientSettings.showModpacksButton.warning")));
		rows.add(toggleRow("autoPruneStorage", c -> c.autoPruneStorage, (c, on) -> c.autoPruneStorage = on, null));
		rows.add(daysRow());
		rows.add(pinnedModsRow());
		return rows;
	}

	private SettingRow toggleRow(
			String key,
			Predicate<ClientConfigFieldsV3> getter,
			BiConsumer<ClientConfigFieldsV3, Boolean> setter,
			Component extraTooltip) {
		Component title = VersionedText.text("automodpack.clientSettings." + key);
		Component description = VersionedText.text("automodpack.clientSettings." + key + ".description");
		Component tooltip = extraTooltip == null ? description
				: description.copy().append("\n\n").append(extraTooltip.copy().withStyle(ChatFormatting.YELLOW));
		boolean defaultValue = getter.test(DEFAULTS);
		Button toggle = VersionedScreen.buttonWidget(0, 0, CONTROL_WIDTH, 20, boolLabel(getter.test(config)), press -> {
			boolean next = !getter.test(config);
			update(c -> setter.accept(c, next));
			press.setMessage(boolLabel(next));
		});
		VersionedScreen.setTooltip(toggle, tooltip);
		VersionedIconButton reset = resetButton(() -> {
			update(c -> setter.accept(c, defaultValue));
			toggle.setMessage(boolLabel(defaultValue));
		});
		return new SettingRow(title, description, tooltip, toggle, reset, () -> getter.test(config) != defaultValue);
	}

	private SettingRow daysRow() {
		Component title = VersionedText.text("automodpack.clientSettings.autoPruneDays");
		Component description = VersionedText.text("automodpack.clientSettings.autoPruneDays.description");
		EditBox field = new EditBox(this.font, 0, 0, CONTROL_WIDTH, 20, title);
		field.setMaxLength(5);
		field.setValue(daysDraft);
		field.setResponder(value -> {
			String digits = value.replaceAll("[^0-9]", "");
			if (!digits.equals(value)) {
				field.setValue(digits);
				return;
			}
			daysDraft = digits;
			daysDirty = true;
		});
		this.daysField = field;
		this.daysFocusedLastTick = field.isFocused();
		VersionedScreen.setTooltip(field, description);
		VersionedIconButton reset = resetButton(() -> {
			daysDraft = Integer.toString(DEFAULTS.autoPruneDays);
			daysDirty = false;
			field.setValue(daysDraft);
			update(c -> c.autoPruneDays = DEFAULTS.autoPruneDays);
		});
		return new SettingRow(
				title, description, description, field, reset,
				() -> typedDays(Integer.MAX_VALUE) != DEFAULTS.autoPruneDays);
	}

	private SettingRow pinnedModsRow() {
		Component title = VersionedText.text("automodpack.clientSettings.pinnedMods");
		Component subtitle = pinnedModsSubtitle();
		Component tooltip = VersionedText.text("automodpack.clientSettings.pinnedMods.description");
		Button manage = VersionedScreen.buttonWidget(
				0, 0, CONTROL_WIDTH, 20, VersionedText.text("automodpack.clientSettings.manage"), press -> {
					flushDays();
					ScreenImpl.setScreen(new PinnedModsScreen(this));
				});
		VersionedScreen.setTooltip(manage, tooltip);
		return new SettingRow(title, subtitle, tooltip, manage, null, () -> false);
	}

	private Component pinnedModsSubtitle() {
		int count = config.pinnedModIds == null ? 0 : config.pinnedModIds.size();
		if (count == 0) return VersionedText.text("automodpack.clientSettings.pinnedMods.none");
		return UiFormat.plural(count, "automodpack.clientSettings.pinnedMods.count");
	}

	private VersionedIconButton resetButton(Runnable action) {
		Component label = VersionedText.text("automodpack.clientSettings.resetDefault");
		VersionedIconButton button = VersionedScreen
				.iconButtonWidget(0, 0, RESET_SIZE, 16, press -> action.run(), "reset", label);
		VersionedScreen.setTooltip(button, label);
		return button;
	}

	private void update(Consumer<ClientConfigFieldsV3> change) {
		UnaryOperator<ClientConfigFieldsV3> changed = c -> {
			change.accept(c);
			return c;
		};
		config = changed.apply(new ClientConfigFieldsV3(config));
		config.autoPruneDays = Math.max(0, config.autoPruneDays);
		controller.workspace().updateClientConfig(changed);
	}

	/** The days in the field, the saved ones while it is empty, or {@code tooLarge} for a number that does not fit. */
	private int typedDays(int tooLarge) {
		if (daysDraft.isEmpty()) return Math.max(0, config.autoPruneDays);
		try {
			return Integer.parseInt(daysDraft);
		} catch (NumberFormatException ignored) {
			return tooLarge;
		}
	}

	private void flushDays() {
		if (!daysDirty) return;
		daysDirty = false;
		int parsed = typedDays(Math.max(0, config.autoPruneDays));
		daysDraft = Integer.toString(parsed);
		if (daysField != null && !daysField.getValue().equals(daysDraft)) {
			daysField.setValue(daysDraft);
		}
		if (parsed != config.autoPruneDays) update(c -> c.autoPruneDays = parsed);
	}

	private void openConfigFile() {
		Path file = controller.workspace().clientConfigFile();
		if (file != null) UriOpener.openUri(file.toUri());
	}

	private static Component boolLabel(boolean value) {
		return VersionedText.text(value ? "automodpack.clientSettings.on" : "automodpack.clientSettings.off")
				.withStyle(ChatFormatting.WHITE);
	}

	@Override
	public void tick() {
		super.tick();
		if (daysField != null) {
			boolean focused = daysField.isFocused();
			if (daysFocusedLastTick && !focused) flushDays();
			daysFocusedLastTick = focused;
		}
	}

	@Override
	public boolean onKeyPress(int keyCode, int scanCode, int modifiers) {
		if (daysField != null && daysField.isFocused() && isEnterKey(keyCode)) {
			flushDays();
			this.setFocused(null);
			return true;
		}
		return super.onKeyPress(keyCode, scanCode, modifiers);
	}

	@Override
	public void removed() {
		flushDays();
		super.removed();
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawPageHeader(
				matrices, this.title, VersionedText.text("automodpack.clientSettings.description"), 0, mouseX, mouseY);
	}

	private static final class SettingsList extends UniformList<SettingRow> {
		private SettingsList(Minecraft client, int width, int screenHeight, int contentWidth, int top, int bottom,
				List<SettingRow> rows) {
			super(client, width, screenHeight, 0, top, bottom, contentWidth, ROW_HEIGHT);
			for (SettingRow row : rows) this.addEntry(row);
			this.syncLayout();
		}

		@Override
		protected boolean rowsHoldControls() {
			return true;
		}

		/** Only the control in a row can be pressed, so the row itself draws nothing. */
		@Override
		protected boolean rowChrome() {
			return false;
		}

	}

	private final class SettingRow extends UniformList.Row<SettingRow> {
		private final Component title;
		private final Component description;
		private final Component tooltip;
		private final AbstractWidget control;
		private final VersionedIconButton reset;
		private final BooleanSupplier modified;

		private SettingRow(Component title, Component description, Component tooltip, AbstractWidget control,
				VersionedIconButton reset, BooleanSupplier modified) {
			this.title = title;
			this.description = description;
			this.tooltip = tooltip;
			this.control = control;
			this.reset = reset;
			this.modified = modified;
		}

		private boolean showReset() {
			return reset != null && modified.getAsBoolean();
		}

		@Override
		protected void place(int x, int y, int width) {
			super.place(x, y, width);
			int controlX = x + width - RIGHT_PAD - CONTROL_WIDTH;
			int resetX = controlX - CONTROL_GAP - RESET_SIZE;
			int controlY = y + (ROW_HEIGHT - 20) / 2;
			VersionedScreen.positionWidget(control, controlX, controlY);
			if (reset != null) {
				boolean show = showReset();
				VersionedControl.setVisible(reset, show);
				reset.active = show;
				VersionedScreen.positionWidget(reset, resetX, controlY);
			}
		}

		private List<AbstractWidget> controls() {
			return showReset() ? List.of(control, reset) : List.of(control);
		}

		@Override
		public List<? extends GuiEventListener> children() {
			return controls();
		}

		@Override
		public List<? extends NarratableEntry> narratables() {
			return controls();
		}

		@Override
		public Component getNarration() {
			return title;
		}

		@Override
		protected UniformList.RowView view() {
			return new UniformList.RowView(title.getString() + " | " + description.getString(), true, null);
		}

		@Override
		protected void versionedRender(VersionedMatrices matrices, UniformList.Slot at) {
			place(at.x(), at.y(), at.width());
			int rightReserve = RIGHT_PAD + RESET_SIZE + CONTROL_GAP + CONTROL_WIDTH + 8;
			int maxTextWidth = Math.max(1, at.width() - LEFT_PAD - rightReserve);
			matrices.text(UiText.cut(font, title, maxTextWidth), at.x() + LEFT_PAD, at.y() + 4);
			matrices.text(
					UiText.cut(font, description, maxTextWidth).withStyle(ChatFormatting.GRAY), at.x() + LEFT_PAD,
					at.y() + 15);

			VersionedControl.renderChild(control, matrices, at.mouseX(), at.mouseY(), at.delta());
			if (showReset()) VersionedControl.renderChild(reset, matrices, at.mouseX(), at.mouseY(), at.delta());

			int controlLeft = at.x() + at.width() - rightReserve;
			if (at.hovered() && tooltip != null && at.mouseX() < controlLeft) {
				VersionedScreen.showComponentTooltip(tooltip, at.mouseX(), at.mouseY());
			}
		}
	}
}
