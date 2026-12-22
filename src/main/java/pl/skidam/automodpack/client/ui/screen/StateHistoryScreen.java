package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
import pl.skidam.automodpack.client.ui.widget.ListControlButton;
import pl.skidam.automodpack.client.ui.widget.TimelineList;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.InstanceChanges;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.StateHistory.FileGate;
import pl.skidam.automodpack_core.update.StateHistory.Restorability;
import pl.skidam.automodpack_core.update.StateHistory.TimelineState;
import pl.skidam.automodpack_core.update.TimelinePoint;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * The timeline: every way the game has been, newest first. A row says in plain words what the player or a pack changed.
 * Going back never moves a row, only the marker that says where the player is.
 */
public final class StateHistoryScreen extends WorkspaceScreen {
	private static final int STORAGE_LINE_HEIGHT = 16;
	private static final int STORAGE_BUTTON_GAP = 4;
	private static final int CLEAN_UP_WIDTH = 58;

	private enum Step {
		CLEAN_UP, FORGET_OLDER
	}

	private final InstalledModpackController controller;
	private List<TimelinePoint> points;
	private Long selectedSeq;
	private ListControlButton forgetButton;
	private AbstractWidget filesButton;
	private AbstractWidget restoreButton;
	private boolean loading = true;
	private boolean revealSelection;
	private PackWorkspace.StorageUse storage;
	private MutableComponent result;
	private int storageLineTop;
	private int storageTextWidth;
	private Map<String, String> packNames = Map.of();
	private Future<?> load;

	public StateHistoryScreen(Screen parent, InstalledModpackController controller, Runnable closedCallback) {
		super(parent, closedCallback, VersionedText.text("automodpack.stateHistory.title"));
		this.controller = controller;
	}

	@Override
	protected void init() {
		super.init();
		ActionDefinition files = optionalAction(
				VersionedText.text("automodpack.stateHistory.files"), press -> openFiles(selected(), this));
		ActionDefinition restore = primaryAction(
				VersionedText.text("automodpack.stateHistory.restore"), press -> askToGoBack());
		ActionRow[] rail = {actionRow(ActionAreaLayout.RowKind.FOOTER, backAction(), files, restore)};
		this.storageLineTop = railTop(rail) - 4 - STORAGE_LINE_HEIGHT;
		buildTimeline(storageLineTop - 4);
		addForgetOlder(addCleanUp());
		List<AbstractWidget> footer = rail(rail);
		this.filesButton = footer.get(1);
		this.restoreButton = footer.get(2);
		updateButtons();
		if (loading && load == null) load = task(this::read, this::loaded, this::fail);
	}

	private void buildTimeline(int bottom) {
		List<TimelineList.Event> events = new ArrayList<>();
		int selected = -1;
		if (points != null) {
			for (TimelinePoint point : points) {
				if (selectedSeq != null && seq(point) == selectedSeq) selected = events.size();
				events.add(event(point));
			}
		}
		TimelineList list = showList(
				new TimelineList(
						this.minecraft, this.width, this.height, pageWidth(), PAGE_TOP, bottom, events, this::select));
		if (selected < 0) return;
		list.setSelected(list.children().get(list.entryOf(selected)));
		if (revealSelection) list.revealEvent(selected);
		revealSelection = false;
	}

	/** Returns where the button starts. */
	private int addCleanUp() {
		boolean armed = isArmed(Step.CLEAN_UP);
		Component label = armed
				? VersionedText.text("automodpack.storage.cleanupArmed", UiFormat.formatSize(storage.freeableBytes()))
				: VersionedText.text("automodpack.storage.cleanupShort");
		int width = Math.max(CLEAN_UP_WIDTH, this.font.width(label) + 12);
		ListControlButton button = ListControlButton.label(
				this.font, pageLeft() + pageWidth() - width, storageLineTop, width, STORAGE_LINE_HEIGHT, label,
				press -> cleanUpPressed());
		button.active = !isBusy() && !updatePending() && storage != null && storage.freeableBytes() > 0;
		String tooltip = "automodpack.storage.cleanupTooltip";
		if (updatePending()) {
			tooltip = "automodpack.stateHistory.restoreUpdatePending";
		} else if (storage != null && storage.freeableBytes() == 0) {
			tooltip = "automodpack.storage.cleanupNothing";
		}
		setTooltip(button, VersionedText.text(tooltip));
		this.addRenderableWidget(button);
		return pageLeft() + pageWidth() - width;
	}

