package pl.skidam.automodpack.client.ui.screen;

import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;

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
import pl.skidam.automodpack.client.ui.widget.ListChrome;
import pl.skidam.automodpack.client.ui.widget.ListControlButton;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.ActionAreaLayout;

/**
 * Instance timeline: snapshots this computer lived. Restore checkouts the whole tree. Files shows the parent diff
 * first. Forget drops older snapshots.
 */
public final class StateHistoryScreen extends VersionedScreen {
	private static final int PANEL_WIDTH = 500;
	private static final int STORAGE_BAR_TOP = 38;
	private static final int STORAGE_BAR_HEIGHT = 28;
	private static final int TIMELINE_TOP = 72;
	private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

	private enum Mode {
		TIMELINE, FILES
	}

	private enum WorkResult {
		NONE, RESTORED, SAVED
	}

	private final Screen parent;
	private final InstalledModpackController controller;
	private final Runnable closedCallback;
	private List<StateHistory.SnapshotView> views;
	private Long selectedSeq;
	private String selectedFileKey;
	private Mode mode = Mode.TIMELINE;
	private boolean showFullTree;
	private final Map<String, StateHistory.FileGate> fileGates = new HashMap<>();
	private RowListWidget timeline;
	private RowListWidget files;
	private List<AbstractWidget> timelineButtons;
	private boolean loading = true;
	private boolean busy;
	private boolean closed;
	private boolean restoreArmed;
	private boolean forgetArmed;
	private boolean compactArmed;
	private boolean autoPrune = ClientPreferences.autoPruneStorage();
	private ClientObjectStore.StorageReport storageReport;
	private String storageFeedback;
	private boolean storageFeedbackWarn;
	private WorkResult result = WorkResult.NONE;
	private Map<String, String> packNames = Map.of();
	private Future<?> load;

	public StateHistoryScreen(Screen parent, InstalledModpackController controller, Runnable closedCallback) {
		super(VersionedText.text("automodpack.stateHistory.title"));
		this.parent = parent;
		this.controller = controller;
		this.closedCallback = closedCallback;
	}

	@Override
	protected void init() {
		super.init();
		if (mode == Mode.TIMELINE) initTimeline();
		else initFiles();
		if (loading && load == null) load = ScreenManager.background(this::loadEntries);
	}

