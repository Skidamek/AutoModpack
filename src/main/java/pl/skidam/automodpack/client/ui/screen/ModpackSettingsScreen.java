package pl.skidam.automodpack.client.ui.screen;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.audio.WaitingMusicPlayer;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedIconButton;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.ConfirmClick;
import pl.skidam.automodpack.client.ui.widget.ListChrome;
import pl.skidam.automodpack_core.client.InstalledPacks;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.VersionSwitchNotice;

/** A single, calm entry point for all actions on one installed modpack. */
public final class ModpackSettingsScreen extends VersionedScreen {
	private static final int PANEL_WIDTH = ActionAreaLayout.RAIL;
	private static final int CARD_HEIGHT = 44;
	/** The card is the dialog's title block, so the actions sit one dialog gap under it. */
	private static final int CARD_GAP = 16;
	private static final String GROUPS_KEY = "automodpack.management.groups";
	private static final String TRUST_KEY = "automodpack.management.trustPack";

	private final Screen parent;
	private final InstalledModpackController controller;
	private final InstalledPacks.Pack pack;
	private PackWorkspace.PackFacts facts;
	private final List<AbstractWidget> actionButtons = new ArrayList<>();
	private List<Action> actions = List.of();
	private AbstractWidget primaryButton;
	private int cardTop;
	private int statusY;
	private boolean upToDate;
	private MutableComponent nameLine;
	private MutableComponent statusBadge;
	private int statusAccent;
	private String metaLine;
	private MutableComponent headerTooltip;
	private VersionedIconButton musicButton;
	private final WaitingMusicPlayer music;
	private boolean launchWrites;
	private final ConfirmClick trustClick = new ConfirmClick(
			TRUST_KEY, "automodpack.management.trustConfirm", this::updateActions);

	public ModpackSettingsScreen(Screen parent, InstalledModpackController controller, InstalledPacks.Pack pack,
			PackWorkspace.PackFacts facts) {
		super(VersionedText.text("automodpack.packDetails.title"));
		this.parent = parent;
		this.controller = controller;
		this.pack = pack;
		this.facts = facts;
		this.music = controller.waitingMusicPlayer();
		this.launchWrites = facts.launchWritesUnverified();
	}

	@Override
	protected void init() {
		super.init();
		actionButtons.clear();
		buildHeaderLines();

		boolean active = pack.active();
		String primaryKey = active ? "automodpack.management.update" : "automodpack.management.activate";
		if (pack.pending()) primaryKey = "automodpack.management.finishInstall";
		boolean replaces = !active && !pack.pending() && !facts.activePackName().isEmpty();
		Component primaryTooltip = null;
		if (active) {
			primaryTooltip = VersionedText.text("automodpack.management.updateTooltip");
		} else if (replaces) {
			primaryTooltip = VersionedText.text("automodpack.stateHistory.restorePackOff", facts.activePackName());
		}
		Action primary = new Action(primaryKey, this::primaryAction, primaryTooltip, true);
		Action files = explained("automodpack.management.packFiles", this::openFiles, true);
		Action remove = new Action(
				"automodpack.management.remove", this::remove,
				VersionedText.text("automodpack.management.removeTooltip"), true);
		// The active pack and an installed one share a grid. What only the active pack can do fills the last row, disabled
		// for the other. A pack that is not installed yet gets just what it can do.
		List<List<Action>> rows = pack.pending() ? List.of(List.of(primary, files, remove))
				: List.of(
						List.of(primary, trustAction(), explained(GROUPS_KEY, this::openGroups, true)),
						List.of(files, explained("automodpack.management.history", this::openHistory, true), remove),
						activeOnlyActions(active));

		ActionRow[] grid = rows.stream().map(row -> intentRow(row, primary)).toArray(ActionRow[]::new);
		ActionRow footer = actionRow(
				ActionAreaLayout.RowKind.FOOTER,
				secondaryAction(VersionedText.text("automodpack.back"), button -> ScreenImpl.setScreen(parent)));
		int gridHeight = actionAreaHeight(grid);
		// The busy line gets its own stack slot, the hosting dialog's idiom, so Back never moves while work runs.
		Dialog dialog = layoutDialog(0, CARD_HEIGHT + CARD_GAP + gridHeight, LINE_HEIGHT, footer);
		cardTop = dialog.bodyTop();
		statusY = dialog.stackTop();
		int gridTop = cardTop + CARD_HEIGHT + CARD_GAP;
		actionButtons.addAll(addActionAreaAt(gridTop, grid));
		actions = rows.stream().flatMap(List::stream).toList();
		for (int index = 0; index < actions.size(); index++) {
			Component tooltip = actions.get(index).tooltip();
			if (tooltip != null) setTooltip(actionButtons.get(index), tooltip);
		}
		primaryButton = actionButtons.get(actions.indexOf(primary));

		AbstractWidget back = addActionAreaAt(dialog.actionsTop(), footer).get(0);
		// The waiting-music preview is one square icon button 4px right of Back, the vanilla icon-button idiom.
		int iconX = VersionedScreen.widgetX(back) + back.getWidth() + ActionAreaLayout.SEAM;
		int iconY = VersionedScreen.widgetY(back);
		musicButton = addRenderableWidget(
				VersionedScreen.iconButtonWidget(
						iconX, iconY, ActionAreaLayout.BUTTON_HEIGHT, 16, button -> toggleMusic(), "music-note",
						VersionedText.literal("")));
		updateActions();
		updateMusicButton();
		refreshFacts();
	}

