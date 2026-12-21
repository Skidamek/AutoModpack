package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.loader.PinnedMods;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** Instance-wide list of live mods/ ids that stay loaded instead of the pack copy. */
public final class PinnedModsScreen extends WorkspaceScreen {
	private static final int ROW_HEIGHT = 34;

	private final InstalledModpackController controller = new InstalledModpackController();
	private List<PackWorkspace.LiveMod> liveMods = List.of();
	private List<String> pins = List.of();
	private boolean loading = true;
	private EditBox idField;
	private String typedId = "";
	private String selectedKey;
	private int listTop;

	public PinnedModsScreen(Screen parent) {
		super(parent, null, VersionedText.text("automodpack.pinnedMods.title"));
	}

	@Override
	protected void init() {
		super.init();
		if (loading && !taskBusy()) {
			task(
					() -> Map.entry(
							controller.workspace().liveMods(), controller.workspace().preferences().pinnedModIds()),
					loaded -> {
						liveMods = loaded.getKey();
						pins = loaded.getValue();
						loading = false;
						rebuild();
					});
		}
		int width = pageWidth();
		int x = pageLeft();
		int fieldY = PAGE_TOP;
		listTop = fieldY + ActionAreaLayout.BUTTON_HEIGHT + ActionAreaLayout.GAP;
		int addWidth = Math.max(64, this.font.width(VersionedText.str("automodpack.pinnedMods.add")) + 16);
		this.idField = fieldWidget(
				x, fieldY, width - addWidth - ActionAreaLayout.SEAM, VersionedText.text("automodpack.pinnedMods.field"),
				null, 128);
		this.idField.setValue(typedId);
		this.idField.setResponder(value -> typedId = value);
		Button add = this.addRenderableWidget(
				buttonWidget(
						x + width - addWidth, fieldY, addWidth, 20, VersionedText.text("automodpack.pinnedMods.add"),
						press -> addTypedId()));
		// Adding before the load lands would build from the empty local copy; the workspace merge keeps disk pins, but the
		// control stays quiet until the list it acts on is real.
		add.active = !loading;

		List<Row> rows = rows();
		Row selected = selected(rows);
		ActionRow[] rail = {backRow()};
		int textWidth = Math.max(1, width - 16 - RowListWidget.CHECKBOX_RESERVE);
		List<RowListWidget.Row> listRows = new ArrayList<>(rows.size());
		for (Row row : rows) {
			listRows.add(
					new RowListWidget.Row(
							rowLines(row, textWidth),
							VersionedText.text(
									row.present ? "automodpack.pinnedMods.presentTooltip"
											: "automodpack.pinnedMods.missingTooltip"),
							row.pinned ? CheckboxWidget.State.CHECKED : CheckboxWidget.State.UNCHECKED));
		}
		// The list fills the space between the input row and the pinned actions; only a real overflow scrolls.
		buildList(
				ROW_HEIGHT, listTop, railTop(rail) - 8, listRows, index -> toggle(rows.get(index)),
				selected == null ? -1 : rows.indexOf(selected));
		rail(rail);
	}

	private List<Row> rows() {
		List<String> pins = currentPins();
		Set<String> listed = new LinkedHashSet<>(pins);
		List<Row> rows = new ArrayList<>();
		Set<String> covered = new LinkedHashSet<>();
		for (PackWorkspace.LiveMod mod : liveMods) {
			boolean pinned = PinnedMods.matches(listed, mod.ids());
			rows.add(new Row(mod.modId(), mod.fileName(), true, pinned, mod.ids()));
			if (pinned) covered.addAll(mod.ids());
		}
		for (String pin : pins) {
			if (!covered.contains(pin)) rows.add(new Row(pin, "", false, true, Set.of(pin)));
		}
		return rows;
	}

	private List<MutableComponent> rowLines(Row row, int width) {
		ChatFormatting idColor;
		if (key(row).equals(selectedKey)) {
			idColor = ChatFormatting.GREEN;
		} else if (row.present) {
			idColor = ChatFormatting.WHITE;
		} else {
			idColor = ChatFormatting.YELLOW;
		}
		MutableComponent title = VersionedText.literal(truncateToWidth(this.font, row.id, width)).withStyle(idColor);
		String subtitleText = row.present ? row.fileName : VersionedText.str("automodpack.pinnedMods.missingSubtitle");
		MutableComponent subtitle = VersionedText.literal(truncateToWidth(this.font, subtitleText, width))
				.withStyle(ChatFormatting.GRAY);
		return List.of(title, subtitle);
	}

	private void toggle(Row row) {
		if (loading) return;
		selectedKey = key(row);
		List<String> updated = currentPins();
		if (row.pinned) {
			updated.removeIf(pin -> PinnedMods.matches(Set.of(pin), row.ids));
		} else if (!updated.contains(row.id)) {
			updated.add(row.id);
		}
		pins = List.copyOf(updated);
		controller.workspace().setPinnedModIds(updated);
		rebuild();
	}

	private Row selected(List<Row> rows) {
		if (selectedKey == null) return null;
		return rows.stream().filter(row -> key(row).equals(selectedKey)).findFirst().orElse(null);
	}

	private static String key(Row row) {
		return row.present ? row.fileName : row.id;
	}

	private void addTypedId() {
		if (loading) return;
		List<String> added = PinnedMods.normalize(List.of(typedId));
		if (added.isEmpty()) return;
		// The workspace merges the addition into the saved list on its write lane, so it also survives a stale local copy.
		controller.workspace().addPinnedModIds(added);
		List<String> updated = currentPins();
		for (String id : added) {
			if (!updated.contains(id)) updated.add(id);
		}
		pins = List.copyOf(updated);
		typedId = "";
		rebuild();
	}

	private List<String> currentPins() {
		return new ArrayList<>(pins);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawPageHeader(
				matrices, this.title, VersionedText.text("automodpack.pinnedMods.description"), 0, mouseX, mouseY);
		if (!loading && rows().isEmpty()) {
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.text("automodpack.pinnedMods.empty").withStyle(ChatFormatting.GRAY), this.width / 2,
					listTop + 8, TextColors.WHITE);
		}
	}

	@Override
	public boolean onKeyPress(int keyCode, int scanCode, int modifiers) {
		if (idField != null && idField.isFocused() && isEnterKey(keyCode)) {
			if (!loading) addTypedId();
			return true;
		}
		return super.onKeyPress(keyCode, scanCode, modifiers);
	}

	private record Row(String id, String fileName, boolean present, boolean pinned, Set<String> ids) {}
}
