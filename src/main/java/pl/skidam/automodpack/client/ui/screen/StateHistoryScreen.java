package pl.skidam.automodpack.client.ui.screen;

import java.time.Instant;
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
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.screen.ChangeBrowserScreen.BrowserFileAction;
import pl.skidam.automodpack.client.ui.screen.ChangeBrowserScreen.BrowserView;
import pl.skidam.automodpack.client.ui.screen.CleanUpScreen.Cutoff;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.TimelineList;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.FreeableFile;
import pl.skidam.automodpack_core.update.InstanceChanges;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.StateRestore.FileGate;
import pl.skidam.automodpack_core.update.Timeline;
import pl.skidam.automodpack_core.update.Timeline.Restorability;
import pl.skidam.automodpack_core.update.TimelinePoint;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * The timeline: every way the game has been, newest first. A row says in plain words what the player or a pack changed.
 * Going back never moves a row, only the marker that says where the player is.
 */
public final class StateHistoryScreen extends WorkspaceScreen {
	private static final int WIDE_RAIL = 412;
	private final InstalledModpackController controller;
	private List<TimelinePoint> points;
	private Long selectedSeq;
	/** Back, clean up, see changes, go back to this. */
	private List<ActionDefinition> buttons = List.of();
	private boolean loading = true;
	private boolean revealSelection;
	private PackWorkspace.StorageUse storage;
	private MutableComponent result;
	private Map<String, String> packNames = Map.of();
	private Future<?> load;

	public StateHistoryScreen(Screen parent, InstalledModpackController controller, Runnable closedCallback) {
		super(parent, closedCallback, VersionedText.text("automodpack.stateHistory.title"));
		this.controller = controller;
	}

	@Override
	protected void init() {
		super.init();
		ActionRow page = row(
				backAction(), action("automodpack.storage.cleanupShort", this::askToCleanUp),
				seeChangesAction(this::openSelected), action("automodpack.stateHistory.restore", this::askToGoBack));
		buildTimeline(page);
		rail(page);
		buttons = page.actions();
		updateButtons();
		if (loading && load == null) load();
	}

	private void buildTimeline(ActionRow page) {
		List<TimelineList.Event> events = new ArrayList<>();
		int selected = -1;
		if (points != null) {
			for (TimelinePoint point : points) {
				if (selectedSeq != null && seq(point) == selectedSeq) selected = events.size();
				events.add(event(point));
			}
		}
		showTimeline(
				events, page, selected, revealSelection, this::select, this::open, index -> details(points.get(index)));
		if (selected >= 0) revealSelection = false;
	}

	/** Four buttons, the longest of them "Go back to this". */
	@Override
	protected int actionRail() {
		return WIDE_RAIL;
	}

	// ---- freeing space ----

	private void askToCleanUp() {
		TimelinePoint point = selected();
		if (point == null || isBusy()) return;
		int older = Timeline.older(points.stream().map(TimelinePoint::state).toList(), seq(point)).size();
		ScreenImpl.setScreen(
				new CleanUpScreen(
						this, controller.workspace(), new Cutoff(seq(point), describe(point), older), storage));
	}

	/** Shows the files a clean up deletes, where a copy of any of them can be saved first. */
	void openFreeable(Screen question, Callable<List<FreeableFile>> read) {
		hostTask(question, () -> {}, () -> {
			Map<String, FreeableFile> files = FreeableFile.byOwnPath(read.call());
			Map<String, String> packs = new HashMap<>();
			for (FreeableFile file : files.values()) {
				for (String modpackId : file.modpackIds()) {
					packs.computeIfAbsent(modpackId, controller.workspace()::packName);
				}
			}
			return new Freeable(files, packs);
		}, freeable -> {
			ChangeBrowserScreen browser = new ChangeBrowserScreen(
					question, VersionedText.text("automodpack.storage.seeFilesTitle"),
					VersionedText.text("automodpack.storage.seeFilesDescription"),
					FreeableFile.removals(freeable.files()), freeable.packNames());
			browser.withFileActions(
					null,
					saveFileAction(
							browser, freeable.files().keySet(),
							path -> controller.workspace().saveFileCopy(freeable.files().get(path))));
			ScreenImpl.setScreen(browser);
		});
	}

