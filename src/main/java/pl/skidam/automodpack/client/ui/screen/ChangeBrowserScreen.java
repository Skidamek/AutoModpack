package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.MarkdownText;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.ChangeBrowserWidget;
import pl.skidam.automodpack.client.ui.widget.DetailLines;
import pl.skidam.automodpack.client.ui.widget.DropdownWidget;
import pl.skidam.automodpack.client.ui.widget.ListChrome;
import pl.skidam.automodpack.client.ui.widget.TextLink;
import pl.skidam.automodpack_core.change.ChangeBrowserProjection;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.change.PlatformReferences;
import pl.skidam.automodpack_core.client.FileDetails;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.net.UriOpener;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.storage.ModpackContentType;

/**
 * The file viewer behind catalogues, version changes, previews and the instance timeline: the files at the left and the
 * selected one beside them, with its project pages and what it holds. A narrow page opens a file on a page of its own.
 */
public class ChangeBrowserScreen extends WorkspaceScreen {
	private static final Logger LOGGER = LogManager.getLogger(ChangeBrowserScreen.class);
	/** A list shorter than one row hands vanilla an empty scissor, which crashes the frame. */
	private static final int MIN_BROWSER_HEIGHT = 20;
	private static final int CONTROLS_Y = 9;
	private static final int FILTER_MENU_WIDTH = 190;
	private static final int PATH_Y = 12;
	private static final int FACTS_Y = 24;
	private static final int PAGES_Y = 38;
	private static final int OVERVIEW_BODY_Y = 16;
	private final InstalledModpackController controller = new InstalledModpackController();
	private final Component heading;
	private final Component description;
	private final String notes;
	private final long downloadBytes;
	private List<BrowserView> views;
	private int selectedView;
	private Map<String, String> groupNames;
	private final BrowserAction auxiliaryAction;
	private BrowserWork work;
	private AbstractWidget workButton;
	private boolean cacheLookupStarted;
	private boolean referencesResolved;
	private String search = "";
	private String selectedContent = "";
	private String selectedGroup;
	private Boolean selectedSource = null;
	private String selectedPath = "";
	/** Whether a narrow page shows the selected file instead of the list. */
	private boolean opened;
	private ChangeBrowserWidget browser;
	private DropdownWidget filterMenu;
	private EditBox searchField;
	private int browserTop;
	private int browserBottom;
	private ChangeBrowserProjection.Projection currentProjection;
	/** The filter behind the rows on screen, or null when they belong to another view. */
	private ChangeBrowserProjection.Filter shownFilter;
	private String summaryText = "";
	private final Map<AbstractWidget, BrowserFileAction> fileButtons = new LinkedHashMap<>();
	private Set<String> broughtBack = Set.of();
	private Set<String> merged = Set.of();
	private Map<String, String> fileLabels = Map.of();
	private BrowserFileAction restoreFile;
	private BrowserFileAction saveFile;
	private boolean fileActionBusy;
	private final Set<String> collapsedFolders = new TreeSet<>();
	private Component feedback;
	private FileReader reader = (file, before) -> controller.workspace()
			.fileDetails(file.path(), file.writtenHash(), before);
	/** What was read of each file, by its hashes; empty for a file this computer does not have. */
	private final Map<String, Optional<FileDetails>> readFiles = new HashMap<>();
	private final Set<String> filesBeingRead = new HashSet<>();
	/** The widgets beside the list, which change with the selection. */
	private final List<GuiEventListener> paneWidgets = new ArrayList<>();
	private String paneFile = "";
	private boolean noPage;

	/** {@code notes} is Markdown (for example an entry's patch notes) shown until a file is selected. */
	public ChangeBrowserScreen(Screen parent, Component heading, Component description, ChangeSet changes,
			Map<String, String> groupNames, BrowserAction auxiliaryAction, String notes, long downloadBytes,
			String initialGroup) {
		super(parent, null, heading);
		this.heading = Objects.requireNonNull(heading, "browser heading");
		this.description = Objects.requireNonNull(description, "browser description");
		this.notes = notes == null ? "" : notes;
		ChangeSet initial = Objects.requireNonNull(changes, "browser changes");
		this.views = List
				.of(new BrowserView(VersionedText.text("automodpack.browser.view.changes"), this.description, initial));
		this.groupNames = Map.copyOf(groupNames == null ? Map.of() : groupNames);
		this.auxiliaryAction = auxiliaryAction;
		this.downloadBytes = Math.max(0, downloadBytes);
		this.selectedGroup = initialGroup == null ? "" : initialGroup;
	}

