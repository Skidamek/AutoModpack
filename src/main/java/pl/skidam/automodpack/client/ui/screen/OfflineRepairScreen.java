package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.UiText;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack.client.ui.widget.ListChrome;
import pl.skidam.automodpack.client.ui.widget.ListControlButton;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack_core.client.ClientOfflineRepair;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.update.OfflineRepair;

/**
 * Reviews one cache-bypassing offline integrity inspection before any files are changed: a summary card, then at most
 * three decision cards (mods the player added, config files they changed, pack settings they changed in their own config
 * files) that each say what Repair does to them, with file-by-file choices one page deeper.
 */
public final class OfflineRepairScreen extends VersionedScreen {
	private static final int CARD_TOP = PAGE_TOP;
	private static final int CARD_HEIGHT = 28;
	private static final int DECISION_HEIGHT = 36;
	private static final int DECISION_GAP = 4;
	private static final int NOTE_LINE = 11;

	private final Screen parent;
	private final String modpackName;
	private final ClientOfflineRepair repair;
	private final Runnable updateAction;
	private final Runnable closedCallback;
	/** Editable files Repair resets; every other candidate keeps the player's changes. */
	private final Set<String> resetConfigs = new TreeSet<>();
	/** Merged files where Repair puts the pack's settings back. The files are the player's own, so none are by default. */
	private final Set<String> resetSettings = new TreeSet<>();
	/** Mods outside the pack that Repair moves out of the mods folder; every other one stays. */
	private final Set<String> movedMods = new TreeSet<>();
	private OfflineRepair.Prepared prepared;
	private OfflineRepair.Receipt receipt;
	private boolean busy;
	private boolean presentingFailure;
	private boolean presentingFiles;
	private boolean callbackRan;
	private List<Decision> decisions = List.of();
	private int notesTop;
	private int notesBottom;

	/** One decision card: the group's files, the live set Repair will change, and the words for both outcomes. */
	private record Decision(
			List<String> paths,
			Set<String> changed,
			String labelKey,
			String changedKey,
			String keptKey,
			String files,
			String badgeKey,
			int top) {}

	public OfflineRepairScreen(Screen parent, String modpackName, ClientOfflineRepair repair,
			OfflineRepair.Prepared prepared, Runnable updateAction, Runnable closedCallback) {
		super(VersionedText.text("automodpack.repair.title"));
		this.parent = parent;
		this.modpackName = modpackName == null ? "" : modpackName;
		this.repair = repair;
		this.prepared = prepared;
		this.updateAction = updateAction;
		this.closedCallback = closedCallback;
		resetConfigs.addAll(resettable(false));
		movedMods.addAll(prepared.unownedModPaths());
	}

	@Override
	protected void init() {
		super.init();
		int left = pageLeft();
		int width = pageWidth();

		decisions = new ArrayList<>(3);
		addDecision(
				prepared.unownedModPaths(), movedMods, "automodpack.confirm.keepExistingMods",
				"automodpack.repair.modsMoved", "automodpack.repair.modsKept", "mods", "automodpack.repair.badgeMoved");
		addDecision(
				resettable(false), resetConfigs, "automodpack.repair.keepConfigs", "automodpack.repair.configsReset",
				"automodpack.repair.configsKept", "configs", "automodpack.repair.badgeReset");
		addDecision(
				resettable(true), resetSettings, "automodpack.repair.keepSettings", "automodpack.repair.settingsReset",
				"automodpack.repair.configsKept", "settings", "automodpack.repair.badgeReset");
		for (Decision decision : decisions) addControls(decision, left, width);

		boolean canUpdate = prepared.requiresUpdate() && updateAction != null;
		List<ActionDefinition> footer = new ArrayList<>();
		footer.add(action("automodpack.back", this::back));
		footer.add(action("automodpack.repair.apply", () -> apply(false)));
		if (canUpdate) {
			footer.add(action("automodpack.repair.updateAndFinish", this::updateAndFinish));
		}
		ActionRow rail = row(footer);
		int railBottom = this.height - 28;
		notesTop = decisionTop(decisions.size()) + 2;
		notesBottom = actionAreaTop(railBottom, rail) - 4;
		addActionArea(railBottom, rail);
		footer.get(1).widget().active = !busy && hasRepairWork();
		if (canUpdate) footer.get(2).widget().active = !busy;
	}

