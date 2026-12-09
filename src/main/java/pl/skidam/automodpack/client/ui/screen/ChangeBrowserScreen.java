package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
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

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.ChangeBrowserWidget;
import pl.skidam.automodpack.client.ui.widget.DropdownWidget;
import pl.skidam.automodpack_core.change.ChangeBrowserProjection;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.net.UriOpener;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** Shared vanilla-style file browser used for catalogues, generation diffs, previews, and the instance timeline. */
public class ChangeBrowserScreen extends WorkspaceScreen {
	private static final Logger LOGGER = LogManager.getLogger(ChangeBrowserScreen.class);

	private static final int LINE_STEP = 10;
	/** Below this page width the search field takes its own row above the three filters. */
	private static final int ONE_ROW_CONTROLS = 400;
	/** A list shorter than one row hands vanilla an empty scissor, which crashes the frame. */
	private static final int MIN_BROWSER_HEIGHT = 20;
	private final InstalledModpackController controller = new InstalledModpackController();
	private final Component heading;
	private final Component description;
	private final List<MutableComponent> preamble;
	private final long downloadBytes;
	private ChangeSet changes;
	private ChangeSet allChanges;
	private Map<String, String> groupNames;
	private final BrowserAction auxiliaryAction;
	private boolean cacheLookupStarted;
	private boolean referencesResolved;
	private String search = "";
	private String selectedContent = "";
	private String selectedGroup;
	private Boolean selectedSource = null;
	private String selectedPath = "";
	private ChangeBrowserWidget browser;
	private DropdownWidget groupDropdown;
	private DropdownWidget contentDropdown;
	private DropdownWidget sourceDropdown;
	private EditBox searchField;
	private int browserTop;
	private int browserBottom;
	private int summaryY;
	private int paneTop;
	private int paneActionsY;
	private ChangeBrowserProjection.Projection currentProjection;
	private String summaryText;
	private final List<AbstractWidget> paneButtons = new ArrayList<>();
	private Set<String> broughtBack = Set.of();
	private Map<String, String> fileLabels = Map.of();
	private BrowserFileAction restoreFile;
	private BrowserFileAction saveFile;
	private boolean showingAll;
	private boolean folderView;
	private boolean fileActionBusy;
	private final Set<String> collapsedFolders = new TreeSet<>();
	private Component feedback;

	public ChangeBrowserScreen(Screen parent, Component heading, Component description, ChangeSet changes,
			Map<String, String> groupNames, BrowserAction auxiliaryAction) {
		this(parent, heading, description, changes, groupNames, auxiliaryAction, List.of(), 0, "");
	}

	/** The preamble is a pre-wrapped text block (for example an entry's full patch notes) drawn between the description and the browser. */
	public ChangeBrowserScreen(Screen parent, Component heading, Component description, ChangeSet changes,
			Map<String, String> groupNames, BrowserAction auxiliaryAction, List<? extends MutableComponent> preamble,
			long downloadBytes, String initialGroup) {
		super(parent, null, heading);
		this.heading = Objects.requireNonNull(heading, "browser heading");
		this.description = Objects.requireNonNull(description, "browser description");
		this.preamble = preamble == null ? List.of() : List.copyOf(preamble);
		this.changes = Objects.requireNonNull(changes, "browser changes");
		this.groupNames = Map.copyOf(groupNames == null ? Map.of() : groupNames);
		this.auxiliaryAction = auxiliaryAction;
		this.downloadBytes = Math.max(0, downloadBytes);
		this.selectedGroup = initialGroup == null ? "" : initialGroup;
	}

	/** Adds the complete file set behind a diff, so the screen can offer Show all files. */
	public ChangeBrowserScreen withAllFiles(ChangeSet allChanges) {
		this.allChanges = allChanges;
		return this;
	}

	/** Marks the paths a silent sync-back put back to the pack version. */
	public ChangeBrowserScreen withBroughtBack(Set<String> paths) {
		this.broughtBack = paths == null ? Set.of() : Set.copyOf(paths);
		return this;
	}

	/** Per-file actions shown in the details rail; null hides the action for callers that do not allow it. */
	public ChangeBrowserScreen withFileActions(BrowserFileAction restoreFile, BrowserFileAction saveFile) {
		this.restoreFile = restoreFile;
		this.saveFile = saveFile;
		return this;
	}

