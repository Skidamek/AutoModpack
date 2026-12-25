package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack_core.client.InstalledPacks;

/** Lists locally installed packs; lifecycle actions live behind the details screen. */
public final class InstalledModpacksScreen extends WorkspaceScreen {
	private static final int ROW_HEIGHT = 44;
	private final InstalledModpackController controller = new InstalledModpackController();
	private List<InstalledPacks.Pack> entries = List.of();
	private boolean discoveryFailureShown;
	private boolean loading = true;
	private int activeIndex = -1;

	public InstalledModpacksScreen(Screen parent) {
		super(parent, null, VersionedText.text("automodpack.packManager.title"));
	}

	@Override
	protected void init() {
		super.init();
		if (loading && !taskBusy()) {
			task(controller.workspace()::installed, this::loaded, InstalledModpackController::storageFailure);
		}
		if (controller.workspace().discoveryFailure() != null && !discoveryFailureShown) {
			discoveryFailureShown = true;
			InstalledModpackController.storageFailure(controller.workspace().discoveryFailure());
		}
		ActionRow footer = row(
				backAction(),
				action(
						"automodpack.management.timelineAndStorage",
						() -> ScreenImpl.setScreen(new StateHistoryScreen(this, controller, this::reloadEntries))),
				action(
						"automodpack.clientSettings.title",
						() -> ScreenImpl.setScreen(new ClientSettingsScreen(this, controller))));
		List<RowListWidget.Row> rows = rows();
		buildList(ROW_HEIGHT, PAGE_TOP, railTop(footer) - 8, rows, index -> open(entries.get(index)), activeIndex);
		rail(footer);
	}

	/** One row per installed pack; the active one carries its badge and accent and starts selected. */
	private List<RowListWidget.Row> rows() {
		activeIndex = -1;
		List<RowListWidget.Row> rows = new ArrayList<>(entries.size());
		for (int index = 0; index < entries.size(); index++) {
			InstalledPacks.Pack entry = entries.get(index);
			if (entry.active()) activeIndex = index;
			PackStatus status = PackStatus.of(entry, entry.trusted());
			MutableComponent name = VersionedText.literal(entry.name())
					.withStyle(entry.active() ? ChatFormatting.BOLD : ChatFormatting.WHITE)
					.withStyle(status.nameColor());
			rows.add(
					new RowListWidget.Row(
							List.of(
									name,
									VersionedText.literal(sourceSubtitle(entry, status))
											.withStyle(ChatFormatting.GRAY)),
							null, null, status.badge(), status.accent()));
		}
		return rows;
	}

	private static String sourceSubtitle(InstalledPacks.Pack entry, PackStatus status) {
		if (!status.origin().isEmpty()) return InstalledPacks.displayOrigin(status.origin());
		return VersionedText.str(
				entry.connectionAvailable() ? "automodpack.packManager.sourceServer"
						: "automodpack.packManager.sourceLocal");
	}

	/** Drops the loaded list so the next init re-scans; a resize reuses the list, refresh paths call this first. */
	void reload() {
		entries = List.of();
		loading = true;
	}

	private void reloadEntries() {
		reload();
		rebuild();
	}

	private void loaded(List<InstalledPacks.Pack> loaded) {
		entries = loaded;
		loading = false;
		rebuild();
	}

	private void open(InstalledPacks.Pack entry) {
		if (taskBusy()) return;
		task(
				() -> controller.workspace().packFacts(entry),
				facts -> ScreenImpl.setScreen(new ModpackSettingsScreen(this, controller, entry, facts)),
				InstalledModpackController::storageFailure);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		String description = entries.isEmpty() ? "empty" : "description";
		if (loading) description = "loading";
		drawPageHeader(
				matrices, this.title, VersionedText.text("automodpack.packManager." + description), 0, mouseX, mouseY);
	}
}
