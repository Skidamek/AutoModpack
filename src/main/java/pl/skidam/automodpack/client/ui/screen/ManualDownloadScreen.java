package pl.skidam.automodpack.client.ui.screen;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.ManualDownloadView;

/**
 * Lists the files only CurseForge's website hands out, opens their pages, and marks each one as it arrives in the
 * watched folder or is dropped on the window.
 */
public final class ManualDownloadScreen extends WorkspaceScreen {
	private static final int ROW_HEIGHT = 28;

	private final ManualDownloadView session;
	private final String modpackName;
	private int lastResolvedCount = -1;
	private int hintY;

	public ManualDownloadScreen(Screen parent, ManualDownloadView session, String modpackName, Runnable onCancel) {
		super(parent, onCancel, VersionedText.text("automodpack.manualDownload.title"));
		this.session = Objects.requireNonNull(session, "session");
		this.modpackName = modpackName == null ? "" : modpackName;
	}

	@Override
	protected void init() {
		super.init();
		lastResolvedCount = session.resolvedCount();
		int width = RowListWidget.plainTextWidth(pageWidth());
		List<ManualDownloadView.Item> items = session.items();
		List<RowListWidget.Row> rows = new ArrayList<>(items.size());
		for (ManualDownloadView.Item item : items) rows.add(row(item, width));

		ActionRow footer = actionRow(
				ActionAreaLayout.RowKind.FOOTER,
				secondaryAction(VersionedText.text("automodpack.cancel"), button -> back()),
				optionalAction(
						VersionedText.text("automodpack.manualDownload.openFolder"),
						button -> session.openWatchDirectory()),
				primaryAction(
						VersionedText.text("automodpack.manualDownload.openAll"), button -> session.openAllUrls()));
		hintY = railTop(footer) - this.font.lineHeight - 4;
		buildList(ROW_HEIGHT, PAGE_TOP, hintY - 4, rows, this::openRow, -1);
		rail(footer);
	}

	private RowListWidget.Row row(ManualDownloadView.Item item, int width) {
		boolean done = session.isResolved(item.sha1());
		String name = truncateToWidth(this.font, item.fileName(), width);
		MutableComponent firstLine = VersionedText.literal(name)
				.withStyle(done ? ChatFormatting.GRAY : ChatFormatting.WHITE);
		MutableComponent secondLine = VersionedText
				.text(done ? "automodpack.manualDownload.done" : "automodpack.manualDownload.pending")
				.withStyle(done ? ChatFormatting.GREEN : ChatFormatting.YELLOW)
				.append(VersionedText.literal(" · " + UiFormat.formatSize(item.size())).withStyle(ChatFormatting.GRAY));
		return new RowListWidget.Row(List.of(firstLine, secondLine));
	}

	private void openRow(int index) {
		List<ManualDownloadView.Item> items = session.items();
		if (index < 0 || index >= items.size()) return;
		ManualDownloadView.Item item = items.get(index);
		if (!session.isResolved(item.sha1())) session.openItemUrl(item);
	}

	@Override
	public void tick() {
		super.tick();
		if (session.isCancelled()) {
			back();
		} else if (session.resolvedCount() != lastResolvedCount) {
			rebuild();
		}
	}

	@Override
	public void onFilesDrop(List<Path> files) {
		session.offer(files);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		String heading = modpackName.isBlank() ? VersionedText.str("automodpack.manualDownload.title")
				: VersionedText.str("automodpack.manualDownload.titleNamed", modpackName);
		MutableComponent subtitle = VersionedText
				.text("automodpack.manualDownload.description", session.resolvedCount(), session.totalCount());
		drawPageHeader(matrices, VersionedText.literal(heading), subtitle, 0, mouseX, mouseY);

		boolean readable = session.watchReadable();
		String hint = VersionedText.str(
				readable ? "automodpack.manualDownload.folder" : "automodpack.manualDownload.folderUnreadable",
				session.watchDirectory());
		String shown = truncateToWidth(this.font, hint, pageWidth());
		drawCenteredTextWithShadow(
				matrices, this.font,
				VersionedText.literal(shown).withStyle(readable ? ChatFormatting.GRAY : ChatFormatting.RED),
				this.width / 2, hintY, TextColors.WHITE);
		if (!shown.equals(hint) && mouseY >= hintY && mouseY < hintY + this.font.lineHeight
				&& Math.abs(mouseX - this.width / 2) <= this.font.width(shown) / 2) {
			showComponentTooltip(
					VersionedText.literal(String.join("\n", wrapToWidth(this.font, hint, 240))), mouseX, mouseY);
		}
	}
}