	private Action trustAction() {
		if (launchWrites) {
			return new Action(
					"automodpack.management.untrustPack", this::toggleTrust,
					VersionedText.text("automodpack.management.untrustPackTooltip"), true);
		}
		return new Action(TRUST_KEY, this::toggleTrust, PackConfirmCopy.launchWritesTooltip(), true);
	}

	private List<Action> activeOnlyActions(boolean active) {
		Action sync = pack.detached()
				? new Action(
						"automodpack.management.resumeSyncing", this::resumeSyncing,
						VersionedText.text("automodpack.management.resumeSyncingTooltip"), active)
				: new Action(
						"automodpack.management.stopSyncing", this::stopSyncing,
						VersionedText.text("automodpack.management.stopSyncingTooltip"), active);
		return List.of(
				explained("automodpack.management.repair", this::repair, active), sync,
				new Action(
						"automodpack.management.deactivate", this::deactivate,
						VersionedText.text("automodpack.management.deactivateTooltip"), active));
	}

	private ActionRow intentRow(List<Action> actions, Action primary) {
		List<ActionDefinition> row = new ArrayList<>(actions.size());
		for (Action action : actions) {
			MutableComponent message = VersionedText.text(action.labelKey());
			Button.OnPress press = button -> {
				// Any other button takes the half-given trust back.
				if (!action.labelKey().equals(TRUST_KEY)) trustClick.cancel();
				updateActions();
				action.action().run();
			};
			row.add(action == primary ? primaryAction(message, press) : optionalAction(message, press));
		}
		return actionRow(ActionAreaLayout.RowKind.AUXILIARY, row.toArray(ActionDefinition[]::new));
	}

	/** Trusting skips later warnings, so it takes a second click; taking trust back does not. */
	private void toggleTrust() {
		if (isBusy()) return;
		if (!launchWrites && !trustClick.click()) return;
		launchWrites = !launchWrites;
		facts = new PackWorkspace.PackFacts(
				launchWrites, facts.pendingGroupChanges(), facts.savedSelection(), facts.origin(), facts.newGroups(),
				facts.activePackName());
		controller.workspace().setLaunchWritesUnverified(pack, launchWrites);
		rebuild();
	}

	private void toggleMusic() {
		if (music.state().playing()) music.stop();
		else music.play(pack);
	}

	@Override
	public void tick() {
		super.tick();
		updateMusicButton();
		tickBusy(this::updateActions);
	}

	private record Action(String labelKey, Runnable action, Component tooltip, boolean available) {}

	/** An action whose tooltip has the label's key plus "Tooltip". */
	private static Action explained(String labelKey, Runnable action, boolean available) {
		return new Action(labelKey, action, VersionedText.text(labelKey + "Tooltip"), available);
	}

	private void primaryAction() {
		if (isBusy()) return;
		beginBusy();
		if (pack.active() || pack.pending()) controller.update(pack, this::updateCompleted);
		else controller.activate(pack, this::released);
	}

	private void updateCompleted(boolean current) {
		upToDate = current;
		released();
		if (current) rebuild();
	}

