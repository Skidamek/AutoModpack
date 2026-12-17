package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack.client.ui.widget.ListChrome;
import pl.skidam.automodpack.client.ui.widget.ListControlButton;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack_core.client.ClientOfflineRepair;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.OfflineRepair;

/**
 * Reviews one cache-bypassing offline integrity inspection before any files are changed: a summary card, one checkbox
 * list for every choice the repair needs, the consequences above the footer, then the footer.
 */
public final class OfflineRepairScreen extends VersionedScreen {
	private static final int CARD_TOP = PAGE_TOP;
	private static final int CARD_HEIGHT = 28;
	private static final int LIST_TOP = CARD_TOP + CARD_HEIGHT + 6;
	private static final int ROW_HEIGHT = 24;
	private static final int NOTE_LINE = 11;
	private static final int MAX_NOTE_LINES = 4;

	private final Screen parent;
	private final String modpackName;
	private final ClientOfflineRepair repair;
	private final Runnable updateAction;
	private final Runnable closedCallback;
	private final Set<String> selectedEditablePaths = new TreeSet<>();
	private OfflineRepair.Prepared prepared;
	private OfflineRepair.Receipt receipt;
	// Checkbox convention: [x] checked keeps the files in place; unchecked is the removal consent
	// (copies land in the recovered folder). Same meaning on every screen.
	private boolean keepUnownedMods;
	private boolean busy;
	private boolean presentingFailure;
	private boolean callbackRan;
	private List<MutableComponent> notes = List.of();
	private int notesTop;
	/** The card width the bulk toggle takes from the summary line, zero without one. */
	private int toggleRoom;

	public OfflineRepairScreen(Screen parent, String modpackName, ClientOfflineRepair repair,
			OfflineRepair.Prepared prepared, Runnable updateAction, Runnable closedCallback) {
		super(VersionedText.text("automodpack.repair.title"));
		this.parent = parent;
		this.modpackName = modpackName == null ? "" : modpackName;
		this.repair = repair;
		this.prepared = prepared;
		this.updateAction = updateAction;
		this.closedCallback = closedCallback;
		prepared.editableResetCandidates().forEach(candidate -> selectedEditablePaths.add(candidate.logicalPath()));
	}

	@Override
	protected void init() {
		super.init();
		int left = pageLeft();
		int width = pageWidth();
		List<OfflineRepair.EditableResetCandidate> candidates = prepared.editableResetCandidates();
		List<String> unowned = prepared.unownedModPaths();

		// One bulk control only once there is more than one file to flip; a single row is its own toggle.
		toggleRoom = 0;
		if (candidates.size() > 1) {
			boolean keepAllMode = !selectedEditablePaths.isEmpty();
			Component label = VersionedText
					.text(keepAllMode ? "automodpack.repair.keepAllEditable" : "automodpack.repair.resetAllEditable");
			int controlWidth = this.font.width(label) + 12;
			ListControlButton toggle = ListControlButton.label(
					this.font, left + width - 6 - controlWidth, CARD_TOP + (CARD_HEIGHT - 16) / 2, controlWidth, 16,
					label, press -> {
						if (keepAllMode) keepAllEditable();
						else resetAllEditable();
					});
			toggle.active = !busy;
			toggleRoom = controlWidth + 8;
			this.addRenderableWidget(toggle);
		}

		boolean canUpdate = prepared.requiresUpdate() && updateAction != null;
		List<ActionDefinition> footer = new ArrayList<>();
		footer.add(secondaryAction(VersionedText.text("automodpack.back"), press -> back()));
		footer.add(primaryAction(VersionedText.text("automodpack.repair.apply"), press -> apply()));
		if (canUpdate) {
			footer.add(
					optionalAction(
							VersionedText.text("automodpack.repair.updateAndFinish"), press -> updateAndFinish()));
		}
		ActionRow[] rail = {actionRow(ActionAreaLayout.RowKind.FOOTER, footer.toArray(ActionDefinition[]::new))};
		int railBottom = this.height - 28;
		int railTop = actionAreaTop(railBottom, rail);
		notes = notes(width - 16);
		int notesHeight = notes.isEmpty() ? 0 : notes.size() * NOTE_LINE + 13;
		notesTop = railTop - 4 - notesHeight;
		List<AbstractWidget> buttons = addActionArea(railBottom, rail);
		buttons.get(1).active = !busy && hasRepairWork();
		if (canUpdate) buttons.get(2).active = !busy;

		List<RowListWidget.Row> rows = new ArrayList<>(candidates.size() + 1);
		if (!unowned.isEmpty()) {
			String files = String.join(", ", unowned);
			Component tooltip = VersionedText.text(
					"automodpack.confirm.leftoverTooltip", String.join("\n", wrapToWidth(this.font, files, 240, 8)));
			rows.add(
					new RowListWidget.Row(
							List.of(UiFormat.plural(unowned.size(), "automodpack.confirm.keepExistingMods")), tooltip,
							keepUnownedMods ? CheckboxWidget.State.CHECKED : CheckboxWidget.State.UNCHECKED,
							VersionedText.literal(truncateToWidth(this.font, files, width / 2 - 20))
									.withStyle(ChatFormatting.GRAY),
							0));
		}
		for (OfflineRepair.EditableResetCandidate candidate : candidates) {
			// Membership in selectedEditablePaths is the reset consent, so the row renders unchecked
			// while it consents and checked once the player's changes are kept.
			boolean resetConsent = selectedEditablePaths.contains(candidate.logicalPath());
			rows.add(
					new RowListWidget.Row(
							List.of(VersionedText.text("automodpack.repair.editableKeep", candidate.logicalPath())),
							editableTooltip(resetConsent, candidate.logicalPath()),
							resetConsent ? CheckboxWidget.State.UNCHECKED : CheckboxWidget.State.CHECKED));
		}
		if (!rows.isEmpty()) {
			int unownedRows = unowned.isEmpty() ? 0 : 1;
			int listBottom = (notes.isEmpty() ? railTop : notesTop) - 6;
			this.addRenderableWidget(
					new RowListWidget(
							this.minecraft, this.width, this.height, width, 0, LIST_TOP, listBottom, ROW_HEIGHT, rows,
							index -> {
								if (busy) return;
								if (index < unownedRows) toggleUnowned();
								else toggleEditable(candidates.get(index - unownedRows).logicalPath());
							}));
		}
	}