	/** Adds the complete file set behind a diff, so the screen can offer Show all files. */
	public ChangeBrowserScreen withAllFiles(ChangeSet allChanges) {
		if (allChanges == null) return this;
		List<BrowserView> updated = new ArrayList<>(views);
		updated.add(
				new BrowserView(VersionedText.text("automodpack.browser.view.allFiles"), this.description, allChanges));
		this.views = List.copyOf(updated);
		return this;
	}

	/** Replaces the screen's lenses with an explicit ordered list; index 0 is shown first. */
	public ChangeBrowserScreen withViews(List<BrowserView> views) {
		if (views == null || views.isEmpty()) throw new IllegalArgumentException("browser views must not be empty");
		this.views = List.copyOf(views);
		this.selectedView = 0;
		return this;
	}

	/** Marks the paths a silent sync-back put back to the pack version. */
	public ChangeBrowserScreen withBroughtBack(Set<String> paths) {
		this.broughtBack = paths == null ? Set.of() : Set.copyOf(paths);
		return this;
	}

	/** Marks the paths applied as partial-config merges rather than whole-file replacements. */
	public ChangeBrowserScreen withMerged(Set<String> paths) {
		this.merged = paths == null ? Set.of() : Set.copyOf(paths);
		return this;
	}

	/** Per-file actions shown in the details rail; null hides the action for callers that do not allow it. */
	public ChangeBrowserScreen withFileActions(BrowserFileAction restoreFile, BrowserFileAction saveFile) {
		this.restoreFile = restoreFile;
		this.saveFile = saveFile;
		return this;
	}

	/** For files of someone else's server: shows only what the caller handed over and never looks into this instance. */
	public ChangeBrowserScreen withoutLocalLookups() {
		this.cacheLookupStarted = true;
		this.reader = null;
		return this;
	}

	/** Replaces where the insides of files come from. */
	public ChangeBrowserScreen withReader(FileReader reader) {
		this.reader = reader;
		return this;
	}

	/** Adds one footer action that runs while the screen stays open. */
	public ChangeBrowserScreen withWork(BrowserWork work) {
		this.work = work;
		return this;
	}

	/** Called by a file action when its work finishes; the message replaces the facts line until the selection changes. */
	public void fileActionFinished(Component message) {
		fileActionBusy = false;
		feedback = message;
		rebuild();
	}

	/** Swaps the display names after an async load; the browser keeps rendering whatever ids resolve. */
	void setGroupNames(Map<String, String> names) {
		this.groupNames = Map.copyOf(names == null ? Map.of() : names);
	}

	private boolean filePage() {
		return !split() && opened && !selectedPath.isEmpty();
	}

	private int left() {
		return split() ? splitLeft() : pageLeft();
	}

	private int room() {
		return split() ? splitWidth() : pageWidth();
	}

	@Override
	protected void init() {
		super.init();
		resolveCachedReferences();
		paneWidgets.clear();
		List<BrowserFileAction> fileActions = new ArrayList<>();
		if (split() || filePage()) {
			if (restoreFile != null) fileActions.add(restoreFile);
			if (saveFile != null) fileActions.add(saveFile);
		}
		ActionRow rail = buildActions(fileActions);
		addSearchAndFilter();
		this.browserTop = PAGE_TOP + (split() ? 0 : addIntroduction());
		this.browserBottom = Math.max(browserTop + MIN_BROWSER_HEIGHT, railTop(rail) - 4);
		List<AbstractWidget> footer = this.rail(rail);
		workButton = work == null || filePage() ? null : footer.get(footer.size() - fileActions.size() - 1);
		if (workButton != null) {
			workButton.active = !isBusyVisible();
			setTooltip(workButton, work.tooltip());
		}
		// The file actions close the footer row, so each button pairs with its action from the end.
		fileButtons.clear();
		for (int index = 0; index < fileActions.size(); index++) {
			fileButtons.put(footer.get(footer.size() - fileActions.size() + index), fileActions.get(index));
		}
		refreshFilter();
		rebuildBrowser();
	}

	private int searchWidth() {
		return split() ? Math.max(110, Math.min(160, room() / 4)) : Math.min(120, pageWidth() / 3);
	}

