package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.ChangeBrowserWidget;
import pl.skidam.automodpack.client.ui.widget.DropdownWidget;
import pl.skidam.automodpack_core.change.ChangeBrowserProjection;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.change.PlatformReferences;
import pl.skidam.automodpack_core.loader.FileInspection;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.ActionAreaLayout;
import pl.skidam.automodpack_core.utils.JarUtils;
import pl.skidam.automodpack_core.utils.UriOpener;

/** Shared vanilla-style file browser used for catalogues, generation diffs, previews, and the instance timeline. */
public class ChangeBrowserScreen extends VersionedScreen {
	private static final int PANEL_WIDTH = 600;
	private static final int GAP = 6;
	private static final int LINE_STEP = 10;
	private final Screen parent;
	private final Component heading;
	private final Component description;
	private final List<MutableComponent> preamble;
	private final long downloadBytes;
	private ChangeSet changes;
	private ChangeSet allChanges;
	private Map<String, String> groupNames;
	private final BrowserAction auxiliaryAction;
	private boolean closed;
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
	private final List<Button> paneButtons = new ArrayList<>();
	private Set<String> broughtBack = Set.of();
	private Map<String, String> fileLabels = Map.of();
	private BrowserFileAction restoreFile;
	private BrowserFileAction saveFile;
	private boolean showingAll;
	private boolean folderView;
	private boolean fileActionBusy;
	private final Set<String> collapsedFolders = new TreeSet<>();
	private Component feedback;

	public ChangeBrowserScreen(Screen parent, Component heading, Component description, ChangeSet changes, Map<String, String> groupNames) {
		this(parent, heading, description, changes, groupNames, null, List.of(), 0, "");
	}

	public ChangeBrowserScreen(Screen parent, Component heading, Component description, ChangeSet changes, Map<String, String> groupNames, BrowserAction auxiliaryAction) {
		this(parent, heading, description, changes, groupNames, auxiliaryAction, List.of(), 0, "");
	}

	/** The preamble is a pre-wrapped text block (for example an entry's full patch notes) drawn between the description and the browser. */
	public ChangeBrowserScreen(Screen parent, Component heading, Component description, ChangeSet changes, Map<String, String> groupNames, BrowserAction auxiliaryAction, List<? extends MutableComponent> preamble,
			long downloadBytes, String initialGroup) {
		super(heading);
		this.parent = parent;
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
		int panelLeft = panelLeft(PANEL_WIDTH);
		int panelWidth = panelWidth(PANEL_WIDTH);
		int preambleHeight = preamble.isEmpty() ? 0 : preamble.size() * LINE_STEP + 6;
		boolean narrow = panelWidth < 500;
		int searchWidth = narrow ? panelWidth : 280;
		int searchY = 35 + preambleHeight;
		int controlsY = (narrow ? 59 : 35) + preambleHeight;
		int controlsLeft = narrow ? panelLeft : panelLeft + searchWidth + GAP;
		int controlCount = 3;
		int controlWidth = Math.max(1, (panelWidth - (narrow ? GAP * controlCount : searchWidth + GAP * (controlCount + 1))) / controlCount);
		this.browserTop = (narrow ? 83 : 59) + preambleHeight;
		this.searchField = fieldWidget(panelLeft, searchY, searchWidth, VersionedText.text("automodpack.browser.search"), null, Integer.MAX_VALUE);
		this.searchField.setValue(search);
		String searchHint = VersionedText.str("automodpack.browser.search");
		this.searchField.setSuggestion(search.isEmpty() ? searchHint : "");
		this.searchField.setResponder(value -> {
			search = value;
			searchField.setSuggestion(value.isEmpty() ? searchHint : "");
			rebuildBrowser();
		});
		List<ActionRow> actionRows = buildActionRows();
		List<AbstractWidget> actionButtons = this.addActionArea(ActionAreaLayout.FOOTER_RAIL, this.height - 28, actionRows.toArray(ActionRow[]::new));
		if (auxiliaryAction != null) actionButtons.get(actionButtons.size() - (allChanges == null ? 1 : 2)).active = auxiliaryAction.active();
		int footerTop = actionAreaTop(ActionAreaLayout.FOOTER_RAIL, this.height - 28, actionRows.toArray(ActionRow[]::new));
		int summaryY = footerTop - this.font.lineHeight - 5;
		// The pane reserves path, facts, and action rail so selection never moves the layout.
		int paneTop = summaryY - 3 - (2 * this.font.lineHeight + 2 + ActionAreaLayout.BUTTON_HEIGHT);
		this.summaryY = summaryY;
		this.paneTop = paneTop;
		this.browserBottom = paneTop - 4;
		this.paneActionsY = paneTop + 2 * this.font.lineHeight + 2;
		this.contentDropdown = dropdownWidget(controlsLeft, controlsY, controlWidth, 20, VersionedText.literal(""));
		this.groupDropdown = dropdownWidget(controlsLeft + GAP + controlWidth, controlsY, controlWidth, 20, VersionedText.literal(""));
		this.sourceDropdown = dropdownWidget(controlsLeft + (GAP + controlWidth) * 2, controlsY, controlWidth, 20, VersionedText.literal(""));
		refreshDropdowns();
		rebuildBrowser();
		addPaneActions(this.paneActionsY);
	}