	private void initTimeline() {
		int panelLeft = panelLeft(PANEL_WIDTH);
		int panelWidth = panelWidth(PANEL_WIDTH);

		// Compact storage controls on the right side of the storage header card.
		int controlY = STORAGE_BAR_TOP + (STORAGE_BAR_HEIGHT - 16) / 2;
		int rightX = panelLeft + panelWidth - 6;

		Component compactLabel = VersionedText.text(compactArmed ? "automodpack.storage.confirmArmedShort" : "automodpack.storage.cleanupShort");
		int compactW = Math.max(58, this.font.width(compactLabel) + 12);
		rightX -= compactW;
		ListControlButton compactBtn = ListControlButton.label(this.font, rightX, controlY, compactW, 16, compactLabel, press -> compactPressed());
		compactBtn.active = !busy && !loading;
		setTooltip(compactBtn, VersionedText.text("automodpack.storage.removes"));
		this.addRenderableWidget(compactBtn);
		rightX -= 4;

		Component verifyLabel = VersionedText.text("automodpack.storage.verifyShort");
		int verifyW = Math.max(46, this.font.width(verifyLabel) + 12);
		rightX -= verifyW;
		ListControlButton verifyBtn = ListControlButton.label(this.font, rightX, controlY, verifyW, 16, verifyLabel, press -> verifyStorage());
		verifyBtn.active = !busy && !loading;
		this.addRenderableWidget(verifyBtn);
		rightX -= 4;

		Component autoPruneLabel = VersionedText.text(autoPrune ? "automodpack.storage.autoPruneOn" : "automodpack.storage.autoPruneOff");
		int autoPruneW = Math.max(82, this.font.width(autoPruneLabel) + 12);
		rightX -= autoPruneW;
		ListControlButton autoPruneBtn = ListControlButton.label(this.font, rightX, controlY, autoPruneW, 16, autoPruneLabel, press -> toggleAutoPrune());
		autoPruneBtn.active = !busy;
		setTooltip(autoPruneBtn, VersionedText.text("automodpack.storage.autoPruneTooltip", ClientPreferences.autoPruneDays(), StateHistory.AUTO_PRUNE_KEEP_SNAPSHOTS));
		this.addRenderableWidget(autoPruneBtn);

		ActionDefinition restore = primaryAction(VersionedText.text(restoreArmed ? "automodpack.stateHistory.restoreArmed" : "automodpack.stateHistory.restore"), press -> restoreState());
		ActionDefinition filesAction = optionalAction(VersionedText.text("automodpack.stateHistory.files"), press -> openFiles());
		ActionDefinition forget = optionalAction(VersionedText.text(forgetArmed ? "automodpack.stateHistory.forgetArmed" : "automodpack.stateHistory.forgetOlder"), press -> forgetOlder());
		ActionRow[] rows = {actionRow(ActionAreaLayout.RowKind.AUXILIARY, restore, filesAction, forget),
				actionRow(ActionAreaLayout.RowKind.FOOTER, secondaryAction(VersionedText.text("automodpack.back"), press -> back()))};
		int listBottom = actionAreaTop(ActionAreaLayout.FOOTER_RAIL, this.height - 28, rows) - 6;
		List<RowListWidget.Row> listRows = new ArrayList<>();
		List<Snapshot> newestFirst = reversed();
		Snapshot selected = selectedEntry();
		for (Snapshot entry : newestFirst) listRows.add(entryRow(entry));
		this.timeline = this.addRenderableWidget(new RowListWidget(this.minecraft, this.width, this.height, panelWidth, 0, TIMELINE_TOP, listBottom, 38, listRows, this::select, index -> openFiles()));
		selectRow(this.timeline, newestFirst, selected);
		this.timelineButtons = this.addActionArea(ActionAreaLayout.FOOTER_RAIL, this.height - 28, rows);
		updateTimelineButtons();
	}

	private void toggleAutoPrune() {
		autoPrune = !autoPrune;
		ClientPreferences.setAutoPruneStorage(autoPrune);
		compactArmed = false;
		super.rebuild();
	}

	private void verifyStorage() {
		if (busy || closed) return;
		busy = true;
		beginBusy();
		compactArmed = false;
		storageFeedback = null;
		super.rebuild();
		ScreenManager.background(() -> {
			try {
				ClientObjectStore.StorageReport report = controller.inspectStorage();
				this.minecraft.execute(() -> {
					if (closed) return;
					busy = false;
					endBusy();
					storageReport = report;
					boolean issues = report.missingReferencedObjectCount() > 0 || report.invalidReferencedObjectCount() > 0;
					storageFeedbackWarn = issues;
					storageFeedback = VersionedText.str("automodpack.storage.verifySummary", report.validReferencedObjectCount(), report.referencedObjectCount(),
							report.missingReferencedObjectCount() + report.invalidReferencedObjectCount());
					super.rebuild();
				});
			} catch (Exception e) {
				this.minecraft.execute(() -> fail(e));
			}
		});
	}

	private void compactPressed() {
		if (busy || closed) return;
		if (!compactArmed) {
			compactArmed = true;
			restoreArmed = false;
			forgetArmed = false;
			super.rebuild();
			return;
		}
		busy = true;
		beginBusy();
		compactArmed = false;
		storageFeedback = null;
		super.rebuild();
		ScreenManager.background(() -> {
			try {
				ClientGenerationStore.CompactionResult compacted = controller.compactStorage();
				ClientObjectStore.StorageReport after = compacted.collection().after();
				long freed = Math.max(0L, compacted.collection().before().objectBytes() - after.objectBytes()) + compacted.collection().deletedStagingBytes();
				this.minecraft.execute(() -> {
					if (closed) return;
					busy = false;
					endBusy();
					storageReport = after;
					storageFeedbackWarn = false;
					storageFeedback = VersionedText.str("automodpack.storage.cleanedSummary", UiFormat.formatSize(freed));
					loading = true;
					load = ScreenManager.background(this::loadEntries);
					super.rebuild();
				});
			} catch (Exception e) {
				this.minecraft.execute(() -> fail(e));
			}
		});
	}