	private int filterWidth() {
		return split() ? Math.max(100, Math.min(130, room() / 5)) : Math.min(90, pageWidth() / 4);
	}

	/** At the right of the header; a page with one file has neither. */
	private void addSearchAndFilter() {
		searchField = null;
		filterMenu = null;
		if (filePage()) return;
		int filterLeft = left() + room() - filterWidth();
		int searchLeft = filterLeft - ActionAreaLayout.SEAM - searchWidth();
		String searchHint = VersionedText.str("automodpack.browser.search");
		searchField = fieldWidget(
				searchLeft, CONTROLS_Y, searchWidth(), VersionedText.literal(searchHint), null, Integer.MAX_VALUE);
		searchField.setValue(search);
		searchField.setSuggestion(search.isEmpty() ? searchHint : "");
		searchField.setResponder(value -> {
			search = value;
			searchField.setSuggestion(value.isEmpty() ? searchHint : "");
			rebuildBrowser();
		});
		filterMenu = dropdownWidget(
				filterLeft, CONTROLS_Y, filterWidth(), ActionAreaLayout.BUTTON_HEIGHT, VersionedText.literal(""));
	}

	/**
	 * What a wide page says beside the list goes above it here: the description and the notes. They take at most 40% of
	 * the height and scroll past that, so the list stays usable. Returns the height they take.
	 */
	private int addIntroduction() {
		if (filePage()) return 0;
		List<MutableComponent> lines = overviewLines(columnTextWidth(pageWidth()));
		if (lines.isEmpty()) return 0;
		int most = notes.isBlank() ? 2 * LINE_HEIGHT : (this.height - PAGE_TOP) * 2 / 5;
		int height = Math.min(lines.size(), Math.max(1, most / LINE_HEIGHT)) * LINE_HEIGHT;
		addColumnBody(pageLeft(), pageWidth(), PAGE_TOP, PAGE_TOP + height, lines);
		return height + 8;
	}

	private List<MutableComponent> overviewLines(int width) {
		List<MutableComponent> lines = new ArrayList<>(
				wrapParagraph(this.font, activeView().description().getString(), width, ChatFormatting.GRAY));
		if (notes.isBlank()) return lines;
		if (!lines.isEmpty()) lines.add(blankLine());
		lines.addAll(MarkdownText.lines(this.font, notes, width, true));
		return lines;
	}

	private ActionRow buildActions(List<BrowserFileAction> fileActions) {
		List<ActionDefinition> footer = new ArrayList<>();
		footer.add(secondaryAction(VersionedText.text("automodpack.back"), press -> onClose()));
		if (!filePage()) {
			if (auxiliaryAction != null) {
				footer.add(
						auxiliaryAction.active()
								? optionalAction(
										auxiliaryAction.label(), button -> auxiliaryAction.action().accept(this))
								: disabledAction(auxiliaryAction.label()));
			}
			if (work != null) footer.add(optionalAction(work.label(), press -> runWork()));
		}
		for (BrowserFileAction action : fileActions) {
			footer.add(optionalAction(action.label(), press -> runFileAction(action)));
		}
		return actionRow(ActionAreaLayout.RowKind.FOOTER, footer.toArray(ActionDefinition[]::new));
	}

	private void runWork() {
		if (isBusy()) return;
		beginBusy();
		work.start().accept(() -> {
			endBusy();
			if (workButton != null) workButton.active = true;
		});
	}

	@Override
	public void tick() {
		super.tick();
		tickBusy(() -> { if (workButton != null) workButton.active = false; });
		// The arrow keys move the selection without a click, and the details follow it.
		ChangeBrowserProjection.FileRow selected = split() ? selectedFile() : null;
		if (selected != null && !selected.path().equals(selectedPath)) onFileSelected(selected);
	}

	private BrowserView activeView() {
		return views.get(Math.max(0, Math.min(selectedView, views.size() - 1)));
	}

	private void selectView(int index) {
		if (index < 0 || index >= views.size() || index == selectedView) return;
		selectedView = index;
		shownFilter = null;
		selectedPath = "";
		feedback = null;
		rebuild();
	}

	private void toggleFolder(String path) {
		if (!collapsedFolders.remove(path)) collapsedFolders.add(path);
		rebuildBrowser();
	}

	private ChangeSet displayedChanges() {
		return activeView().changes();
	}