	private List<ActionRow> buildActionRows() {
		List<ActionDefinition> footer = new ArrayList<>();
		footer.add(secondaryAction(VersionedText.text("automodpack.back"), button -> back()));
		if (auxiliaryAction != null) footer.add(optionalAction(auxiliaryAction.label(), button -> auxiliaryAction.action().accept(this)));
		if (allChanges != null) footer.add(optionalAction(VersionedText.text(showingAll ? "automodpack.browser.showChanges" : "automodpack.browser.showAllFiles"), button -> toggleAllFiles()));
		footer.add(optionalAction(VersionedText.text(folderView ? "automodpack.browser.showFlatList" : "automodpack.browser.showFolders"), button -> toggleFolderView()));
		return List.of(actionRow(ActionAreaLayout.RowKind.FOOTER, footer.toArray(ActionDefinition[]::new)));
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
		if (contentDropdown != null) {
			contentDropdown.setMessage(VersionedText.text("automodpack.browser.contentFilter",
					selectedContent.isBlank() ? VersionedText.str("automodpack.browser.all") : VersionedText.str("automodpack.browser.content." + selectedContent)));
			List<String> ids = new ArrayList<>();
			ids.add("");
			ids.addAll(contentKinds());
			List<Component> options = new ArrayList<>(ids.size());
			for (String id : ids)
				options.add(id.isBlank() ? VersionedText.text("automodpack.browser.all") : VersionedText.text("automodpack.browser.content." + id));
			contentDropdown.setOptions(options, Math.max(0, ids.indexOf(selectedContent)), browserBottom, index -> pickContent(ids.get(index)));
		}
		if (groupDropdown != null) {
			groupDropdown.active = !groupIds().isEmpty();
			groupDropdown.setMessage(VersionedText.text("automodpack.browser.groupFilter",
					selectedGroup.isBlank() ? VersionedText.str("automodpack.browser.allGroups") : groupName(selectedGroup)));
			List<String> optionIds = new ArrayList<>();
			optionIds.add("");
			List<String> ids = new ArrayList<>(groupIds());
			ids.sort(Comparator.comparing(this::groupName, String.CASE_INSENSITIVE_ORDER));
			optionIds.addAll(ids);
			List<Component> options = new ArrayList<>(optionIds.size());
			for (String optionId : optionIds)
				options.add(optionId.isBlank() ? VersionedText.text("automodpack.browser.allGroups") : VersionedText.literal(groupName(optionId)));
			groupDropdown.setOptions(options, Math.max(0, optionIds.indexOf(selectedGroup)), browserBottom, index -> pickGroup(optionIds.get(index)));
		}
		if (sourceDropdown != null) {
			sourceDropdown.setMessage(VersionedText.text("automodpack.browser.sourceFilter",
					selectedSource == null
							? VersionedText.str("automodpack.browser.all")
							: VersionedText.str(selectedSource.booleanValue() ? "automodpack.browser.source.published" : "automodpack.browser.source.custom")));
			List<Boolean> ids = Arrays.asList(null, Boolean.TRUE, Boolean.FALSE);
			sourceDropdown.setOptions(List.of(
					VersionedText.text("automodpack.browser.all"),
					VersionedText.text("automodpack.browser.source.published"),
					VersionedText.text("automodpack.browser.source.custom")), selectedSource == null ? 0 : selectedSource.booleanValue() ? 1 : 2, browserBottom, index -> pickSource(ids.get(index)));
		}
	}