	private void cleanUpPressed() {
		if (isBusy() || isScreenClosed()) return;
		if (!confirm(Step.CLEAN_UP)) {
			result = null;
			rebuild();
			return;
		}
		beginBusy();
		disarm();
		result = null;
		rebuild();
		task(() -> controller.workspace().cleanUpStorage(), freed -> {
			result = VersionedText.text("automodpack.storage.cleanedSummary", UiFormat.formatSize(freed));
			reload();
		}, this::fail);
	}

	// ---- forgetting older points ----

	/** The points Forget older would delete now. */
	private List<TimelineState> older() {
		if (points == null || selected() == null) return List.of();
		return StateHistory.older(points.stream().map(TimelinePoint::state).toList(), selectedSeq);
	}

	private void addForgetOlder(int right) {
		// As wide as either label, so picking another row while the question shows needs no new layout.
		int width = 12 + Math.max(
				this.font.width(VersionedText.text("automodpack.stateHistory.forgetOlder")),
				this.font.width(VersionedText.text("automodpack.stateHistory.forgetArmed", 99)));
		int left = right - STORAGE_BUTTON_GAP - width;
		forgetButton = ListControlButton.label(
				this.font, left, storageLineTop, width, STORAGE_LINE_HEIGHT, forgetLabel(), press -> forgetPressed());
		this.addRenderableWidget(forgetButton);
		this.storageTextWidth = Math.max(1, left - pageLeft() - 12);
	}

	private MutableComponent forgetLabel() {
		return isArmed(Step.FORGET_OLDER) ? VersionedText.text("automodpack.stateHistory.forgetArmed", older().size())
				: VersionedText.text("automodpack.stateHistory.forgetOlder");
	}

	private void forgetPressed() {
		if (isBusy() || isScreenClosed() || older().isEmpty()) return;
		result = null;
		if (!confirm(Step.FORGET_OLDER)) {
			rebuild();
			return;
		}
		long seq = selectedSeq;
		beginBusy();
		rebuild();
		task(() -> controller.workspace().forgetOlder(seq), freed -> {
			result = VersionedText.text("automodpack.stateHistory.forgotSummary", UiFormat.formatSize(freed));
			reload();
		}, this::fail);
	}

	// ---- loading ----

	private record Loaded(List<TimelinePoint> points, Map<String, String> names, PackWorkspace.StorageUse storage) {}

	private Loaded read() throws Exception {
		List<TimelinePoint> read = controller.workspace().timeline();
		Map<String, String> names = new HashMap<>();
		for (TimelinePoint point : read) {
			for (String modpackId : List.of(point.event().modpackId(), activePack(point))) {
				if (!modpackId.isEmpty()) names.putIfAbsent(modpackId, controller.workspace().packName(modpackId));
			}
		}
		return new Loaded(read, names, controller.workspace().inspectStorage());
	}

	private void loaded(Loaded read) {
		points = read.points();
		packNames = read.names();
		storage = read.storage();
		loading = false;
		load = null;
		if (selected() == null) {
			TimelinePoint shown = here();
			if (shown == null && !points.isEmpty()) shown = points.get(0);
			selectedSeq = shown == null ? null : seq(shown);
			revealSelection = true;
		}
		rebuild();
	}

