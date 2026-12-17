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

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack_core.client.ClientOfflineRepair;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.OfflineRepair;

/** Reviews one cache-bypassing offline integrity inspection before any files are changed. */
public final class OfflineRepairScreen extends VersionedScreen {
	private static final int ROW_HEIGHT = 22;
	/** Body lines under the header band: the findings state, then the choices or the unowned-mods line. */
	private static final int CHOICES_Y = PAGE_TOP + 12;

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
		int width = pageWidth();
		int x = pageLeft();

		List<OfflineRepair.EditableResetCandidate> candidates = prepared.editableResetCandidates();
		boolean needsUpdate = prepared.requiresUpdate();
		boolean canUpdate = needsUpdate && updateAction != null;
		List<ActionRow> actions = new ArrayList<>();
		boolean showEditableToggle = !candidates.isEmpty();
		boolean keepAllMode = !selectedEditablePaths.isEmpty();
		if (showEditableToggle) {
			actions.add(
					actionRow(
							ActionAreaLayout.RowKind.AUXILIARY,
							optionalAction(
									VersionedText.text(
											keepAllMode ? "automodpack.repair.keepAllEditable"
													: "automodpack.repair.resetAllEditable"),
									press -> {
										if (keepAllMode) keepAllEditable();
										else resetAllEditable();
									})));
		}
		List<ActionDefinition> primaryActions = new ArrayList<>();
		primaryActions.add(secondaryAction(VersionedText.text("automodpack.back"), press -> back()));
		primaryActions.add(primaryAction(VersionedText.text("automodpack.repair.apply"), press -> apply()));
		if (canUpdate) {
			primaryActions.add(
					optionalAction(
							VersionedText.text("automodpack.repair.updateAndFinish"), press -> updateAndFinish()));
		}
		actions.add(actionRow(ActionAreaLayout.RowKind.FOOTER, primaryActions.toArray(ActionDefinition[]::new)));
		ActionRow[] actionRows = actions.toArray(ActionRow[]::new);
		List<RowListWidget.Row> listRows = new ArrayList<>(candidates.size());
		for (OfflineRepair.EditableResetCandidate candidate : candidates) {
			// Membership in selectedEditablePaths is the reset consent, so the row renders unchecked
			// while it consents and checked once the player's changes are kept.
			boolean resetConsent = selectedEditablePaths.contains(candidate.logicalPath());
			listRows.add(
					new RowListWidget.Row(
							List.of(
									VersionedText.literal(
											truncateToWidth(
													this.font,
													VersionedText.str(
															"automodpack.repair.editableKeep", candidate.logicalPath()),
													width - 12))),
							editableTooltip(resetConsent, candidate.logicalPath()),
							resetConsent ? CheckboxWidget.State.UNCHECKED : CheckboxWidget.State.CHECKED));
		}
		// The list fills the space between the header state and the pinned actions; only a real overflow scrolls.
		int actionsBottom = this.height - 28;
		int listBottom = actionAreaTop(actionsBottom, actionRows) - 8;
		List<AbstractWidget> actionButtons = addActionArea(actionsBottom, actionRows);
		int actionIndex = 0;
		if (showEditableToggle) actionButtons.get(actionIndex++).active = !busy;
		actionIndex++; // Back leads the footer row and stays live.
		actionButtons.get(actionIndex++).active = !busy && hasRepairWork();
		if (canUpdate) actionButtons.get(actionIndex).active = !busy;
		RowListWidget list = null;
		if (!candidates.isEmpty()) {
			list = new RowListWidget(
					this.minecraft, this.width, this.height, pageWidth(), 0, listTop(), listBottom, ROW_HEIGHT,
					listRows, index -> {
						if (!busy) toggleEditable(candidates.get(index).logicalPath());
					});
			this.addRenderableWidget(list);
		}
		if (!prepared.unownedModPaths().isEmpty()) {
			// The checkbox anchors to the list's real row left, so it and the row checkboxes share one x on every version.
			int checkboxX = list == null ? x : list.rowLeft();
			String files = String
					.join("\n", wrapToWidth(this.font, String.join(", ", prepared.unownedModPaths()), 240, 8));
			AbstractWidget keep = new CheckboxWidget(
					this.font, checkboxX, keepCheckboxY(), x + width - checkboxX,
					UiFormat.plural(prepared.unownedModPaths().size(), "automodpack.confirm.keepExistingMods"),
					keepUnownedMods, value -> {
						keepUnownedMods = value;
						rebuild();
					});
			keep.active = !busy;
			VersionedScreen.setTooltip(keep, VersionedText.text("automodpack.confirm.leftoverTooltip", files));
			this.addRenderableWidget(keep);
		}
	}

	/** The header above the list wraps to real lines, so the list starts below the deepest line instead of a fixed guess. */
	private int listTop() {
		int headerEnd = statusBandTop() + (prepared.requiresUpdate() ? 24 : 12);
		if (prepared.unownedModPaths().isEmpty()) return headerEnd + 4;
		return headerEnd + 27;
	}

	/** Where the keep checkbox sits: one tight gap above the editable list's first checkbox. */
	private int keepCheckboxY() {
		return listTop() - 24;
	}

	/** Where the working/receipt/update-needed line sits: under the wrapped unowned line, never above the fixed band. */
	private int statusBandTop() {
		if (prepared.unownedModPaths().isEmpty()) return CHOICES_Y + 12;
		String unownedState = UiFormat
				.plural(
						prepared.unownedModPaths().size(),
						keepUnownedMods ? "automodpack.repair.unownedKept" : "automodpack.repair.unownedArchived")
				.getString();
		return CHOICES_Y + wrapToWidth(this.font, unownedState, pageWidth(), 2).size() * 11 + 1;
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
		String title = VersionedText.str("automodpack.repair.titleNamed", modpackName);
		String hashed = VersionedText.str(
				"automodpack.repair.hashed", prepared.directlyHashedFileCount(),
				UiFormat.formatSize(prepared.directlyHashedBytes()));
		drawPageHeader(matrices, VersionedText.literal(title), VersionedText.literal(hashed), 0, mouseX, mouseY);
		long missing = prepared.findings()
				.stream()
				.filter(finding -> finding.condition() == OfflineRepair.Condition.MISSING)
				.count();
		long damaged = prepared.findings()
				.stream()
				.filter(finding -> finding.condition() != OfflineRepair.Condition.MISSING)
				.count();
		long repairable = prepared.findings().stream().filter(OfflineRepair.Finding::locallyRepairable).count();
		String state = prepared.findings().isEmpty() ? VersionedText.str("automodpack.repair.healthy")
				: VersionedText.str("automodpack.repair.findings", missing, damaged, repairable);
		drawCenteredTextWithShadow(
				matrices, this.font,
				VersionedText.literal(truncateToWidth(this.font, state, pageWidth()))
						.withStyle(prepared.findings().isEmpty() ? ChatFormatting.GREEN : ChatFormatting.YELLOW),
				this.width / 2, PAGE_TOP, TextColors.WHITE);
		if (!prepared.unownedModPaths().isEmpty()) {
			String unownedState = UiFormat
					.plural(
							prepared.unownedModPaths().size(),
							keepUnownedMods ? "automodpack.repair.unownedKept" : "automodpack.repair.unownedArchived")
					.getString();
			List<String> unownedLines = wrapToWidth(this.font, unownedState, pageWidth(), 2);
			for (int index = 0; index < unownedLines.size(); index++) {
				drawCenteredTextWithShadow(
						matrices, this.font,
						VersionedText.literal(unownedLines.get(index))
								.withStyle(keepUnownedMods ? ChatFormatting.YELLOW : ChatFormatting.GRAY),
						this.width / 2, CHOICES_Y + index * 11, TextColors.WHITE);
			}
		} else if (!prepared.editableResetCandidates().isEmpty()) {
			String choices = VersionedText.str(
					"automodpack.repair.choices", selectedEditablePaths.size(),
					prepared.editableResetCandidates().size());
			drawCenteredTextWithShadow(
					matrices, this.font, VersionedText.literal(truncateToWidth(this.font, choices, pageWidth()))
							.withStyle(ChatFormatting.WHITE),
					this.width / 2, CHOICES_Y, TextColors.WHITE);
		}
		if (isBusyVisible()) {
			drawBusyStatus(matrices, statusBandTop());
		} else if (receipt != null) {
			String result = VersionedText.text(
					"automodpack.repair.receipt", receipt.repairedCasObjects(), receipt.repairedMaterializedFiles(),
					receipt.resetEditableFiles(), receipt.archivedUnownedMods()).getString();
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.literal(truncateToWidth(this.font, result, pageWidth()))
							.withStyle(receipt.complete() ? ChatFormatting.GREEN : ChatFormatting.YELLOW),
					this.width / 2, statusBandTop(), TextColors.WHITE);
		} else if (prepared.requiresUpdate()) {
			String updateMessage = VersionedText.str(
					updateAction == null ? "automodpack.repair.updateNeededOffline"
							: "automodpack.repair.updateNeeded");
			List<String> lines = wrapToWidth(this.font, updateMessage, pageWidth(), 2);
			for (int index = 0; index < lines.size(); index++) {
				drawCenteredTextWithShadow(
						matrices, this.font, VersionedText.literal(lines.get(index)).withStyle(ChatFormatting.YELLOW),
						this.width / 2, statusBandTop() + index * 12, TextColors.WHITE);
			}
		}
	}

	@Override
	public void onClose() {
		back();
	}
}