	/** Re-sets the filter button and its menu from the current choices and the files of the current view. */
	private void refreshFilter() {
		if (filterMenu == null) return;
		List<DropdownWidget.Section> sections = new ArrayList<>();
		List<String> chosen = new ArrayList<>();
		if (views.size() > 1) {
			sections.add(
					new DropdownWidget.Section(
							VersionedText.text("automodpack.browser.filter.view"),
							views.stream().map(BrowserView::label).toList(), selectedView, this::selectView));
			if (selectedView > 0) chosen.add(activeView().label().getString());
		}
		addFilter(
				sections, chosen, "content", contentKinds(), selectedContent,
				kind -> VersionedText.str("automodpack.browser.content." + kind), kind -> {
					selectedContent = kind;
					filterChanged();
				});
		List<String> groups = new ArrayList<>(groupIds());
		groups.sort(Comparator.comparing(this::groupName, String.CASE_INSENSITIVE_ORDER));
		if (!groups.isEmpty()) {
			addFilter(sections, chosen, "group", groups, selectedGroup, this::groupName, group -> {
				selectedGroup = group;
				filterChanged();
			});
		}
		addFilter(
				sections, chosen, "source", List.of("true", "false"),
				selectedSource == null ? "" : selectedSource.toString(),
				listed -> capitalized(
						VersionedText.str(
								listed.equals("true") ? "automodpack.confirm.mods.listed"
										: "automodpack.browser.source.noPage")),
				listed -> {
					selectedSource = listed.isEmpty() ? null : Boolean.valueOf(listed);
					filterChanged();
				});
		String label = switch (chosen.size()) {
			case 0 -> VersionedText.str("automodpack.browser.filter.none");
			case 1 -> chosen.get(0);
			default -> String.valueOf(chosen.size());
		};
		filterMenu.setMessage(VersionedText.text("automodpack.browser.filter", label));
		filterMenu.setSections(sections, Math.min(FILTER_MENU_WIDTH, room()), this.height);
	}

	/** One question of the filter menu; {@code picked} gets the answer, or "" for all files. */
	private static void addFilter(
			List<DropdownWidget.Section> sections,
			List<String> chosen,
			String name,
			List<String> ids,
			String selected,
			UnaryOperator<String> label,
			Consumer<String> picked) {
		List<Component> options = new ArrayList<>();
		options.add(VersionedText.text("automodpack.browser.all"));
		for (String id : ids) options.add(VersionedText.literal(label.apply(id)));
		sections.add(
				new DropdownWidget.Section(
						VersionedText.text("automodpack.browser.filter." + name), options, ids.indexOf(selected) + 1,
						index -> picked.accept(index == 0 ? "" : ids.get(index - 1))));
		if (!selected.isEmpty()) chosen.add(label.apply(selected));
	}

	private static String capitalized(String text) {
		return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
	}

	private void filterChanged() {
		refreshFilter();
		rebuildBrowser();
	}

	// ---- the selected file ----

	private int paneLeft() {
		return split() ? detailsLeft() : pageLeft();
	}

	private int paneWidth() {
		return split() ? detailsWidth() : pageWidth();
	}

	private int paneTop() {
		return PAGE_TOP + DETAILS_TOP;
	}

	private <W extends GuiEventListener> W pane(W widget) {
		paneWidgets.add(widget);
		return widget;
	}

	/** Re-reads the selection into the footer's file actions and everything beside the list. */
	private void refreshPane() {
		fileButtons.forEach(this::fileActionState);
		paneWidgets.forEach(this::removeWidget);
		paneWidgets.clear();
		noPage = false;
		ChangeBrowserProjection.FileRow file = selectedFile();
		paneFile = file == null ? "" : file.path();
		if (!split() && !filePage()) return;
		int bodyBottom = browserBottom - DETAILS_TOTAL - 4;
		if (file == null) {
			if (!split()) return;
			pane(
					addColumnBody(
							paneLeft(), paneWidth(), paneTop() + OVERVIEW_BODY_Y, bodyBottom,
							overviewLines(columnTextWidth(paneWidth()))));
			return;
		}
		int bodyTop = paneTop() + PAGES_Y + addPages(file);
		int rows = Math.max(0, bodyBottom - bodyTop) / DetailLines.ROW_HEIGHT;
		int text = paneWidth();
		List<DetailLines.Line> lines = detailLines(file, text);
		if (lines.size() > rows) {
			text = columnTextWidth(paneWidth());
			lines = detailLines(file, text);
		}
		pane(
				this.addRenderableWidget(
						new DetailLines(
								this.minecraft, this.height, paneLeft(), text, COLUMN_SCROLLBAR, bodyTop,
								bodyTop + rows * DetailLines.ROW_HEIGHT, lines)));
		addPaneLinks(file);
	}

