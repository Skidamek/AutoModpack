package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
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
import pl.skidam.automodpack.client.ui.widget.DropdownWidget;
import pl.skidam.automodpack.client.ui.widget.GroupSelectionList;
import pl.skidam.automodpack.client.ui.widget.GroupSelectionList.Item;
import pl.skidam.automodpack.client.ui.widget.GroupSelectionList.Kind;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupSelection;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionSummary;
import pl.skidam.automodpack_core.modpack.group.SelectionResolutionException;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.SourceAvailability;

/** Group picker: cards under category headers, with radio buttons for exclusive categories. Selection math is in {@link SelectedModpackTarget}, submission in {@link Session}. */
public class GroupSelectionScreen extends VersionedScreen {
	private static final int STATUS_Y = GroupCards.SUMMARY_Y + LINE_HEIGHT + 2;
	private static final int ACCENT_SELECTED = 0xFF55FF55;
	private static final int ACCENT_ERROR = 0xFFFF5555;

	@FunctionalInterface
	private interface Submit {
		void accept(SelectionIntent intent, Runnable release);
	}

	/** What a save does and where the selection came from; {@code newGroups} are the ones the player has yet to look at. */
	private record Session(
			SelectionIntent initialSelection,
			String origin,
			Set<String> newGroups,
			BooleanSupplier cancelled,
			Supplier<SourceAvailability> sources,
			Submit submit,
			Consumer<String> groupSeen,
			Runnable cancel) {}

	private static Submit previewSubmit(Consumer<SelectionIntent> selectionAction) {
		return (intent, release) -> {
			try {
				selectionAction.accept(intent);
			} catch (RuntimeException e) {
				release.run();
				ScreenManager.failure(
						FailureRequest.of(
								e, "automodpack.error.update", FailureCategory.UPDATE,
								FailureDestination.CURRENT_SCREEN, null));
			}
		};
	}

	private final Screen parent;
	private final GroupManifest manifest;
	private final String modpackName;
	private final Map<String, GroupManifest.Group> groups;
	private final String origin;
	private final Session session;
	/** Whether saving leads to a preview, which then also takes an unchanged selection. */
	private final boolean preview;
	private final SelectionIntent initialSelection;
	private final ClientPlatform detectedPlatform;

	private SelectionIntent draft;
	private GroupSelection resolution;
	private GroupSelectionSummary summary;
	private String resolutionError = "";
	private String notice = "";

	private boolean submitting;
	private boolean leaving;
	private GroupSelectionList groupList;
	private double scrollAmount;
	private DropdownWidget platformDropdown;
	private final Set<String> unseenGroups;

	public static GroupSelectionScreen forReview(
			Screen parent,
			SelectedModpackTarget target,
			String origin,
			Set<String> newGroups,
			ReviewConsent actions,
			Consumer<SelectionIntent> selectionAction) {
		Objects.requireNonNull(target, "target");
		Objects.requireNonNull(selectionAction, "selectionAction");
		Session session = new Session(
				target.selection().intent(), origin, newGroups,
				() -> actions != null && actions.reviewClosed().getAsBoolean(),
				() -> actions == null ? null : actions.sourceAvailability().get(), previewSubmit(selectionAction),
				groupId -> {}, () -> {});
		return new GroupSelectionScreen(parent, target.manifest(), session, true);
	}

	public static GroupSelectionScreen repair(
			Screen parent,
			GroupManifest manifest,
			SelectionIntent savedSelection,
			Consumer<SelectionIntent> selectionAction,
			Runnable cancelAction) {
		Objects.requireNonNull(selectionAction, "selectionAction");
		Session session = new Session(
				savedSelection, "", Set.of(), () -> false, () -> null, previewSubmit(selectionAction), groupId -> {},
				cancelAction);
		return new GroupSelectionScreen(parent, manifest, session, true);
	}

	static GroupSelectionScreen forInstalled(
			Screen parent,
			InstalledModpackController controller,
			PackDocument record,
			SelectionIntent savedSelection,
			String origin,
			Set<String> newGroups) {
		Objects.requireNonNull(controller, "controller");
		Objects.requireNonNull(record, "record");
		GroupManifest manifest = record.manifest();
		Session session = new Session(
				savedSelection, origin, newGroups, () -> false, () -> null,
				(intent, release) -> controller.switchSelection(record, intent, manifest.modpackName(), release),
				groupId -> controller.workspace().markGroupSeen(manifest.modpackId(), groupId), () -> {});
		return new GroupSelectionScreen(parent, manifest, session, false);
	}