	/** What the repair will leave behind that the rows cannot show: a needed update and where unowned mods go. */
	private List<MutableComponent> notes(int width) {
		List<MutableComponent> lines = new ArrayList<>();
		if (prepared.requiresUpdate()) {
			String message = VersionedText.str(
					updateAction == null ? "automodpack.repair.updateNeededOffline"
							: "automodpack.repair.updateNeeded");
			wrapToWidth(this.font, message, width, 2)
					.forEach(line -> lines.add(VersionedText.literal(line).withStyle(ChatFormatting.YELLOW)));
		}
		if (!prepared.unownedModPaths().isEmpty()) {
			String message = UiFormat
					.plural(
							prepared.unownedModPaths().size(),
							keepUnownedMods ? "automodpack.repair.unownedKept" : "automodpack.repair.unownedArchived")
					.getString();
			ChatFormatting color = keepUnownedMods ? ChatFormatting.YELLOW : ChatFormatting.GRAY;
			wrapToWidth(this.font, message, width, 2)
					.forEach(line -> lines.add(VersionedText.literal(line).withStyle(color)));
		}
		return lines.size() > MAX_NOTE_LINES ? lines.subList(0, MAX_NOTE_LINES) : lines;
	}

	private void toggleUnowned() {
		keepUnownedMods = !keepUnownedMods;
		rebuild();
	}

	private void toggleEditable(String path) {
		if (!selectedEditablePaths.remove(path)) selectedEditablePaths.add(path);
		rebuild();
	}

	private void keepAllEditable() {
		selectedEditablePaths.clear();
		rebuild();
	}

	private void resetAllEditable() {
		prepared.editableResetCandidates().forEach(candidate -> selectedEditablePaths.add(candidate.logicalPath()));
		rebuild();
	}

	/** Same help for an editable row: unchecked consents to reset, checked keeps the player's changes. */
	private Component editableTooltip(boolean resetConsent, String path) {
		return VersionedText.text(
				resetConsent ? "automodpack.repair.editableTooltipReset" : "automodpack.repair.editableTooltipKeep",
				path);
	}

	private boolean hasRepairWork() {
		return prepared.findings().stream().anyMatch(OfflineRepair.Finding::locallyRepairable)
				|| !selectedEditablePaths.isEmpty() || !keepUnownedMods && !prepared.unownedModPaths().isEmpty()
				|| !prepared.ledgerTombstonePaths().isEmpty();
	}

	private void apply() {
		apply(false);
	}

	private void apply(boolean updateAfterRepair) {
		if (busy || isScreenClosed() || !hasRepairWork()) return;
		busy = true;
		beginBusy();
		rebuild();
		Set<String> editable = Set.copyOf(selectedEditablePaths);
		Set<String> unowned = keepUnownedMods ? Set.of() : Set.copyOf(prepared.unownedModPaths());
		task(() -> repair.apply(prepared, editable, unowned), result -> applied(result, updateAfterRepair), this::fail);
	}