	/** Buttons to the file's project pages, or the note that it has none; returns the height they take. */
	private int addPages(ChangeBrowserProjection.FileRow file) {
		int gap = ActionAreaLayout.SEAM;
		int buttonWidth = (paneWidth() - gap) / 2;
		int left = paneLeft();
		List<String> platforms = List.of("modrinth", "curseforge");
		// Both buttons say it the same way: "Open on ..." only when it fits on either.
		boolean roomy = platforms.stream()
				.allMatch(platform -> this.font.width(openLabel(platform)) <= buttonWidth - 8);
		for (String platform : platforms) {
			String page = ChangeBrowserWidget.projectPage(file, platform);
			if (page == null) continue;
			String label = roomy ? openLabel(platform) : VersionedText.str("automodpack.browser." + platform);
			AbstractWidget button = buttonWidget(
					left, paneTop() + PAGES_Y, buttonWidth, ActionAreaLayout.BUTTON_HEIGHT,
					VersionedText.literal(label), press -> UriOpener.openUri(page));
			setTooltip(button, VersionedText.literal(page));
			pane(this.addRenderableWidget(button));
			left += buttonWidth + gap;
		}
		if (left > paneLeft()) return ActionAreaLayout.BUTTON_HEIGHT + 8;
		noPage = referencesResolved && ModpackContentType.isPublishable(file.path());
		return noPage ? LINE_HEIGHT + 8 : 2;
	}

	private static String openLabel(String platform) {
		return VersionedText.str("automodpack.browser.openOn", VersionedText.str("automodpack.browser." + platform));
	}

	private List<DetailLines.Line> detailLines(ChangeBrowserProjection.FileRow file, int width) {
		String hash = file.writtenHash();
		if (reader == null || hash == null) return List.of();
		String before = file.beforeHash();
		String key = file.path() + " " + hash + " " + before;
		Optional<FileDetails> read = readFiles.get(key);
		if (read == null) {
			if (filesBeingRead.add(key)) {
				task(() -> Optional.ofNullable(reader.read(file, before)), details -> {
					readFiles.put(key, details);
					if (paneFile.equals(file.path())) refreshPane();
				}, error -> LOGGER.warn("Could not read what {} holds", file.path(), error));
			}
			return List.of();
		}
		if (read.isEmpty()) return FileDetailLines.hint(this.font, width, "automodpack.browser.notHere");
		return FileDetailLines.of(this.font, width, read.get());
	}

	/** The pane's last line: the file's hash, which a click copies, and the way back to the overview. */
	private void addPaneLinks(ChangeBrowserProjection.FileRow file) {
		int y = browserBottom - DETAILS_TOTAL + 7;
		String hash = file.writtenHash();
		if (hash != null && feedback == null) {
			TextLink link = new TextLink(
					this.font, "sha1 " + hash.substring(0, Math.min(12, hash.length())), TextColors.LIGHT_GRAY, false,
					press -> {
						Minecraft.getInstance().keyboardHandler.setClipboard(hash);
						feedback = VersionedText.text("automodpack.browser.hashCopied");
						refreshPane();
					});
			setTooltip(link, VersionedText.text("automodpack.browser.copyHashTooltip").append("\n" + hash));
			positionWidget(link, paneLeft(), y);
			pane(this.addRenderableWidget(link));
		}
		if (!split()) return;
		TextLink overview = new TextLink(
				this.font, VersionedText.str("automodpack.browser.overview"), TextColors.LIGHT_GRAY, false, press -> {
					browser.selectPath("");
					onFileSelected(null);
				});
		positionWidget(overview, paneLeft() + paneWidth() - overview.getWidth(), y);
		pane(this.addRenderableWidget(overview));
	}

	private void fileActionState(AbstractWidget button, BrowserFileAction action) {
		ChangeBrowserProjection.FileRow selected = selectedFile();
		button.active = selected != null && !fileActionBusy && action.enabled().test(selected.path());
		if (selected == null) {
			setTooltip(button, VersionedText.text("automodpack.browser.selectHint"));
		} else if (!action.enabled().test(selected.path()) && action.disabledReason() != null) {
			setTooltip(button, action.disabledReason().apply(selected.path()));
		}
	}

