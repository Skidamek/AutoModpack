package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.ListChrome;
import pl.skidam.automodpack.client.ui.widget.ListControlButton;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientObjectStore.StorageReport;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.StateHistory.FileGate;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * Instance timeline: the states this computer lived. Rows name the pack and the change, fold identical neighbours, and
 * open the shared file browser. Restore checkouts the whole tree. Forget drops older snapshots.
 */
public final class StateHistoryScreen extends WorkspaceScreen {
	private static final int STORAGE_BAR_TOP = PAGE_TOP;
	private static final int STORAGE_BAR_HEIGHT = 28;
	private static final int TIMELINE_TOP = STORAGE_BAR_TOP + STORAGE_BAR_HEIGHT + 6;
	private static final int ROW_HEIGHT = 38;
	private static final int DETAILS_HEIGHT = 36;

	/** The destructive actions this screen puts behind the shared two-click confirmation. */
	private enum Step {
		FORGET, COMPACT
	}

	/** One visible row: a snapshot, how many identical neighbours it folds, and what its title says. */
	private record TimelineRow(
			StateHistory.SnapshotView view,
			int copies,
			StateHistory.SnapshotView returnedTo,
			Pairing pairing) {}

	private final InstalledModpackController controller;
	private List<StateHistory.SnapshotView> views;
	private List<TimelineRow> rows = List.of();
	private Long selectedSeq;
	private AbstractWidget restoreButton;
	private AbstractWidget filesButton;
	private AbstractWidget forgetButton;
	private boolean loading = true;
	private boolean autoPrune;
	private int autoPruneDays;
	private StorageReport storageReport;
	private String storageFeedback;
	private boolean storageFeedbackWarn;
	private int detailsTop;
	private String resultKey;
	private Map<String, String> packNames = Map.of();
	private Future<?> load;

	public StateHistoryScreen(Screen parent, InstalledModpackController controller, Runnable closedCallback) {
		super(parent, closedCallback, VersionedText.text("automodpack.stateHistory.title"));
		this.controller = controller;
	}

	@Override
	protected void init() {
		super.init();
		initTimeline();
		if (loading && load == null) load = task(this::loadEntries, this::loaded, this::fail);
	}

	private void initTimeline() {
		int panelLeft = pageLeft();
		int width = pageWidth();

		// Compact storage controls on the right side of the storage header card.
		int controlY = STORAGE_BAR_TOP + (STORAGE_BAR_HEIGHT - 16) / 2;
		int rightX = panelLeft + width - 6;
		rightX = addStorageControl(
				rightX, controlY, 58,
				VersionedText.text(
						isArmed(Step.COMPACT) ? "automodpack.storage.confirmArmedShort"
								: "automodpack.storage.cleanupShort"),
				!isBusy() && !loading, this::compactPressed, VersionedText.text("automodpack.storage.removes"));
		rightX = addStorageControl(
				rightX, controlY, 46, VersionedText.text("automodpack.storage.verifyShort"), !isBusy() && !loading,
				this::verifyStorage, null);
		addStorageControl(
				rightX, controlY, 82,
				VersionedText.text(autoPrune ? "automodpack.storage.autoPruneOn" : "automodpack.storage.autoPruneOff"),
				!isBusy() && !loading, this::toggleAutoPrune, VersionedText.text(
						"automodpack.storage.autoPruneTooltip", autoPruneDays, StateHistory.AUTO_PRUNE_KEEP_SNAPSHOTS));

		ActionDefinition restore = primaryAction(
				VersionedText.text("automodpack.stateHistory.restore"), press -> previewRestore());
		ActionDefinition filesAction = optionalAction(
				VersionedText.text("automodpack.stateHistory.files"), press -> openFiles(selectedView(), this));
		ActionDefinition forget = optionalAction(
				VersionedText.text(
						isArmed(Step.FORGET) ? "automodpack.stateHistory.forgetArmed"
								: "automodpack.stateHistory.forgetOlder"),
				press -> forgetOlder());
		ActionRow[] rail = {actionRow(ActionAreaLayout.RowKind.FOOTER, backAction(), restore, filesAction, forget)};
		this.detailsTop = railTop(rail) - DETAILS_HEIGHT - 4;
		List<RowListWidget.Row> listRows = new ArrayList<>(rows.size());
		int selectedIndex = -1;
		StateHistory.SnapshotView selected = selectedView();
		for (int index = 0; index < rows.size(); index++) {
			listRows.add(entryRow(rows.get(index)));
			if (selected != null && rows.get(index).view().snapshot().seq() == selected.snapshot().seq()) {
				selectedIndex = index;
			}
		}
		buildList(ROW_HEIGHT, TIMELINE_TOP, detailsTop - 6, listRows, this::select, selectedIndex);
		List<AbstractWidget> footer = rail(rail);
		this.restoreButton = footer.get(1);
		this.filesButton = footer.get(2);
		this.forgetButton = footer.get(3);
		updateTimelineButtons();
	}

