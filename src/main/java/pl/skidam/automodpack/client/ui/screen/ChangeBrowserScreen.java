package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Predicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.MarkdownText;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.ChangeBrowserWidget;
import pl.skidam.automodpack.client.ui.widget.DropdownWidget;
import pl.skidam.automodpack.client.ui.widget.PlatformLinks;
import pl.skidam.automodpack.client.ui.widget.TextLink;
import pl.skidam.automodpack_core.change.ChangeBrowserProjection;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.change.PlatformReferences;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.storage.ModpackContentType;

/** Shared vanilla-style file browser used for catalogues, generation diffs, previews, and the instance timeline. */
public class ChangeBrowserScreen extends WorkspaceScreen {
	private static final String FACTS_SEPARATOR = " · ";
	/** Between the selected file's path and each project page link. */
	private static final int PANE_GAP = 8;
	private static final Logger LOGGER = LogManager.getLogger(ChangeBrowserScreen.class);

	/** Below this page width the search field takes its own row above the filters; at it, "View: Snapshot" still fits. */
	private static final int ONE_ROW_CONTROLS = 400;
	/** A list shorter than one row hands vanilla an empty scissor, which crashes the frame. */
	private static final int MIN_BROWSER_HEIGHT = 20;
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
	private ChangeBrowserWidget browser;
	private DropdownWidget viewDropdown;
	private DropdownWidget groupDropdown;
	private DropdownWidget contentDropdown;
	private DropdownWidget sourceDropdown;
	private EditBox searchField;
	private int browserTop;
	private int browserBottom;
	private int paneTop;
	private ChangeBrowserProjection.Projection currentProjection;
	/** The filter behind the rows on screen, or null when they belong to another view. */
	private ChangeBrowserProjection.Filter shownFilter;
	private String summaryText;
	private final Map<AbstractWidget, BrowserFileAction> fileButtons = new LinkedHashMap<>();
	private Set<String> broughtBack = Set.of();
	private Set<String> merged = Set.of();
	private Map<String, String> fileLabels = Map.of();
	private BrowserFileAction restoreFile;
	private BrowserFileAction saveFile;
	private boolean fileActionBusy;
	private final Set<String> collapsedFolders = new TreeSet<>();
	private Component feedback;
	private TextLink hashLink;
	private String factsLine = "";
	private int factsLeft;
	private final List<TextLink> pageLinks = new ArrayList<>();
	private String pathLine = "";
	private int pathLeft;
	/** Whether the pane says that neither platform has the selected file. */
	private boolean noPage;

	/** {@code notes} is Markdown (for example an entry's patch notes) shown between the description and the browser. */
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