	/** The selection's fixed details rail: file actions first, then the storefront pages and Copy hash. */
	private void addPaneActions(int topY) {
		for (Button button : paneButtons) this.removeWidget(button);
		paneButtons.clear();
		ChangeBrowserProjection.FileRow selected = selectedFile();
		String hash = selected == null ? null : selected.writtenHash();
		List<ActionAreaLayout.Action> geometry = new ArrayList<>();
		if (restoreFile != null) geometry.add(new ActionAreaLayout.Action("restore", ActionAreaLayout.Role.OPTIONAL));
		if (saveFile != null) geometry.add(new ActionAreaLayout.Action("save", ActionAreaLayout.Role.OPTIONAL));
		geometry.add(new ActionAreaLayout.Action("modrinth", ActionAreaLayout.Role.OPTIONAL));
		geometry.add(new ActionAreaLayout.Action("curseforge", ActionAreaLayout.Role.OPTIONAL));
		geometry.add(new ActionAreaLayout.Action("hash", ActionAreaLayout.Role.OPTIONAL));
		ActionAreaLayout.Layout layout = ActionAreaLayout.fromTop(panelLeft(PANEL_WIDTH), topY, panelWidth(PANEL_WIDTH), ActionAreaLayout.GAP,
				List.of(new ActionAreaLayout.Row(ActionAreaLayout.RowKind.AUXILIARY, geometry)));
		for (ActionAreaLayout.Placement placement : layout.placements()) {
			Button button = switch (placement.id()) {
				case "restore" -> fileActionButton(placement, restoreFile);
				case "save" -> fileActionButton(placement, saveFile);
				case "modrinth" ->
					buttonWidget(placement.x(), placement.y(), placement.width(), placement.height(), VersionedText.text("automodpack.browser.modrinth"), press -> openPage(platformUrl("modrinth")));
				case "curseforge" ->
					buttonWidget(placement.x(), placement.y(), placement.width(), placement.height(), VersionedText.text("automodpack.browser.curseforge"), press -> openPage(platformUrl("curseforge")));
				default -> buttonWidget(placement.x(), placement.y(), placement.width(), placement.height(), VersionedText.text("automodpack.browser.copyHash"), press -> copyHash());
			};
			if (placement.id().equals("modrinth") || placement.id().equals("curseforge")) button.active = platformUrl(placement.id()) != null;
			if (placement.id().equals("hash")) {
				button.active = hash != null;
				if (hash != null) setTooltip(button, VersionedText.text("automodpack.browser.copyHashTooltip").append("\n" + hash));
			}
			paneButtons.add(button);
			this.addRenderableWidget(button);
		}
	}

	private Button fileActionButton(ActionAreaLayout.Placement placement, BrowserFileAction action) {
		Button button = buttonWidget(placement.x(), placement.y(), placement.width(), placement.height(), action.label(), press -> runFileAction(action));
		ChangeBrowserProjection.FileRow selected = selectedFile();
		button.active = selected != null && !fileActionBusy && action.enabled().test(selected.path());
		if (selected == null) setTooltip(button, VersionedText.text("automodpack.browser.selectHint"));
		else if (!action.enabled().test(selected.path()) && action.disabledReason() != null) setTooltip(button, action.disabledReason().apply(selected.path()));
		return button;
	}

	private void runFileAction(BrowserFileAction action) {
		ChangeBrowserProjection.FileRow selected = selectedFile();
		if (selected == null || fileActionBusy || !action.enabled().test(selected.path())) return;
		fileActionBusy = true;
		action.action().accept(selected.path());
		rebuild();
	}

	private ChangeBrowserProjection.FileRow selectedFile() {
		return menuOpen() || this.browser == null ? null : this.browser.selectedFile();
	}