	private void reload() {
		if (isScreenClosed()) return;
		endBusy();
		loading = true;
		load = task(this::read, this::loaded, this::fail);
		rebuild();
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

	// ---- rows ----

	private TimelineList.Event event(TimelinePoint point) {
		StateHistory.SnapshotView view = point.view();
		boolean here = view.restorability() == Restorability.CURRENT;
		MutableComponent title = title(point);
		MutableComponent badge = null;
		if (here) {
			title.withStyle(ChatFormatting.GREEN);
			badge = VersionedText.text("automodpack.stateHistory.badgeCurrent").withStyle(ChatFormatting.GREEN);
			if (view.syncOff()) {
				badge.append(
						VersionedText.literal(" · " + VersionedText.str("automodpack.stateHistory.badgeSyncOff"))
								.withStyle(ChatFormatting.YELLOW));
			}
		} else if (view.restorability() == Restorability.NOT_KEPT) {
			badge = VersionedText.text("automodpack.stateHistory.badgeFilesGone").withStyle(ChatFormatting.RED);
		}
		return new TimelineList.Event(
				UiFormat.formatDay(point.event().createdAt()), UiFormat.formatTime(point.event().createdAt()), title,
				VersionedText.literal(subtitle(point)), badge, here);
	}

	private MutableComponent title(TimelinePoint point) {
		Kind kind = point.event().kind();
		String pack = packName(point.event().modpackId());
		if (kind != Kind.LIVE) return VersionedText.text("automodpack.stateHistory.event." + kind.name(), pack);
		if (point.start()) {
			return point.beforeInstall() ? VersionedText.text("automodpack.stateHistory.event.beforeInstall", pack)
					: VersionedText.literal(packName(activePack(point)));
		}
		InstanceChanges made = point.made();
		int mods = made.mods();
		if (mods == 0) return VersionedText.text("automodpack.stateHistory.event.LIVE");
		if (mods == made.modsAdded().size()) return UiFormat.plural(mods, "automodpack.stateHistory.youAdded");
		if (mods == made.modsRemoved().size()) return UiFormat.plural(mods, "automodpack.stateHistory.youRemoved");
		if (mods == made.modsUpdated().size()) return UiFormat.plural(mods, "automodpack.stateHistory.youUpdated");
		return UiFormat.plural(mods, "automodpack.stateHistory.youChanged");
	}

	/** The player's own changes by name, a pack's by count, and for the oldest row what the game held then. */
	private String subtitle(TimelinePoint point) {
		InstanceChanges made = point.made();
		if (point.start()) {
			String holds = counts(made, false);
			if (!activePack(point).isEmpty()) return holds;
			return holds.isEmpty() ? VersionedText.str("automodpack.stateHistory.noPack")
					: holds + ", " + VersionedText.str("automodpack.stateHistory.withoutPack");
		}
		if (point.event().kind() != Kind.LIVE && point.event().kind() != Kind.FILE_RESTORE) return counts(made, true);
		List<String> names = new ArrayList<>();
		if (made.mods() == 0) {
			for (String path : made.configs()) names.add(UiFormat.leafName(path));
			for (String path : made.otherFiles()) names.add(UiFormat.leafName(path));
			return String.join(", ", names);
		}
		names.addAll(made.modsAdded());
		names.addAll(made.modsUpdated());
		names.addAll(made.modsRemoved());
		boolean oneKind = names.size() == Math
				.max(made.modsAdded().size(), Math.max(made.modsUpdated().size(), made.modsRemoved().size()));
		return oneKind ? String.join(", ", names) : counts(made, true);
	}

	/** "2 mods updated, 1 config", or with {@code verbs} off "2 mods, 1 config". */
	private static String counts(InstanceChanges changes, boolean verbs) {
		List<String> parts = new ArrayList<>();
		if (verbs) {
			addCount(parts, changes.modsAdded().size(), "automodpack.stateHistory.modsAdded");
			addCount(parts, changes.modsUpdated().size(), "automodpack.stateHistory.modsUpdated");
			addCount(parts, changes.modsRemoved().size(), "automodpack.stateHistory.modsRemoved");
		} else {
			addCount(parts, changes.mods(), "automodpack.stateHistory.mods");
		}
		addCount(parts, changes.configs().size(), "automodpack.stateHistory.configs");
		addCount(parts, changes.otherFiles().size(), "automodpack.stateHistory.otherFiles");
		return String.join(", ", parts);
	}

	private static void addCount(List<String> parts, int count, String key) {
		if (count > 0) parts.add(UiFormat.plural(count, key).getString());
	}

	private String describe(TimelinePoint point) {
		return title(point).getString() + " · " + UiFormat.formatDay(point.event().createdAt()) + " "
				+ UiFormat.formatTime(point.event().createdAt());
	}

	private String packName(String modpackId) {
		if (modpackId == null || modpackId.isEmpty()) return VersionedText.str("automodpack.stateHistory.noPack");
		return packNames.getOrDefault(modpackId, modpackId);
	}

	private static String activePack(TimelinePoint point) {
		return point.view().tree().identity().activeModpackId();
	}

	// ---- selection and going back ----

	private static long seq(TimelinePoint point) {
		return point.event().seq();
	}

	private void select(int index) {
		long picked = seq(points.get(index));
		// A rebuild selects the same row again.
		if (selectedSeq != null && picked == selectedSeq) return;
		selectedSeq = picked;
		// The question named the points below the row picked before.
		if (isArmed(Step.FORGET_OLDER)) {
			disarm();
			forgetButton.setMessage(forgetLabel());
		}
		updateButtons();
	}

	private TimelinePoint selected() {
		if (selectedSeq == null || points == null) return null;
		for (TimelinePoint point : points) {
			if (seq(point) == selectedSeq) return point;
		}
		return null;
	}

	/** The point the game is at now. */
	private TimelinePoint here() {
		for (TimelinePoint point : points) {
			if (point.view().restorability() == Restorability.CURRENT) return point;
		}
		return null;
	}

	private boolean updatePending() {
		return points != null
				&& points.stream().anyMatch(point -> point.view().restorability() == Restorability.UPDATE_PENDING);
	}

	/** Selection changes update the actions in place: a rebuild would drop the list's scroll. */
	private void updateButtons() {
		if (restoreButton == null) return;
		TimelinePoint selected = selected();
		Restorability restorability = selected == null ? null : selected.view().restorability();
		filesButton.active = selected != null && !isBusy();
		restoreButton.active = restorability == Restorability.READY && !isBusy();
		boolean forgettable = !older().isEmpty();
		forgetButton.active = forgettable && !updatePending() && !isBusy();
		String forgetTooltip = "automodpack.stateHistory.forgetNothing";
		if (updatePending()) {
			forgetTooltip = "automodpack.stateHistory.restoreUpdatePending";
		} else if (forgettable) {
			forgetTooltip = "automodpack.stateHistory.forgetTooltip";
		}
		setTooltip(forgetButton, VersionedText.text(forgetTooltip));
		String tooltip = "automodpack.stateHistory.restorePickFirst";
		if (restorability != null) {
			tooltip = switch (restorability) {
				case CURRENT -> "automodpack.stateHistory.restoreCurrent";
				case READY -> "automodpack.stateHistory.restoreReady";
				case NOT_KEPT -> "automodpack.stateHistory.restoreNotKept";
				case UPDATE_PENDING -> "automodpack.stateHistory.restoreUpdatePending";
			};
		}
		setTooltip(restoreButton, VersionedText.text(tooltip));
	}

	private void askToGoBack() {
		TimelinePoint point = selected();
		if (point == null || point.view().restorability() != Restorability.READY || isBusy()) return;
		disarm();
		String target = activePack(point);
		TimelinePoint here = here();
		String current = here == null ? "" : activePack(here);
		String packNote = null;
		if (!target.isEmpty()) {
			packNote = VersionedText.str("automodpack.stateHistory.restoreSyncOff", packName(target));
		} else if (!current.isEmpty()) {
			packNote = VersionedText.str("automodpack.stateHistory.restorePackOff", packName(current));
		}
		ScreenImpl.setScreen(
				new SnapshotRestoreScreen(
						this, describe(point), counts(point.goingBack(), false), packNote,
						dialog -> openFiles(point, dialog), () -> {
							// Reload whenever this screen shows again; it stays closed until the restore is over.
							loading = true;
							load = null;
							controller.restoreState(point.view().snapshot(), () -> ScreenImpl.setScreen(this));
						}));
	}

	// ---- files ----

	/** Opens the shared browser for this point's changes, with restore and save copy for the player's own files. */
	private void openFiles(TimelinePoint point, Screen returnTo) {
		if (point == null) return;
		StateHistory.SnapshotView view = point.view();
		boolean showRestoreDiff = view.restorability() != StateHistory.Restorability.CURRENT;
		ChangeSet restoreChanges = showRestoreDiff ? view.restoreChanges() : null;
		ChangeSet changes = point.state().origin().changes();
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
		for (StateHistory.FileDiff diff : point.state().origin().diffs()) {
			if (!diff.broughtBackToPack()) continue;
			TrackedFile file = diff.after() == null ? diff.before() : diff.after();
			if (file != null) broughtBack.add(file.path());
		}
		long seq = view.snapshot().seq();
		String heading = describe(point);
		hostTask(returnTo, () -> {
			Map<String, FileGate> gates = gameDirPaths.isEmpty() ? Map.of()
					: controller.workspace().stateFileGates(gameDirPaths);
			return gates;
		}, gates -> {
			List<ChangeBrowserScreen.BrowserView> browserViews = new ArrayList<>();
			if (restoreChanges != null) {
				browserViews.add(
						new ChangeBrowserScreen.BrowserView(
								VersionedText.text("automodpack.browser.view.restoreDiff"),
								VersionedText.text("automodpack.stateHistory.restoreDiffDescription"), restoreChanges));
			}
			browserViews.add(
					new ChangeBrowserScreen.BrowserView(
							VersionedText.text("automodpack.browser.view.changes"),
							VersionedText.text("automodpack.stateHistory.filesDescription"), changes));
			browserViews.add(
					new ChangeBrowserScreen.BrowserView(
							VersionedText.text("automodpack.browser.view.allFiles"),
							VersionedText.text("automodpack.stateHistory.allFilesDescription"), allFiles));
			ChangeBrowserScreen browser = new ChangeBrowserScreen(
					returnTo, VersionedText.literal(heading), browserViews.get(0).description(),
					browserViews.get(0).changes(), Map.of(), null, "", 0, "").withViews(browserViews)
					.withBroughtBack(broughtBack);
			ChangeBrowserScreen.BrowserFileAction save = saveFileAction(browser, seq, filesByPath);
			if (!gameDirFiles.isEmpty()) {
				browser.withFileActions(restoreFileAction(browser, seq, gates), save);
			} else if (!view.tree().files().isEmpty()) {
				browser.withFileActions(null, save);
			}
			ScreenImpl.setScreen(browser);
		});
	}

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
			result = VersionedText.text("automodpack.stateHistory.restoredTo");
			ScreenImpl.setScreen(this);
			reload();
		});
	}

	private void saveFileFromBrowser(ChangeBrowserScreen browser, long seq, TrackedFile file) {
		if (file == null) return;
		hostTask(browser, () -> {
			controller.workspace().saveStateFileCopy(seq, file.root(), file.path());
			return null;
		}, ignored -> {
			result = VersionedText.text("automodpack.stateHistory.savedTo");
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

	@Override
	public void tick() {
		super.tick();
		tickBusy(null);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawPageHeader(
				matrices, VersionedText.text("automodpack.stateHistory.title"),
				VersionedText.text("automodpack.stateHistory.shortDescription"), 0, mouseX, mouseY);
		MutableComponent line = storageLine();
		drawTextWithShadow(
				matrices, this.font,
				VersionedText.literal(truncateToWidth(this.font, line.getString(), storageTextWidth))
						.withStyle(line.getStyle()),
				pageLeft() + 2, storageLineTop + (STORAGE_LINE_HEIGHT - this.font.lineHeight) / 2, TextColors.WHITE);
		if (points != null && points.isEmpty()) {
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.text("automodpack.stateHistory.empty").withStyle(ChatFormatting.GRAY), this.width / 2,
					PAGE_TOP + 24, TextColors.WHITE);
		}
	}

	/** One line for whatever matters now: running work, the question a press asks, the last result, or the space used. */
	private MutableComponent storageLine() {
		if (isBusyVisible()) {
			return VersionedText.text("automodpack.stateHistory.working").withStyle(ChatFormatting.YELLOW);
		}
		if (isArmed(Step.CLEAN_UP)) {
			return VersionedText.text("automodpack.storage.cleanupWarning").withStyle(ChatFormatting.YELLOW);
		}
		if (isArmed(Step.FORGET_OLDER)) {
			return UiFormat.plural(older().size(), "automodpack.stateHistory.forgetWarning")
					.withStyle(ChatFormatting.YELLOW);
		}
		if (result != null) return result.copy().withStyle(ChatFormatting.GREEN);
		if (storage == null) {
			return VersionedText.text("automodpack.stateHistory.loading").withStyle(ChatFormatting.GRAY);
		}
		TimelinePoint selected = selected();
		if (selected != null && selected.view().restorability() == Restorability.UPDATE_PENDING) {
			return VersionedText.text("automodpack.stateHistory.restoreUpdatePending").withStyle(ChatFormatting.YELLOW);
		}
		return VersionedText.text("automodpack.storage.used", UiFormat.formatSize(storage.report().objectBytes()))
				.withStyle(ChatFormatting.GRAY);
	}
}