	private void runFileAction(BrowserFileAction action) {
		ChangeBrowserProjection.FileRow selected = selectedFile();
		if (selected == null || fileActionBusy || !action.enabled().test(selected.path())) return;
		fileActionBusy = true;
		try {
			action.action().accept(selected.path());
		} finally {
			rebuild();
		}
	}

	private ChangeBrowserProjection.FileRow selectedFile() {
		return this.browser == null ? null : this.browser.selectedFile();
	}

	private void rebuildBrowser() {
		if (this.minecraft == null) return;
		ChangeBrowserProjection.Filter filter = new ChangeBrowserProjection.Filter(
				search, selectedContent.isBlank() ? Set.of() : Set.of(selectedContent),
				selectedGroup.isBlank() ? Set.of() : Set.of(selectedGroup), selectedSource);
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection.project(displayedChanges(), filter);
		this.currentProjection = projection.collapse(collapsedFolders);
		recomputeSummary(projection);
		ChangeBrowserWidget previous = this.browser;
		if (previous != null) this.removeWidget(previous);
		int left = split() ? splitLeft() - SPLIT_GAP / 2 : 0;
		int window = split() ? timelineWidth() + SPLIT_GAP : this.width;
		this.browser = new ChangeBrowserWidget(
				this.currentProjection, groupNames, fileLabels, broughtBack, merged, collapsedFolders,
				this::toggleFolder, this::onFileSelected, this.minecraft, left, window, this.height, timelineWidth(),
				browserTop, browserBottom);
		if (split()) this.browser.shareBackdrop();
		if (!filePage()) showList(this.browser);
		if (!filter.equals(shownFilter)) this.browser.restoreScrollAmount(0);
		this.browser.selectPath(selectedPath);
		if (filter.equals(shownFilter)) this.browser.keepScrollOf(previous);
		shownFilter = filter;
		// A filter or a collapsed folder can hide the selected file, so its details follow the new list.
		refreshPane();
	}

	/** The line under the title; folded folders still count. */
	private void recomputeSummary(ChangeBrowserProjection.Projection projection) {
		String summary = UiFormat
				.plural(
						projection.total().fileCount(), "automodpack.browser.summary",
						UiFormat.formatSize(projection.total().byteCount()))
				.getString();
		if (!projection.effects().isEmpty()) {
			summary += " · "
					+ UiFormat.plural(projection.effects().size(), "automodpack.browser.effectsSummary").getString();
		}
		if (downloadBytes > 0) {
			summary += " · "
					+ VersionedText.str("automodpack.browser.downloadCost", UiFormat.formatSize(downloadBytes));
		}
		this.summaryText = summary;
	}

	private void onFileSelected(ChangeBrowserProjection.FileRow file) {
		selectedPath = file == null ? "" : file.path();
		opened = file != null;
		feedback = null;
		if (split()) refreshPane();
		else rebuild();
	}

	private List<String> contentKinds() {
		return displayedChanges().changes()
				.stream()
				.flatMap(change -> change.occurrences().stream())
				.map(ChangeSet.Occurrence::contentKind)
				.distinct()
				.sorted()
				.toList();
	}

	private List<String> groupIds() {
		return displayedChanges().changes()
				.stream()
				.flatMap(change -> change.occurrences().stream())
				.flatMap(occurrence -> occurrence.featureIds().stream())
				.distinct()
				.sorted()
				.toList();
	}

	private String groupName(String groupId) {
		String name = groupNames.get(groupId);
		return name == null || name.isBlank() ? VersionedText.str("automodpack.browser.unknownGroup") : name;
	}

	private void resolveCachedReferences() {
		if (cacheLookupStarted) return;
		cacheLookupStarted = true;
		Map<String, String> writtenHashes = writtenHashes();
		Map<String, String> beforeHashes = beforeHashes();
		if (writtenHashes.isEmpty()) {
			referencesResolved = true;
			return;
		}
		resolveReferences(writtenHashes, beforeHashes, false);
	}