	private void rebuildBrowser() {
		if (this.minecraft == null) return;
		ChangeBrowserProjection.Filter filter = new ChangeBrowserProjection.Filter(search,
				selectedContent.isBlank() ? Set.of() : Set.of(selectedContent), selectedGroup.isBlank() ? Set.of() : Set.of(selectedGroup), selectedSource);
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection.project(displayedChanges(), folderView ? ChangeBrowserProjection.Mode.TREE : ChangeBrowserProjection.Mode.GROUPED,
				filter);
		this.currentProjection = folderView ? projection.collapse(collapsedFolders) : projection;
		recomputeSummary();
		if (menuOpen()) return;
		if (this.browser != null) this.removeWidget(this.browser);
		this.browser = new ChangeBrowserWidget(this.currentProjection, groupNames, fileLabels, broughtBack, collapsedFolders, referencesResolved, this::toggleFolder,
				this::onFileSelected, this.minecraft, this.width, this.height, browserTop, browserBottom);
		this.addRenderableWidget(this.browser);
		this.browser.selectPath(selectedPath);
	}

	/** The totals line under the browser, computed from the cached projection whenever the projection changes. */
	private void recomputeSummary() {
		if (currentProjection == null) {
			this.summaryText = "";
			return;
		}
		String summary = UiFormat.plural(currentProjection.total().fileCount(), "automodpack.browser.summary", UiFormat.formatSize(currentProjection.total().byteCount())).getString();
		if (!currentProjection.effects().isEmpty()) summary += " | " + UiFormat.plural(currentProjection.effects().size(), "automodpack.browser.effectsSummary").getString();
		long custom = currentProjection.files().stream().filter(ChangeBrowserScreen::isUnreferencedJar).count();
		if (custom > 0) summary += " · " + UiFormat.plural(custom, "automodpack.browser.customSummary").getString();
		if (downloadBytes > 0) summary += " · " + VersionedText.str("automodpack.browser.downloadCost", UiFormat.formatSize(downloadBytes));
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
		Set<String> values = new TreeSet<>();
		for (ChangeSet.Change change : displayedChanges().changes()) for (ChangeSet.Occurrence occurrence : change.occurrences()) values.add(occurrence.contentKind());
		return List.copyOf(values);
	}

	private List<String> groupIds() {
		Set<String> values = new TreeSet<>();
		for (ChangeSet.Change change : displayedChanges().changes()) for (ChangeSet.Occurrence occurrence : change.occurrences()) values.addAll(occurrence.featureIds());
		return List.copyOf(values);
	}

	private String groupName(String groupId) {
		String name = groupNames.get(groupId);
		return name == null || name.isBlank() ? VersionedText.str("automodpack.browser.unknownGroup") : name;
	}

	private void resolveCachedReferences() {
		if (cacheLookupStarted) return;
		cacheLookupStarted = true;
		if (!hasAnyHash()) {
			referencesResolved = true;
			return;
		}
		ScreenManager.background(() -> {
			ClientStorage storage = ClientStorage.open(GameDirectory.current());
			try (PlatformCache platform = PlatformCache.open(storage.platformCacheFile());
					ModFileCache mods = ModFileCache.open(storage.modCacheFile())) {
				ChangeSet referenced = PlatformReferences.withCachedReferences(changes, platform);
				ChangeSet referencedAll = allChanges == null ? null : PlatformReferences.withCachedReferences(allChanges, platform);
				Map<String, String> labels = resolveFileLabels(referenced, referencedAll, storage, mods, platform);
				this.minecraft.execute(() -> {
					referencesResolved = true;
					if (closed) return;
					this.changes = referenced;
					this.allChanges = referencedAll;
					this.fileLabels = labels;
					// In-place refresh instead of a full screen rebuild, so the search field keeps its content and focus.
					double scrollAmount = this.browser == null ? 0 : this.browser.preservedScrollAmount();
					rebuildBrowser();
					if (this.browser == null) return;
					// Both vanilla setters clamp, so a stale scroll from the smaller old list is safe.
					this.browser.restoreScrollAmount(scrollAmount);
					if (this.currentProjection != null && !menuOpen()) this.browser.selectPath(selectedPath);
					addPaneActions(this.paneActionsY);
				});
			} catch (Exception e) {
				this.minecraft.execute(() -> {
					if (!closed) {
						referencesResolved = true;
						rebuildBrowser();
					}
				});
			}
		});
	}