	private GroupSelectionScreen(Screen parent, GroupManifest manifest, Session session, boolean preview) {
		super(VersionedText.text("automodpack.selection.title"));
		this.parent = parent;
		this.manifest = Objects.requireNonNull(manifest, "manifest");
		this.session = Objects.requireNonNull(session, "session");
		this.preview = preview;
		this.unseenGroups = new HashSet<>(session.newGroups());
		this.modpackName = manifest.modpackName();
		this.groups = manifest.groups();
		this.origin = Objects.requireNonNullElse(session.origin(), "");
		this.detectedPlatform = ClientPlatform.current();
		this.initialSelection = Objects.requireNonNullElse(session.initialSelection(), SelectionIntent.DEFAULTS);
		this.draft = initialSelection;
		try {
			useSelection(SelectedModpackTarget.resolve(manifest, draft, effectivePlatform()));
		} catch (SelectionResolutionException e) {
			useSelection(
					Objects.requireNonNull(e.selection(), "Invalid selection did not include a partial resolution"));
			this.resolutionError = VersionedText.str("automodpack.selection.savedInvalid");
		}
	}

	@Override
	protected void init() {
		if (this.groupList != null) this.scrollAmount = this.groupList.preservedScrollAmount();
		super.init();

		int actionY = this.height - 28;
		ActionRow footer = row(
				action("automodpack.back", this::back), action("automodpack.selection.reset", this::resetToDefaults),
				action(preview ? "automodpack.selection.preview" : "automodpack.selection.save", this::save));
		List<AbstractWidget> actionButtons = this.addActionArea(actionY, footer);
		actionButtons.get(1).active = !submitting && !draft.isDefaults();
		AbstractWidget save = actionButtons.get(2);
		save.active = canSave();
		if (!preview && !submitting && resolutionError.isEmpty() && !save.active) {
			setTooltip(save, VersionedText.text("automodpack.selection.noChanges"));
		}

		int listBottom = actionAreaTop(actionY, footer) - GroupCards.LIST_FOOTER_GAP;
		this.groupList = this.addRenderableWidget(
				new GroupSelectionList(
						this.minecraft, this.width, this.height, pageWidth(), GroupCards.LIST_TOP, listBottom,
						listItems(), this::onListToggle, this::onListInspect, this::onCategoryReset,
						this::onGroupSeen));
		if (this.scrollAmount > 0) this.groupList.restoreScrollAmount(this.scrollAmount);

		this.platformDropdown = null;
		if (manifest.hasDeclaredPlatforms()) {
			String platformLabel = VersionedText
					.str("automodpack.selection.platformButton", GroupCards.platformName(effectivePlatform()));
			int platformButtonWidth = Math.max(90, Math.min(160, this.font.width(platformLabel) + 26));
			this.platformDropdown = dropdownWidget(
					pageLeft() + pageWidth() - platformButtonWidth, PAGE_TOP, platformButtonWidth, 20,
					VersionedText.literal(platformLabel));
			setTooltip(this.platformDropdown, VersionedText.text("automodpack.selection.platformTooltip"));
			List<ClientPlatform> choices = platformChoices();
			int selected = choices.indexOf(effectivePlatform());
			if (selected < 0 && detectedPlatform != null) selected = choices.indexOf(detectedPlatform);
			this.platformDropdown.setOptions(
					platformOptions(choices), Math.max(0, selected), listBottom,
					index -> pickPlatform(choices.get(index)));
			this.platformDropdown.active = !submitting;
		}
	}

	private List<ClientPlatform> platformChoices() {
		List<ClientPlatform> choices = new ArrayList<>(ClientPlatform.builtIns());
		for (ClientPlatform platform : manifest.declaredPlatforms()) {
			if (!choices.contains(platform)) choices.add(platform);
		}
		return choices;
	}

	private List<Component> platformOptions(List<ClientPlatform> choices) {
		List<Component> options = new ArrayList<>(choices.size());
		for (ClientPlatform platform : choices) {
			options.add(
					platform.equals(detectedPlatform)
							? VersionedText
									.text("automodpack.selection.platformDetected", GroupCards.platformName(platform))
							: VersionedText.literal(GroupCards.platformName(platform)));
		}
		return options;
	}

