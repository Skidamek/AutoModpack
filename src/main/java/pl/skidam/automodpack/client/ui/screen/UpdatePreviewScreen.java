package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.ChangeSummary;
import pl.skidam.automodpack.client.ui.MarkdownText;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack.client.ui.widget.ListControlButton;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.HistoryViewRequest;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.VersionSwitchNotice;
import pl.skidam.automodpack_core.update.UpdatePreview;

/** A concise confirmation screen. Detailed file changes open in the shared browser. */
public final class UpdatePreviewScreen extends VersionedScreen {
	private final Screen parent;
	private final UpdatePreview preview;
	private final String modpackName;
	private final String origin;
	private final UpdatePreview.Mode mode;
	private final ReviewConsent actions;
	private final SelectedModpackTarget target;
	private final Runnable continueAction;
	private final Runnable cancelAction;
	private final ChangeSet changes;
	private boolean launchWrites;
	private final boolean trustedOnOpen;
	private final int unverifiedPlanJarCount;
	private boolean finished;
	private int historyWidth;
	private CheckboxWidget launchWritesCheckbox;
	private CheckboxWidget localModsCheckbox;

	public UpdatePreviewScreen(Screen parent, PreviewPayload payload) {
		super(VersionedText.text(titleKey(payload.preview().mode())));
		this.parent = parent;
		this.preview = payload.preview();
		this.modpackName = payload.modpackName() == null ? "" : payload.modpackName();
		this.origin = payload.origin() == null ? "" : payload.origin();
		this.mode = preview.mode();
		this.actions = payload.actions();
		this.target = payload.target();
		this.continueAction = Objects.requireNonNull(payload.continueAction(), "continueAction");
		this.cancelAction = Objects.requireNonNull(payload.cancelAction(), "cancelAction");
		this.changes = preview.changeSet();
		this.launchWrites = payload.launchWritesUnverified();
		this.trustedOnOpen = launchWrites;
		this.unverifiedPlanJarCount = payload.unverifiedPlanJarCount();
	}

	@Override
	protected void init() {
		super.init();
		ActionRow[] rowArray = buildRows().toArray(ActionRow[]::new);
		List<MutableComponent> body = buildBodyLines();
		int bodyLeft = dialogLeft();
		int bodyWidth = dialogWidth();
		List<CheckboxWidget> stack = new ArrayList<>();
		localModsCheckbox = null;
		if (showsLocalModsCheckbox()) {
			localModsCheckbox = new CheckboxWidget(
					this.font, checkboxLeft(), 0, checkboxWidth(),
					PackConfirmCopy.leftoverLabel(preview.unownedLocalMods().size()),
					actions.localModArchive().getAsBoolean(), value -> actions.setLocalModCleanup().accept(value));
			String joined = String
					.join("\n", wrapToWidth(this.font, String.join(", ", preview.unownedLocalMods()), 240, 8));
			VersionedScreen.setTooltip(
					localModsCheckbox, VersionedText.text("automodpack.confirm.moveExistingTooltip", joined));
			stack.add(localModsCheckbox);
		}
		launchWritesCheckbox = null;
		if (showsLaunchWritesCheckbox()) {
			launchWritesCheckbox = new CheckboxWidget(
					this.font, checkboxLeft(), 0, checkboxWidth(), PackConfirmCopy.launchWritesLabel(), launchWrites,
					value -> {
						launchWrites = value;
						actions.setLaunchWritesUnverified().accept(value);
					});
			stack.add(launchWritesCheckbox);
		}
		int stackHeight = checkboxStackHeight(stack);
		List<MutableComponent> notes = MarkdownText
				.lines(this.font, preview.latestPatchNotes(), cardScrollWidth(), true);
		Dialog dialog = addDialogWithNotes(cardHeaderHeight(true), bodyWidth, body, notes, stackHeight, rowArray);
		historyWidth = 0;
		if (Changelogs.hasNotes(preview.journal())) {
			Component historyText = VersionedText.text("automodpack.management.history");
			historyWidth = Math.max(54, this.font.width(historyText) + 14);
			this.addRenderableWidget(
					ListControlButton.label(
							this.font, bodyLeft + bodyWidth - historyWidth, dialog.titleTop() - 5, historyWidth, 16,
							historyText, button -> openHistory()));
		}
		addCheckboxStack(stack, dialog.stackTop());
		List<AbstractWidget> buttons = this.addActionAreaAt(dialog.actionsTop(), rowArray);
		setTooltip(buttons.get(buttons.size() - 2), ChangeSummary.diffLegend());
	}