	@Override
	protected void init() {
		super.init();
		resolveCachedReferences();
		int panelLeft = pageLeft();
		int panelWidth = pageWidth();
		List<BrowserFileAction> fileActions = new ArrayList<>();
		if (restoreFile != null) fileActions.add(restoreFile);
		if (saveFile != null) fileActions.add(saveFile);
		ActionRow[] rail = buildActionRows(fileActions);
		// The pane reserves the path and facts lines so selection never moves the layout.
		int paneTop = railTop(rail) - (2 * this.font.lineHeight + 2) - 4;
		// Search and the filters (View first when the screen has more than one) share one evenly split row; a narrow
		// page stacks search above them.
		int filters = views.size() > 1 ? 4 : 3;
		boolean oneRow = panelWidth >= ONE_ROW_CONTROLS;
		int seam = ActionAreaLayout.SEAM;
		int controlsHeight = oneRow ? ActionAreaLayout.BUTTON_HEIGHT : 2 * ActionAreaLayout.BUTTON_HEIGHT + seam;
		int controlWidth = oneRow ? (panelWidth - filters * seam) / (filters + 1)
				: (panelWidth - (filters - 1) * seam) / filters;
		int searchWidth = oneRow ? panelWidth - filters * (controlWidth + seam) : panelWidth;
		int notesHeight = addNotes(paneTop - 4 - 8 - controlsHeight - PAGE_TOP);
		int searchY = PAGE_TOP + notesHeight;
		int controlsY = oneRow ? searchY : searchY + ActionAreaLayout.BUTTON_HEIGHT + seam;
		int controlsLeft = oneRow ? panelLeft + searchWidth + seam : panelLeft;
		this.browserTop = controlsY + ActionAreaLayout.BUTTON_HEIGHT + 8;
		this.searchField = fieldWidget(
				panelLeft, searchY, searchWidth, VersionedText.text("automodpack.browser.search"), null,
				Integer.MAX_VALUE);
		this.searchField.setValue(search);
		String searchHint = VersionedText.str("automodpack.browser.search");
		this.searchField.setSuggestion(search.isEmpty() ? searchHint : "");
		this.searchField.setResponder(value -> {
			search = value;
			searchField.setSuggestion(value.isEmpty() ? searchHint : "");
			rebuildBrowser();
		});
		List<AbstractWidget> footer = this.rail(rail);
		workButton = work == null ? null : footer.get(footer.size() - fileActions.size() - 1);
		if (workButton != null) {
			workButton.active = !isBusyVisible();
			setTooltip(workButton, work.tooltip());
		}
		// The file actions close the footer row, so each button pairs with its action from the end.
		fileButtons.clear();
		for (int index = 0; index < fileActions.size(); index++) {
			fileButtons.put(footer.get(footer.size() - fileActions.size() + index), fileActions.get(index));
		}
		this.paneTop = paneTop;
		this.browserBottom = Math.max(browserTop + MIN_BROWSER_HEIGHT, paneTop - 4);
		IntFunction<DropdownWidget> filterAt = slot -> dropdownWidget(
				controlsLeft + slot * (controlWidth + seam), controlsY, controlWidth, 20, VersionedText.literal(""));
		int first = filters - 3;
		this.viewDropdown = first == 1 ? filterAt.apply(0) : null;
		this.contentDropdown = filterAt.apply(first);
		this.groupDropdown = filterAt.apply(first + 1);
		this.sourceDropdown = filterAt.apply(first + 2);
		refreshDropdowns();
		setTooltip(sourceDropdown, VersionedText.text("automodpack.browser.sourceTooltip"));
		rebuildBrowser();
	}

	/**
	 * Adds the notes above the browser and returns the height they take with their gap. They get at most 40% of
	 * {@code shared}, the height the notes and the file list split, and scroll past that so the list stays usable.
	 */
	private int addNotes(int shared) {
		if (notes.isBlank()) return 0;
		List<MutableComponent> lines = MarkdownText.lines(this.font, notes, pageWidth() - 4, true);
		int height = Math
				.min(lines.size() * LINE_HEIGHT, Math.max(LINE_HEIGHT, shared * 2 / 5 / LINE_HEIGHT * LINE_HEIGHT));
		addPageBody(PAGE_TOP, PAGE_TOP + height, lines);
		return height + 6;
	}