	private List<Item> listItems() {
		List<String> included = groups.keySet()
				.stream()
				.filter(id -> !groups.get(id).selection().choosable() && resolution.selectedGroups().contains(id))
				.toList();
		return GroupCards.sections(manifest, included, this::categoryHeaderItem, (categoryId, groupIds) -> {
			GroupManifest.Category category = manifest.categories().get(categoryId);
			List<Item> items = new ArrayList<>();
			if (category != null && category.pick() == CategoryPickMode.AT_MOST_ONE) {
				items.add(noneRadioItem(categoryId, groupIds));
			}
			Kind kind = category != null && category.pick().isExclusive() ? Kind.RADIO_GROUP : Kind.CHECKBOX_GROUP;
			for (String groupId : groupIds) items.add(groupItem(groupId, kind));
			return items;
		}, this::includedGroupItem);
	}

	private Item includedGroupItem(String groupId) {
		GroupManifest.Group group = groups.get(groupId);
		GroupSelection.Explanation explanation = resolution.explanation(groupId);
		Component title = VersionedText.literal(manifest.displayName(groupId));
		// Without the badge's own gray, which would win over the muted color of a locked card.
		Component badge = VersionedText.literal(metrics(group).getString());
		Component subtitle = explanation != null && !explanation.relatedGroups().isEmpty()
				? VersionedText.text("automodpack.selection.dependencyNamed", names(explanation.relatedGroups()))
				: VersionedText.text("automodpack.selection.required");
		Component tooltip = cardTooltip(groupId, group, explanation, subtitle);
		return Item.card(Kind.INCLUDED_GROUP, groupId, group.category(), title, subtitle, badge, tooltip);
	}

	private Item categoryHeaderItem(String catId) {
		CheckboxWidget.State bulk = null;
		if (!manifest.categories().get(catId).pick().isExclusive()) {
			List<String> toggleable = SelectedModpackTarget
					.bulkToggleTargets(manifest, resolution, catId, effectivePlatform());
			if (toggleable.size() >= 2) {
				long selected = toggleable.stream().filter(resolution.selectedGroups()::contains).count();
				bulk = selected == 0 ? CheckboxWidget.State.UNCHECKED : CheckboxWidget.State.PARTIAL;
				if (selected == toggleable.size()) bulk = CheckboxWidget.State.CHECKED;
			}
		}
		return GroupCards.header(manifest, catId, bulk, SelectedModpackTarget.categoryModified(manifest, draft, catId));
	}

	private Item noneRadioItem(String catId, List<String> members) {
		boolean noneSelected = members.stream().noneMatch(resolution.selectedGroups()::contains);
		boolean locked = members.stream()
				.anyMatch(id -> resolution.selectedGroups().contains(id) && resolution.requiredGroups().contains(id));
		return new Item(
				Kind.RADIO_GROUP, "", catId,
				VersionedText.text("automodpack.selection.noneOption")
						.withStyle(noneSelected ? ChatFormatting.WHITE : ChatFormatting.GRAY),
				VersionedText.text("automodpack.selection.noneSubtitle"), VersionedText.literal(""), null, noneSelected,
				!locked, noneSelected ? ACCENT_SELECTED : 0, null, false, false);
	}

	private Item groupItem(String groupId, Kind kind) {
		GroupManifest.Group group = groups.get(groupId);
		boolean selected = resolution.selectedGroups().contains(groupId);
		boolean canToggle = canToggle(groupId, group);
		GroupSelection.Explanation explanation = resolution.explanation(groupId);
		RowStyle style = rowStyle(groupId, selected, explanation);
		MutableComponent title = VersionedText.literal(manifest.displayName(groupId)).withStyle(style.color());
		MutableComponent badge = metrics(group);
		boolean isNew = unseenGroups.contains(groupId);
		Component subtitle = cardSubtitle(groupId, group, explanation);
		Component tooltip = cardTooltip(groupId, group, explanation, subtitle);
		return new Item(
				kind, groupId, group.category(), title, subtitle, badge, tooltip, selected, canToggle, style.accent(),
				null, false, isNew);
	}

