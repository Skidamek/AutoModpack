package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack_core.client.InstalledPacks;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.utils.ActionAreaLayout;

/** Lists locally installed packs; lifecycle actions live behind the details screen. */
public final class InstalledModpacksScreen extends VersionedScreen {
	private static final int PANEL_WIDTH = 440;
	private static final int ROW_HEIGHT = 38;
	private static final int LIST_TOP = 50;
	private static final int ACCENT_ACTIVE = 0xFF4CAF50;
	private static final int ACCENT_DETACHED = 0xFFE0A84B;

	private final Screen parent;
	private final InstalledModpackController controller;
	private List<InstalledPacks.Pack> entries = List.of();
	private RowListWidget packList;
	private boolean discoveryFailureShown;
	private boolean loading = true;
	private boolean closed;
	private Future<?> load;
	private MutableComponent titleLine;
	private MutableComponent subtitleLine;

	public InstalledModpacksScreen(Screen parent) {
		super(VersionedText.text("automodpack.packManager.title"));
		this.parent = parent;
		this.controller = new InstalledModpackController();
	}

	@Override
	protected void init() {
		super.init();
		closed = false;
		if (loading && load == null) load = ScreenManager.background(this::loadEntries);
		if (controller.discoveryFailure() != null && !discoveryFailureShown) {
			discoveryFailureShown = true;
			ScreenManager.failure(FailureRequest.of(controller.discoveryFailure(), "automodpack.error.storage", FailureCategory.STORAGE,
					FailureDestination.CURRENT_SCREEN, null));
		}
		buildHeader();
		ActionRow management = actionRow(ActionAreaLayout.RowKind.AUXILIARY,
				optionalAction(VersionedText.text("automodpack.management.timelineAndStorage"), press -> controller.openStateHistory(this, this::reloadEntries)),
				optionalAction(VersionedText.text("automodpack.pinnedMods.button"), press -> ScreenImpl.setScreen(new PinnedModsScreen(this))));
		ActionRow footer = actionRow(ActionAreaLayout.RowKind.FOOTER, secondaryAction(VersionedText.text("automodpack.back"), press -> ScreenImpl.setScreen(parent)));
		ActionRow[] actionRows = {management, footer};

		int activeIndex = -1;
		List<RowListWidget.Row> rows = new ArrayList<>(entries.size());
		for (int index = 0; index < entries.size(); index++) {
			InstalledPacks.Pack entry = entries.get(index);
			String source = sourceSubtitle(entry);
			Component badge = null;
			int accent = 0;
			if (entry.active()) {
				activeIndex = index;
				if (entry.detached()) {
					badge = VersionedText.text("automodpack.packManager.badgeDetached").withStyle(ChatFormatting.YELLOW);
					accent = ACCENT_DETACHED;
				} else {
					badge = VersionedText.text("automodpack.packManager.badgeActive").withStyle(ChatFormatting.GREEN);
					accent = ACCENT_ACTIVE;
				}
			}
			MutableComponent name = VersionedText.literal(entry.name()).withStyle(entry.active() ? ChatFormatting.BOLD : ChatFormatting.WHITE);
			if (entry.active()) name = name.withStyle(entry.detached() ? ChatFormatting.YELLOW : ChatFormatting.GREEN);
			rows.add(new RowListWidget.Row(List.of(name, VersionedText.literal(source).withStyle(ChatFormatting.GRAY)), null, null, badge, accent));
		}

		int listBottom = actionAreaTop(ActionAreaLayout.FOOTER_RAIL, this.height - 28, actionRows) - 8;
		this.packList = this.addRenderableWidget(new RowListWidget(this.minecraft, this.width, this.height, panelWidth(PANEL_WIDTH), 0, LIST_TOP, listBottom, ROW_HEIGHT, rows,
				index -> open(entries.get(index))));
		if (activeIndex >= 0) {
			this.packList.setSelected(this.packList.children().get(activeIndex));
			this.packList.revealRow(activeIndex);
		}
		addActionArea(ActionAreaLayout.FOOTER_RAIL, this.height - 28, actionRows);
	}

	private static String sourceSubtitle(InstalledPacks.Pack entry) {
		if (entry.connectionAvailable() && entry.connectionOrigin() != null && !entry.connectionOrigin().isBlank()) {
			return PackConfirmCopy.displayOrigin(entry.connectionOrigin());
		}
		return VersionedText.str(entry.connectionAvailable() ? "automodpack.packManager.sourceServer" : "automodpack.packManager.sourceLocal");
	}

	private void buildHeader() {
		titleLine = VersionedText.text("automodpack.packManager.title").withStyle(ChatFormatting.BOLD);
		String description = loading
				? VersionedText.str("automodpack.packManager.loading")
				: entries.isEmpty()
						? VersionedText.str("automodpack.packManager.empty")
						: VersionedText.str("automodpack.packManager.description");
		subtitleLine = VersionedText.literal(truncateToWidth(this.font, description, panelWidth(PANEL_WIDTH))).withStyle(ChatFormatting.GRAY);
	}

	/** Drops the loaded list so the next init re-scans; a resize reuses the list, refresh paths call this first. */
	void reload() {
		entries = List.of();
		loading = true;
		load = null;
	}

	private void reloadEntries() {
		reload();
		rebuild();
	}

	private void loadEntries() {
		try {
			List<InstalledPacks.Pack> loaded = controller.installed();
			this.minecraft.execute(() -> loaded(loaded));
		} catch (Exception e) {
			this.minecraft.execute(() -> fail(e));
		}
	}

	private void loaded(List<InstalledPacks.Pack> loaded) {
		if (closed) return;
		entries = loaded;
		loading = false;
		load = null;
		rebuild();
	}

	private void fail(Exception exception) {
		if (closed) return;
		ScreenManager.failure(FailureRequest.of(exception, "automodpack.error.storage", FailureCategory.STORAGE, FailureDestination.CURRENT_SCREEN, null));
	}

	private void open(InstalledPacks.Pack entry) {
		ScreenImpl.setScreen(new ModpackSettingsScreen(this, controller, entry));
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCenteredTextWithShadow(matrices, this.font, titleLine, this.width / 2, 14, TextColors.WHITE);
		drawCenteredTextWithShadow(matrices, this.font, subtitleLine, this.width / 2, 28, TextColors.WHITE);
	}

	@Override
	public void removed() {
		closed = true;
		if (load != null) load.cancel(true);
		super.removed();
	}

	@Override
	public void onClose() {
		ScreenImpl.setScreen(parent);
	}
}