	private static Map<String, String> resolveFileLabels(ChangeSet changes, ChangeSet allChanges, ClientStorage storage, ModFileCache mods, PlatformCache platform) {
		Set<String> hashes = new HashSet<>();
		if (changes != null) collectHashes(changes, hashes);
		if (allChanges != null) collectHashes(allChanges, hashes);
		if (hashes.isEmpty()) return Map.of();
		Map<String, PlatformCache.Record> records = platform.getAll(hashes);
		Map<String, String> labels = new HashMap<>();
		if (changes != null) collectLabels(changes, storage, mods, records, labels);
		if (allChanges != null) collectLabels(allChanges, storage, mods, records, labels);
		return Map.copyOf(labels);
	}

	private static void collectHashes(ChangeSet changes, Set<String> hashes) {
		for (ChangeSet.Change change : changes.changes()) {
			if (!JarUtils.hasJarExtension(change.logicalPath())) continue;
			String hash = writtenHash(change);
			if (hash != null) hashes.add(hash);
		}
	}

	private static void collectLabels(ChangeSet changes, ClientStorage storage, ModFileCache mods, Map<String, PlatformCache.Record> records, Map<String, String> labels) {
		for (ChangeSet.Change change : changes.changes()) {
			if (!JarUtils.hasJarExtension(change.logicalPath())) continue;
			String hash = writtenHash(change);
			if (hash == null) continue;
			String label = modLabel(mods.getCachedInspectionOrNull(hash, storage.gamePath(change.logicalPath())));
			if (label == null) label = storefrontLabel(records.get(hash));
			if (label != null) labels.putIfAbsent(change.logicalPath(), label);
		}
	}

	private static String writtenHash(ChangeSet.Change change) {
		for (ChangeSet.Occurrence occurrence : change.occurrences())
			if (occurrence.afterHash() != null) return occurrence.afterHash();
		for (ChangeSet.Occurrence occurrence : change.occurrences())
			if (occurrence.beforeHash() != null) return occurrence.beforeHash();
		return null;
	}

	private static String modLabel(FileInspection.Inspection inspection) {
		if (inspection == null || inspection.metadata() == null) return null;
		FileInspection.Mod mod = inspection.metadata();
		String name = mod.id();
		if (name == null || name.isBlank()) name = mod.IDs().stream().filter(id -> id != null && !id.isBlank()).findFirst().orElse(null);
		String version = mod.version();
		if (name == null || name.isBlank()) return version == null || version.isBlank() ? null : version;
		return version == null || version.isBlank() ? name : name + " " + version;
	}

	private static String storefrontLabel(PlatformCache.Record record) {
		if (record == null) return null;
		String fileName = record.modrinth() != null ? record.modrinth().fileName() : record.curseforge() != null ? record.curseforge().fileName() : null;
		if (fileName != null && !fileName.isBlank()) return stripJar(fileName);
		String version = record.modrinth() != null ? record.modrinth().fileVersion() : record.curseforge() != null ? record.curseforge().fileVersion() : null;
		return version == null || version.isBlank() ? null : version;
	}

	private static String stripJar(String fileName) {
		return fileName.toLowerCase(Locale.ROOT).endsWith(".jar") ? fileName.substring(0, fileName.length() - 4) : fileName;
	}

	private boolean hasAnyHash() {
		return hasAnyHash(changes) || allChanges != null && hasAnyHash(allChanges);
	}

	private static boolean hasAnyHash(ChangeSet changes) {
		for (ChangeSet.Change change : changes.changes())
			for (ChangeSet.Occurrence occurrence : change.occurrences())
				if (occurrence.beforeHash() != null || occurrence.afterHash() != null) return true;
		return false;
	}

	/** A jar whose every occurrence lacks a platform reference: no Modrinth or CurseForge page is recorded for it. */
	private static boolean isUnreferencedJar(ChangeBrowserProjection.FileRow file) {
		if (!JarUtils.hasJarExtension(file.path())) return false;
		for (ChangeSet.Occurrence occurrence : file.occurrences()) if (!occurrence.references().isEmpty()) return false;
		return true;
	}