	private Component cardSubtitle(String groupId, GroupManifest.Group group, GroupSelection.Explanation explanation) {
		if (explanation != null && explanation.status() == GroupSelection.Status.CONFLICT
				&& !explanation.relatedGroups().isEmpty()) {
			return VersionedText.text("automodpack.selection.conflictsWith", names(explanation.relatedGroups()))
					.withStyle(ChatFormatting.RED);
		}
		if (explanation != null && explanation.status() == GroupSelection.Status.UNAVAILABLE) {
			return VersionedText
					.text("automodpack.selection.unavailableOn", GroupCards.platformName(effectivePlatform()))
					.withStyle(ChatFormatting.RED);
		}
		if (explanation != null && explanation.status() == GroupSelection.Status.BLOCKED) {
			return VersionedText.literal(blockedBy(explanation)).withStyle(ChatFormatting.RED);
		}
		if (resolution.requiredGroups().contains(groupId)) {
			return VersionedText.text("automodpack.selection.alwaysIncluded").withStyle(ChatFormatting.GRAY);
		}
		if (resolution.dependencyGroups().contains(groupId) && explanation != null
				&& !explanation.relatedGroups().isEmpty()) {
			return VersionedText.text("automodpack.selection.dependencyNamed", names(explanation.relatedGroups()))
					.withStyle(ChatFormatting.GRAY);
		}
		if (!group.description().isBlank()) return VersionedText.literal(group.description());
		if (explanation != null && explanation.reasons().contains(GroupSelection.Reason.RECOMMENDED)) {
			return VersionedText.text("automodpack.selection.recommended").withStyle(ChatFormatting.GRAY);
		}
		return VersionedText.literal("");
	}

	private Component cardTooltip(
			String groupId,
			GroupManifest.Group group,
			GroupSelection.Explanation explanation,
			Component subtitle) {
		List<String> lines = GroupCards.facts(manifest, groupId);
		if (explanation != null && !explanation.relatedGroups().isEmpty()
				&& explanation.reasons().contains(GroupSelection.Reason.DEPENDENCY)) {
			lines.add(VersionedText.str("automodpack.selection.dependencyNamed", names(explanation.relatedGroups())));
		}
		if (explanation != null && explanation.status() == GroupSelection.Status.BLOCKED) {
			lines.add(blockedBy(explanation));
		} else if (!group.supports(effectivePlatform())) {
			lines.add(
					VersionedText
							.str("automodpack.selection.unavailableOn", GroupCards.platformName(effectivePlatform())));
		}
		return GroupCards.tooltip(lines, subtitle, this.font, pageWidth());
	}

	private String blockedBy(GroupSelection.Explanation explanation) {
		return explanation.relatedGroups().isEmpty()
				? VersionedText.str("automodpack.selection.status.dependencyUnavailable")
				: VersionedText.str("automodpack.selection.blockedBy", names(explanation.relatedGroups()));
	}

	private record RowStyle(ChatFormatting color, int accent) {}

	private RowStyle rowStyle(String groupId, boolean selected, GroupSelection.Explanation explanation) {
		if (isUnavailableOrConflicting(explanation)) return new RowStyle(ChatFormatting.RED, ACCENT_ERROR);
		if (!selected) return new RowStyle(ChatFormatting.WHITE, 0);
		return draft.enabled().contains(groupId) ? new RowStyle(ChatFormatting.GREEN, ACCENT_SELECTED)
				: new RowStyle(ChatFormatting.WHITE, ACCENT_SELECTED);
	}

	private static boolean isUnavailableOrConflicting(GroupSelection.Explanation explanation) {
		return explanation != null && (explanation.status() == GroupSelection.Status.UNAVAILABLE
				|| explanation.status() == GroupSelection.Status.BLOCKED
				|| explanation.status() == GroupSelection.Status.CONFLICT
				|| explanation.reasons().contains(GroupSelection.Reason.EXPLICIT_ENABLE_UNAVAILABLE));
	}

	private void onListToggle(Item item) {
		if (submitting) return;
		if (item.kind() == Kind.HEADER) {
			List<String> toggleable = SelectedModpackTarget
					.bulkToggleTargets(manifest, resolution, item.categoryId(), effectivePlatform());
			boolean allSelected = toggleable.stream().allMatch(resolution.selectedGroups()::contains);
			applyUpdate(
					SelectedModpackTarget
							.setCategoryAll(manifest, draft, item.categoryId(), !allSelected, effectivePlatform()));
			return;
		}
		// A radio pick this platform cannot install has no choice to re-pick; clicking it forgets the ask.
		if (item.kind() == Kind.RADIO_GROUP && !carriesUninstalledAsk(item.id())) {
			String chosen = item.id().isEmpty() ? null : item.id();
			applyUpdate(
					SelectedModpackTarget
							.pickInCategory(manifest, draft, item.categoryId(), chosen, effectivePlatform()));
			return;
		}
		applyUpdate(SelectedModpackTarget.toggleGroup(manifest, draft, item.id(), effectivePlatform()));
	}

