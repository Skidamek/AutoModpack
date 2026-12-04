package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.change.PlatformReferences;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.StateHistory.FileGate;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.ActionAreaLayout;

/**
 * Instance timeline: the states this computer lived. Rows name the pack and the change, fold identical neighbours, and
 * open the shared file browser. Restore checkouts the whole tree. Forget drops older snapshots.
 */
public final class StateHistoryScreen extends VersionedScreen {
	private static final int PANEL_WIDTH = 500;
	private static final int STORAGE_BAR_TOP = 38;
	private static final int STORAGE_BAR_HEIGHT = 28;
	private static final int TIMELINE_TOP = 72;
	private static final int ROW_HEIGHT = 38;
	private static final int DETAILS_HEIGHT = 36;

	private enum WorkResult {
		NONE, RESTORED, SAVED
	}

	/** One visible row: a snapshot, how many identical neighbours it folds, and what its title says. */
	private record TimelineRow(StateHistory.SnapshotView view, int copies, StateHistory.SnapshotView returnedTo, Pairing pairing) {}

	private final Screen parent;
	private final InstalledModpackController controller;
	private final Runnable closedCallback;
	private List<StateHistory.SnapshotView> views;
	private List<TimelineRow> rows = List.of();
	private Long selectedSeq;
	private RowListWidget timeline;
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
	private int detailsTop;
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
		initTimeline();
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
		int footerTop = actionAreaTop(ActionAreaLayout.FOOTER_RAIL, this.height - 28, rows);
		this.detailsTop = footerTop - DETAILS_HEIGHT - 4;
		int listBottom = detailsTop - 6;
		List<RowListWidget.Row> listRows = new ArrayList<>();
		for (TimelineRow row : this.rows) listRows.add(entryRow(row));
		this.timeline = this.addRenderableWidget(new RowListWidget(this.minecraft, this.width, this.height, panelWidth, 0, TIMELINE_TOP, listBottom, ROW_HEIGHT, listRows, this::select));
		selectRow(this.rows, selectedSnapshot());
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

	/** Selection changes update the actions in place: a rebuild would drop the list's scroll. */
	private void updateTimelineButtons() {
		if (timelineButtons == null) return;
		StateHistory.SnapshotView selected = selectedView();
		StateHistory.Restorability restorability = selected == null ? null : selected.restorability();
		boolean timelineLocked = restorability == StateHistory.Restorability.UPDATE_PENDING;
		timelineButtons.get(0).active = selected != null && restorability == StateHistory.Restorability.READY && !busy;
		timelineButtons.get(1).active = selected != null && !busy;
		timelineButtons.get(2).active = selected != null && !busy && !timelineLocked && newestSeq() != selected.snapshot().seq();
		setTooltip(timelineButtons.get(0), restoreTooltip(selected, restorability));
	}

	private RowListWidget.Row entryRow(TimelineRow row) {
		StateHistory.SnapshotView view = row.view();
		Snapshot entry = view.snapshot();
		ChatFormatting color = switch (entry.kind()) {
			case INSTALL, UPDATE, ROLLBACK, RESTORE -> ChatFormatting.GREEN;
			case LIVE, FILE_RESTORE, REPAIR -> ChatFormatting.YELLOW;
			case DEACTIVATION, REMOVAL -> ChatFormatting.RED;
		};
		MutableComponent title = eventTitle(row).withStyle(color);
		Component badge = badge(view);
		int accent = accent(view);
		Component tooltip = null;
		List<StateHistory.FileDiff> changed = byPath(view.diffs());
		if (changed.size() == 1) {
			StateHistory.FileDiff diff = changed.get(0);
			TrackedFile file = diff.after() == null ? diff.before() : diff.after();
			if (file != null) tooltip = VersionedText.literal(file.path());
		}
		return new RowListWidget.Row(List.of(title, VersionedText.literal(summaryLine(row)).withStyle(ChatFormatting.GRAY)), tooltip, null, badge, accent);
	}