	/** Selection changes update the actions in place: a rebuild would drop the list's scroll and break double-click detection. */
	private void updateTimelineButtons() {
		if (timelineButtons == null) return;
		Snapshot selected = selectedEntry();
		StateHistory.Restorability restorability = selected == null ? null : restorability(selected.seq());
		boolean timelineLocked = restorability == StateHistory.Restorability.UPDATE_PENDING;
		timelineButtons.get(0).active = selected != null && restorability == StateHistory.Restorability.READY && !busy;
		timelineButtons.get(1).active = selected != null && !busy && !timelineLocked;
		timelineButtons.get(2).active = selected != null && !busy && !timelineLocked && views != null && !views.isEmpty() && selected.seq() != views.get(0).snapshot().seq();
		setTooltip(timelineButtons.get(0), restoreTooltip(selected, restorability));
	}

	private void initFiles() {
		ActionDefinition restore = primaryAction(VersionedText.text("automodpack.stateHistory.restoreFile"), press -> restoreFile());
		ActionDefinition save = optionalAction(VersionedText.text("automodpack.stateHistory.saveCopy"), press -> saveFileCopy());
		ActionDefinition openFolder = optionalAction(VersionedText.text("automodpack.stateHistory.openFolder"), press -> controller.openRecoveredFolder());
		ActionDefinition all = optionalAction(VersionedText.text(showFullTree ? "automodpack.stateHistory.showDiff" : "automodpack.stateHistory.showAll"), press -> {
			showFullTree = !showFullTree;
			super.rebuild();
		});
		ActionRow[] rows = {actionRow(ActionAreaLayout.RowKind.AUXILIARY, restore, save, openFolder, all),
				actionRow(ActionAreaLayout.RowKind.FOOTER, secondaryAction(VersionedText.text("automodpack.back"), press -> showTimeline()))};
		int listBottom = actionAreaTop(ActionAreaLayout.FOOTER_RAIL, this.height - 28, rows) - 6;
		List<RowListWidget.Row> listRows = new ArrayList<>();
		List<TrackedFile> shown = selectedFiles();
		Map<String, StateHistory.FileDiff> diffsByFile = diffsByFile();
		for (TrackedFile file : shown) listRows.add(fileRow(file, diffsByFile.get(fileKey(file))));
		this.files = this.addRenderableWidget(new RowListWidget(this.minecraft, this.width, this.height, this.width - 20, 0, 64, listBottom, 24, listRows, this::pickFile));
		selectFileRow();
		TrackedFile selectedFile = selectedFile();
		StateHistory.FileGate gate = gate(selectedFile);
		List<AbstractWidget> buttons = this.addActionArea(ActionAreaLayout.FOOTER_RAIL, this.height - 28, rows);
		boolean timelineLocked = selectedEntry() != null && restorability(selectedEntry().seq()) == StateHistory.Restorability.UPDATE_PENDING;
		buttons.get(0).active = !busy && gate == StateHistory.FileGate.AVAILABLE && !timelineLocked;
		buttons.get(1).active = selectedFile != null && !busy;
		setTooltip(buttons.get(0), timelineLocked ? VersionedText.text("automodpack.stateHistory.restoreUpdatePending") : fileRestoreTooltip(gate));
	}