	/** An ask for a group that is not selected here: its platform or a blocked dependency keeps it from installing, so the click can only forget it. */
	private boolean carriesUninstalledAsk(String groupId) {
		return !groupId.isEmpty() && draft.enabled().contains(groupId)
				&& !resolution.selectedGroups().contains(groupId);
	}

	private void applyUpdate(SelectedModpackTarget.SelectionUpdate update) {
		if (!update.ok()) {
			this.resolutionError = update.error();
			rebuild();
			return;
		}
		this.draft = update.intent();
		useSelection(update.resolution());
		this.resolutionError = "";
		String noticeKey = update.turnedOffByConflict() ? "automodpack.selection.conflictTurnedOff"
				: "automodpack.selection.cascadeTurnedOff";
		this.notice = update.turnedOff().isEmpty() ? ""
				: UiFormat.plural(update.turnedOff().size(), noticeKey, names(update.turnedOff())).getString();
		rebuild();
	}

	private void resetToDefaults() {
		if (submitting) return;
		SelectionIntent reset = SelectionIntent.DEFAULTS;
		try {
			useSelection(SelectedModpackTarget.resolve(manifest, reset, ClientPlatform.effective(reset)));
			this.draft = reset;
			this.resolutionError = "";
			this.notice = "";
		} catch (SelectionResolutionException e) {
			this.resolutionError = String.join("; ", e.errors());
		}
		rebuild();
	}

	private void onCategoryReset(Item item) {
		if (submitting || item.kind() != Kind.HEADER) return;
		applyUpdate(SelectedModpackTarget.resetCategory(manifest, draft, item.categoryId(), effectivePlatform()));
	}

	private void onGroupSeen(Item item) {
		if (unseenGroups.remove(item.id())) session.groupSeen().accept(item.id());
	}

	private void onListInspect(Item item) {
		if (!submitting) inspect(item.id());
	}

	private void inspect(String groupId) {
		if (!groups.containsKey(groupId)) return;
		ScreenImpl.setScreen(
				new ChangeBrowserScreen(
						this, VersionedText.literal(manifest.displayName(groupId)),
						VersionedText.text("automodpack.browser.groupDescription"), ChangeSet.catalogue(manifest),
						PackWorkspace.groupNames(manifest)).withGroup(groupId).withMerged(manifest.mergedPaths()));
	}

	@Override
	public void tick() {
		super.tick();
		if (session.cancelled().getAsBoolean()) ScreenImpl.multiplayer();
	}

	private boolean canToggle(String groupId, GroupManifest.Group group) {
		if (group == null || !group.selection().choosable()) return false;
		if (resolution.requiredGroups().contains(groupId)) return false;
		GroupManifest.Category cat = manifest.categoryOf(groupId);
		if (cat != null && cat.pick() == CategoryPickMode.EXACTLY_ONE
				&& resolution.selectedGroups().contains(groupId)) {
			return false;
		}
		GroupSelection.Explanation explanation = resolution.explanation(groupId);
		if (explanation != null && explanation.status() == GroupSelection.Status.BLOCKED
				&& !resolution.selectedGroups().contains(groupId) && !draft.enabled().contains(groupId)) {
			return false;
		}
		return group.supports(effectivePlatform()) || draft.enabled().contains(groupId);
	}

	private void useSelection(GroupSelection resolved) {
		this.resolution = Objects.requireNonNull(resolved, "resolution");
		this.summary = GroupSelectionSummary.of(manifest, resolved.selectedGroups());
	}

	private void save() {
		if (!canSave()) return;
		submitting = true;
		rebuild();
		session.submit().accept(draft, this::releaseSubmit);
	}

	private void releaseSubmit() {
		Runnable finish = () -> {
			submitting = false;
			if (!isScreenClosed()) rebuild();
		};
		if (this.minecraft != null) this.minecraft.execute(finish);
		else finish.run();
	}

	private void back() {
		if (isScreenClosed() || leaving) return;
		leaving = true;
		session.cancel().run();
		ScreenImpl.setScreen(parent);
	}

	private ClientPlatform override() {
		ClientPlatform current = draft.platform();
		return Objects.equals(detectedPlatform, current) ? null : current;
	}

	private ClientPlatform effectivePlatform() {
		return ClientPlatform.effective(draft);
	}

	private void pickPlatform(ClientPlatform platform) {
		if (submitting) return;
		ClientPlatform nextOverride = Objects.equals(detectedPlatform, platform) ? null : platform;
		ClientPlatform effective = nextOverride != null ? nextOverride : detectedPlatform;
		applyUpdate(SelectedModpackTarget.withPlatform(manifest, draft, nextOverride, effective));
	}