	private void applied(OfflineRepair.Receipt result, boolean updateAfterRepair) {
		if (updateAfterRepair) {
			callbackRan = true;
			ScreenImpl.setScreen(parent);
			updateAction.run();
			return;
		}
		receipt = result;
		prepared = result.after();
		Set<String> remaining = new HashSet<>();
		prepared.editableResetCandidates().forEach(candidate -> remaining.add(candidate.logicalPath()));
		selectedEditablePaths.retainAll(remaining);
		if (prepared.unownedModPaths().isEmpty()) keepUnownedMods = false;
		busy = false;
		endBusy();
		rebuild();
	}

	private void updateAndFinish() {
		if (busy || isScreenClosed() || updateAction == null) return;
		if (hasRepairWork()) apply(true);
		else {
			callbackRan = true;
			ScreenImpl.setScreen(parent);
			updateAction.run();
		}
	}

	private void back() {
		if (isScreenClosed() || callbackRan) return;
		callbackRan = true;
		closedCallback.run();
		ScreenImpl.setScreen(parent);
	}

	private void fail(Throwable exception) {
		busy = false;
		endBusy();
		rebuild();
		presentingFailure = true;
		ScreenManager.failure(
				FailureRequest.of(
						exception, "automodpack.error.repair", FailureCategory.STORAGE,
						FailureDestination.CURRENT_SCREEN, null));
	}

	@Override
	public void removed() {
		if (presentingFailure) {
			presentingFailure = false;
			super.removed();
			return;
		}
		if (!callbackRan) {
			callbackRan = true;
			closedCallback.run();
		}
		super.removed();
	}

	@Override
	public void tick() {
		super.tick();
		tickBusy(null);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		int left = pageLeft();
		int width = pageWidth();
		String title = VersionedText.str("automodpack.repair.titleNamed", modpackName);
		String hashed = VersionedText.str(
				"automodpack.repair.hashed", prepared.directlyHashedFileCount(),
				UiFormat.formatSize(prepared.directlyHashedBytes()));
		drawPageHeader(matrices, VersionedText.literal(title), VersionedText.literal(hashed), 0, mouseX, mouseY);

		MutableComponent summary;
		int accent;
		if (isBusyVisible()) {
			summary = busyStatus();
			accent = ListChrome.ACCENT_PENDING;
		} else if (receipt != null) {
			summary = VersionedText.text(
					"automodpack.repair.receipt", receipt.repairedCasObjects(), receipt.repairedMaterializedFiles(),
					receipt.resetEditableFiles(), receipt.archivedUnownedMods())
					.withStyle(receipt.complete() ? ChatFormatting.GREEN : ChatFormatting.YELLOW);
			accent = receipt.complete() ? ListChrome.ACCENT_ACTIVE : ListChrome.ACCENT_ATTENTION;
		} else if (prepared.findings().isEmpty()) {
			summary = VersionedText.text("automodpack.repair.healthy").withStyle(ChatFormatting.GREEN);
			accent = ListChrome.ACCENT_ACTIVE;
		} else {
			long missing = prepared.findings()
					.stream()
					.filter(finding -> finding.condition() == OfflineRepair.Condition.MISSING)
					.count();
			long repairable = prepared.findings().stream().filter(OfflineRepair.Finding::locallyRepairable).count();
			summary = VersionedText
					.text("automodpack.repair.findings", missing, prepared.findings().size() - missing, repairable)
					.withStyle(ChatFormatting.YELLOW);
			accent = ListChrome.ACCENT_ATTENTION;
		}
		ListChrome.drawPanel(matrices, left, CARD_TOP, left + width, CARD_TOP + CARD_HEIGHT, accent);
		drawTextWithShadow(
				matrices, this.font,
				VersionedText.literal(truncateToWidth(this.font, summary.getString(), width - 16 - toggleRoom))
						.withStyle(summary.getStyle()),
				left + 8, CARD_TOP + (CARD_HEIGHT - this.font.lineHeight) / 2 + 1, TextColors.WHITE);

		if (!notes.isEmpty()) {
			ListChrome.drawPanel(matrices, left, notesTop, left + width, notesTop + notes.size() * NOTE_LINE + 13, 0);
			for (int index = 0; index < notes.size(); index++) {
				drawTextWithShadow(
						matrices, this.font, notes.get(index), left + 8, notesTop + 7 + index * NOTE_LINE,
						TextColors.WHITE);
			}
		}
	}

	@Override
	public void onClose() {
		back();
	}
}