	private void repair() {
		if (isBusy() || !pack.active()) return;
		beginBusy();
		controller.repair(this, pack, this::updateCompleted);
	}

	private void openGroups() {
		if (isBusy()) return;
		ScreenImpl.setScreen(
				GroupSelectionScreen.forInstalled(
						this, controller, pack.record(), facts.savedSelection(), facts.origin(), facts.newGroups()));
	}

	private void openHistory() {
		if (isBusy()) return;
		beginBusy();
		controller.openHistory(pack, this::released);
	}

	private void openFiles() {
		if (isBusy()) return;
		controller.openFiles(this, pack);
	}

	private void deactivate() {
		if (isBusy() || !pack.active()) return;
		beginBusy();
		controller.deactivate(pack, this::released, this::reopenOrList);
	}

	private void remove() {
		if (isBusy()) return;
		beginBusy();
		controller.remove(pack, this::released, this::returnToList);
	}

	private void stopSyncing() {
		if (isBusy() || !pack.active() || pack.detached()) return;
		beginBusy();
		controller.stopSyncing(pack, () -> {
			released();
			reopenOrList();
		});
	}

	private void resumeSyncing() {
		if (isBusy()) return;
		beginBusy();
		controller.update(pack, completed -> {
			released();
			if (completed) reopenOrList();
		});
	}

	private void returnToList() {
		if (parent instanceof InstalledModpacksScreen list) list.reload();
		ScreenImpl.setScreen(parent);
	}

	private void reopenOrList() {
		controller.reopen(
				pack.modpackId(),
				next -> ScreenImpl.setScreen(
						next == null ? parent
								: new ModpackSettingsScreen(parent, controller, next.pack(), next.facts())));
	}

	private void released() {
		endBusy();
		updateActions();
		refreshFacts();
	}

	private void refreshFacts() {
		task(() -> controller.workspace().packFacts(pack), loaded -> {
			facts = loaded;
			updateActions();
		});
	}

	private void updateActions() {
		boolean pending = pack.active() && facts.pendingGroupChanges();
		for (int index = 0; index < actionButtons.size(); index++) {
			AbstractWidget button = actionButtons.get(index);
			boolean primary = button == primaryButton;
			button.active = !isBusyVisible() && actions.get(index).available() && (!primary
					|| !pack.active() && !pack.pending() || pack.connectionAvailable() && (!upToDate || pending));
			if (actions.get(index).labelKey().equals(GROUPS_KEY)) button.setMessage(groupsLabel());
			if (actions.get(index).labelKey().equals(TRUST_KEY)) button.setMessage(trustClick.label());
		}
		if (primaryButton == null || !pack.active()) return;
		primaryButton.setMessage(
				VersionedText.text(
						upToDate && !pending ? "automodpack.management.upToDate" : "automodpack.management.update"));
	}

	/** The groups button carries the mark until the player has looked at every new group. */
	private MutableComponent groupsLabel() {
		MutableComponent label = VersionedText.text(GROUPS_KEY);
		if (facts.newGroups().isEmpty()) return label;
		return label.append(" ")
				.append(VersionedText.text("automodpack.selection.new").withStyle(ChatFormatting.YELLOW));
	}