	private RowListWidget.Row entryRow(Snapshot entry) {
		ChatFormatting color = switch (entry.kind()) {
			case INSTALL, UPDATE, ROLLBACK, RESTORE -> ChatFormatting.GREEN;
			case LIVE, FILE_RESTORE, REPAIR -> ChatFormatting.YELLOW;
			case DEACTIVATION, REMOVAL -> ChatFormatting.RED;
		};
		MutableComponent title = VersionedText.text("automodpack.stateHistory.kind." + entry.kind().name()).withStyle(color);
		StateHistory.SnapshotView view = view(entry.seq());
		List<StateHistory.FileDiff> diffs = view == null ? List.of() : view.diffs();
		int added = 0, changed = 0, removed = 0;
		for (StateHistory.FileDiff diff : diffs) {
			switch (diff.kind()) {
				case ADDED -> added++;
				case CHANGED -> changed++;
				case REMOVED -> removed++;
			}
		}
		int files = view == null ? 0 : view.tree().files().size();
		String pack = entry.modpackId().isEmpty() ? "" : packNames.getOrDefault(entry.modpackId(), entry.modpackId());
		String summary = DATE_FORMAT.format(entry.createdAt()) + " · " + pack + " · " + UiFormat.plural(files, "automodpack.stateHistory.entrySummary", added, changed, removed).getString();
		StateHistory.Restorability state = view == null ? null : view.restorability();
		Component badge = null;
		int accent = 0;
		if (state == StateHistory.Restorability.CURRENT) {
			badge = VersionedText.text("automodpack.stateHistory.badgeCurrent").withStyle(ChatFormatting.GREEN);
			accent = 0xFF4CAF50;
		} else if (state == StateHistory.Restorability.NOT_KEPT) {
			badge = VersionedText.text("automodpack.stateHistory.badgeNotKept").withStyle(ChatFormatting.GRAY);
		}
		return new RowListWidget.Row(List.of(title, VersionedText.literal(summary).withStyle(ChatFormatting.GRAY)), null, null, badge, accent);
	}

	private RowListWidget.Row fileRow(TrackedFile file, StateHistory.FileDiff diff) {
		MutableComponent title = VersionedText.literal(rootLabel(file.root()) + " · " + file.path()).withStyle(ChatFormatting.WHITE);
		if (diff != null && diff.broughtBackToPack())
			return new RowListWidget.Row(List.of(title, VersionedText.text("automodpack.stateHistory.broughtBack").withStyle(ChatFormatting.GRAY)));
		return new RowListWidget.Row(List.of(title));
	}

	private Map<String, StateHistory.FileDiff> diffsByFile() {
		Snapshot selected = selectedEntry();
		StateHistory.SnapshotView view = selected == null ? null : view(selected.seq());
		if (view == null) return Map.of();
		Map<String, StateHistory.FileDiff> diffs = new HashMap<>();
		for (StateHistory.FileDiff diff : view.diffs()) {
			TrackedFile side = diff.after() == null ? diff.before() : diff.after();
			if (side != null) diffs.put(fileKey(side), diff);
		}
		return diffs;
	}

	private static String fileKey(TrackedFile file) {
		return file.root() + ":" + file.overlayPackId() + ":" + file.path();
	}

	private MutableComponent restoreTooltip(Snapshot selected, StateHistory.Restorability option) {
		if (selected == null) return VersionedText.text("automodpack.stateHistory.restorePickFirst");
		if (option == null) return VersionedText.text("automodpack.stateHistory.checking");
		return switch (option) {
			case READY -> VersionedText.text("automodpack.stateHistory.restoreReady");
			case CURRENT -> VersionedText.text("automodpack.stateHistory.restoreCurrent");
			case NOT_KEPT -> VersionedText.text("automodpack.stateHistory.restoreNotKept");
			case UPDATE_PENDING -> VersionedText.text("automodpack.stateHistory.restoreUpdatePending");
		};
	}

	private StateHistory.FileGate gate(TrackedFile file) {
		Snapshot selected = selectedEntry();
		if (selected == null || file == null) return null;
		return fileGates.get(gateKey(selected, file));
	}

