package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.ListChrome;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack_core.client.InstalledPacks;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;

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
		if (loading && !taskBusy()) task(controller.workspace()::installed, this::loaded, this::fail);
		if (controller.workspace().discoveryFailure() != null && !discoveryFailureShown) {
			discoveryFailureShown = true;
			ScreenManager.failure(
					FailureRequest.of(
							controller.workspace().discoveryFailure(), "automodpack.error.storage",
							FailureCategory.STORAGE, FailureDestination.CURRENT_SCREEN, null));
		}
		ActionRow footer = actionRow(
				ActionAreaLayout.RowKind.FOOTER, backAction(),
				optionalAction(
						VersionedText.text("automodpack.management.timelineAndStorage"),
						press -> controller.openStateHistory(this, this::reloadEntries)),
				optionalAction(
						VersionedText.text("automodpack.clientSettings.title"),
						press -> ScreenImpl.setScreen(new ClientSettingsScreen(this, controller))));
		List<RowListWidget.Row> rows = rows();
		ActionRow[] rail = {footer};
		buildList(ROW_HEIGHT, PAGE_TOP, railTop(rail) - 8, rows, index -> open(entries.get(index)), activeIndex);
		rail(rail);
	}

	/** One row per installed pack; the active one carries its badge and accent and starts selected. */
	private List<RowListWidget.Row> rows() {
		activeIndex = -1;
		List<RowListWidget.Row> rows = new ArrayList<>(entries.size());
		for (int index = 0; index < entries.size(); index++) {
			InstalledPacks.Pack entry = entries.get(index);
			boolean active = entry.active();
			ChatFormatting tint = ChatFormatting.WHITE;
			MutableComponent badge;
			int accent;
			if (active) {
				activeIndex = index;
				boolean detached = entry.detached();
				tint = detached ? ChatFormatting.YELLOW : ChatFormatting.GREEN;
				accent = detached ? ListChrome.ACCENT_ATTENTION : ListChrome.ACCENT_ACTIVE;
				badge = VersionedText.text(
						detached ? "automodpack.packManager.badgeDetached" : "automodpack.packManager.badgeActive")
						.withStyle(tint);
			} else if (entry.pending()) {
				tint = ChatFormatting.YELLOW;
				accent = ListChrome.ACCENT_PENDING;
				badge = VersionedText.text("automodpack.packManager.badgePending").withStyle(tint);
			} else {
				accent = ListChrome.ACCENT_INACTIVE;
				badge = VersionedText.text("automodpack.packManager.badgeInactive").withStyle(ChatFormatting.GRAY);
			}
			if (entry.trusted()) {
				badge.append(
						VersionedText.literal(" · " + VersionedText.str("automodpack.packManager.badgeTrusted"))
								.withStyle(ChatFormatting.YELLOW));
			}
			MutableComponent name = VersionedText.literal(entry.name())
					.withStyle(active ? ChatFormatting.BOLD : ChatFormatting.WHITE)
					.withStyle(tint);
			rows.add(
					new RowListWidget.Row(
							List.of(name, VersionedText.literal(sourceSubtitle(entry)).withStyle(ChatFormatting.GRAY)),
							null, null, badge, accent));
		}
		return rows;
	}

	private static String sourceSubtitle(InstalledPacks.Pack entry) {
		if (entry.connectionAvailable() && entry.connectionOrigin() != null && !entry.connectionOrigin().isBlank()) {
			return PackConfirmCopy.displayOrigin(entry.connectionOrigin());
		}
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

	private void fail(Throwable exception) {
		ScreenManager.failure(
				FailureRequest.of(
						exception, "automodpack.error.storage", FailureCategory.STORAGE,
						FailureDestination.CURRENT_SCREEN, null));
	}

	private void open(InstalledPacks.Pack entry) {
		if (taskBusy()) return;
		task(
				() -> controller.workspace().packFacts(entry),
				facts -> ScreenImpl.setScreen(new ModpackSettingsScreen(this, controller, entry, facts)), this::fail);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		String description;
		if (loading) {
			description = "automodpack.packManager.loading";
		} else if (entries.isEmpty()) {
			description = "automodpack.packManager.empty";
		} else {
			description = "automodpack.packManager.description";
		}
		drawPageHeader(matrices, this.title, VersionedText.text(description), 0, mouseX, mouseY);
	}
}