	private MutableComponent eventTitle(TimelineRow row) {
		StateHistory.SnapshotView view = row.view();
		Snapshot entry = view.snapshot();
		String pack = packName(entry.modpackId());
		if (entry.kind() == Kind.LIVE) {
			return switch (row.pairing()) {
				case INSTALL -> VersionedText.text("automodpack.stateHistory.event.beforeInstall", pack);
				case UPDATE -> VersionedText.text("automodpack.stateHistory.event.beforeUpdate", pack);
				case REMOVAL -> VersionedText.text("automodpack.stateHistory.event.beforeRemoval", pack);
				case REPAIR -> VersionedText.text("automodpack.stateHistory.event.beforeRepair", pack);
				case NONE -> VersionedText.text("automodpack.stateHistory.event.LIVE", pack);
			};
		}
		if (row.returnedTo() != null && returnsToEarlierState(entry.kind()))
			return VersionedText.text("automodpack.stateHistory.event.backTo", pack, UiFormat.formatInstant(row.returnedTo().snapshot().createdAt()));
		return VersionedText.text("automodpack.stateHistory.event." + entry.kind().name(), pack);
	}

	private static boolean returnsToEarlierState(Kind kind) {
		return switch (kind) {
			case ROLLBACK, RESTORE, INSTALL, UPDATE -> true;
			default -> false;
		};
	}

	private String summaryLine(TimelineRow row) {
		StateHistory.SnapshotView view = row.view();
		String date = UiFormat.formatInstant(view.snapshot().createdAt());
		List<StateHistory.FileDiff> diffs = byPath(view.diffs());
		String summary;
		if (diffs.size() == 1) {
			StateHistory.FileDiff diff = diffs.get(0);
			TrackedFile file = diff.after() == null ? diff.before() : diff.after();
			summary = file == null ? VersionedText.str("automodpack.stateHistory.noFiles") : leafName(file.path());
		} else if (diffs.isEmpty()) {
			summary = VersionedText.str(view.tree().files().isEmpty() ? "automodpack.stateHistory.emptyInstance" : "automodpack.stateHistory.noFiles");
		} else if (view.snapshot().kind() == Kind.REPAIR && allBroughtBack(diffs)) {
			summary = UiFormat.plural(diffs.size(), "automodpack.stateHistory.putBack").getString();
		} else {
			summary = UiFormat.plural(diffs.size(), "automodpack.stateHistory.fileChanges").getString();
			String breakdown = breakdown(diffs);
			if (!breakdown.isEmpty()) summary += " (" + breakdown + ")";
		}
		if (row.copies() > 1) summary += " · " + UiFormat.plural(row.copies(), "automodpack.stateHistory.copies").getString();
		return date + " · " + summary;
	}

	private Component badge(StateHistory.SnapshotView view) {
		return switch (view.restorability()) {
			case CURRENT -> {
				MutableComponent current = VersionedText.text("automodpack.stateHistory.badgeCurrent").withStyle(ChatFormatting.GREEN);
				if (view.syncOff()) current.append(VersionedText.literal(" · " + VersionedText.str("automodpack.stateHistory.badgeSyncOff")).withStyle(ChatFormatting.YELLOW));
				yield current;
			}
			case READY -> VersionedText.text("automodpack.stateHistory.badgeRestorable").withStyle(ChatFormatting.GREEN);
			case NOT_KEPT -> VersionedText.text("automodpack.stateHistory.badgeFilesGone").withStyle(ChatFormatting.RED);
			case UPDATE_PENDING -> VersionedText.text("automodpack.stateHistory.badgeUpdatePending").withStyle(ChatFormatting.YELLOW);
		};
	}

	private static int accent(StateHistory.SnapshotView view) {
		return switch (view.restorability()) {
			case CURRENT -> 0xFF4CAF50;
			case NOT_KEPT -> 0xFFE05252;
			case UPDATE_PENDING -> 0xFFE0B84C;
			case READY -> 0;
		};
	}