	private record Freeable(Map<String, FreeableFile> files, Map<String, String> packNames) {}

	/** Comes back here and deletes; the header then says how much space that freed. */
	void free(Callable<Long> work) {
		result = null;
		beginBusy();
		ScreenImpl.setScreen(this);
		task(work, freed -> {
			result = VersionedText.text("automodpack.storage.cleanedSummary", UiFormat.formatSize(freed));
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

	private void load() {
		beginBusy();
		load = task(this::read, this::loaded, this::fail);
	}

	private void loaded(Loaded read) {
		endBusy();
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
		loading = true;
		load();
		rebuild();
	}

	private void fail(Throwable exception) {
		if (isScreenClosed()) return;
		endBusy();
		runClosed();
		InstalledModpackController.storageFailure(exception);
	}

	// ---- rows ----

	/** The oldest point has nothing before it, so its details list what the game held then. */
	private EventDetails details(TimelinePoint point) {
		ChangeSet changes = point.start() ? point.view().allFiles() : point.state().origin().changes();
		ChangeSet.Summary counts = changes.summary();
		MutableComponent total = point.start() ? VersionedText.literal(subtitle(point)).withStyle(ChatFormatting.GRAY)
				: total(counts.addedFiles(), counts.modifiedFiles(), counts.removedFiles());
		MutableComponent when = when(point.event().createdAt(), badge(point));
		return new EventDetails(title(point), when, "", changes.changes(), changes.changes().size(), total);
	}

	private static MutableComponent badge(TimelinePoint point) {
		return switch (point.view().restorability()) {
			case CURRENT -> VersionedText.text("automodpack.stateHistory.badgeCurrent").withStyle(ChatFormatting.GREEN);
			case NOT_KEPT ->
				VersionedText.text("automodpack.stateHistory.badgeFilesGone").withStyle(ChatFormatting.RED);
			case READY -> null;
		};
	}

	private TimelineList.Event event(TimelinePoint point) {
		boolean here = point.view().restorability() == Restorability.CURRENT;
		MutableComponent title = title(point);
		if (here) title.withStyle(ChatFormatting.GREEN);
		return new TimelineList.Event(
				UiFormat.formatDay(point.event().createdAt()), UiFormat.formatTime(point.event().createdAt()), title,
				VersionedText.literal(subtitle(point) + startedFrom(point)), badge(point), here);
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

	/** A change made after going back sits on top of points it did not come from, so the row names the one it did. */
	private String startedFrom(TimelinePoint point) {
		if (point.wentBackTo() == null) return "";
		Instant at = point.wentBackTo().createdAt();
		boolean sameDay = UiFormat.formatDay(at).equals(UiFormat.formatDay(point.event().createdAt()));
		return " · " + VersionedText.str(
				"automodpack.stateHistory.wentBackTo", sameDay ? UiFormat.formatTime(at) : UiFormat.formatDayTime(at));
	}

	/** "2 mods updated, 1 config", or with {@code verbs} off "2 mods, 1 config". */
	private static String counts(InstanceChanges changes, boolean verbs) {
		List<String> parts = new ArrayList<>();
		if (verbs) {
			UiFormat.addCount(parts, changes.modsAdded().size(), "automodpack.stateHistory.modsAdded");
			UiFormat.addCount(parts, changes.modsUpdated().size(), "automodpack.stateHistory.modsUpdated");
			UiFormat.addCount(parts, changes.modsRemoved().size(), "automodpack.stateHistory.modsRemoved");
		} else {
			UiFormat.addCount(parts, changes.mods(), "automodpack.stateHistory.mods");
		}
		UiFormat.addCount(parts, changes.configs().size(), "automodpack.stateHistory.configs");
		UiFormat.addCount(parts, changes.otherFiles().size(), "automodpack.stateHistory.otherFiles");
		return String.join(", ", parts);
	}

	private String describe(TimelinePoint point) {
		return title(point).getString() + " · " + UiFormat.formatDayTime(point.event().createdAt());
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
		long seq = seq(points.get(index));
		if (selectedSeq != null && selectedSeq == seq) return;
		selectedSeq = seq;
		result = null;
		updateButtons();
	}

	private void openSelected() {
		TimelinePoint point = selected();
		if (point != null && !isBusy()) openFiles(point);
	}

	private void open(int index) {
		if (!isBusy()) openFiles(points.get(index));
	}

	private TimelinePoint selected() {
		if (selectedSeq == null || points == null) return null;
		return points.stream().filter(point -> seq(point) == selectedSeq).findFirst().orElse(null);
	}

	/** The point the game is at now. */
	private TimelinePoint here() {
		return points.stream()
				.filter(point -> point.view().restorability() == Restorability.CURRENT)
				.findFirst()
				.orElse(null);
	}

	private void updateButtons() {
		TimelinePoint point = selected();
		boolean idle = point != null && !isBusy();
		Restorability restorability = point == null ? Restorability.CURRENT : point.view().restorability();
		AbstractWidget goBack = buttons.get(3).widget();
		goBack.active = idle && restorability == Restorability.READY;
		setTooltip(goBack, VersionedText.text(switch (restorability) {
			case CURRENT -> "automodpack.stateHistory.restoreCurrent";
			case READY -> "automodpack.stateHistory.restoreReady";
			case NOT_KEPT -> "automodpack.stateHistory.restoreNotKept";
		}));
		buttons.get(1).widget().active = idle;
		buttons.get(2).widget().active = idle;
	}

	private void askToGoBack() {
		TimelinePoint point = selected();
		if (point == null || isBusy()) return;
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
				new SnapshotRestoreScreen(this, describe(point), counts(point.goingBack(), false), packNote, () -> {
					// Reload whenever this screen shows again; it stays closed until the restore is over.
					loading = true;
					load = null;
					controller.restoreState(point.view().snapshot(), () -> ScreenImpl.setScreen(this));
				}));
	}

	// ---- files ----

	/** Opens the point in the shared browser: its changes, with restore and save copy for single files. */
	private void openFiles(TimelinePoint point) {
		Timeline.SnapshotView view = point.view();
		boolean showRestoreDiff = view.restorability() != Timeline.Restorability.CURRENT;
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
		for (Timeline.FileDiff diff : point.state().origin().diffs()) {
			if (!diff.broughtBackToPack()) continue;
			TrackedFile file = diff.after() == null ? diff.before() : diff.after();
			if (file != null) broughtBack.add(file.path());
		}
		long seq = view.snapshot().seq();
		String heading = describe(point);
		task(
				() -> gameDirPaths.isEmpty() ? Map.<String, FileGate>of()
						: controller.workspace().stateFileGates(gameDirPaths),
				gates -> {
					List<BrowserView> views = new ArrayList<>();
					if (!changes.changes().isEmpty()) views.add(view("changes", "files", changes));
					if (restoreChanges != null) views.add(view("restoreDiff", "restoreDiff", restoreChanges));
					views.add(view("allFiles", "allFiles", allFiles));
					BrowserView first = views.get(0);
					ChangeBrowserScreen browser = new ChangeBrowserScreen(
							this, VersionedText.literal(heading), first.description(), first.changes(), Map.of())
							.withViews(views)
							.withBroughtBack(broughtBack);
					BrowserFileAction save = saveFileAction(browser, filesByPath.keySet(), path -> {
						TrackedFile file = filesByPath.get(path);
						controller.workspace().saveStateFileCopy(seq, file.root(), file.path());
					});
					if (!gameDirFiles.isEmpty()) {
						browser.withFileActions(restoreFileAction(browser, seq, gates), save);
					} else if (!view.tree().files().isEmpty()) {
						browser.withFileActions(null, save);
					}
					ScreenImpl.setScreen(browser);
				});
	}

	private static BrowserView view(String kind, String descriptionKey, ChangeSet changes) {
		return new BrowserView(
				kind, VersionedText.text("automodpack.stateHistory." + descriptionKey + "Description"), changes);
	}

	private BrowserFileAction restoreFileAction(ChangeBrowserScreen browser, long seq, Map<String, FileGate> gates) {
		return new BrowserFileAction(
				VersionedText.text("automodpack.browser.restoreFile"), path -> gates.get(path) == FileGate.AVAILABLE,
				path -> fileRestoreReason(gates.get(path)), path -> restoreFileFromBrowser(browser, seq, path));
	}

	@FunctionalInterface
	private interface FileCopy {
		void save(String path) throws Exception;
	}

	private BrowserFileAction saveFileAction(ChangeBrowserScreen browser, Set<String> stored, FileCopy copy) {
		return new BrowserFileAction(
				VersionedText.text("automodpack.browser.saveCopy"), stored::contains,
				path -> stored.contains(path) ? null : VersionedText.text("automodpack.browser.saveCopyMissing"),
				path -> hostTask(browser, browser::fileActionEnded, () -> {
					copy.save(path);
					return null;
				}, ignored -> browser.fileActionFinished(VersionedText.text("automodpack.stateHistory.savedTo"))));
	}

	private static Component fileRestoreReason(FileGate gate) {
		if (gate == null) return VersionedText.text("automodpack.browser.restoreFileManaged");
		return switch (gate) {
			case AVAILABLE -> VersionedText.text("automodpack.browser.restoreFileReady");
			case OWNED -> VersionedText.text("automodpack.browser.restoreFileOwned");
			case PROTECTED -> VersionedText.text("automodpack.browser.restoreFileProtected");
		};
	}

	private void restoreFileFromBrowser(ChangeBrowserScreen browser, long seq, String path) {
		if (isBusy()) {
			browser.fileActionEnded();
			return;
		}
		hostTask(
				browser, browser::fileActionEnded,
				() -> controller.workspace().restoreStateFile(seq, Root.GAME_DIR, path), waits -> {
					result = VersionedText.text(
							waits ? "automodpack.stateHistory.restoreWaits" : "automodpack.stateHistory.restoredTo");
					ScreenImpl.setScreen(this);
					reload();
				});
	}

	/**
	 * Runs work for {@code host}. This screen's own runner drops every result while a screen it opened covers it, so
	 * work for that screen lands only while it is still on display. {@code ended} runs first and always.
	 */
	private <T> void hostTask(Screen host, Runnable ended, Callable<T> work, Consumer<T> done) {
		if (host == this) {
			task(work, done, this::fail);
			return;
		}
		backgroundTask(() -> {
			try {
				T result = work.call();
				ScreenManager.clientThread(() -> {
					ended.run();
					if (ScreenImpl.currentScreen() == host) done.accept(result);
				});
			} catch (Exception failure) {
				ScreenManager.clientThread(() -> {
					ended.run();
					if (ScreenImpl.currentScreen() == host) InstalledModpackController.storageFailure(failure);
				});
			}
		});
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawPageHeader(matrices, this.title, statusLine(), 0, mouseX, mouseY);
		drawDetails(matrices);
		if (points != null && points.isEmpty()) drawEmpty(matrices, "automodpack.stateHistory.empty");
	}

	/** The line under the title: running work, the last result, or the space used. */
	private MutableComponent statusLine() {
		if (isBusyVisible()) return busyStatus();
		if (result != null) return result.copy().withStyle(ChatFormatting.GREEN);
		if (storage == null) return null;
		return VersionedText.text("automodpack.storage.used", UiFormat.formatSize(storage.report().objectBytes()));
	}
}