	private void buildHeaderLines() {
		nameLine = VersionedText.literal(pack.name()).withStyle(ChatFormatting.BOLD);
		if (pack.active()) {
			if (pack.detached()) {
				statusBadge = VersionedText.text("automodpack.packManager.badgeSyncOff")
						.withStyle(ChatFormatting.YELLOW);
				statusAccent = ListChrome.ACCENT_ATTENTION;
			} else {
				statusBadge = VersionedText.text("automodpack.packManager.badgeActive").withStyle(ChatFormatting.GREEN);
				statusAccent = ListChrome.ACCENT_ACTIVE;
			}
		} else if (pack.pending()) {
			statusBadge = VersionedText.text("automodpack.packManager.badgePending").withStyle(ChatFormatting.YELLOW);
			statusAccent = ListChrome.ACCENT_PENDING;
		} else {
			statusBadge = VersionedText.text("automodpack.packManager.badgeInactive").withStyle(ChatFormatting.GRAY);
			statusAccent = ListChrome.ACCENT_INACTIVE;
		}
		if (launchWrites) {
			statusBadge.append(
					VersionedText.literal(" · " + VersionedText.str("automodpack.packManager.badgeTrusted"))
							.withStyle(ChatFormatting.YELLOW));
		}

		GroupManifest manifest = pack.record().manifest();
		List<String> parts = new ArrayList<>();
		if (!manifest.loader().isBlank() || !manifest.mcVersion().isBlank()) {
			String loader = manifest.loader().isBlank() ? "" : VersionSwitchNotice.loaderName(manifest.loader());
			parts.add((loader + " " + manifest.mcVersion()).trim());
		}
		parts.add(
				UiFormat.plural(pack.fileCount(), "automodpack.confirm.fileCount").getString() + " ("
						+ UiFormat.formatSize(pack.fileBytes()) + ")");
		if (pack.connectionAvailable() && pack.connectionOrigin() != null && !pack.connectionOrigin().isBlank()) {
			parts.add(PackConfirmCopy.displayOrigin(pack.connectionOrigin()));
		}
		metaLine = String.join(" · ", parts);

		String contentToken = pack.record().contentToken();
		Instant createdAt = pack.record().createdAt();
		String createdText = createdAt == null || createdAt.equals(Instant.EPOCH) ? "-"
				: UiFormat.formatInstant(createdAt);
		List<String> tip = new ArrayList<>();
		tip.add(VersionedText.str("automodpack.packDetails.id", pack.modpackId()));
		tip.add(
				VersionedText.str(
						"automodpack.packDetails.generation",
						contentToken.substring(0, Math.min(contentToken.length(), 7)), createdText));
		if (pack.connectionAvailable() && pack.connectionOrigin() != null && !pack.connectionOrigin().isBlank()) {
			tip.add(VersionedText.str("automodpack.packDetails.server", pack.connectionOrigin()));
		}
		headerTooltip = VersionedText.literal(String.join("\n", tip)).withStyle(ChatFormatting.GRAY);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		int left = panelLeft(PANEL_WIDTH);
		int width = panelWidth(PANEL_WIDTH);
		ListChrome.drawPanel(matrices, left, cardTop, left + width, cardTop + CARD_HEIGHT, statusAccent);

		int badgeWidth = statusBadge == null ? 0 : this.font.width(statusBadge) + 12;
		int textX = left + (statusAccent != 0 ? 12 : 10);
		int maxNameWidth = Math.max(40, width - (textX - left) - badgeWidth - 8);
		MutableComponent drawnName = VersionedText
				.literal(truncateToWidth(this.font, nameLine.getString(), maxNameWidth))
				.withStyle(ChatFormatting.BOLD);
		drawTextWithShadow(matrices, this.font, drawnName, textX, cardTop + 10, TextColors.WHITE);
		if (statusBadge != null) {
			drawTextWithShadow(
					matrices, this.font, statusBadge.copy(), left + width - 10 - this.font.width(statusBadge),
					cardTop + 10, TextColors.WHITE);
		}
		drawTextWithShadow(
				matrices, this.font,
				VersionedText.literal(truncateToWidth(this.font, metaLine, width - 20)).withStyle(ChatFormatting.GRAY),
				textX, cardTop + 24, TextColors.WHITE);

		if (mouseX >= left && mouseX < left + width && mouseY >= cardTop && mouseY < cardTop + CARD_HEIGHT) {
			VersionedScreen.showComponentTooltip(headerTooltip, mouseX, mouseY);
		}
		drawBusyStatus(matrices, statusY);
	}

	private void updateMusicButton() {
		if (musicButton == null) return;
		WaitingMusicPlayer.MusicState state = music.state();
		Component action = VersionedText.text(state.playing() ? "automodpack.music.stop" : "automodpack.music.play");
		musicButton.setSprite(state.playing() ? "mute-music-note" : "music-note");
		musicButton.setNarration(action);
		musicButton.active = !state.busy();
		Component tooltip;
		if (state.fetching()) {
			tooltip = VersionedText.text("automodpack.waitingMusic.fetching");
		} else if (state.refreshFailed()) {
			tooltip = VersionedText.text("automodpack.waitingMusic.refreshFailed");
		} else {
			tooltip = action;
		}
		setTooltip(musicButton, tooltip);
	}

	@Override
	public void removed() {
		music.close();
		super.removed();
	}

	@Override
	public void onClose() {
		ScreenImpl.setScreen(parent);
	}
}
