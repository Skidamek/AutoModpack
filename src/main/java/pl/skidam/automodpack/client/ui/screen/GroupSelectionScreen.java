package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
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
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack.client.ui.widget.DropdownWidget;
import pl.skidam.automodpack.client.ui.widget.GroupSelectionList;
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
	/** The summary and the status stack as two text lines beside the 20px platform dropdown. */
	private static final int SUMMARY_Y = PAGE_TOP;
	private static final int STATUS_Y = PAGE_TOP + LINE_HEIGHT + 2;
	private static final int LIST_TOP = PAGE_TOP + ActionAreaLayout.BUTTON_HEIGHT + 6;
	private static final int LIST_FOOTER_GAP = 12;
	private static final int ACCENT_SELECTED = 0xFF55FF55;
	private static final int ACCENT_ERROR = 0xFFFF5555;

	interface Session {
		String submitLabelKey();

		boolean allowSubmitUnchanged();

		String unchangedTooltipKey();

		SelectionIntent initialSelection();

		String origin();

		/** Groups updates brought that the player has yet to look at, marked in the list. */
		Set<String> newGroups();

		void groupSeen(String groupId);

		boolean isCancelled();

		SourceAvailability sourceAvailability();

		void submit(SelectionIntent intent, Runnable release);

		void cancel();
	}

	@FunctionalInterface
	private interface Submit {
		void accept(SelectionIntent intent, Runnable release);
	}

	private record SessionData(
			String submitLabelKey,
			boolean allowSubmitUnchanged,
			String unchangedTooltipKey,
			SelectionIntent initialSelection,
			String origin,
			Set<String> newGroups,
			BooleanSupplier cancelled,
			Supplier<SourceAvailability> availability,
			Submit onSubmit,
			Consumer<String> onGroupSeen,
			Runnable onCancel) implements Session {
		SessionData {
			origin = origin == null ? "" : origin;
			onCancel = onCancel == null ? () -> {} : onCancel;
		}

		@Override
		public boolean isCancelled() {
			return cancelled.getAsBoolean();
		}

		@Override
		public SourceAvailability sourceAvailability() {
			return availability.get();
		}

		@Override
		public void submit(SelectionIntent intent, Runnable release) {
			onSubmit.accept(intent, release);
		}

		@Override
		public void groupSeen(String groupId) {
			onGroupSeen.accept(groupId);
		}

		@Override
		public void cancel() {
			onCancel.run();
		}
	}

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
	private final SelectionIntent initialSelection;
	private final ClientPlatform detectedPlatform;

	private SelectionIntent draft;
	private GroupSelection resolution;
	private GroupSelectionSummary summary;
	private String resolutionError = "";
	private String notice = "";

	private boolean submitting;
	private boolean leaving;
	private AbstractWidget saveButton;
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
		Session session = new SessionData(
				"automodpack.selection.preview", true, null, target.selection().intent(), origin == null ? "" : origin,
				newGroups, () -> actions != null && actions.reviewClosed().getAsBoolean(),
				() -> actions == null ? null : actions.sourceAvailability().get(), previewSubmit(selectionAction),
				groupId -> {}, null);
		return new GroupSelectionScreen(parent, target.manifest(), session);
	}

	public static GroupSelectionScreen repair(
			Screen parent,
			GroupManifest manifest,
			SelectionIntent savedSelection,
			Consumer<SelectionIntent> selectionAction,
			Runnable cancelAction) {
		Objects.requireNonNull(selectionAction, "selectionAction");
		Session session = new SessionData(
				"automodpack.selection.preview", true, null, savedSelection, "", Set.of(), () -> false, () -> null,
				previewSubmit(selectionAction), groupId -> {}, cancelAction);
		return new GroupSelectionScreen(parent, manifest, session);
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
		Session session = new SessionData(
				"automodpack.selection.save", false, "automodpack.selection.noChanges", savedSelection, origin,
				newGroups, () -> false, () -> null,
				(intent, release) -> controller.switchSelection(record, intent, manifest.modpackName(), release),
				groupId -> controller.workspace().markGroupSeen(manifest.modpackId(), groupId), null);
		return new GroupSelectionScreen(parent, manifest, session);
	}

	private GroupSelectionScreen(Screen parent, GroupManifest manifest, Session session) {
		super(VersionedText.text("automodpack.selection.title"));
		this.parent = parent;
		this.manifest = Objects.requireNonNull(manifest, "manifest");
		this.session = Objects.requireNonNull(session, "session");
		this.unseenGroups = new HashSet<>(session.newGroups());
		this.modpackName = manifest.modpackName();
		this.groups = manifest.groups();
		this.origin = session.origin();
		this.detectedPlatform = ClientPlatform.current();
		SelectionIntent initial = session.initialSelection();
		if (initial == null) initial = SelectionIntent.DEFAULTS;
		this.initialSelection = initial;
		this.draft = initial;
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
		ActionRow footer = actionRow(
				ActionAreaLayout.RowKind.FOOTER,
				secondaryAction(VersionedText.text("automodpack.back"), press -> back()),
				optionalAction(VersionedText.text("automodpack.selection.reset"), press -> resetToDefaults()),
				primaryAction(VersionedText.text(session.submitLabelKey()), press -> save()));
		List<AbstractWidget> actionButtons = this.addActionArea(actionY, footer);
		actionButtons.get(1).active = !submitting && !draft.isDefaults();
		this.saveButton = actionButtons.get(2);
		this.saveButton.active = canSave();
		String unchangedTooltip = session.unchangedTooltipKey();
		if (unchangedTooltip != null && !submitting && resolutionError.isEmpty() && !this.saveButton.active) {
			setTooltip(this.saveButton, VersionedText.text(unchangedTooltip));
		}

		int listBottom = actionAreaTop(actionY, footer) - LIST_FOOTER_GAP;
		this.groupList = this.addRenderableWidget(
				new GroupSelectionList(
						this.minecraft, this.width, this.height, pageWidth(), LIST_TOP, listBottom, listItems(),
						this::onListToggle, this::onListInspect, this::onCategoryReset, this::onGroupSeen));
		if (this.scrollAmount > 0) this.groupList.restoreScrollAmount(this.scrollAmount);

		this.platformDropdown = null;
		if (manifest.hasDeclaredPlatforms()) {
			String platformLabel = platformLabel();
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
							? VersionedText.text("automodpack.selection.platformDetected", platformDisplay(platform))
							: VersionedText.literal(platformDisplay(platform)));
		}
		return options;
	}

	private List<GroupSelectionList.Item> listItems() {
		List<GroupSelectionList.Item> items = new ArrayList<>();

		for (var catEntry : manifest.categories().entrySet()) {
			String catId = catEntry.getKey();
			GroupManifest.Category cat = catEntry.getValue();
			List<String> members = new ArrayList<>();
			for (String groupId : manifest.groupsOf(catId)) {
				if (groups.get(groupId).selection().choosable()) members.add(groupId);
			}
			if (members.isEmpty()) continue;

			items.add(categoryHeaderItem(catId, cat));
			boolean exclusive = cat.pick().isExclusive();
			if (cat.pick() == CategoryPickMode.AT_MOST_ONE) items.add(noneRadioItem(catId, members));
			for (String groupId : members) items.add(groupItem(groupId, exclusive));
		}

		List<String> uncategorized = new ArrayList<>();
		for (String groupId : manifest.groupsOf("")) {
			if (groups.get(groupId).selection().choosable()) uncategorized.add(groupId);
		}
		if (!uncategorized.isEmpty()) {
			if (!manifest.categories().isEmpty()) {
				items.add(
						GroupSelectionList.Item.header(
								"", VersionedText.text("automodpack.selection.otherCategory")
										.withStyle(ChatFormatting.BOLD),
								VersionedText.literal("")));
			}
			for (String groupId : uncategorized) items.add(groupItem(groupId, false));
		}

		List<String> included = new ArrayList<>();
		for (var entry : groups.entrySet()) {
			if (entry.getValue().selection().choosable() || !resolution.selectedGroups().contains(entry.getKey())) {
				continue;
			}
			included.add(entry.getKey());
		}
		if (!included.isEmpty()) {
			items.add(
					GroupSelectionList.Item.header(
							"", VersionedText.text("automodpack.selection.includedAutomatically")
									.withStyle(ChatFormatting.BOLD, ChatFormatting.WHITE),
							VersionedText.literal("")));
			for (String groupId : included) items.add(includedGroupItem(groupId));
		}
		return List.copyOf(items);
	}

	private GroupSelectionList.Item includedGroupItem(String groupId) {
		GroupManifest.Group group = groups.get(groupId);
		GroupSelection.Explanation explanation = resolution.explanation(groupId);
		Component title = VersionedText.literal(manifest.displayName(groupId));
		Component badge = VersionedText.literal(
				UiFormat.plural(
						group.files().size(), "automodpack.selection.metrics", UiFormat.formatSize(groupBytes(group)))
						.getString());
		Component subtitle = explanation != null && !explanation.relatedGroups().isEmpty()
				? VersionedText.text("automodpack.selection.dependencyNamed", names(explanation.relatedGroups()))
				: VersionedText.text("automodpack.selection.required");
		Component tooltip = cardTooltip(groupId, group, explanation, subtitle);
		return GroupSelectionList.Item.included(groupId, group.category(), title, subtitle, badge, tooltip);
	}

	private GroupSelectionList.Item categoryHeaderItem(String catId, GroupManifest.Category cat) {
		CheckboxWidget.State bulk = null;
		if (!cat.pick().isExclusive()) {
			List<String> toggleable = SelectedModpackTarget
					.bulkToggleTargets(manifest, resolution, catId, effectivePlatform());
			if (toggleable.size() >= 2) {
				long selected = toggleable.stream().filter(resolution.selectedGroups()::contains).count();
				if (selected == 0) {
					bulk = CheckboxWidget.State.UNCHECKED;
				} else if (selected == toggleable.size()) {
					bulk = CheckboxWidget.State.CHECKED;
				} else {
					bulk = CheckboxWidget.State.PARTIAL;
				}
			}
		}
		MutableComponent title = VersionedText.literal(manifest.categoryDisplayName(catId))
				.withStyle(ChatFormatting.BOLD, ChatFormatting.WHITE);
		String subtitleText = headerSubtitle(cat);
		return GroupSelectionList.Item.header(
				catId, title, subtitleText.isBlank() ? VersionedText.literal("") : VersionedText.literal(subtitleText),
				bulk, SelectedModpackTarget.categoryModified(manifest, draft, catId));
	}

	private static String headerSubtitle(GroupManifest.Category cat) {
		String pickHint = "";
		if (cat.pick() == CategoryPickMode.EXACTLY_ONE) {
			pickHint = VersionedText.str("automodpack.selection.pickOne");
		} else if (cat.pick() == CategoryPickMode.AT_MOST_ONE) {
			pickHint = VersionedText.str("automodpack.selection.pickAtMostOne");
		}
		if (cat.description().isBlank()) return pickHint;
		if (pickHint.isBlank()) return cat.description();
		return pickHint + " · " + cat.description();
	}

	private GroupSelectionList.Item noneRadioItem(String catId, List<String> members) {
		boolean noneSelected = members.stream().noneMatch(resolution.selectedGroups()::contains);
		boolean locked = members.stream()
				.anyMatch(id -> resolution.selectedGroups().contains(id) && resolution.requiredGroups().contains(id));
		return GroupSelectionList.Item.radio(
				"", catId,
				VersionedText.text("automodpack.selection.noneOption")
						.withStyle(noneSelected ? ChatFormatting.WHITE : ChatFormatting.GRAY),
				VersionedText.text("automodpack.selection.noneSubtitle"), VersionedText.literal(""), null, noneSelected,
				!locked, noneSelected ? ACCENT_SELECTED : 0, false);
	}

	private GroupSelectionList.Item groupItem(String groupId, boolean radio) {
		GroupManifest.Group group = groups.get(groupId);
		boolean selected = resolution.selectedGroups().contains(groupId);
		boolean canToggle = canToggle(groupId, group);
		GroupSelection.Explanation explanation = resolution.explanation(groupId);
		RowStyle style = rowStyle(groupId, selected, explanation);
		MutableComponent title = VersionedText.literal(manifest.displayName(groupId)).withStyle(style.color());
		String metrics = UiFormat
				.plural(group.files().size(), "automodpack.selection.metrics", UiFormat.formatSize(groupBytes(group)))
				.getString();
		MutableComponent badge = VersionedText.literal(metrics).withStyle(ChatFormatting.GRAY);
		boolean isNew = unseenGroups.contains(groupId);
		Component subtitle = cardSubtitle(groupId, group, explanation);
		Component tooltip = cardTooltip(groupId, group, explanation, subtitle);
		return radio ? GroupSelectionList.Item.radio(
				groupId, group.category(), title, subtitle, badge, tooltip, selected, canToggle, style.accent(), isNew)
				: GroupSelectionList.Item.checkable(
						groupId, group.category(), title, subtitle, badge, tooltip, selected, canToggle, style.accent(),
						isNew);
	}

	private Component cardSubtitle(String groupId, GroupManifest.Group group, GroupSelection.Explanation explanation) {
		if (explanation != null && explanation.status() == GroupSelection.Status.CONFLICT
				&& !explanation.relatedGroups().isEmpty()) {
			return VersionedText.text("automodpack.selection.conflictsWith", names(explanation.relatedGroups()))
					.withStyle(ChatFormatting.RED);
		}
		if (explanation != null && explanation.status() == GroupSelection.Status.UNAVAILABLE) {
			return VersionedText.text("automodpack.selection.unavailableOn", platformDisplay(effectivePlatform()))
					.withStyle(ChatFormatting.RED);
		}
		if (explanation != null && explanation.status() == GroupSelection.Status.BLOCKED) {
			String text = explanation.relatedGroups().isEmpty()
					? VersionedText.str("automodpack.selection.status.dependencyUnavailable")
					: VersionedText.str("automodpack.selection.blockedBy", names(explanation.relatedGroups()));
			return VersionedText.literal(text).withStyle(ChatFormatting.RED);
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
		List<String> lines = new ArrayList<>();
		if (!group.description().isBlank()) lines.add(group.description());
		if (!group.requires().isEmpty()) {
			lines.add(VersionedText.str("automodpack.selection.requires", names(group.requires())));
		}
		Set<String> conflicts = manifest.conflictsOf(groupId);
		if (!conflicts.isEmpty()) lines.add(VersionedText.str("automodpack.selection.conflictsWith", names(conflicts)));
		if (explanation != null && !explanation.relatedGroups().isEmpty()
				&& explanation.reasons().contains(GroupSelection.Reason.DEPENDENCY)) {
			lines.add(VersionedText.str("automodpack.selection.dependencyNamed", names(explanation.relatedGroups())));
		}
		if (!group.compatiblePlatforms().isEmpty()) {
			List<String> platforms = group.compatiblePlatforms().stream().map(this::platformDisplay).toList();
			lines.add(VersionedText.str("automodpack.selection.onlyFor", String.join(", ", platforms)));
		}
		if (explanation != null && explanation.status() == GroupSelection.Status.BLOCKED) {
			lines.add(
					explanation.relatedGroups().isEmpty()
							? VersionedText.str("automodpack.selection.status.dependencyUnavailable")
							: VersionedText.str("automodpack.selection.blockedBy", names(explanation.relatedGroups())));
		} else if (!group.supports(effectivePlatform())) {
			lines.add(VersionedText.str("automodpack.selection.unavailableOn", platformDisplay(effectivePlatform())));
		}
		if (lines.isEmpty()) return null;
		String subtitleText = subtitle == null ? "" : subtitle.getString();
		if (lines.size() == 1 && lines.get(0).equals(subtitleText)
				&& this.font.width(subtitleText) <= GroupSelectionList.cardTextWidth(pageWidth())) {
			return null;
		}
		return VersionedText.literal(String.join("\n", lines)).withStyle(ChatFormatting.GRAY);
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

	private void onListToggle(GroupSelectionList.Item item) {
		if (submitting) return;
		if (item.kind() == GroupSelectionList.Kind.HEADER) {
			List<String> toggleable = SelectedModpackTarget
					.bulkToggleTargets(manifest, resolution, item.categoryId(), effectivePlatform());
			boolean allSelected = toggleable.stream().allMatch(resolution.selectedGroups()::contains);
			applyUpdate(
					SelectedModpackTarget
							.setCategoryAll(manifest, draft, item.categoryId(), !allSelected, effectivePlatform()));
			return;
		}
		if (item.kind() == GroupSelectionList.Kind.RADIO_GROUP) {
			if (carriesUninstalledAsk(item.id())) {
				// A radio pick this platform cannot install has no choice to re-pick; clicking it forgets the ask.
				applyUpdate(SelectedModpackTarget.toggleGroup(manifest, draft, item.id(), effectivePlatform()));
				return;
			}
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
			GroupSelection resolved = SelectedModpackTarget.resolve(manifest, reset, ClientPlatform.effective(reset));
			this.draft = reset;
			useSelection(resolved);
			this.resolutionError = "";
			this.notice = "";
			rebuild();
		} catch (SelectionResolutionException e) {
			this.resolutionError = String.join("; ", e.errors());
			rebuild();
		}
	}

	private void onCategoryReset(GroupSelectionList.Item item) {
		if (submitting || item.kind() != GroupSelectionList.Kind.HEADER) return;
		applyUpdate(SelectedModpackTarget.resetCategory(manifest, draft, item.categoryId(), effectivePlatform()));
	}

	private void onGroupSeen(GroupSelectionList.Item item) {
		if (unseenGroups.remove(item.id())) session.groupSeen(item.id());
	}

	private void onListInspect(GroupSelectionList.Item item) {
		if (submitting) return;
		if (item.kind() != GroupSelectionList.Kind.HEADER && !item.id().isEmpty()) inspect(item.id());
	}

	private void inspect(String groupId) {
		if (!groups.containsKey(groupId)) return;
		ScreenImpl.setScreen(
				new ChangeBrowserScreen(
						this, VersionedText.literal(manifest.displayName(groupId)),
						VersionedText.text("automodpack.browser.groupDescription"), ChangeSet.catalogue(manifest),
						PackWorkspace.groupNames(manifest), null, "", 0, groupId).withMerged(manifest.mergedPaths()));
	}

	@Override
	public void tick() {
		super.tick();
		if (session.isCancelled()) ScreenImpl.multiplayer();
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
		session.submit(draft, this::releaseSubmit);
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
		session.cancel();
		ScreenImpl.setScreen(parent);
	}

	private ClientPlatform override() {
		ClientPlatform current = draft.platform();
		return Objects.equals(detectedPlatform, current) ? null : current;
	}

	private ClientPlatform effectivePlatform() {
		return ClientPlatform.effective(draft);
	}

	private String platformLabel() {
		return VersionedText.str("automodpack.selection.platformButton", platformDisplay(effectivePlatform()));
	}

	private String platformDisplay(ClientPlatform platform) {
		if (platform == null) return VersionedText.str("automodpack.selection.platformUndetected");
		if (platform.equals(ClientPlatform.WINDOWS)) return "Windows";
		if (platform.equals(ClientPlatform.LINUX)) return "Linux";
		if (platform.equals(ClientPlatform.MACOS)) return "macOS";
		return platform.id();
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
				&& (session.allowSubmitUnchanged() || !draft.equals(initialSelection) || platformChanged);
	}

	private static long groupBytes(GroupManifest.Group group) {
		long total = 0;
		for (GroupManifest.GroupFile file : group.files().values()) total = Math.addExact(total, file.size());
		return total;
	}

	private String names(Iterable<String> ids) {
		List<String> list = new ArrayList<>();
		for (String id : ids) {
			list.add(
					groups.containsKey(id) ? manifest.displayName(id)
							: VersionedText.str("automodpack.browser.unknownGroup"));
		}
		return list.isEmpty() ? VersionedText.str("automodpack.ui.none") : String.join(", ", list);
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
		return VersionedText.str("automodpack.selection.summaryPlatform", platformDisplay(platform), counts, size);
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
				SUMMARY_Y, mouseX, mouseY);

		if (!resolutionError.isEmpty()) {
			drawStatusLine(
					matrices, VersionedText.literal(resolutionError).withStyle(ChatFormatting.RED), STATUS_Y, mouseX,
					mouseY);
		} else if (!notice.isEmpty()) {
			drawStatusLine(
					matrices, VersionedText.literal(notice).withStyle(ChatFormatting.YELLOW), STATUS_Y, mouseX, mouseY);
		} else {
			SourceAvailability availability = session.sourceAvailability();
			if (availability != null && availability.totalFiles() > 0) {
				String sourceKey;
				if (availability.cancelled()) {
					sourceKey = "automodpack.selection.sourcesCancelled";
				} else if (!availability.complete()) {
					sourceKey = "automodpack.selection.sourcesResolving";
				} else {
					sourceKey = "automodpack.selection.sourcesResolved";
				}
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
		String shown = truncateToWidth(this.font, full, width);
		int shownWidth = this.font.width(shown);
		int left = pageLeft() + Math.min((pageWidth() - shownWidth) / 2, width - shownWidth);
		drawTextWithShadow(
				matrices, this.font, VersionedText.literal(shown).withStyle(text.getStyle()), left, y,
				TextColors.WHITE);
		if (!shown.equals(full) && mouseY >= y && mouseY < y + LINE_HEIGHT && mouseX >= left
				&& mouseX < left + shownWidth) {
			showComponentTooltip(
					VersionedText.literal(String.join("\n", wrapToWidth(this.font, full, 240))), mouseX, mouseY);
		}
	}

	@Override
	public void onClose() {
		if (closeOpenMenus()) return;
		back();
	}
}