	/** The selected file's first cached page URL for the platform, or null when it has none. */
	private String platformUrl(String platform) {
		if (selectedPath == null || selectedPath.isBlank()) return null;
		for (ChangeSet.Change change : displayedChanges().changes()) {
			if (!change.logicalPath().equals(selectedPath)) continue;
			for (ChangeSet.Occurrence occurrence : change.occurrences())
				for (String reference : occurrence.references())
					if (ChangeBrowserWidget.platform(reference).equals(platform)) return reference;
		}
		return null;
	}

	private void openPage(String url) {
		if (url != null) UriOpener.openUri(url);
	}

	private void copyHash() {
		ChangeBrowserProjection.FileRow selected = selectedFile();
		String hash = selected == null ? null : selected.writtenHash();
		if (hash != null) Minecraft.getInstance().keyboardHandler.setClipboard(hash);
	}

	private void back() {
		ScreenImpl.setScreen(parent);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		int contentWidth = panelWidth(PANEL_WIDTH);
		drawCenteredTextWithShadow(matrices, this.font, VersionedText.literal(truncateToWidth(this.font, heading.getString(), contentWidth)).withStyle(ChatFormatting.BOLD), this.width / 2, 8, TextColors.WHITE);
		drawCenteredTextWithShadow(matrices, this.font, VersionedText.literal(truncateToWidth(this.font, description.getString(), contentWidth)).withStyle(ChatFormatting.GRAY), this.width / 2, 21, TextColors.WHITE);
		int preambleY = 34;
		for (MutableComponent line : preamble) {
			drawCenteredTextWithShadow(matrices, this.font, line, this.width / 2, preambleY, TextColors.WHITE);
			preambleY += LINE_STEP;
		}
		String summary = feedback != null ? feedback.getString() : summaryText == null ? "" : summaryText;
		drawCenteredTextWithShadow(matrices, this.font, VersionedText.literal(truncateToWidth(this.font, summary, contentWidth)).withStyle(feedback != null ? ChatFormatting.GREEN : ChatFormatting.GRAY),
				this.width / 2, this.summaryY, TextColors.WHITE);
		if (currentProjection == null || currentProjection.rows().isEmpty())
			drawCenteredTextWithShadow(matrices, this.font, VersionedText.text("automodpack.browser.empty").withStyle(ChatFormatting.GRAY), this.width / 2, browserTop + 24, TextColors.WHITE);
		ChangeBrowserProjection.FileRow selected = selectedFile();
		if (selected == null) drawCenteredTextWithShadow(matrices, this.font, VersionedText.text("automodpack.browser.selectHint").withStyle(ChatFormatting.GRAY), this.width / 2, this.paneTop, TextColors.WHITE);
		else {
			drawCenteredTextWithShadow(matrices, this.font, VersionedText.literal(truncateToWidth(this.font, selected.path(), contentWidth)).withStyle(ChatFormatting.WHITE), this.width / 2, this.paneTop,
					TextColors.WHITE);
			String facts = this.browser.facts();
			String hash = selected.writtenHash();
			if (hash != null) facts += " · sha1 " + hash.substring(0, Math.min(12, hash.length()));
			drawCenteredTextWithShadow(matrices, this.font, VersionedText.literal(truncateToWidth(this.font, facts, contentWidth)).withStyle(ChatFormatting.GRAY), this.width / 2, this.paneTop + this.font.lineHeight,
					TextColors.WHITE);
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

	@Override
	public void removed() {
		closed = true;
		super.removed();
	}

	public record BrowserAction(Component label, Consumer<Screen> action, boolean active) {
		public BrowserAction {
			label = Objects.requireNonNull(label, "browser action");
			action = Objects.requireNonNull(action, "browser action");
		}
	}

	/** One per-file rail action: its label, when it applies, why it does not, and the work it starts. */
	public record BrowserFileAction(Component label, Predicate<String> enabled, Function<String, Component> disabledReason, Consumer<String> action) {
		public BrowserFileAction {
			label = Objects.requireNonNull(label, "file action label");
			enabled = Objects.requireNonNull(enabled, "file action predicate");
			action = Objects.requireNonNull(action, "file action");
		}
	}
}