	private boolean canSave() {
		boolean platformChanged = !Objects.equals(ClientPlatform.effective(initialSelection), effectivePlatform());
		return !submitting && resolutionError.isEmpty()
				&& (preview || !draft.equals(initialSelection) || platformChanged);
	}

	private static MutableComponent metrics(GroupManifest.Group group) {
		long total = 0;
		for (GroupManifest.GroupFile file : group.files().values()) total = Math.addExact(total, file.size());
		return GroupCards.metrics(group.files().size(), total);
	}

	private String names(Collection<String> ids) {
		return GroupCards.names(manifest, ids);
	}

	private String summaryText() {
		int requiredCount = 0;
		int optionalSelected = 0;
		int optionalTotal = 0;
		ClientPlatform platform = effectivePlatform();
		for (var entry : groups.entrySet()) {
			GroupManifest.Group group = entry.getValue();
			boolean selected = resolution.selectedGroups().contains(entry.getKey());
			if (group.selection().choosable()) {
				if (group.supports(platform)) {
					optionalTotal++;
					if (selected) optionalSelected++;
				}
			} else if (selected) {
				requiredCount++;
			}
		}
		String counts = optionalTotal > 0
				? VersionedText
						.str("automodpack.selection.countsWithOptional", requiredCount, optionalSelected, optionalTotal)
				: VersionedText.str("automodpack.selection.countsRequiredOnly", requiredCount);
		String size = UiFormat.formatSize(summary == null ? 0 : summary.byteCount());
		if (!manifest.hasDeclaredPlatforms()) return VersionedText.str("automodpack.selection.summary", counts, size);
		return VersionedText
				.str("automodpack.selection.summaryPlatform", GroupCards.platformName(platform), counts, size);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		MutableComponent header = modpackName.isBlank() ? VersionedText.text("automodpack.selection.title")
				: VersionedText.literal(modpackName);
		String description = VersionedText.str("automodpack.selection.description");
		if (!origin.isBlank()) {
			description = VersionedText.str("automodpack.packDetails.server", origin) + " · " + description;
		}
		drawPageHeader(matrices, header, VersionedText.literal(description), 0, mouseX, mouseY);
		drawStatusLine(
				matrices,
				VersionedText.literal(summaryText())
						.withStyle(override() == null ? ChatFormatting.GRAY : ChatFormatting.YELLOW),
				GroupCards.SUMMARY_Y, mouseX, mouseY);

		if (!resolutionError.isEmpty()) {
			drawStatusLine(
					matrices, VersionedText.literal(resolutionError).withStyle(ChatFormatting.RED), STATUS_Y, mouseX,
					mouseY);
		} else if (!notice.isEmpty()) {
			drawStatusLine(
					matrices, VersionedText.literal(notice).withStyle(ChatFormatting.YELLOW), STATUS_Y, mouseX, mouseY);
		} else {
			SourceAvailability availability = session.sources().get();
			if (availability != null && availability.totalFiles() > 0) {
				String sourceKey = availability.complete() ? "automodpack.selection.sourcesResolved"
						: "automodpack.selection.sourcesResolving";
				if (availability.cancelled()) sourceKey = "automodpack.selection.sourcesCancelled";
				String sourceStatus = VersionedText
						.str(sourceKey, availability.resolvedFiles(), availability.totalFiles());
				drawStatusLine(
						matrices, VersionedText.literal(sourceStatus).withStyle(ChatFormatting.GRAY), STATUS_Y, mouseX,
						mouseY);
			}
		}
	}

	/** One line centered under the title, moved aside only to clear the platform dropdown; a cut line shows in full on hover. */
	private void drawStatusLine(VersionedMatrices matrices, MutableComponent text, int y, int mouseX, int mouseY) {
		int width = pageWidth() - (platformDropdown != null ? platformDropdown.getWidth() + ActionAreaLayout.GAP : 0);
		String full = text.getString();
		String shown = UiText.truncateToWidth(this.font, full, width);
		int shownWidth = this.font.width(shown);
		int left = pageLeft() + Math.min((pageWidth() - shownWidth) / 2, width - shownWidth);
		String whole = String.join("\n", UiText.wrapToWidth(this.font, full, CUT_TOOLTIP_WIDTH));
		drawCut(matrices, text, shown, whole, left, y, mouseX, mouseY);
	}

	@Override
	public void onClose() {
		if (closeOpenMenus()) return;
		back();
	}
}