	private static int decisionTop(int index) {
		return CARD_TOP + CARD_HEIGHT + 6 + index * (DECISION_HEIGHT + DECISION_GAP);
	}

	/** Asks about a group of files, when there are any. */
	private void addDecision(
			List<String> paths,
			Set<String> changed,
			String labelKey,
			String changedKey,
			String keptKey,
			String files,
			String badgeKey) {
		if (paths.isEmpty()) return;
		int top = decisionTop(decisions.size());
		decisions.add(new Decision(paths, changed, labelKey, changedKey, keptKey, files, badgeKey, top));
	}

	/** The files whose changes Repair can undo: whole files, or only the pack's settings in {@code merged} ones. */
	private List<String> resettable(boolean merged) {
		return prepared.editableResetCandidates()
				.stream()
				.filter(candidate -> candidate.merged() == merged)
				.map(OfflineRepair.EditableResetCandidate::logicalPath)
				.toList();
	}

	/** The card's checkbox keeps or changes the whole group; with more than one file, Choose files picks them one by one. The outcome line spans the card under both. */
	private void addControls(Decision decision, int left, int width) {
		int chooseRoom = 0;
		if (decision.paths().size() > 1) {
			Component label = VersionedText.text("automodpack.repair.chooseFiles");
			int controlWidth = this.font.width(label) + 12;
			ListControlButton choose = ListControlButton.label(
					this.font, left + width - 6 - controlWidth, decision.top() + 4, controlWidth, 16, label,
					press -> openFiles(decision));
			choose.active = !busy;
			this.addRenderableWidget(choose);
			chooseRoom = controlWidth + 8;
		}
		int changed = decision.changed().size();
		CheckboxWidget keep = new CheckboxWidget(
				this.font, left + 6, decision.top() + 4, width - 12 - chooseRoom,
				UiFormat.plural(decision.paths().size(), decision.labelKey()), changed == 0, value -> {
					if (value) decision.changed().clear();
					else decision.changed().addAll(decision.paths());
					rebuild();
				});
		if (changed > 0 && changed < decision.paths().size()) keep.setState(CheckboxWidget.State.PARTIAL);
		keep.active = !busy;
		this.addRenderableWidget(keep);
	}

	private void openFiles(Decision decision) {
		if (busy || isScreenClosed()) return;
		presentingFiles = true;
		ScreenImpl.setScreen(
				new KeepListScreen(
						this, VersionedText.text("automodpack.repair." + decision.files() + "Title"),
						VersionedText.text("automodpack.repair." + decision.files() + "Hint"), decision.paths(),
						path -> null, decision.changed(), VersionedText.text(decision.badgeKey())));
	}

	/** File names only: the card line is a reminder of which files, the Choose files page shows full paths. */
	private static String names(List<String> paths) {
		return String.join(", ", paths.stream().map(UiFormat::leafName).toList());
	}

	private boolean hasRepairWork() {
		return prepared.findings().stream().anyMatch(OfflineRepair.Finding::locallyRepairable) || changesFiles()
				|| !prepared.ledgerTombstonePaths().isEmpty();
	}

	/** Whether any file of the player's gives way, a copy of which is kept. */
	private boolean changesFiles() {
		return !resetConfigs.isEmpty() || !resetSettings.isEmpty() || !movedMods.isEmpty();
	}

	private void apply(boolean updateAfterRepair) {
		if (busy || isScreenClosed() || !hasRepairWork()) return;
		busy = true;
		beginBusy();
		rebuild();
		Set<String> editable = new HashSet<>(resetConfigs);
		editable.addAll(resetSettings);
		Set<String> unowned = Set.copyOf(movedMods);
		task(() -> repair.apply(prepared, editable, unowned), result -> applied(result, updateAfterRepair), this::fail);
	}