	/** Fills in what the local cache knows, then asks the platforms once about the files it has no page for. */
	private void resolveReferences(
			Map<String, String> writtenHashes,
			Map<String, String> beforeHashes,
			boolean askPlatforms) {
		List<BrowserView> snapshot = List.copyOf(views);
		task(() -> {
			PackWorkspace workspace = controller.workspace();
			boolean answered = askPlatforms
					&& workspace.lookUpMissingPages(snapshot.stream().map(BrowserView::changes).toList());
			List<BrowserView> resolvedViews = new ArrayList<>(snapshot.size());
			for (BrowserView view : snapshot) {
				resolvedViews.add(
						new BrowserView(
								view.label(), view.description(), workspace.withCachedReferences(view.changes())));
			}
			boolean missing = PlatformReferences
					.missingPages(resolvedViews.stream().map(BrowserView::changes).toList());
			return new ResolvedReferences(
					resolvedViews, workspace.fileLabels(writtenHashes, beforeHashes), !missing || answered);
		}, resolved -> {
			referencesResolved = resolved.settled();
			this.views = List.copyOf(resolved.views());
			this.fileLabels = resolved.labels();
			// In-place refresh instead of a full screen rebuild, so the search field keeps its content and focus.
			rebuildBrowser();
			if (!askPlatforms && !resolved.settled()) resolveReferences(writtenHashes, beforeHashes, true);
		}, error -> LOGGER.warn("Failed to resolve project pages; the browser shows only the ones it has", error));
	}

	/** {@code settled} when a file still without a page has none, rather than nobody having answered about it. */
	private record ResolvedReferences(List<BrowserView> views, Map<String, String> labels, boolean settled) {}

	/** The written hash of every change, by logical path; the one walk the label lookup and the reference rewrite share. */
	private Map<String, String> writtenHashes() {
		Map<String, String> hashes = new HashMap<>();
		for (BrowserView view : views) collectHashes(view.changes(), hashes);
		return hashes;
	}

	/** The hash each changed file replaces, by logical path. */
	private Map<String, String> beforeHashes() {
		Map<String, String> hashes = new HashMap<>();
		for (BrowserView view : views) {
			for (ChangeSet.Change change : view.changes().changes()) {
				if (change.kind() != ChangeSet.Kind.MODIFIED) continue;
				String before = change.occurrences().get(0).beforeHash();
				if (before != null) hashes.putIfAbsent(change.logicalPath(), before);
			}
		}
		return hashes;
	}

	private static void collectHashes(ChangeSet changes, Map<String, String> hashes) {
		for (ChangeSet.Change change : changes.changes()) {
			String hash = writtenHash(change);
			if (hash != null) hashes.putIfAbsent(change.logicalPath(), hash);
		}
	}

	private static String writtenHash(ChangeSet.Change change) {
		for (ChangeSet.Occurrence occurrence : change.occurrences()) {
			if (occurrence.afterHash() != null) return occurrence.afterHash();
		}
		for (ChangeSet.Occurrence occurrence : change.occurrences()) {
			if (occurrence.beforeHash() != null) return occurrence.beforeHash();
		}
		return null;
	}

	@Override
	protected void versionedRenderBehind(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		int top = browser.viewportTop();
		int bottom = browser.viewportBottom();
		if (split()) {
			drawSplitFrame(matrices, top, bottom, browserBottom);
		} else if (filePage()) {
			ListChrome.drawBackdrop(matrices, 0, top, this.width, bottom);
			ListChrome.drawSeparators(matrices, 0, top, this.width, bottom);
		} else {
			return;
		}
		int line = browserBottom - DETAILS_TOTAL;
		matrices.fill(paneLeft(), line, paneLeft() + paneWidth(), line + 1, DIVIDER);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		int controls = filePage() ? 0 : searchWidth() + filterWidth() + 2 * ActionAreaLayout.SEAM + GAP_TEXT;
		Component subtitle = isBusyVisible() ? busyStatus() : VersionedText.literal(summaryText);
		drawPageHeaderAt(
				matrices, heading.getString(), subtitle, left(), Math.max(1, room() - controls), mouseX, mouseY);
		if (!filePage() && currentProjection.rows().isEmpty()) {
			drawCenteredTextWithShadow(
					matrices, this.font, VersionedText.text("automodpack.browser.empty").withStyle(ChatFormatting.GRAY),
					left() + timelineWidth() / 2, browserTop + 24, TextColors.WHITE);
		}
		ChangeBrowserProjection.FileRow file = selectedFile();
		if (file != null && (split() || filePage())) {
			drawFile(matrices, file, mouseX, mouseY);
		} else if (split()) {
			drawOverview(matrices);
		}
	}