	private ActionRow[] buildActionRows(List<BrowserFileAction> fileActions) {
		List<ActionDefinition> footer = new ArrayList<>();
		footer.add(backAction());
		if (auxiliaryAction != null) {
			footer.add(
					auxiliaryAction.active()
							? optionalAction(auxiliaryAction.label(), button -> auxiliaryAction.action().accept(this))
							: disabledAction(auxiliaryAction.label()));
		}
		if (work != null) footer.add(optionalAction(work.label(), press -> runWork()));
		for (BrowserFileAction action : fileActions) {
			footer.add(optionalAction(action.label(), press -> runFileAction(action)));
		}
		return new ActionRow[]{actionRow(ActionAreaLayout.RowKind.FOOTER, footer.toArray(ActionDefinition[]::new))};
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

	/** Re-sets every dropdown's label, options and highlight from the current selection and change set. */
	private void refreshDropdowns() {
		if (viewDropdown != null) {
			List<Integer> viewIndices = new ArrayList<>(views.size());
			for (int index = 0; index < views.size(); index++) viewIndices.add(index);
			fillFilter(
					viewDropdown, VersionedText.text("automodpack.browser.viewFilter", activeView().label()),
					viewIndices, index -> views.get(index).label(), selectedView, this::selectView);
		}
		List<String> contentIds = new ArrayList<>();
		contentIds.add("");
		contentIds.addAll(contentKinds());
		fillFilter(
				contentDropdown,
				VersionedText.text(
						"automodpack.browser.contentFilter",
						selectedContent.isBlank() ? VersionedText.str("automodpack.browser.all")
								: VersionedText.str("automodpack.browser.content." + selectedContent)),
				contentIds, id -> id.isBlank() ? VersionedText.text("automodpack.browser.all")
						: VersionedText.text("automodpack.browser.content." + id),
				selectedContent, this::pickContent);
		List<String> sortedGroups = new ArrayList<>(groupIds());
		sortedGroups.sort(Comparator.comparing(this::groupName, String.CASE_INSENSITIVE_ORDER));
		if (groupDropdown != null) groupDropdown.active = !sortedGroups.isEmpty();
		List<String> groupIds = new ArrayList<>();
		groupIds.add("");
		groupIds.addAll(sortedGroups);
		fillFilter(
				groupDropdown,
				VersionedText.text(
						"automodpack.browser.groupFilter",
						selectedGroup.isBlank() ? VersionedText.str("automodpack.browser.all")
								: groupName(selectedGroup)),
				groupIds, id -> id.isBlank() ? VersionedText.text("automodpack.browser.all")
						: VersionedText.literal(groupName(id)),
				selectedGroup, this::pickGroup);
		List<Boolean> sources = Arrays.asList(null, Boolean.TRUE, Boolean.FALSE);
		fillFilter(
				sourceDropdown,
				VersionedText.text(
						"automodpack.browser.sourceFilter",
						selectedSource == null ? VersionedText.str("automodpack.browser.all")
								: VersionedText.str(sourceLabelKey(selectedSource))),
				sources, source -> source == null ? VersionedText.text("automodpack.browser.all")
						: VersionedText.text(sourceLabelKey(source)),
				selectedSource, this::pickSource);
	}

	private static String sourceLabelKey(boolean published) {
		return published ? "automodpack.browser.source.published" : "automodpack.browser.source.none";
	}

	private <T> void fillFilter(
			DropdownWidget dropdown,
			Component message,
			List<T> ids,
			Function<T, Component> label,
			T selected,
			Consumer<T> pick) {
		if (dropdown == null) return;
		dropdown.setMessage(message);
		dropdown.setOptions(
				ids.stream().map(label).toList(), Math.max(0, ids.indexOf(selected)), browserBottom,
				index -> pick.accept(ids.get(index)));
	}

	/** Re-reads the selection into the footer's file actions, its project page links and the facts line's copyable hash. */
	private void refreshPane() {
		fileButtons.forEach(this::fileActionState);
		if (hashLink != null) {
			this.removeWidget(hashLink);
			hashLink = null;
		}
		pageLinks.forEach(this::removeWidget);
		pageLinks.clear();
		addPageLinks();
		addHashLink();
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
		return menuOpen() || this.browser == null ? null : this.browser.selectedFile();
	}

	private void rebuildBrowser() {
		if (this.minecraft == null) return;
		ChangeBrowserProjection.Filter filter = new ChangeBrowserProjection.Filter(
				search, selectedContent.isBlank() ? Set.of() : Set.of(selectedContent),
				selectedGroup.isBlank() ? Set.of() : Set.of(selectedGroup), selectedSource);
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection.project(displayedChanges(), filter);
		this.currentProjection = projection.collapse(collapsedFolders);
		recomputeSummary(projection);
		if (menuOpen()) return;
		ChangeBrowserWidget previous = this.browser;
		if (previous != null) this.removeWidget(previous);
		this.browser = new ChangeBrowserWidget(
				this.currentProjection, groupNames, fileLabels, broughtBack, merged, collapsedFolders,
				referencesResolved, this::toggleFolder, this::onFileSelected, this.minecraft, this.width, this.height,
				pageWidth(), browserTop, browserBottom);
		this.addRenderableWidget(this.browser);
		this.browser.selectPath(selectedPath);
		if (filter.equals(shownFilter)) this.browser.keepScrollOf(previous);
		shownFilter = filter;
		// A filter or a collapsed folder can hide the selected file, so its hash and actions follow the new list.
		refreshPane();
	}

	/** The totals line under the browser; folded folders still count. */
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
		long noSource = !referencesResolved ? 0
				: projection.files().stream().filter(ChangeBrowserScreen::isUnreferencedJar).count();
		if (noSource > 0) {
			summary += " · " + UiFormat.plural(noSource, "automodpack.browser.noSourceSummary").getString();
		}
		if (downloadBytes > 0) {
			summary += " · "
					+ VersionedText.str("automodpack.browser.downloadCost", UiFormat.formatSize(downloadBytes));
		}
		this.summaryText = summary;
	}