	private void applied(OfflineRepair.Receipt result, boolean updateAfterRepair) {
		if (updateAfterRepair) {
			update();
			return;
		}
		receipt = result;
		prepared = result.after();
		resetConfigs.retainAll(resettable(false));
		resetSettings.retainAll(resettable(true));
		movedMods.retainAll(prepared.unownedModPaths());
		busy = false;
		endBusy();
		rebuild();
	}

	private void updateAndFinish() {
		if (busy || isScreenClosed() || updateAction == null) return;
		if (hasRepairWork()) apply(true);
		else update();
	}

	private void update() {
		callbackRan = true;
		ScreenImpl.setScreen(parent);
		updateAction.run();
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
		InstalledModpackController.failure(exception, "automodpack.error.repair", FailureCategory.STORAGE);
	}

	@Override
	public void removed() {
		if (!presentingFailure && !presentingFiles && !callbackRan) {
			callbackRan = true;
			closedCallback.run();
		}
		presentingFailure = false;
		presentingFiles = false;
		super.removed();
	}

	@Override
	protected void versionedRenderBehind(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		int left = pageLeft();
		int width = pageWidth();
		for (Decision decision : decisions) {
			ListChrome.drawPanel(matrices, left, decision.top(), left + width, decision.top() + DECISION_HEIGHT, 0);
		}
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
			boolean done = receipt.complete();
			String finished = receipt.waiting() ? "automodpack.repair.doneWaiting" : "automodpack.repair.done";
			summary = VersionedText.text(done ? finished : "automodpack.repair.doneIncomplete")
					.withStyle(done ? ChatFormatting.GREEN : ChatFormatting.YELLOW);
			accent = done ? ListChrome.ACCENT_ACTIVE : ListChrome.ACCENT_ATTENTION;
		} else if (prepared.findings().isEmpty()) {
			summary = VersionedText.text("automodpack.repair.healthy").withStyle(ChatFormatting.GREEN);
			accent = ListChrome.ACCENT_ACTIVE;
		} else {
			summary = UiFormat.plural(prepared.findings().size(), "automodpack.repair.broken")
					.withStyle(ChatFormatting.YELLOW);
			accent = ListChrome.ACCENT_ATTENTION;
		}
		ListChrome.drawPanel(matrices, left, CARD_TOP, left + width, CARD_TOP + CARD_HEIGHT, accent);
		matrices.text(
				UiText.cut(this.font, summary, width - 16), left + 8,
				CARD_TOP + (CARD_HEIGHT - this.font.lineHeight) / 2 + 1);

		for (Decision decision : decisions) {
			int top = decision.top();
			List<String> changed = decision.paths().stream().filter(decision.changed()::contains).toList();
			MutableComponent outcome = changed.isEmpty()
					? VersionedText.text(decision.keptKey(), names(decision.paths())).withStyle(ChatFormatting.GRAY)
					: VersionedText.text(decision.changedKey(), names(changed)).withStyle(ChatFormatting.YELLOW);
			int textLeft = left + 6 + RowListWidget.CHECKBOX_RESERVE;
			matrices.text(UiText.cut(this.font, outcome, left + width - 8 - textLeft), textLeft, top + 24);
		}

		List<MutableComponent> notes = new ArrayList<>();
		if (prepared.requiresUpdate()) {
			String key = updateAction == null ? "automodpack.repair.updateNeededOffline"
					: "automodpack.repair.updateNeeded";
			notes.addAll(UiText.wrapParagraph(this.font, VersionedText.str(key), width - 16, ChatFormatting.YELLOW));
		}
		if (changesFiles()) {
			notes.addAll(
					UiText.wrapParagraph(
							this.font, VersionedText.str("automodpack.repair.copiesKept"), width - 16,
							ChatFormatting.GRAY));
		}
		int y = notesTop + 4;
		for (MutableComponent note : notes) {
			if (y + this.font.lineHeight > notesBottom) break;
			matrices.text(note, left + 8, y);
			y += NOTE_LINE;
		}
	}

	@Override
	public void onClose() {
		back();
	}
}