	private List<ActionRow> buildRows() {
		List<ActionDefinition> footer = new ArrayList<>();
		footer.add(secondaryAction(VersionedText.text("automodpack.back"), button -> cancel()));
		if (canCustomize()) footer.add(optionalAction(PackConfirmCopy.customizeLabel(), button -> customize()));
		footer.add(optionalAction(VersionedText.text("automodpack.browser.reviewFiles"), button -> openFiles()));
		footer.add(primaryAction(VersionedText.text(actionKey(mode)), button -> continueUpdate()));
		return List.of(actionRow(ActionAreaLayout.RowKind.FOOTER, footer.toArray(ActionDefinition[]::new)));
	}

	/** Only an untrusted pack asks; a trusted one says so in the body, and Untrust lives on the modpack settings screen. */
	private boolean showsLaunchWritesCheckbox() {
		return (mode == UpdatePreview.Mode.UPDATE || mode == UpdatePreview.Mode.ROLLBACK) && actions != null
				&& target != null && unverifiedPlanJarCount > 0 && !trustedOnOpen;
	}

	/** A pack change that would leave the player's own mod files in place asks about them once, here. */
	private boolean showsLocalModsCheckbox() {
		return mode == UpdatePreview.Mode.UPDATE && actions != null && !preview.unownedLocalMods().isEmpty();
	}

	private boolean canCustomize() {
		// Customize re-enters the review flow, so it only exists when a live review stands behind this preview; a switch
		// or removal preview has an idle confirmation and reselecting there would dead-end on the missing connection.
		if (mode != UpdatePreview.Mode.UPDATE || actions == null || !actions.reviewActive().getAsBoolean()) {
			return false;
		}
		try {
			return PackConfirmCopy.canCustomize(target.manifest());
		} catch (RuntimeException ignored) {
			return false;
		}
	}

	private List<MutableComponent> buildBodyLines() {
		int wrapWidth = dialogWidth();
		List<MutableComponent> lines = new ArrayList<>();
		String versionSwitch = PackConfirmCopy.versionSwitch(VersionSwitchNotice.of(preview.restartReasons()), target);
		if (!versionSwitch.isEmpty()) {
			lines.addAll(accentParagraph(this.font, versionSwitch, wrapWidth));
			lines.add(blankLine());
		}
		if (mode == UpdatePreview.Mode.ROLLBACK) {
			lines.addAll(wrapParagraph(this.font, VersionedText.str("automodpack.update.rollbackDetaches"), wrapWidth));
			lines.add(blankLine());
		}
		UpdatePreview.GroupConsequences groups = preview.groupConsequences();
		if (!groups.staleGroups().isEmpty()) {
			lines.add(VersionedText.text("automodpack.update.staleSelection").withStyle(ChatFormatting.RED));
		}
		if (!groups.newGroups().isEmpty()) {
			String names = groups.newGroups()
					.stream()
					.map(id -> preview.featureNames().getOrDefault(id, id))
					.collect(Collectors.joining(", "));
			lines.addAll(
					wrapParagraph(
							this.font,
							VersionedText.str(
									UiFormat.pluralKey(groups.newGroups().size(), "automodpack.update.newGroups"),
									names),
							wrapWidth, ChatFormatting.WHITE));
		}
		if (!preview.conflicts().isEmpty()) {
			lines.add(
					UiFormat.plural(preview.conflicts().size(), "automodpack.browser.conflicts")
							.withStyle(ChatFormatting.RED));
		}
		if (unverifiedPlanJarCount > 0) {
			lines.addAll(
					accentParagraph(
							this.font,
							UiFormat.plural(unverifiedPlanJarCount, "automodpack.update.unverifiedTrusted").getString(),
							wrapWidth));
		}
		ChangeSet.Summary summary = changes.summary();
		List<MutableComponent> unsafe = ChangeSummary.counts(0, 0, 0, summary.unsafeFiles(), true);
		if (unsafe.isEmpty() || summary.addedFiles() + summary.modifiedFiles() + summary.removedFiles() > 0) {
			lines.add(
					ChangeSummary.diffLine(
							this.font, wrapWidth, summary.addedFiles(), summary.modifiedFiles(),
							summary.removedFiles()));
		}
		// On its own line, because the counts above are cut when they do not fit.
		lines.addAll(unsafe);
		if (summary.preservedFiles() > 0) {
			lines.add(
					VersionedText.text("automodpack.summary.kind.kept", summary.preservedFiles())
							.withStyle(ChatFormatting.GRAY));
		}
		// A pending manual switch already says what to do; restarting alone would not load the pack.
		if (VersionSwitchNotice.of(preview.restartReasons()) != VersionSwitchNotice.MANUAL || versionSwitch.isEmpty()) {
			lines.add(blankLine());
			lines.add(switch (preview.restartDemand()) {
				case REQUIRED -> VersionedText.text(
						mayLoadLive(preview) ? "automodpack.summary.restartMaybe"
								: "automodpack.summary.restartRequired");
				case OFFERED -> VersionedText.text("automodpack.summary.restartOffered");
				case NONE -> VersionedText.text("automodpack.summary.noRestart").withStyle(ChatFormatting.GRAY);
			});
		}
		// The notes themselves go in their own scroll box under this label (see init).
		if (!preview.latestPatchNotes().isBlank()) {
			lines.add(blankLine());
			lines.add(VersionedText.text("automodpack.patchNotes.latest").withStyle(ChatFormatting.GRAY));
		}
		return lines;
	}