	/** Called by a file action when its work finishes; the message replaces the summary line until the next action. */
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
		int preambleHeight = preamble.isEmpty() ? 0 : preamble.size() * LINE_STEP + 6;
		// Search and the three filters share one row split like a four-button rail; a narrow page stacks them.
		boolean oneRow = panelWidth >= ONE_ROW_CONTROLS;
		int seam = ActionAreaLayout.SEAM;
		int controlWidth = oneRow ? (panelWidth - 3 * seam) / 4 : (panelWidth - 2 * seam) / 3;
		int searchWidth = oneRow ? panelWidth - 3 * (controlWidth + seam) : panelWidth;
		int searchY = PAGE_TOP + preambleHeight;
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
		ActionRow[] rail = buildActionRows();
		this.rail(rail);
		int footerTop = railTop(rail);
		int summaryY = footerTop - this.font.lineHeight - 5;
		// The pane reserves path, facts, and action rail so selection never moves the layout.
		int paneActionsHeight = actionAreaHeight(
				rowsOf(3, ActionAreaLayout.RowKind.AUXILIARY, paneDefinitions(new ArrayList<>())));
		int paneTop = summaryY - 3 - (2 * this.font.lineHeight + 2 + paneActionsHeight);
		this.summaryY = summaryY;
		this.paneTop = paneTop;
		this.browserBottom = Math.max(browserTop + MIN_BROWSER_HEIGHT, paneTop - 4);
		this.paneActionsY = paneTop + 2 * this.font.lineHeight + 2;
		this.contentDropdown = dropdownWidget(controlsLeft, controlsY, controlWidth, 20, VersionedText.literal(""));
		this.groupDropdown = dropdownWidget(
				controlsLeft + seam + controlWidth, controlsY, controlWidth, 20, VersionedText.literal(""));
		this.sourceDropdown = dropdownWidget(
				controlsLeft + (seam + controlWidth) * 2, controlsY, controlWidth, 20, VersionedText.literal(""));
		refreshDropdowns();
		rebuildBrowser();
		addPaneActions(this.paneActionsY);
	}

	private ActionRow[] buildActionRows() {
		List<ActionDefinition> footer = new ArrayList<>();
		footer.add(secondaryAction(VersionedText.text("automodpack.back"), button -> back()));
		if (auxiliaryAction != null) {
			footer.add(
					auxiliaryAction.active()
							? optionalAction(auxiliaryAction.label(), button -> auxiliaryAction.action().accept(this))
							: disabledAction(auxiliaryAction.label()));
		}
		if (allChanges != null) {
			footer.add(
					optionalAction(
							VersionedText.text(
									showingAll ? "automodpack.browser.showChanges"
											: "automodpack.browser.showAllFiles"),
							button -> toggleAllFiles()));
		}
		footer.add(
				optionalAction(
						VersionedText.text(
								folderView ? "automodpack.browser.showFlatList" : "automodpack.browser.showFolders"),
						button -> toggleFolderView()));
		return new ActionRow[]{actionRow(ActionAreaLayout.RowKind.FOOTER, footer.toArray(ActionDefinition[]::new))};
	}

	private void toggleAllFiles() {
		showingAll = !showingAll;
		selectedPath = "";
		rebuild();
	}

	private void toggleFolderView() {
		folderView = !folderView;
		selectedPath = "";
		rebuild();
	}

	private void toggleFolder(String path) {
		if (!collapsedFolders.remove(path)) collapsedFolders.add(path);
		rebuildBrowser();
	}

	private ChangeSet displayedChanges() {
		return showingAll && allChanges != null ? allChanges : changes;
	}

	/** Re-sets every dropdown's label, options and highlight from the current selection and change set. */
	private void refreshDropdowns() {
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
						selectedGroup.isBlank() ? VersionedText.str("automodpack.browser.allGroups")
								: groupName(selectedGroup)),
				groupIds, id -> id.isBlank() ? VersionedText.text("automodpack.browser.allGroups")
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
		return published ? "automodpack.browser.source.published" : "automodpack.browser.source.custom";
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

	/** The selection's fixed details rail: file actions first, then the storefront pages and Copy hash. */
	private void addPaneActions(int topY) {
		for (AbstractWidget button : paneButtons) this.removeWidget(button);
		paneButtons.clear();
		List<Consumer<AbstractWidget>> configure = new ArrayList<>();
		List<ActionDefinition> definitions = paneDefinitions(configure);
		List<AbstractWidget> buttons = addActionAreaAt(
				topY, rowsOf(3, ActionAreaLayout.RowKind.AUXILIARY, definitions));
		for (int index = 0; index < buttons.size(); index++) configure.get(index).accept(buttons.get(index));
		paneButtons.addAll(buttons);
	}

	private List<ActionDefinition> paneDefinitions(List<Consumer<AbstractWidget>> configure) {
		ChangeBrowserProjection.FileRow selected = selectedFile();
		String hash = selected == null ? null : selected.writtenHash();
		String modrinth = platformUrl("modrinth");
		String curseforge = platformUrl("curseforge");
		List<ActionDefinition> definitions = new ArrayList<>();
		if (restoreFile != null) {
			definitions.add(optionalAction(restoreFile.label(), press -> runFileAction(restoreFile)));
			configure.add(button -> fileActionState(button, restoreFile));
		}
		if (saveFile != null) {
			definitions.add(optionalAction(saveFile.label(), press -> runFileAction(saveFile)));
			configure.add(button -> fileActionState(button, saveFile));
		}
		definitions
				.add(optionalAction(VersionedText.text("automodpack.browser.modrinth"), press -> openPage(modrinth)));
		configure.add(button -> button.active = modrinth != null);
		definitions.add(
				optionalAction(VersionedText.text("automodpack.browser.curseforge"), press -> openPage(curseforge)));
		configure.add(button -> button.active = curseforge != null);
		definitions.add(optionalAction(VersionedText.text("automodpack.browser.copyHash"), press -> copyHash()));
		configure.add(button -> {
			button.active = hash != null;
			if (hash != null) {
				setTooltip(button, VersionedText.text("automodpack.browser.copyHashTooltip").append("\n" + hash));
			}
		});
		return definitions;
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
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection.project(
				displayedChanges(),
				folderView ? ChangeBrowserProjection.Mode.TREE : ChangeBrowserProjection.Mode.GROUPED, filter);
		this.currentProjection = folderView ? projection.collapse(collapsedFolders) : projection;
		recomputeSummary();
		if (menuOpen()) return;
		if (this.browser != null) this.removeWidget(this.browser);
		this.browser = new ChangeBrowserWidget(
				this.currentProjection, groupNames, fileLabels, broughtBack, collapsedFolders, referencesResolved,
				this::toggleFolder, this::onFileSelected, this.minecraft, this.width, this.height, browserTop,
				browserBottom);
		this.addRenderableWidget(this.browser);
		this.browser.selectPath(selectedPath);
	}

	/** The totals line under the browser, computed from the cached projection whenever the projection changes. */
	private void recomputeSummary() {
		if (currentProjection == null) {
			this.summaryText = "";
			return;
		}
		String summary = UiFormat
				.plural(
						currentProjection.total().fileCount(), "automodpack.browser.summary",
						UiFormat.formatSize(currentProjection.total().byteCount()))
				.getString();
		if (!currentProjection.effects().isEmpty()) {
			summary += " | " + UiFormat.plural(currentProjection.effects().size(), "automodpack.browser.effectsSummary")
					.getString();
		}
		long custom = currentProjection.files().stream().filter(ChangeBrowserScreen::isUnreferencedJar).count();
		if (custom > 0) summary += " · " + UiFormat.plural(custom, "automodpack.browser.customSummary").getString();
		if (downloadBytes > 0) {
			summary += " · "
					+ VersionedText.str("automodpack.browser.downloadCost", UiFormat.formatSize(downloadBytes));
		}
		this.summaryText = summary;
	}

	private void onFileSelected(ChangeBrowserProjection.FileRow file) {
		selectedPath = file == null ? "" : file.path();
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
		task(
				() -> new ResolvedReferences(
						controller.workspace().withCachedReferences(changes),
						controller.workspace().withCachedReferences(allChanges),
						controller.workspace().fileLabels(writtenHashes)),
				resolved -> {
					referencesResolved = true;
					this.changes = resolved.changes();
					this.allChanges = resolved.allChanges();
					this.fileLabels = resolved.labels();
					// In-place refresh instead of a full screen rebuild, so the search field keeps its content and focus.
					double scrollAmount = this.browser == null ? 0 : this.browser.preservedScrollAmount();
					rebuildBrowser();
					if (this.browser == null) return;
					// Both vanilla setters clamp, so a stale scroll from the smaller old list is safe.
					this.browser.restoreScrollAmount(scrollAmount);
					if (this.currentProjection != null && !menuOpen()) this.browser.selectPath(selectedPath);
					addPaneActions(this.paneActionsY);
				}, error -> {
					LOGGER.warn("Failed to resolve change references; showing the browser without them", error);
					referencesResolved = true;
					rebuildBrowser();
				});
	}

	private record ResolvedReferences(ChangeSet changes, ChangeSet allChanges, Map<String, String> labels) {}

	/** The written hash of every change, by logical path; the one walk the label lookup and the reference rewrite share. */
	private Map<String, String> writtenHashes() {
		Map<String, String> hashes = new HashMap<>();
		if (changes != null) collectHashes(changes, hashes);
		if (allChanges != null) collectHashes(allChanges, hashes);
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

	/** The selected file's first cached page URL for the platform, or null when it has none. */
	private String platformUrl(String platform) {
		if (selectedPath == null || selectedPath.isBlank()) return null;
		return displayedChanges().changes()
				.stream()
				.filter(change -> change.logicalPath().equals(selectedPath))
				.flatMap(change -> change.occurrences().stream())
				.flatMap(occurrence -> occurrence.references().stream())
				.filter(reference -> ChangeBrowserWidget.platform(reference).equals(platform))
				.findFirst()
				.orElse(null);
	}

	private void openPage(String url) {
		if (url != null) UriOpener.openUri(url);
	}

	private void copyHash() {
		ChangeBrowserProjection.FileRow selected = selectedFile();
		String hash = selected == null ? null : selected.writtenHash();
		if (hash != null) Minecraft.getInstance().keyboardHandler.setClipboard(hash);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		int contentWidth = pageWidth();
		drawPageHeader(matrices, heading, description, 0, mouseX, mouseY);
		int preambleY = PAGE_TOP;
		for (MutableComponent line : preamble) {
			drawCenteredTextWithShadow(matrices, this.font, line, this.width / 2, preambleY, TextColors.WHITE);
			preambleY += LINE_STEP;
		}
		String summary;
		if (feedback != null) {
			summary = feedback.getString();
		} else {
			summary = summaryText == null ? "" : summaryText;
		}
		drawCenteredTextWithShadow(
				matrices, this.font,
				VersionedText.literal(truncateToWidth(this.font, summary, contentWidth))
						.withStyle(feedback != null ? ChatFormatting.GREEN : ChatFormatting.GRAY),
				this.width / 2, this.summaryY, TextColors.WHITE);
		if (currentProjection == null || currentProjection.rows().isEmpty()) {
			drawCenteredTextWithShadow(
					matrices, this.font, VersionedText.text("automodpack.browser.empty").withStyle(ChatFormatting.GRAY),
					this.width / 2, browserTop + 24, TextColors.WHITE);
		}
		ChangeBrowserProjection.FileRow selected = selectedFile();
		if (selected == null) {
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.text("automodpack.browser.selectHint").withStyle(ChatFormatting.GRAY), this.width / 2,
					this.paneTop, TextColors.WHITE);
		} else {
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.literal(truncateToWidth(this.font, selected.path(), contentWidth))
							.withStyle(ChatFormatting.WHITE),
					this.width / 2, this.paneTop, TextColors.WHITE);
			String facts = this.browser.facts();
			String hash = selected.writtenHash();
			if (hash != null) facts += " · sha1 " + hash.substring(0, Math.min(12, hash.length()));
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.literal(truncateToWidth(this.font, facts, contentWidth))
							.withStyle(ChatFormatting.GRAY),
					this.width / 2, this.paneTop + this.font.lineHeight, TextColors.WHITE);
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

	public record BrowserAction(Component label, Consumer<Screen> action, boolean active) {
		public BrowserAction {
			label = Objects.requireNonNull(label, "browser action");
			action = Objects.requireNonNull(action, "browser action");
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