	/** Adds one right-aligned storage control and returns the next free right edge. */
	private int addStorageControl(
			int rightX,
			int y,
			int minWidth,
			Component label,
			boolean active,
			Runnable action,
			Component tooltip) {
		int width = Math.max(minWidth, this.font.width(label) + 12);
		ListControlButton button = ListControlButton
				.label(this.font, rightX - width, y, width, 16, label, press -> action.run());
		button.active = active;
		if (tooltip != null) setTooltip(button, tooltip);
		this.addRenderableWidget(button);
		return rightX - width - 4;
	}

	private void toggleAutoPrune() {
		autoPrune = !autoPrune;
		controller.workspace().setAutoPruneStorage(autoPrune);
		disarm();
		super.rebuild();
	}

	private void verifyStorage() {
		runStorageWork(controller.workspace()::inspectStorage, report -> {
			storageReport = report;
			boolean issues = report.missingReferencedObjectCount() > 0 || report.invalidReferencedObjectCount() > 0;
			storageFeedbackWarn = issues;
			storageFeedback = VersionedText.str(
					"automodpack.storage.verifySummary", report.validReferencedObjectCount(),
					report.referencedObjectCount(),
					report.missingReferencedObjectCount() + report.invalidReferencedObjectCount());
		});
	}

	private void compactPressed() {
		if (isBusy() || isScreenClosed()) return;
		if (!confirm(Step.COMPACT)) {
			rebuild();
			return;
		}
		runStorageWork(
				() -> Map.entry(controller.workspace().compactStorage(), controller.workspace().inspectStorage()),
				compacted -> {
					long freed = compacted.getKey().collection().deletedObjectBytes()
							+ compacted.getKey().collection().deletedStagingBytes();
					storageReport = compacted.getValue();
					storageFeedbackWarn = false;
					storageFeedback = VersionedText
							.str("automodpack.storage.cleanedSummary", UiFormat.formatSize(freed));
					loading = true;
					load = task(this::loadEntries, this::loaded, this::fail);
				});
	}

	private <T> void runStorageWork(Callable<T> work, Consumer<T> done) {
		if (isBusy() || isScreenClosed()) return;
		beginBusy();
		disarm();
		storageFeedback = null;
		super.rebuild();
		task(work, result -> {
			endBusy();
			done.accept(result);
			super.rebuild();
		}, this::fail);
	}

	/** Selection changes update the actions in place: a rebuild would drop the list's scroll. */
	private void updateTimelineButtons() {
		if (restoreButton == null) return;
		StateHistory.SnapshotView selected = selectedView();
		StateHistory.Restorability restorability = selected == null ? null : selected.restorability();
		boolean timelineLocked = restorability == StateHistory.Restorability.UPDATE_PENDING;
		restoreButton.active = selected != null && restorability == StateHistory.Restorability.READY && !isBusy();
		filesButton.active = selected != null && !isBusy() && !timelineLocked;
		forgetButton.active = selected != null && !isBusy() && !timelineLocked
				&& newestSeq() != selected.snapshot().seq();
		MutableComponent restoreTooltip;
		if (selected == null) {
			restoreTooltip = VersionedText.text("automodpack.stateHistory.restorePickFirst");
		} else if (restorability == null) {
			restoreTooltip = VersionedText.text("automodpack.stateHistory.checking");
		} else {
			restoreTooltip = restorabilityPresentation(selected).restoreTooltip();
		}
		setTooltip(restoreButton, restoreTooltip);
	}

