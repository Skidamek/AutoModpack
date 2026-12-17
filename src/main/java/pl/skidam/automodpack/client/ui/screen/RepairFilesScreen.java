package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** Picks, file by file, which of one repair group's files stay; every change lands in the repair screen's set at once. */
final class RepairFilesScreen extends WorkspaceScreen {
	private static final int ROW_HEIGHT = 24;

	private final Component hint;
	private final List<String> paths;
	private final Set<String> notKept;
	private final Component notKeptBadge;

	/** {@code notKept} is the repair screen's live set of paths it will move or reset; ticking a row removes its path. */
	RepairFilesScreen(Screen parent, Component title, Component hint, List<String> paths, Set<String> notKept,
			Component notKeptBadge) {
		super(parent, null, title);
		this.hint = hint;
		this.paths = List.copyOf(paths);
		this.notKept = notKept;
		this.notKeptBadge = notKeptBadge;
	}

	@Override
	protected void init() {
		super.init();
		ActionRow[] rail = {actionRow(
				ActionAreaLayout.RowKind.FOOTER, backAction(),
				secondaryAction(VersionedText.text("automodpack.repair.keepAll"), press -> {
					notKept.removeAll(paths);
					rebuild();
				}), secondaryAction(VersionedText.text("automodpack.repair.keepNone"), press -> {
					notKept.addAll(paths);
					rebuild();
				}))};
		List<RowListWidget.Row> rows = new ArrayList<>(paths.size());
		for (String path : paths) {
			boolean kept = !notKept.contains(path);
			rows.add(
					new RowListWidget.Row(
							List.of(VersionedText.literal(path)), null,
							kept ? CheckboxWidget.State.CHECKED : CheckboxWidget.State.UNCHECKED,
							kept ? null : notKeptBadge.copy().withStyle(ChatFormatting.YELLOW), 0));
		}
		buildList(ROW_HEIGHT, PAGE_TOP, railTop(rail) - 6, rows, index -> {
			String path = paths.get(index);
			if (!notKept.remove(path)) notKept.add(path);
			rebuild();
		}, -1);
		rail(rail);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawPageHeader(matrices, this.title, hint, 0, mouseX, mouseY);
	}
}