	private MutableComponent fileRestoreTooltip(StateHistory.FileGate gate) {
		if (gate == null) return VersionedText.text("automodpack.stateHistory.restorePickFirst");
		return switch (gate) {
			case AVAILABLE -> VersionedText.text("automodpack.stateHistory.restoreFileReady");
			case NOT_GAME_DIR -> VersionedText.text("automodpack.stateHistory.restoreFileManaged");
			case OWNED -> VersionedText.text("automodpack.stateHistory.restoreFileOwned");
			case PROTECTED -> VersionedText.text("automodpack.stateHistory.restoreFileProtected");
		};
	}

	private void loadEntries() {
		try {
			List<StateHistory.SnapshotView> loaded = controller.stateViews();
			ClientObjectStore.StorageReport report = storageReport == null ? controller.inspectStorage() : storageReport;
			Map<String, String> names = new HashMap<>();
			for (StateHistory.SnapshotView view : loaded) {
				String modpackId = view.snapshot().modpackId();
				if (!modpackId.isEmpty()) names.putIfAbsent(modpackId, controller.packName(modpackId));
			}
			this.minecraft.execute(() -> loaded(loaded, names, report));
		} catch (Exception e) {
			this.minecraft.execute(() -> fail(e));
		}
	}

	private void loaded(List<StateHistory.SnapshotView> loaded, Map<String, String> names, ClientObjectStore.StorageReport report) {
		if (closed) return;
		views = loaded;
		packNames = names;
		storageReport = report;
		loading = false;
		load = null;
		if (selectedSeq == null && !loaded.isEmpty()) selectedSeq = loaded.get(loaded.size() - 1).snapshot().seq();
		super.rebuild();
		if (mode == Mode.FILES) resolveFileGate(selectedFile());
	}

	private void pickFile(int index) {
		List<TrackedFile> shown = selectedFiles();
		if (index < 0 || index >= shown.size() || selectedEntry() == null) return;
		selectedFileKey = gateKey(selectedEntry(), shown.get(index));
		resolveFileGate(shown.get(index));
		super.rebuild();
	}

	private void resolveFileGate(TrackedFile file) {
		Snapshot selected = selectedEntry();
		if (selected == null || file == null || fileGates.containsKey(gateKey(selected, file))) return;
		ScreenManager.background(() -> {
			try {
				StateHistory.FileGate gate = controller.stateFileGate(file.root(), file.path());
				this.minecraft.execute(() -> {
					if (closed) return;
					fileGates.put(gateKey(selected, file), gate);
					super.rebuild();
				});
			} catch (Exception e) {
				this.minecraft.execute(() -> fail(e));
			}
		});
	}

	private static String gateKey(Snapshot entry, TrackedFile file) {
		return entry.seq() + ":" + file.root() + ":" + file.overlayPackId() + ":" + file.path();
	}

	/** The destructive commands fire on the second press only; changing the selection or starting other work disarms them. */
	private void restoreState() {
		Snapshot entry = selectedEntry();
		if (entry == null || restorability(entry.seq()) != StateHistory.Restorability.READY || busy) return;
		if (!restoreArmed) {
			restoreArmed = true;
			forgetArmed = false;
			super.rebuild();
			return;
		}
		beginWork();
		controller.restoreState(entry, this::refreshAfterMutation);
	}

	private void forgetOlder() {
		Snapshot entry = selectedEntry();
		if (entry == null || busy || views == null || views.isEmpty() || entry.seq() == views.get(0).snapshot().seq()) return;
		if (restorability(entry.seq()) == StateHistory.Restorability.UPDATE_PENDING) return;
		if (!forgetArmed) {
			forgetArmed = true;
			restoreArmed = false;
			super.rebuild();
			return;
		}
		beginWork();
		controller.forgetOlderThan(entry.seq(), this::refreshAfterMutation);
	}

	private void restoreFile() {
		TrackedFile file = selectedFile();
		if (file == null || busy) return;
		if (selectedEntry() != null && restorability(selectedEntry().seq()) == StateHistory.Restorability.UPDATE_PENDING) return;
		beginWork();
		runFileOp(() -> controller.restoreStateFile(selectedEntry().seq(), file.root(), file.path()), WorkResult.RESTORED);
	}