	private void drawFile(VersionedMatrices matrices, ChangeBrowserProjection.FileRow file, int mouseX, int mouseY) {
		int left = paneLeft();
		int width = paneWidth();
		drawDetailsTitle(matrices, browser.selectedLabel(), left, paneTop(), width);
		String path = FileDetailLines.shortPath(this.font, file.path(), width);
		drawPaneLine(matrices, path, file.path(), PATH_Y, mouseX, mouseY);
		String facts = browser.facts();
		drawPaneLine(matrices, truncateToWidth(this.font, facts, width), facts, FACTS_Y, mouseX, mouseY);
		if (noPage) {
			drawTextWithShadow(
					matrices, this.font, accented(VersionedText.text("automodpack.browser.source.noPage")), left,
					paneTop() + PAGES_Y, TextColors.WHITE);
		}
		if (feedback != null) {
			drawTextWithShadow(
					matrices, this.font,
					VersionedText.literal(truncateToWidth(this.font, feedback.getString(), width))
							.withStyle(ChatFormatting.GREEN),
					left, browserBottom - DETAILS_TOTAL + 8, TextColors.WHITE);
		}
	}

	/** A gray line of the pane, which shows whole when hovered if it had to be cut. */
	private void drawPaneLine(VersionedMatrices matrices, String shown, String full, int y, int mouseX, int mouseY) {
		int top = paneTop() + y;
		drawTextWithShadow(
				matrices, this.font, VersionedText.literal(shown).withStyle(ChatFormatting.GRAY), paneLeft(), top,
				TextColors.WHITE);
		boolean hovered = mouseY >= top && mouseY < top + LINE_HEIGHT && mouseX >= paneLeft()
				&& mouseX < paneLeft() + paneWidth();
		if (hovered && !shown.equals(full)) showComponentTooltip(VersionedText.literal(full), mouseX, mouseY);
	}

	private void drawOverview(VersionedMatrices matrices) {
		String title = views.size() > 1 ? activeView().label().getString()
				: VersionedText.str("automodpack.browser.overview");
		drawDetailsTitle(matrices, title, paneLeft(), paneTop(), paneWidth());
		drawTextWithShadow(
				matrices, this.font,
				VersionedText.literal(
						truncateToWidth(this.font, VersionedText.str("automodpack.browser.selectHint"), paneWidth()))
						.withStyle(ChatFormatting.GRAY),
				paneLeft(), browserBottom - DETAILS_TOTAL + 8, TextColors.WHITE);
	}

	@Override
	public void onClose() {
		if (closeOpenMenus()) return;
		if (filePage()) {
			opened = false;
			feedback = null;
			rebuild();
			return;
		}
		back();
	}

	/** Reads what a file on this computer holds, off the render thread; null when it is not here. */
	@FunctionalInterface
	public interface FileReader {
		FileDetails read(ChangeBrowserProjection.FileRow file, String beforeHash) throws Exception;
	}

	/** One named lens over the screen's files (for example restore diff, snapshot diff, or all files). */
	public record BrowserView(Component label, Component description, ChangeSet changes) {
		public BrowserView {
			label = Objects.requireNonNull(label, "view label");
			description = Objects.requireNonNull(description, "view description");
			changes = Objects.requireNonNull(changes, "view changes");
		}
	}

	public record BrowserAction(Component label, Consumer<Screen> action, boolean active) {
		public BrowserAction {
			label = Objects.requireNonNull(label, "browser action");
			action = Objects.requireNonNull(action, "browser action");
		}
	}

	/** One footer action over the whole screen; {@code start} gets the callback that ends the busy state. */
	public record BrowserWork(Component label, Component tooltip, Consumer<Runnable> start) {
		public BrowserWork {
			label = Objects.requireNonNull(label, "browser work");
			tooltip = Objects.requireNonNull(tooltip, "browser work tooltip");
			start = Objects.requireNonNull(start, "browser work start");
		}
	}

	/** One per-file rail action: its label, when it applies, why it does not, and the work it starts. */
	public record BrowserFileAction(
			Component label,
			Predicate<String> enabled,
			Function<String, Component> disabledReason,
			Consumer<String> action) {
		public BrowserFileAction {
			label = Objects.requireNonNull(label, "file action label");
			enabled = Objects.requireNonNull(enabled, "file action predicate");
			action = Objects.requireNonNull(action, "file action");
		}
	}
}