	private RowListWidget.Row entryRow(TimelineRow row) {
		StateHistory.SnapshotView view = row.view();
		Snapshot entry = view.snapshot();
		ChatFormatting color = switch (entry.kind()) {
			case INSTALL, UPDATE, ROLLBACK, RESTORE -> ChatFormatting.GREEN;
			case LIVE, FILE_RESTORE, REPAIR, SYNC_BACK -> ChatFormatting.YELLOW;
			case DEACTIVATION, REMOVAL -> ChatFormatting.RED;
		};
		MutableComponent title = eventTitle(row).withStyle(color);
		RestorabilityPresentation presentation = restorabilityPresentation(view);
		Component tooltip = null;
		List<StateHistory.FileDiff> changed = byPath(view.diffs());
		if (changed.size() == 1) {
			StateHistory.FileDiff diff = changed.get(0);
			TrackedFile file = diff.after() == null ? diff.before() : diff.after();
			if (file != null) tooltip = VersionedText.literal(file.path());
		}
		return new RowListWidget.Row(
				List.of(title, VersionedText.literal(summaryLine(row)).withStyle(ChatFormatting.GRAY)), tooltip, null,
				presentation.badge(), presentation.accent());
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
		if (row.returnedTo() != null && returnsToEarlierState(entry.kind())) {
			return VersionedText.text(
					"automodpack.stateHistory.event.backTo", pack,
					UiFormat.formatInstant(row.returnedTo().snapshot().createdAt()));
		}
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
			summary = file == null ? VersionedText.str("automodpack.stateHistory.noFiles")
					: UiFormat.leafName(file.path());
		} else if (diffs.isEmpty()) {
			summary = VersionedText.str(
					view.tree().files().isEmpty() ? "automodpack.stateHistory.emptyInstance"
							: "automodpack.stateHistory.noFiles");
		} else
			if (view.snapshot().kind() == Kind.REPAIR
					&& diffs.stream().allMatch(StateHistory.FileDiff::broughtBackToPack)) {
						summary = UiFormat.plural(diffs.size(), "automodpack.stateHistory.putBack").getString();
					} else {
						summary = UiFormat.plural(diffs.size(), "automodpack.stateHistory.fileChanges").getString();
						String breakdown = breakdown(diffs);
						if (!breakdown.isEmpty()) summary += " (" + breakdown + ")";
					}
		if (row.copies() > 1) {
			summary += " · " + UiFormat.plural(row.copies(), "automodpack.stateHistory.copies").getString();
		}
		return date + " · " + summary;
	}

	private record RestorabilityPresentation(Component badge, int accent, MutableComponent restoreTooltip) {}

	private RestorabilityPresentation restorabilityPresentation(StateHistory.SnapshotView view) {
		return switch (view.restorability()) {
			case CURRENT -> {
				MutableComponent badge = VersionedText.text("automodpack.stateHistory.badgeCurrent")
						.withStyle(ChatFormatting.GREEN);
				if (view.syncOff()) {
					badge.append(
							VersionedText.literal(" · " + VersionedText.str("automodpack.stateHistory.badgeSyncOff"))
									.withStyle(ChatFormatting.YELLOW));
				}
				yield new RestorabilityPresentation(
						badge, ListChrome.ACCENT_ACTIVE, VersionedText.text("automodpack.stateHistory.restoreCurrent"));
			}
			case READY ->
				new RestorabilityPresentation(null, 0, VersionedText.text("automodpack.stateHistory.restoreReady"));
			case NOT_KEPT -> new RestorabilityPresentation(
					VersionedText.text("automodpack.stateHistory.badgeFilesGone").withStyle(ChatFormatting.RED),
					ListChrome.ACCENT_ERROR, VersionedText.text("automodpack.stateHistory.restoreNotKept"));
			case UPDATE_PENDING -> new RestorabilityPresentation(
					VersionedText.text("automodpack.stateHistory.badgeUpdatePending").withStyle(ChatFormatting.YELLOW),
					ListChrome.ACCENT_PENDING, VersionedText.text("automodpack.stateHistory.restoreUpdatePending"));
		};
	}

	private Entries loadEntries() throws Exception {
		List<StateHistory.SnapshotView> loaded = controller.workspace().stateViews();
		PackWorkspace.Preferences preferences = controller.workspace().preferences();
		StorageReport report = storageReport == null ? controller.workspace().inspectStorage() : storageReport;
		Map<String, String> names = new HashMap<>();
		for (StateHistory.SnapshotView view : loaded) {
			String modpackId = view.snapshot().modpackId();
			if (!modpackId.isEmpty()) names.putIfAbsent(modpackId, controller.workspace().packName(modpackId));
		}
		return new Entries(loaded, names, report, preferences.autoPruneStorage(), preferences.autoPruneDays());
	}

	private void loaded(Entries entries) {
		views = entries.views();
		packNames = entries.names();
		storageReport = entries.report();
		autoPrune = entries.autoPrune();
		autoPruneDays = entries.autoPruneDays();
		loading = false;
		load = null;
		rows = buildRows(entries.views());
		boolean keepSelection = selectedSeq != null
				&& rows.stream().anyMatch(row -> row.view().snapshot().seq() == selectedSeq);
		if (!keepSelection) selectedSeq = rows.isEmpty() ? null : rows.get(0).view().snapshot().seq();
		super.rebuild();
	}

	private record Entries(
			List<StateHistory.SnapshotView> views,
			Map<String, String> names,
			StorageReport report,
			boolean autoPrune,
			int autoPruneDays) {}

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
					newestFirst.set(
							newestFirst.size() - 1, new TimelineRow(
									previous.view(), previous.copies() + 1, previous.returnedTo(), previous.pairing()));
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

	private static StateHistory.SnapshotView returnedTo(
			List<StateHistory.SnapshotView> views,
			StateHistory.SnapshotView view) {
		if (!returnsToEarlierState(view.snapshot().kind())) return null;
		StateHistory.SnapshotView returned = null;
		for (StateHistory.SnapshotView candidate : views) {
			if (candidate.snapshot().seq() >= view.snapshot().seq()) break;
			if (candidate.snapshot().treeSha1().equals(view.snapshot().treeSha1())) returned = candidate;
		}
		return returned;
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
		beginBusy();
		disarm();
		resultKey = null;
		super.rebuild();
	}

	/** Restore confirms on its own preview, which names the snapshot and counts the files it would change. */
	private void previewRestore() {
		TimelineRow row = selectedRow();
		if (row == null || row.view().restorability() != StateHistory.Restorability.READY || isBusy()) return;
		StateHistory.SnapshotView entry = row.view();
		int added = 0, changed = 0, removed = 0;
		for (StateHistory.FileDiff diff : byPath(entry.restoreDiff())) {
			switch (diff.kind()) {
				case ADDED -> added++;
				case CHANGED -> changed++;
				case REMOVED -> removed++;
			}
		}
		String snapshot = eventTitle(row).getString() + " · " + UiFormat.formatInstant(entry.snapshot().createdAt());
		disarm();
		ScreenImpl.setScreen(
				new SnapshotRestoreScreen(
						this, snapshot, added, changed, removed, preview -> openFiles(entry, preview), () -> {
							ScreenImpl.setScreen(this);
							if (isBusy()) return;
							beginWork();
							controller.restoreState(entry.snapshot(), this::refreshAfterMutation);
						}));
	}

	private void forgetOlder() {
		StateHistory.SnapshotView entry = selectedView();
		if (entry == null || isBusy() || views == null || newestSeq() == entry.snapshot().seq()) return;
		if (entry.restorability() == StateHistory.Restorability.UPDATE_PENDING) return;
		if (!confirm(Step.FORGET)) {
			rebuild();
			return;
		}
		beginWork();
		controller.forgetOlderThan(entry.snapshot().seq(), this::refreshAfterMutation);
	}

	/** Opens the shared browser for this snapshot's changes, with restore and save copy for the player's own files. */
	private void openFiles(StateHistory.SnapshotView view, Screen returnTo) {
		if (view == null) return;
		boolean showRestoreDiff = view.restorability() != StateHistory.Restorability.CURRENT;
		ChangeSet restoreChanges = showRestoreDiff ? view.restoreChanges() : null;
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
		String heading = VersionedText
				.str("automodpack.stateHistory.filesTitle", packName(view.snapshot().modpackId()));
		hostTask(returnTo, () -> {
			ChangeSet referencedRestore = restoreChanges == null ? null
					: controller.workspace().withCachedReferences(restoreChanges);
			ChangeSet referenced = controller.workspace().withCachedReferences(changes);
			ChangeSet referencedAll = controller.workspace().withCachedReferences(allFiles);
			Map<String, FileGate> gates = gameDirPaths.isEmpty() ? Map.of()
					: controller.workspace().stateFileGates(gameDirPaths);
			return new FilesData(referencedRestore, referenced, referencedAll, gates);
		}, data -> {
			List<ChangeBrowserScreen.BrowserView> browserViews = new ArrayList<>();
			if (data.restoreDiff() != null) {
				browserViews.add(
						new ChangeBrowserScreen.BrowserView(
								VersionedText.text("automodpack.browser.view.restoreDiff"),
								VersionedText.text("automodpack.stateHistory.restoreDiffDescription"),
								data.restoreDiff()));
			}
			browserViews.add(
					new ChangeBrowserScreen.BrowserView(
							VersionedText.text("automodpack.browser.view.changes"),
							VersionedText.text("automodpack.stateHistory.filesDescription"), data.referenced()));
			browserViews.add(
					new ChangeBrowserScreen.BrowserView(
							VersionedText.text("automodpack.browser.view.allFiles"),
							VersionedText.text("automodpack.stateHistory.allFilesDescription"), data.allFiles()));
			ChangeBrowserScreen browser = new ChangeBrowserScreen(
					returnTo, VersionedText.literal(heading), browserViews.get(0).description(),
					browserViews.get(0).changes(), Map.of(), null, "", 0, "").withViews(browserViews)
					.withBroughtBack(broughtBack);
			ChangeBrowserScreen.BrowserFileAction save = saveFileAction(browser, seq, filesByPath);
			if (!gameDirFiles.isEmpty()) {
				browser.withFileActions(restoreFileAction(browser, seq, data.gates()), save);
			} else if (!view.tree().files().isEmpty()) {
				browser.withFileActions(null, save);
			}
			ScreenImpl.setScreen(browser);
		});
	}

	private record FilesData(
			ChangeSet restoreDiff,
			ChangeSet referenced,
			ChangeSet allFiles,
			Map<String, FileGate> gates) {}

	private ChangeBrowserScreen.BrowserFileAction restoreFileAction(
			ChangeBrowserScreen browser,
			long seq,
			Map<String, FileGate> gates) {
		return new ChangeBrowserScreen.BrowserFileAction(
				VersionedText.text("automodpack.browser.restoreFile"), path -> gates.get(path) == FileGate.AVAILABLE,
				path -> fileRestoreReason(gates.get(path)), path -> restoreFileFromBrowser(browser, seq, path));
	}

	private ChangeBrowserScreen.BrowserFileAction saveFileAction(
			ChangeBrowserScreen browser,
			long seq,
			Map<String, TrackedFile> filesByPath) {
		return new ChangeBrowserScreen.BrowserFileAction(
				VersionedText.text("automodpack.browser.saveCopy"), filesByPath::containsKey,
				path -> filesByPath.containsKey(path) ? null
						: VersionedText.text("automodpack.browser.saveCopyMissing"),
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

	private void restoreFileFromBrowser(ChangeBrowserScreen browser, long seq, String path) {
		if (isBusy()) return;
		hostTask(browser, () -> {
			controller.workspace().restoreStateFile(seq, Root.GAME_DIR, path);
			return null;
		}, ignored -> {
			resultKey = "automodpack.stateHistory.restoredTo";
			ScreenImpl.setScreen(this);
			refreshAfterMutation();
		});
	}

	private void saveFileFromBrowser(ChangeBrowserScreen browser, long seq, TrackedFile file) {
		if (file == null) return;
		hostTask(browser, () -> {
			controller.workspace().saveStateFileCopy(seq, file.root(), file.path());
			return null;
		}, ignored -> {
			resultKey = "automodpack.stateHistory.savedTo";
			browser.fileActionFinished(VersionedText.text("automodpack.stateHistory.savedTo"));
		});
	}

	/**
	 * Runs work for {@code host}. This screen's own runner drops every result while a screen it opened covers it, so
	 * work for that screen lands only while it is still on display.
	 */
	private <T> void hostTask(Screen host, Callable<T> work, Consumer<T> done) {
		if (host == this) {
			task(work, done, this::fail);
			return;
		}
		backgroundTask(() -> {
			try {
				T result = work.call();
				ScreenManager.clientThread(() -> { if (ScreenImpl.currentScreen() == host) done.accept(result); });
			} catch (Exception failure) {
				ScreenManager.clientThread(() -> { if (ScreenImpl.currentScreen() == host) showFailure(failure); });
			}
		});
	}

	private void refreshAfterMutation() {
		if (isScreenClosed()) return;
		endBusy();
		loading = true;
		load = task(this::loadEntries, this::loaded, this::fail);
		super.rebuild();
	}

	private void fail(Throwable exception) {
		if (isScreenClosed()) return;
		runClosed();
		showFailure(exception);
	}

	private static void showFailure(Throwable exception) {
		ScreenManager.failure(
				FailureRequest.of(
						exception, "automodpack.error.storage", FailureCategory.STORAGE,
						FailureDestination.CURRENT_SCREEN, null));
	}

	private void select(int index) {
		if (index < 0 || index >= rows.size()) return;
		selectedSeq = rows.get(index).view().snapshot().seq();
		if (isArmed(Step.FORGET)) {
			disarm();
			super.rebuild();
			return;
		}
		updateTimelineButtons();
	}

	private TimelineRow selectedRow() {
		if (selectedSeq == null) return null;
		for (TimelineRow row : rows) {
			if (row.view().snapshot().seq() == selectedSeq) return row;
		}
		return null;
	}

	private StateHistory.SnapshotView selectedView() {
		if (selectedSeq == null || views == null) return null;
		for (StateHistory.SnapshotView view : views) {
			if (view.snapshot().seq() == selectedSeq) return view;
		}
		return null;
	}

	private long newestSeq() {
		return rows.isEmpty() ? -1 : rows.get(0).view().snapshot().seq();
	}

	private String packName(String modpackId) {
		if (modpackId == null || modpackId.isEmpty()) return VersionedText.str("automodpack.stateHistory.noPack");
		return packNames.getOrDefault(modpackId, modpackId);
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
		MutableComponent result = resultKey == null ? null
				: VersionedText.text(resultKey).withStyle(ChatFormatting.GREEN);
		drawPageHeader(
				matrices, VersionedText.text("automodpack.management.timelineAndStorage"),
				VersionedText.text(
						loading ? "automodpack.stateHistory.loading" : "automodpack.stateHistory.shortDescription"),
				result == null ? 0 : this.font.width(result) + ActionAreaLayout.SEAM, mouseX, mouseY);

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
			barText = VersionedText.str(
					"automodpack.storage.barSummary", UiFormat.formatSize(storageReport.objectBytes()),
					views == null ? 0 : views.size());
		} else {
			barText = VersionedText.str("automodpack.stateHistory.loading");
			barColor = ChatFormatting.GRAY;
		}
		int maxBarText = Math.max(40, width - 220);
		drawTextWithShadow(
				matrices, this.font,
				VersionedText.literal(truncateToWidth(this.font, barText, maxBarText)).withStyle(barColor), left + 8,
				STORAGE_BAR_TOP + (STORAGE_BAR_HEIGHT - this.font.lineHeight) / 2, TextColors.WHITE);
		if (!loading && views != null && views.isEmpty()) {
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.text("automodpack.stateHistory.empty").withStyle(ChatFormatting.GRAY), this.width / 2,
					TIMELINE_TOP + 24, TextColors.WHITE);
		}
		drawDetailsBand(matrices, left, width);
		if (result != null) {
			drawTextWithShadow(
					matrices, this.font, result, left + width - this.font.width(result), PAGE_TITLE_Y,
					TextColors.WHITE);
		}
	}

	private void drawDetailsBand(VersionedMatrices matrices, int left, int width) {
		StateHistory.SnapshotView view = selectedView();
		int accent = view == null ? 0 : restorabilityPresentation(view).accent();
		ListChrome.drawPanel(matrices, left, detailsTop, left + width, detailsTop + DETAILS_HEIGHT, accent);
		if (view == null) {
			drawTextWithShadow(
					matrices, this.font,
					VersionedText.text("automodpack.stateHistory.details.pick").withStyle(ChatFormatting.GRAY),
					left + 8, detailsTop + 8, TextColors.WHITE);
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
					headline = VersionedText.text(
							"automodpack.stateHistory.details.restore", restoreSummary(byPath(view.restoreDiff())));
				}
			}
		}
		drawTextWithShadow(
				matrices, this.font,
				VersionedText.literal(truncateToWidth(this.font, headline.getString(), width - 16)).withStyle(color),
				left + 8, detailsTop + 6, TextColors.WHITE);
		String stored = UiFormat
				.plural(
						view.tree().files().stream().map(TrackedFile::path).distinct().count(),
						"automodpack.stateHistory.details.stored", UiFormat.formatSize(view.treeBytes()))
				.getString();
		drawTextWithShadow(
				matrices, this.font,
				VersionedText.literal(truncateToWidth(this.font, stored, width - 16)).withStyle(ChatFormatting.GRAY),
				left + 8, detailsTop + 17, TextColors.WHITE);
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
}