	private MutableComponent restoreTooltip(StateHistory.SnapshotView selected, StateHistory.Restorability option) {
		if (selected == null) return VersionedText.text("automodpack.stateHistory.restorePickFirst");
		if (option == null) return VersionedText.text("automodpack.stateHistory.checking");
		return switch (option) {
			case READY -> VersionedText.text("automodpack.stateHistory.restoreReady");
			case CURRENT -> VersionedText.text("automodpack.stateHistory.restoreCurrent");
			case NOT_KEPT -> VersionedText.text("automodpack.stateHistory.restoreNotKept");
			case UPDATE_PENDING -> VersionedText.text("automodpack.stateHistory.restoreUpdatePending");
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
		rows = buildRows(loaded);
		boolean keepSelection = selectedSeq != null && rows.stream().anyMatch(row -> row.view().snapshot().seq() == selectedSeq);
		if (!keepSelection) selectedSeq = rows.isEmpty() ? null : rows.get(0).view().snapshot().seq();
		super.rebuild();
	}

	private static List<TimelineRow> buildRows(List<StateHistory.SnapshotView> views) {
		if (views.isEmpty()) return List.of();
		Snapshot head = views.get(views.size() - 1).snapshot();
		List<StateHistory.SnapshotView> visible = new ArrayList<>();
		for (StateHistory.SnapshotView view : views) {
			Snapshot snapshot = view.snapshot();
			if (snapshot.kind() == Kind.LIVE && snapshot.treeSha1().equals(head.treeSha1())) continue;
			visible.add(view);
		}
		List<TimelineRow> newestFirst = new ArrayList<>();
		for (int index = visible.size() - 1; index >= 0; index--) {
			StateHistory.SnapshotView view = visible.get(index);
			if (!newestFirst.isEmpty()) {
				TimelineRow previous = newestFirst.get(newestFirst.size() - 1);
				if (previous.view().snapshot().treeSha1().equals(view.snapshot().treeSha1())) {
					newestFirst.set(newestFirst.size() - 1, new TimelineRow(previous.view(), previous.copies() + 1, previous.returnedTo(), previous.pairing()));
					continue;
				}
			}
			newestFirst.add(new TimelineRow(view, 1, returnedTo(views, view), pairedKind(views, view)));
		}
		return List.copyOf(newestFirst);
	}

	private enum Pairing {
		NONE, INSTALL, UPDATE, REMOVAL, REPAIR
	}

	private static Pairing pairedKind(List<StateHistory.SnapshotView> views, StateHistory.SnapshotView view) {
		if (view.snapshot().kind() != Kind.LIVE) return Pairing.NONE;
		String transactionId = view.snapshot().transactionId();
		for (StateHistory.SnapshotView candidate : views) {
			if (candidate.snapshot().seq() == view.snapshot().seq()) continue;
			if (!candidate.snapshot().transactionId().equals(transactionId)) continue;
			if (candidate.snapshot().kind() == Kind.LIVE) continue;
			return switch (candidate.snapshot().kind()) {
				case INSTALL -> Pairing.INSTALL;
				case REMOVAL, DEACTIVATION -> Pairing.REMOVAL;
				case REPAIR -> Pairing.REPAIR;
				default -> Pairing.UPDATE;
			};
		}
		return Pairing.NONE;
	}

	private static StateHistory.SnapshotView returnedTo(List<StateHistory.SnapshotView> views, StateHistory.SnapshotView view) {
		if (!returnsToEarlierState(view.snapshot().kind())) return null;
		StateHistory.SnapshotView returned = null;
		for (StateHistory.SnapshotView candidate : views) {
			if (candidate.snapshot().seq() >= view.snapshot().seq()) break;
			if (candidate.snapshot().treeSha1().equals(view.snapshot().treeSha1())) returned = candidate;
		}
		return returned;
	}

	private static boolean allBroughtBack(List<StateHistory.FileDiff> diffs) {
		for (StateHistory.FileDiff diff : diffs) if (!diff.broughtBackToPack()) return false;
		return !diffs.isEmpty();
	}

	private static String breakdown(List<StateHistory.FileDiff> diffs) {
		int added = 0, changed = 0, removed = 0;
		for (StateHistory.FileDiff diff : diffs) {
			switch (diff.kind()) {
				case ADDED -> added++;
				case CHANGED -> changed++;
				case REMOVED -> removed++;
			}
		}
		List<String> parts = new ArrayList<>();
		if (added > 0) parts.add(UiFormat.plural(added, "automodpack.stateHistory.added").getString());
		if (changed > 0) parts.add(UiFormat.plural(changed, "automodpack.stateHistory.changed").getString());
		if (removed > 0) parts.add(UiFormat.plural(removed, "automodpack.stateHistory.removed").getString());
		return parts.size() < 2 ? "" : String.join(", ", parts);
	}

	/** Starts a mutation: the working line replaces any stale result line, so the two never draw over each other. */
	private void beginWork() {
		busy = true;
		restoreArmed = false;
		forgetArmed = false;
		result = WorkResult.NONE;
		super.rebuild();
	}

	/** The destructive commands fire on the second press only; changing the selection or starting other work disarms them. */
	private void restoreState() {
		StateHistory.SnapshotView entry = selectedView();
		if (entry == null || entry.restorability() != StateHistory.Restorability.READY || busy) return;
		if (!restoreArmed) {
			restoreArmed = true;
			forgetArmed = false;
			super.rebuild();
			return;
		}
		beginWork();
		controller.restoreState(entry.snapshot(), this::refreshAfterMutation);
	}

	private void forgetOlder() {
		StateHistory.SnapshotView entry = selectedView();
		if (entry == null || busy || views == null || newestSeq() == entry.snapshot().seq()) return;
		if (entry.restorability() == StateHistory.Restorability.UPDATE_PENDING) return;
		if (!forgetArmed) {
			forgetArmed = true;
			restoreArmed = false;
			super.rebuild();
			return;
		}
		beginWork();
		controller.forgetOlderThan(entry.snapshot().seq(), this::refreshAfterMutation);
	}

	/** Opens the shared browser for this snapshot's changes, with restore and save copy for the player's own files. */
	private void openFiles() {
		StateHistory.SnapshotView view = selectedView();
		if (view == null) return;
		ChangeSet changes = view.changes();
		ChangeSet allFiles = view.allFiles();
		List<TrackedFile> gameDirFiles = new ArrayList<>();
		Map<String, TrackedFile> filesByPath = new HashMap<>();
		for (TrackedFile file : view.tree().files()) {
			TrackedFile current = filesByPath.get(file.path());
			if (current == null || file.root() == Root.GAME_DIR) filesByPath.put(file.path(), file);
			if (file.root() == Root.GAME_DIR) gameDirFiles.add(file);
		}
		List<String> gameDirPaths = gameDirFiles.stream().map(TrackedFile::path).toList();
		Set<String> broughtBack = new HashSet<>();
		for (StateHistory.FileDiff diff : view.diffs()) {
			if (!diff.broughtBackToPack()) continue;
			TrackedFile file = diff.after() == null ? diff.before() : diff.after();
			if (file != null) broughtBack.add(file.path());
		}
		long seq = view.snapshot().seq();
		String heading = VersionedText.str("automodpack.stateHistory.filesTitle", packName(view.snapshot().modpackId()));
		ScreenManager.background(() -> {
			try (PlatformCache platform = PlatformCache.open(ClientStorage.open(GameDirectory.current()).platformCacheFile())) {
				ChangeSet referenced = PlatformReferences.withCachedReferences(changes, platform);
				ChangeSet referencedAll = PlatformReferences.withCachedReferences(allFiles, platform);
				Map<String, FileGate> gates = gameDirPaths.isEmpty() ? Map.of() : controller.stateFileGates(gameDirPaths);
				this.minecraft.execute(() -> {
					if (closed) return;
					ChangeBrowserScreen browser = new ChangeBrowserScreen(this, VersionedText.literal(heading), VersionedText.text("automodpack.stateHistory.filesDescription"),
							referenced, Map.of(), null, List.of(), 0, "").withAllFiles(referencedAll).withBroughtBack(broughtBack);
					ChangeBrowserScreen.BrowserFileAction save = saveFileAction(browser, seq, filesByPath);
					if (!gameDirFiles.isEmpty()) browser.withFileActions(restoreFileAction(seq, gates), save);
					else if (!view.tree().files().isEmpty()) browser.withFileActions(null, save);
					ScreenImpl.setScreen(browser);
				});
			} catch (Exception e) {
				this.minecraft.execute(() -> fail(e));
			}
		});
	}

	private ChangeBrowserScreen.BrowserFileAction restoreFileAction(long seq, Map<String, FileGate> gates) {
		return new ChangeBrowserScreen.BrowserFileAction(VersionedText.text("automodpack.browser.restoreFile"),
				path -> gates.get(path) == FileGate.AVAILABLE,
				path -> fileRestoreReason(gates.get(path)),
				path -> restoreFileFromBrowser(seq, path));
	}

	private ChangeBrowserScreen.BrowserFileAction saveFileAction(ChangeBrowserScreen browser, long seq, Map<String, TrackedFile> filesByPath) {
		return new ChangeBrowserScreen.BrowserFileAction(VersionedText.text("automodpack.browser.saveCopy"),
				filesByPath::containsKey,
				path -> filesByPath.containsKey(path) ? null : VersionedText.text("automodpack.browser.saveCopyMissing"),
				path -> saveFileFromBrowser(browser, seq, filesByPath.get(path)));
	}

	private static Component fileRestoreReason(FileGate gate) {
		if (gate == null) return VersionedText.text("automodpack.browser.restoreFileManaged");
		return switch (gate) {
			case AVAILABLE -> VersionedText.text("automodpack.browser.restoreFileReady");
			case NOT_GAME_DIR -> VersionedText.text("automodpack.browser.restoreFileManaged");
			case OWNED -> VersionedText.text("automodpack.browser.restoreFileOwned");
			case PROTECTED -> VersionedText.text("automodpack.browser.restoreFileProtected");
		};
	}

	private void restoreFileFromBrowser(long seq, String path) {
		if (busy || closed) return;
		ScreenManager.background(() -> {
			try {
				controller.restoreStateFile(seq, Root.GAME_DIR, path);
				this.minecraft.execute(() -> {
					if (closed) return;
					result = WorkResult.RESTORED;
					ScreenImpl.setScreen(this);
					refreshAfterMutation();
				});
			} catch (Exception e) {
				this.minecraft.execute(() -> fail(e));
			}
		});
	}

	private void saveFileFromBrowser(ChangeBrowserScreen browser, long seq, TrackedFile file) {
		if (file == null || closed) return;
		ScreenManager.background(() -> {
			try {
				controller.saveStateFileCopy(seq, file.root(), file.overlayPackId(), file.path());
				this.minecraft.execute(() -> {
					if (closed) return;
					result = WorkResult.SAVED;
					browser.fileActionFinished(VersionedText.text("automodpack.stateHistory.savedTo"));
				});
			} catch (Exception e) {
				this.minecraft.execute(() -> fail(e));
			}
		});
	}

	private void refreshAfterMutation() {
		if (closed) return;
		busy = false;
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

	private void select(int index) {
		if (index < 0 || index >= rows.size()) return;
		selectedSeq = rows.get(index).view().snapshot().seq();
		if (restoreArmed || forgetArmed) {
			restoreArmed = false;
			forgetArmed = false;
			super.rebuild();
			return;
		}
		updateTimelineButtons();
	}

	private StateHistory.SnapshotView selectedView() {
		if (selectedSeq == null || views == null) return null;
		for (StateHistory.SnapshotView view : views) if (view.snapshot().seq() == selectedSeq) return view;
		return null;
	}

	private Snapshot selectedSnapshot() {
		StateHistory.SnapshotView view = selectedView();
		return view == null ? null : view.snapshot();
	}

	private long newestSeq() {
		return rows.isEmpty() ? -1 : rows.get(0).view().snapshot().seq();
	}

	private void selectRow(List<TimelineRow> rows, Snapshot selected) {
		if (selected == null || rows.isEmpty()) return;
		for (int index = 0; index < rows.size(); index++) {
			if (rows.get(index).view().snapshot().seq() == selected.seq()) {
				timeline.setSelected(timeline.children().get(index));
				return;
			}
		}
	}

	private String packName(String modpackId) {
		if (modpackId == null || modpackId.isEmpty()) return VersionedText.str("automodpack.stateHistory.noPack");
		return packNames.getOrDefault(modpackId, modpackId);
	}

	private static String leafName(String path) {
		int separator = path.lastIndexOf('/');
		return separator < 0 ? path : path.substring(separator + 1);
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
		String subtitle = loading ? VersionedText.str("automodpack.stateHistory.loading") : VersionedText.str("automodpack.stateHistory.shortDescription");
		drawCenteredTextWithShadow(matrices, this.font, VersionedText.literal(truncateToWidth(this.font, subtitle, width)).withStyle(ChatFormatting.GRAY), this.width / 2, 23, TextColors.WHITE);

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
		drawDetailsBand(matrices, left, width);
		if (result != WorkResult.NONE) {
			String key = result == WorkResult.RESTORED ? "automodpack.stateHistory.restoredTo" : "automodpack.stateHistory.savedTo";
			drawTextWithShadow(matrices, this.font, VersionedText.text(key).withStyle(ChatFormatting.GREEN), left + width - this.font.width(VersionedText.text(key)), 12, TextColors.WHITE);
		}
	}

	private void drawDetailsBand(VersionedMatrices matrices, int left, int width) {
		StateHistory.SnapshotView view = selectedView();
		int accent = view == null ? 0 : accent(view);
		ListChrome.drawPanel(matrices, left, detailsTop, left + width, detailsTop + DETAILS_HEIGHT, accent);
		if (view == null) {
			drawTextWithShadow(matrices, this.font, VersionedText.text("automodpack.stateHistory.details.pick").withStyle(ChatFormatting.GRAY), left + 8, detailsTop + 8, TextColors.WHITE);
			return;
		}
		MutableComponent headline = VersionedText.literal("");
		ChatFormatting color = ChatFormatting.WHITE;
		switch (view.restorability()) {
			case UPDATE_PENDING -> {
				headline = VersionedText.text("automodpack.stateHistory.details.pending");
				color = ChatFormatting.YELLOW;
			}
			case CURRENT -> {
				headline = VersionedText.text("automodpack.stateHistory.details.current");
				color = ChatFormatting.GREEN;
			}
			case NOT_KEPT -> {
				headline = UiFormat.plural(view.missingObjects(), "automodpack.stateHistory.details.missing");
				color = ChatFormatting.RED;
			}
			case READY -> {
				if (view.restoreDiff().isEmpty()) {
					headline = VersionedText.text("automodpack.stateHistory.details.identity");
				} else {
					headline = VersionedText.text("automodpack.stateHistory.details.restore", restoreSummary(byPath(view.restoreDiff())));
				}
			}
		}
		drawTextWithShadow(matrices, this.font, VersionedText.literal(truncateToWidth(this.font, headline.getString(), width - 16)).withStyle(color), left + 8, detailsTop + 6, TextColors.WHITE);
		String stored = UiFormat.plural(view.tree().files().stream().map(TrackedFile::path).distinct().count(), "automodpack.stateHistory.details.stored", UiFormat.formatSize(view.treeBytes())).getString();
		drawTextWithShadow(matrices, this.font, VersionedText.literal(truncateToWidth(this.font, stored, width - 16)).withStyle(ChatFormatting.GRAY), left + 8, detailsTop + 17, TextColors.WHITE);
	}

	/** One diff per path, the game-directory copy first: an editable file's overlay default is the same file to the player. */
	private static List<StateHistory.FileDiff> byPath(List<StateHistory.FileDiff> diffs) {
		Map<String, StateHistory.FileDiff> byPath = new LinkedHashMap<>();
		for (StateHistory.FileDiff diff : diffs) {
			TrackedFile file = diff.after() == null ? diff.before() : diff.after();
			if (file == null) continue;
			if (file.root() == Root.GAME_DIR || !byPath.containsKey(file.path())) byPath.put(file.path(), diff);
		}
		return List.copyOf(byPath.values());
	}

	private static String restoreSummary(List<StateHistory.FileDiff> diffs) {
		String count = UiFormat.plural(diffs.size(), "automodpack.stateHistory.fileCount").getString();
		String breakdown = breakdown(diffs);
		return breakdown.isEmpty() ? count : count + " (" + breakdown + ")";
	}

	@Override
	public void onClose() {
		back();
	}
}
