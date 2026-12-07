package pl.skidam.automodpack.client.ui.screen;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack_core.change.PlatformReferences;
import pl.skidam.automodpack_core.loader.PinnedMods;
import pl.skidam.automodpack_core.net.UriOpener;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** Instance-wide list of live mods/ ids that stay loaded instead of the pack copy. */
public final class PinnedModsScreen extends VersionedScreen {
	private static final int PANEL_WIDTH = 500;
	private static final int FOOTER_WIDTH = ActionAreaLayout.FOOTER_RAIL;
	private static final int ROW_HEIGHT = 22;
	private static final int LIST_TOP = 90;

	private final Screen parent;
	private final InstalledModpackController controller = new InstalledModpackController();
	private List<InstalledModpackController.LiveMod> liveMods = List.of();
	private List<String> pins = List.of();
	private boolean loading = true;
	private final Map<String, List<PlatformReferences.Page>> platformPagesByRowKey = new HashMap<>();
	private EditBox idField;
	private String typedId = "";
	private String selectedKey;

	public PinnedModsScreen(Screen parent) {
		super(VersionedText.text("automodpack.pinnedMods.title"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		super.init();
		if (loading && !taskBusy()) task(() -> Map.entry(controller.liveMods(), controller.preferences().pinnedModIds()), loaded -> {
			liveMods = loaded.getKey();
			pins = loaded.getValue();
			loading = false;
			rebuild();
		});
		int width = panelWidth(PANEL_WIDTH);
		int x = panelLeft(PANEL_WIDTH);
		int fieldY = 64;
		int addWidth = Math.max(64, this.font.width(VersionedText.str("automodpack.pinnedMods.add")) + 16);
		this.idField = fieldWidget(x, fieldY, width - addWidth - ActionAreaLayout.SEAM, VersionedText.text("automodpack.pinnedMods.field"), null, 128);
		this.idField.setValue(typedId);
		this.idField.setResponder(value -> typedId = value);
		this.addRenderableWidget(buttonWidget(x + width - addWidth, fieldY, addWidth, 20, VersionedText.text("automodpack.pinnedMods.add"), press -> addTypedId()));

		List<Row> rows = rows();
		Row selected = selected(rows);
		List<PlatformReferences.Page> platformPages = selected == null ? List.of() : platformPagesByRowKey.getOrDefault(key(selected), List.of());
		ActionRow footer = actionRow(ActionAreaLayout.RowKind.FOOTER, secondaryAction(VersionedText.text("automodpack.back"), press -> ScreenImpl.setScreen(parent)));
		List<ActionRow> actions = new ArrayList<>();
		if (!platformPages.isEmpty()) actions.add(platformRow(platformPages));
		actions.add(footer);
		ActionRow[] actionRows = actions.toArray(ActionRow[]::new);
		int rowWidth = Math.max(1, width - 8);
		List<RowListWidget.Row> listRows = new ArrayList<>(rows.size());
		for (Row row : rows) {
			listRows.add(new RowListWidget.Row(List.of(rowLabel(row, rowWidth)), VersionedText.text(row.present ? "automodpack.pinnedMods.liveTooltip" : "automodpack.pinnedMods.missingTooltip"),
					row.pinned ? CheckboxWidget.State.CHECKED : CheckboxWidget.State.UNCHECKED));
		}
		// The list fills the space between the input row and the pinned actions; only a real overflow scrolls.
		int listBottom = actionAreaTop(FOOTER_WIDTH, this.height - 28, actionRows) - 8;
		RowListWidget list = new RowListWidget(this.minecraft, this.width, this.height, width, 0, LIST_TOP, listBottom, ROW_HEIGHT, listRows, index -> toggle(rows.get(index)));
		this.addRenderableWidget(list);
		addActionArea(FOOTER_WIDTH, this.height - 28, actionRows);
	}

	private List<Row> rows() {
		List<String> pins = currentPins();
		Set<String> listed = new LinkedHashSet<>(pins);
		List<Row> rows = new ArrayList<>();
		Set<String> covered = new LinkedHashSet<>();
		for (InstalledModpackController.LiveMod mod : liveMods) {
			boolean pinned = PinnedMods.matches(listed, mod.ids());
			rows.add(new Row(mod.modId(), mod.fileName(), true, pinned, mod.ids(), mod.path()));
			if (pinned) covered.addAll(mod.ids());
		}
		for (String pin : pins) if (!covered.contains(pin)) rows.add(new Row(pin, "", false, true, Set.of(pin), null));
		return rows;
	}

	private MutableComponent rowLabel(Row row, int width) {
		String raw = row.present
				? VersionedText.str("automodpack.pinnedMods.live", row.id, row.fileName)
				: VersionedText.str("automodpack.pinnedMods.missing", row.id);
		return VersionedText.literal(truncateToWidth(this.font, raw, Math.max(1, width - 8 - RowListWidget.CHECKBOX_RESERVE))).withStyle(key(row).equals(selectedKey) ? ChatFormatting.GREEN : ChatFormatting.WHITE);
	}

	private void toggle(Row row) {
		selectedKey = key(row);
		resolvePlatformPages(row);
		List<String> updated = currentPins();
		if (row.pinned) updated.removeIf(pin -> PinnedMods.matches(Set.of(pin), row.ids));
		else if (!updated.contains(row.id)) updated.add(row.id);
		pins = List.copyOf(updated);
		controller.setPinnedModIds(updated);
		rebuild();
	}

	private Row selected(List<Row> rows) {
		if (selectedKey == null) return null;
		return rows.stream().filter(row -> key(row).equals(selectedKey)).findFirst().orElse(null);
	}

	private static String key(Row row) {
		return row.present ? row.fileName : row.id;
	}

	/** Cache-only Modrinth/CurseForge page lookup for the selected live mod file; no buttons when nothing was cached. */
	private void resolvePlatformPages(Row row) {
		if (row.path == null || platformPagesByRowKey.containsKey(key(row))) return;
		task(() -> controller.cachedPlatformPages(row.path), pages -> {
			platformPagesByRowKey.put(key(row), pages);
			rebuild();
		});
	}

	private ActionRow platformRow(List<PlatformReferences.Page> pages) {
		List<ActionDefinition> definitions = new ArrayList<>();
		for (PlatformReferences.Page page : pages) definitions.add(optionalAction(VersionedText.text("automodpack.browser." + page.platform()), button -> UriOpener.openUri(page.url())));
		return actionRow(ActionAreaLayout.RowKind.AUXILIARY, definitions.toArray(ActionDefinition[]::new));
	}

	private void addTypedId() {
		List<String> added = PinnedMods.normalize(List.of(typedId));
		if (added.isEmpty()) return;
		List<String> updated = currentPins();
		for (String id : added) if (!updated.contains(id)) updated.add(id);
		pins = List.copyOf(updated);
		controller.setPinnedModIds(updated);
		typedId = "";
		rebuild();
	}

	private List<String> currentPins() {
		return new ArrayList<>(pins);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCenteredTextWithShadow(matrices, this.font, VersionedText.text("automodpack.pinnedMods.title").withStyle(ChatFormatting.BOLD), this.width / 2, 12, TextColors.WHITE);
		int width = panelWidth(PANEL_WIDTH);
		List<String> warning = wrapToWidth(this.font, VersionedText.str("automodpack.pinnedMods.warning"), width, 3);
		int y = 26;
		for (String line : warning) {
			drawCenteredTextWithShadow(matrices, this.font, VersionedText.literal(line).withStyle(ChatFormatting.YELLOW), this.width / 2, y, TextColors.WHITE);
			y += 11;
		}
		if (!loading && rows().isEmpty()) {
			drawCenteredTextWithShadow(matrices, this.font, VersionedText.text("automodpack.pinnedMods.empty").withStyle(ChatFormatting.GRAY), this.width / 2, 94, TextColors.WHITE);
		}
	}

	@Override
	public boolean onKeyPress(int keyCode, int scanCode, int modifiers) {
		if (idField != null && idField.isFocused() && isEnterKey(keyCode)) {
			addTypedId();
			return true;
		}
		return super.onKeyPress(keyCode, scanCode, modifiers);
	}

	@Override
	public void onClose() {
		ScreenImpl.setScreen(parent);
	}

	private record Row(String id, String fileName, boolean present, boolean pinned, Set<String> ids, Path path) {}
}