	private void saveFileCopy() {
		TrackedFile file = selectedFile();
		if (file == null || busy) return;
		beginWork();
		runFileOp(() -> controller.saveStateFileCopy(selectedEntry().seq(), file.root(), file.overlayPackId(), file.path()), WorkResult.SAVED);
	}

	/** Starts a mutation: the working line replaces any stale result line, so the two never draw over each other. */
	private void beginWork() {
		busy = true;
		restoreArmed = false;
		forgetArmed = false;
		result = WorkResult.NONE;
		super.rebuild();
	}

	private void runFileOp(StateOperation operation, WorkResult done) {
		ScreenManager.background(() -> {
			try {
				operation.run();
				this.minecraft.execute(() -> {
					if (closed) return;
					result = done;
					busy = false;
					refreshAfterMutation();
				});
			} catch (Exception e) {
				this.minecraft.execute(() -> fail(e));
			}
		});
	}

	private void refreshAfterMutation() {
		if (closed) return;
		busy = false;
		fileGates.clear();
		selectedFileKey = null;
		loading = true;
		load = ScreenManager.background(this::loadEntries);
		super.rebuild();
	}

	private void fail(Exception exception) {
		if (closed) return;
		closed = true;
		closedCallback.run();
		ScreenManager.failure(FailureRequest.of(exception, "automodpack.error.storage", FailureCategory.STORAGE, FailureDestination.CURRENT_SCREEN, null));
	}

	private void openFiles() {
		if (selectedEntry() == null) return;
		mode = Mode.FILES;
		showFullTree = false;
		selectedFileKey = null;
		super.rebuild();
	}

	private void showTimeline() {
		mode = Mode.TIMELINE;
		super.rebuild();
	}

	private void select(int index) {
		List<Snapshot> newestFirst = reversed();
		if (index < 0 || index >= newestFirst.size()) return;
		selectedSeq = newestFirst.get(index).seq();
		if (restoreArmed || forgetArmed) {
			restoreArmed = false;
			forgetArmed = false;
			super.rebuild();
			return;
		}
		updateTimelineButtons();
	}

	private Snapshot selectedEntry() {
		StateHistory.SnapshotView view = selectedSeq == null ? null : view(selectedSeq);
		return view == null ? null : view.snapshot();
	}

	private StateHistory.SnapshotView view(long seq) {
		if (views == null) return null;
		return views.stream().filter(entry -> entry.snapshot().seq() == seq).findFirst().orElse(null);
	}

	private StateHistory.Restorability restorability(long seq) {
		StateHistory.SnapshotView view = view(seq);
		return view == null ? null : view.restorability();
	}

	private void selectRow(RowListWidget list, List<Snapshot> newestFirst, Snapshot selected) {
		if (selected == null || newestFirst.isEmpty()) return;
		int index = newestFirst.indexOf(selected);
		if (index < 0) return;
		list.setSelected(list.children().get(index));
	}

	private void selectFileRow() {
		if (files == null || selectedFileKey == null || selectedEntry() == null) return;
		List<TrackedFile> shown = selectedFiles();
		for (int index = 0; index < shown.size(); index++) {
			if (selectedFileKey.equals(gateKey(selectedEntry(), shown.get(index)))) {
				files.setSelected(files.children().get(index));
				return;
			}
		}
	}

	private List<Snapshot> reversed() {
		List<Snapshot> newestFirst = new ArrayList<>();
		if (views != null) for (StateHistory.SnapshotView view : views) newestFirst.add(view.snapshot());
		Collections.reverse(newestFirst);
		return newestFirst;
	}

	private List<TrackedFile> selectedFiles() {
		StateHistory.SnapshotView view = selectedSeq == null ? null : view(selectedSeq);
		if (view == null) return List.of();
		if (showFullTree) return view.tree().files();
		List<TrackedFile> files = new ArrayList<>();
		for (StateHistory.FileDiff diff : view.diffs()) files.add(diff.after() == null ? diff.before() : diff.after());
		return files;
	}