	private void onFileSelected(ChangeBrowserProjection.FileRow file) {
		selectedPath = file == null ? "" : file.path();
		feedback = null;
		rebuild();
	}

	private void pickContent(String kind) {
		selectedContent = kind;
		refreshDropdowns();
		rebuildBrowser();
	}

	private void pickSource(Boolean source) {
		selectedSource = source;
		refreshDropdowns();
		rebuildBrowser();
	}

	private void pickGroup(String groupId) {
		selectedGroup = groupId;
		refreshDropdowns();
		rebuildBrowser();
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
		if (writtenHashes.isEmpty()) {
			referencesResolved = true;
			return;
		}
		resolveReferences(writtenHashes, false);
	}

	/** Fills in what the local cache knows, then asks the platforms once about the files it has no page for. */
	private void resolveReferences(Map<String, String> writtenHashes, boolean askPlatforms) {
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
			return new ResolvedReferences(resolvedViews, workspace.fileLabels(writtenHashes), !missing || answered);
		}, resolved -> {
			referencesResolved = resolved.settled();
			this.views = List.copyOf(resolved.views());
			this.fileLabels = resolved.labels();
			// In-place refresh instead of a full screen rebuild, so the search field keeps its content and focus.
			rebuildBrowser();
			if (!askPlatforms && !resolved.settled()) resolveReferences(writtenHashes, true);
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

	/** A jar whose every occurrence lacks a platform reference: no Modrinth or CurseForge page is recorded for it. */
	private static boolean isUnreferencedJar(ChangeBrowserProjection.FileRow file) {
		return JarUtils.hasJarExtension(file.path())
				&& file.occurrences().stream().allMatch(occurrence -> occurrence.references().isEmpty());
	}

	/** The path line's trailing links to the file's project pages, or the note that it has none. */
	private void addPageLinks() {
		ChangeBrowserProjection.FileRow selected = selectedFile();
		if (selected == null) return;
		for (String platform : List.of("modrinth", "curseforge")) {
			String page = ChangeBrowserWidget.projectPage(selected, platform);
			if (page == null) continue;
			TextLink link = PlatformLinks.namedLink(this.font, platform, page);
			setTooltip(link, VersionedText.literal(page));
			pageLinks.add(this.addRenderableWidget(link));
		}
		this.noPage = pageLinks.isEmpty() && referencesResolved && ModpackContentType.isPublishable(selected.path());
		int trailing = noPage ? PANE_GAP + this.font.width(VersionedText.text("automodpack.browser.source.noPage"))
				: pageLinks.stream().mapToInt(link -> PANE_GAP + link.getWidth()).sum();
		this.pathLine = truncateToWidth(this.font, selected.path(), Math.max(1, pageWidth() - trailing));
		int pathWidth = this.font.width(pathLine);
		this.pathLeft = this.width / 2 - (pathWidth + trailing) / 2;
		int left = pathLeft + pathWidth + PANE_GAP;
		for (TextLink link : pageLinks) {
			positionWidget(link, left, this.paneTop - 1);
			left += link.getWidth() + PANE_GAP;
		}
	}

	/** The facts line's trailing "sha1 ..." as a text link: it copies the full hash and reports in the facts line. */
	private void addHashLink() {
		ChangeBrowserProjection.FileRow selected = selectedFile();
		String hash = selected == null ? null : selected.writtenHash();
		if (hash == null || feedback != null) return;
		TextLink link = new TextLink(
				this.font, "sha1 " + hash.substring(0, Math.min(12, hash.length())), TextColors.LIGHT_GRAY, false,
				press -> {
					Minecraft.getInstance().keyboardHandler.setClipboard(hash);
					feedback = VersionedText.text("automodpack.browser.hashCopied");
					rebuild();
				});
		setTooltip(link, VersionedText.text("automodpack.browser.copyHashTooltip").append("\n" + hash));
		this.factsLine = truncateToWidth(
				this.font, this.browser.facts() + FACTS_SEPARATOR, Math.max(1, pageWidth() - link.getWidth()));
		int factsWidth = this.font.width(factsLine);
		this.factsLeft = this.width / 2 - (factsWidth + link.getWidth()) / 2;
		positionWidget(link, factsLeft + factsWidth, factsY() - 1);
		this.hashLink = this.addRenderableWidget(link);
	}

	/** The details pane's second line. */
	private int factsY() {
		return this.paneTop + this.font.lineHeight + 2;
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		int contentWidth = pageWidth();
		drawPageHeader(matrices, heading, activeView().description(), 0, mouseX, mouseY);
		if (currentProjection == null || currentProjection.rows().isEmpty()) {
			drawCenteredTextWithShadow(
					matrices, this.font, VersionedText.text("automodpack.browser.empty").withStyle(ChatFormatting.GRAY),
					this.width / 2, browserTop + 24, TextColors.WHITE);
		}
		ChangeBrowserProjection.FileRow selected = selectedFile();
		if (hashLink != null) VersionedControl.setVisible(hashLink, selected != null);
		for (TextLink link : pageLinks) VersionedControl.setVisible(link, selected != null);
		if (selected == null) {
			String hint = VersionedText.str("automodpack.browser.selectHint");
			String line = summaryText == null || summaryText.isEmpty() ? hint : summaryText + " · " + hint;
			drawCenteredTextWithShadow(
					matrices, this.font, VersionedText.literal(truncateToWidth(this.font, line, contentWidth))
							.withStyle(ChatFormatting.GRAY),
					this.width / 2, this.paneTop, TextColors.WHITE);
			drawBusyStatus(matrices, factsY());
		} else {
			// The page links draw themselves right after the path.
			drawTextWithShadow(
					matrices, this.font, VersionedText.literal(pathLine), pathLeft, this.paneTop, TextColors.WHITE);
			if (noPage) {
				drawTextWithShadow(
						matrices, this.font,
						VersionedText.text("automodpack.browser.source.noPage").withStyle(ChatFormatting.RED),
						pathLeft + this.font.width(pathLine) + PANE_GAP, this.paneTop, TextColors.WHITE);
			}
			int factsY = factsY();
			if (feedback != null) {
				drawCenteredTextWithShadow(
						matrices, this.font,
						VersionedText.literal(truncateToWidth(this.font, feedback.getString(), contentWidth))
								.withStyle(ChatFormatting.GREEN),
						this.width / 2, factsY, TextColors.WHITE);
			} else if (hashLink == null) {
				drawCenteredTextWithShadow(
						matrices, this.font,
						VersionedText.literal(truncateToWidth(this.font, this.browser.facts(), contentWidth))
								.withStyle(ChatFormatting.GRAY),
						this.width / 2, factsY, TextColors.WHITE);
			} else {
				// The hash link draws itself right after the facts.
				drawTextWithShadow(
						matrices, this.font, VersionedText.literal(factsLine).withStyle(ChatFormatting.GRAY), factsLeft,
						factsY, TextColors.WHITE);
			}
		}
	}

	@Override
	public void onClose() {
		if (closeOpenMenus()) {
			rebuildBrowser();
			return;
		}
		back();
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