	private static boolean mayLoadLive(UpdatePreview preview) {
		return LoaderServices.liveModsOrNull() != null && preview.plan().changesModsLive();
	}

	private void continueUpdate() {
		if (finished) return;
		finished = true;
		ScreenManager.waiting(actions == null ? null : actions.cancelFromPlayer());
		continueAction.run();
	}

	private void cancel() {
		if (!finished) cancelAction.run();
		finished = true;
		ScreenImpl.setScreen(parent);
	}

	private void customize() {
		if (finished || actions == null) return;
		Consumer<SelectionIntent> action = intent -> {
			try {
				actions.reselectAndPreview().accept(intent);
			} catch (RuntimeException e) {
				ScreenManager.failure(
						FailureRequest.of(
								e, "automodpack.error.update", FailureCategory.UPDATE, FailureDestination.MULTIPLAYER,
								null));
			}
		};
		ScreenImpl.setScreen(
				GroupSelectionScreen
						.forReview(this, target, origin, preview.groupConsequences().newGroups(), actions, action));
	}

	private void openFiles() {
		ChangeBrowserScreen browser = new ChangeBrowserScreen(
				this, VersionedText.text("automodpack.browser.previewTitle"), VersionedText.text(reviewKey(mode)),
				changes, preview.featureNames(), null, "", preview.uncachedAcquisitionBytes(), "")
				.withMerged(preview.mergedPaths());
		if (mode == UpdatePreview.Mode.UPDATE || mode == UpdatePreview.Mode.ROLLBACK) {
			browser.withAllFiles(preview.finalContents());
		}
		ScreenImpl.setScreen(browser);
	}

	private void openHistory() {
		// The journal is the server's timeline, so no entry of a pending preview is installed yet.
		ScreenImpl.setScreen(
				new ContentHistoryScreen(this, new HistoryViewRequest(preview.journal(), -1, modpackName, () -> {})));
	}

	@Override
	protected boolean card() {
		return true;
	}

	@Override
	protected void versionedRenderBehind(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCard(matrices, true);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		String subtitle = origin.isBlank() ? VersionedText.str(reviewKey(mode)) : PackConfirmCopy.displayOrigin(origin);
		drawCardHeader(matrices, title(mode, modpackName), subtitle, downloadSize(), historyWidth);
	}

	private String downloadSize() {
		if (mode != UpdatePreview.Mode.UPDATE || preview.uncachedAcquisitionBytes() <= 0) return "";
		return VersionedText
				.str("automodpack.browser.downloadCost", UiFormat.formatSize(preview.uncachedAcquisitionBytes()));
	}

	private record ModeText(String title, String namedTitle, String review, String action) {}

	private static final Map<UpdatePreview.Mode, ModeText> MODE_TEXT = Map
			.of(
					UpdatePreview.Mode.UPDATE,
					new ModeText(
							"automodpack.update.title", "automodpack.update.updateNamed",
							"automodpack.update.reviewUpdate", "automodpack.update.apply"),
					UpdatePreview.Mode.DEACTIVATION,
					new ModeText(
							"automodpack.update.deactivationTitle", "automodpack.update.deactivateNamed",
							"automodpack.update.reviewDeactivation", "automodpack.update.deactivate"),
					UpdatePreview.Mode.REMOVAL,
					new ModeText(
							"automodpack.update.removalTitle", "automodpack.update.removeNamed",
							"automodpack.update.reviewRemoval", "automodpack.update.remove"),
					UpdatePreview.Mode.ROLLBACK,
					new ModeText(
							"automodpack.update.rollbackTitle", "automodpack.update.rollbackNamed",
							"automodpack.update.reviewRollback", "automodpack.update.rollbackApply"));

	private static ModeText text(UpdatePreview.Mode mode) {
		return MODE_TEXT.get(mode);
	}

	static String titleKey(UpdatePreview.Mode mode) {
		return text(mode).title();
	}

	static String title(UpdatePreview.Mode mode, String modpackName) {
		return modpackName.isBlank() ? VersionedText.str(titleKey(mode))
				: VersionedText.str(text(mode).namedTitle(), modpackName);
	}

	static String reviewKey(UpdatePreview.Mode mode) {
		return text(mode).review();
	}

	static String actionKey(UpdatePreview.Mode mode) {
		return text(mode).action();
	}

	@Override
	public void tick() {
		super.tick();
		if (actions == null) return;
		if (actions.reviewClosed().getAsBoolean()) {
			finished = true;
			ScreenImpl.setScreen(parent);
		}
	}

	@Override
	public void onClose() {
		cancel();
	}
}