	private TrackedFile selectedFile() {
		List<TrackedFile> shown = selectedFiles();
		if (shown.isEmpty() || selectedEntry() == null) return null;
		if (selectedFileKey != null) {
			for (TrackedFile file : shown) if (selectedFileKey.equals(gateKey(selectedEntry(), file))) return file;
		}
		return null;
	}

	private String rootLabel(Root root) {
		return VersionedText.str("automodpack.stateHistory.root." + root.name());
	}

	private void back() {
		if (closed) return;
		closed = true;
		closedCallback.run();
		ScreenImpl.setScreen(parent);
	}

	@Override
	public void tick() {
		super.tick();
		tickBusy(null);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		int left = panelLeft(PANEL_WIDTH);
		int width = panelWidth(PANEL_WIDTH);
		drawCenteredTextWithShadow(matrices, this.font, VersionedText.text("automodpack.management.timelineAndStorage").withStyle(ChatFormatting.BOLD), this.width / 2, 10, TextColors.WHITE);
		String subtitle = loading
				? VersionedText.str("automodpack.stateHistory.loading")
				: mode == Mode.TIMELINE
						? VersionedText.str("automodpack.stateHistory.shortDescription")
						: VersionedText.str("automodpack.stateHistory.filesDescription", selectedFiles().size());
		drawCenteredTextWithShadow(matrices, this.font, VersionedText.literal(truncateToWidth(this.font, subtitle, width)).withStyle(ChatFormatting.GRAY), this.width / 2, 23, TextColors.WHITE);

		if (mode == Mode.TIMELINE) {
			ListChrome.drawPanel(matrices, left, STORAGE_BAR_TOP, left + width, STORAGE_BAR_TOP + STORAGE_BAR_HEIGHT, 0);
			String barText;
			ChatFormatting barColor = ChatFormatting.WHITE;
			if (isBusyVisible()) {
				barText = VersionedText.str("automodpack.stateHistory.working");
				barColor = ChatFormatting.YELLOW;
			} else if (storageFeedback != null) {
				barText = storageFeedback;
				barColor = storageFeedbackWarn ? ChatFormatting.YELLOW : ChatFormatting.GREEN;
			} else if (storageReport != null) {
				barText = VersionedText.str("automodpack.storage.barSummary", UiFormat.formatSize(storageReport.objectBytes()), views == null ? 0 : views.size());
			} else {
				barText = VersionedText.str("automodpack.stateHistory.loading");
				barColor = ChatFormatting.GRAY;
			}
			int maxBarText = Math.max(40, width - 220);
			drawTextWithShadow(matrices, this.font, VersionedText.literal(truncateToWidth(this.font, barText, maxBarText)).withStyle(barColor), left + 8,
					STORAGE_BAR_TOP + (STORAGE_BAR_HEIGHT - this.font.lineHeight) / 2, TextColors.WHITE);
			if (!loading && views != null && views.isEmpty())
				drawCenteredTextWithShadow(matrices, this.font, VersionedText.text("automodpack.stateHistory.empty").withStyle(ChatFormatting.GRAY), this.width / 2, TIMELINE_TOP + 24, TextColors.WHITE);
		}
		if (result != WorkResult.NONE)
			drawTextWithShadow(matrices, this.font, VersionedText.text(result == WorkResult.RESTORED ? "automodpack.stateHistory.restoredTo" : "automodpack.stateHistory.savedTo").withStyle(ChatFormatting.GREEN),
					left + width - this.font.width(VersionedText.text(result == WorkResult.RESTORED ? "automodpack.stateHistory.restoredTo" : "automodpack.stateHistory.savedTo")), 12, TextColors.WHITE);
	}

	@Override
	public void onClose() {
		if (mode == Mode.FILES) {
			showTimeline();
			return;
		}
		back();
	}

	@FunctionalInterface
	private interface StateOperation {
		Path run() throws Exception;
	}
}
