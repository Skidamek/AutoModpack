package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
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
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack.client.ui.widget.Countdown;
import pl.skidam.automodpack.client.ui.widget.ListControlButton;
import pl.skidam.automodpack.client.ui.widget.UnverifiedJarList;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.HistoryViewRequest;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ReviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.SourceCounts;
import pl.skidam.automodpack_core.screen.VersionSwitchNotice;
import pl.skidam.automodpack_core.update.UpdatePreview;

/** Confirm before an update starts; unverified jars show a red-accented list and gate the primary button behind a read countdown. */
public final class PackConfirmScreen extends VersionedScreen {
	/** The unverified jar list shows at most five rows and scrolls past that. */
	private static final int JAR_ROWS = 5;
	private static final int TIMER_SECONDS = 10;
	private final ReviewPayload welcome;
	private final PreviewPayload later;
	private final ReviewConsent actions;
	private final boolean firstInstall;
	private final List<String> ownMods;
	private final boolean unverified;
	private final Screen parent;
	private final UpdatePreview laterPreview;
	private final Runnable laterContinue;
	private final Runnable laterCancel;
	private final Countdown countdown = new Countdown(TIMER_SECONDS);
	private final List<UnverifiedJarList.UnverifiedFile> unverifiedFiles = new ArrayList<>();
	private boolean keepExistingMods;
	private boolean launchWrites;
	private boolean finished;
	private Component primaryBaseLabel;
	private AbstractWidget cancelButton;
	private AbstractWidget primaryButton;
	private CheckboxWidget leftoverCheckbox;
	private CheckboxWidget launchWritesCheckbox;
	private String originFull = "";
	private String headerTitle = "";
	private String headerSubtitle = "";
	private int titleTop;
	private List<MutableComponent> existingModsLines = List.of();
	private int existingModsTop;
	private int historyWidth;

	/** First-install confirm; every selected jar matched Modrinth or CurseForge unless unverified jars were picked. */
	public PackConfirmScreen(ReviewPayload payload) {
		super(VersionedText.text("automodpack.firstConnect.title"));
		this.welcome = Objects.requireNonNull(payload, "payload");
		this.later = null;
		this.actions = payload.actions();
		this.firstInstall = true;
		this.unverified = !payload.unverifiedJarPaths().isEmpty();
		this.ownMods = payload.firstInstallLocalModPaths();
		this.keepExistingMods = payload.keepExistingMods();
		this.launchWrites = payload.launchWritesUnverified();
		this.parent = null;
		this.laterPreview = null;
		this.laterContinue = null;
		this.laterCancel = null;
	}

	/** Confirm before writing unverified jars on a later update or generation rollback. */
	public PackConfirmScreen(Screen parent, PreviewPayload payload) {
		super(VersionedText.text(UpdatePreviewScreen.titleKey(payload.preview().mode())));
		this.welcome = null;
		this.later = Objects.requireNonNull(payload, "payload");
		this.actions = Objects.requireNonNull(payload.actions(), "actions");
		this.firstInstall = false;
		this.unverified = true;
		this.launchWrites = payload.launchWritesUnverified();
		this.parent = parent;
		this.laterPreview = Objects.requireNonNull(payload.preview(), "preview");
		this.ownMods = laterPreview.mode() == UpdatePreview.Mode.UPDATE ? laterPreview.unownedLocalMods() : List.of();
		this.keepExistingMods = !actions.localModArchive().getAsBoolean();
		this.laterContinue = Objects.requireNonNull(payload.continueAction(), "continueAction");
		this.laterCancel = Objects.requireNonNull(payload.cancelAction(), "cancelAction");
	}

	private SelectedModpackTarget target() {
		return firstInstall ? welcome.target() : later.target();
	}

	private List<String> unverifiedJarPaths() {
		return firstInstall ? welcome.unverifiedJarPaths() : later.unverifiedJarPaths();
	}

	private Set<DownloadSource.Provider> unreachableProviders() {
		Set<DownloadSource.Provider> unreachable = firstInstall ? welcome.unreachableProviders()
				: later.unreachableProviders();
		return unreachable == null ? Set.of() : unreachable;
	}

	private SourceCounts sourceCounts() {
		return firstInstall ? welcome.sourceCounts() : later.sourceCounts();
	}

	@Override
	protected void init() {
		super.init();
		originFull = firstInstall ? welcome.origin() : "";
		refreshUnverifiedFiles();
		if (unverified && !unverifiedFiles.isEmpty()) countdown.restart();
		else countdown.finish();

		headerTitle = this.title.getString();
		headerSubtitle = buildHeaderSubtitle();

		boolean customize = PackConfirmCopy.canCustomize(target().manifest())
				&& (firstInstall || actions.reviewActive().getAsBoolean());
		boolean notes = firstInstall ? Changelogs.hasNotes(welcome.patchNotes())
				: laterPreview != null && Changelogs.hasNotes(laterPreview.journal());

		Component cancelLabel = VersionedText.text("automodpack.back");
		primaryBaseLabel = VersionedText.text(
				firstInstall ? "automodpack.firstConnect.download"
						: UpdatePreviewScreen.actionKey(laterPreview.mode()));
		ActionDefinition cancelAction = secondaryAction(cancelLabel, button -> cancel());
		ActionDefinition customizeAction = customize
				? optionalAction(PackConfirmCopy.customizeLabel(), button -> customize())
				: null;
		ActionDefinition reviewAction = optionalAction(
				VersionedText.text("automodpack.browser.reviewFiles"), button -> openFiles());
		ActionDefinition primaryDef = primaryAction(primaryBaseLabel, button -> confirm());

		List<ActionDefinition> footerActions = new ArrayList<>();
		footerActions.add(cancelAction);
		if (customizeAction != null) footerActions.add(customizeAction);
		footerActions.add(reviewAction);
		footerActions.add(primaryDef);
		ActionRow footer = actionRow(ActionAreaLayout.RowKind.FOOTER, footerActions.toArray(ActionDefinition[]::new));

		leftoverCheckbox = null;
		if (!ownMods.isEmpty()) {
			leftoverCheckbox = new CheckboxWidget(
					this.font, checkboxLeft(), 0, checkboxWidth(), PackConfirmCopy.leftoverLabel(ownMods.size()),
					!keepExistingMods, value -> {
						keepExistingMods = !value;
						(firstInstall ? actions.setFirstInstallLocalModCleanup() : actions.setLocalModCleanup())
								.accept(value);
						rebuild();
					});
			String joined = String.join("\n", wrapToWidth(this.font, String.join(", ", ownMods), 240, 8));
			VersionedScreen.setTooltip(
					leftoverCheckbox, VersionedText.text("automodpack.confirm.moveExistingTooltip", joined));
		}
		launchWritesCheckbox = null;
		if (actions != null && unverified) {
			launchWritesCheckbox = new CheckboxWidget(
					this.font, checkboxLeft(), 0, checkboxWidth(), PackConfirmCopy.launchWritesLabel(), launchWrites,
					value -> {
						launchWrites = value;
						actions.setLaunchWritesUnverified().accept(value);
					});
			VersionedScreen.setTooltip(launchWritesCheckbox, PackConfirmCopy.launchWritesTooltip());
		}

		layoutBody(footer, notes);
		cancelButton = cancelAction.widget();
		primaryButton = primaryDef.widget();
		updatePrimaryButton();
		if (unverified) this.setFocused(cancelButton);
	}

	private String buildHeaderSubtitle() {
		List<String> parts = new ArrayList<>();
		String origin = PackConfirmCopy.displayOrigin(originFull);
		if (!origin.isBlank()) parts.add(origin);
		String packName = target().manifest().modpackName();
		if (!packName.isBlank()) parts.add("\"" + truncateToWidth(this.font, packName, 140) + "\"");
		int fileCount = target().flatTarget().list == null ? 0 : target().flatTarget().list.size();
		parts.add(UiFormat.plural(fileCount, "automodpack.confirm.fileCount").getString());
		if (firstInstall && welcome.uncachedTargetBytes().isPresent()) {
			parts.add(
					VersionedText.str(
							"automodpack.browser.downloadCost",
							UiFormat.formatSize(welcome.uncachedTargetBytes().getAsLong())));
		} else {
			parts.add(UiFormat.formatSize(PackConfirmCopy.selectedBytes(target())));
		}
		return String.join(" · ", parts);
	}

	private void refreshUnverifiedFiles() {
		unverifiedFiles.clear();
		for (String path : unverifiedJarPaths()) {
			unverifiedFiles
					.add(new UnverifiedJarList.UnverifiedFile(path, PackConfirmCopy.selectedJarSize(target(), path)));
		}
	}

	private boolean locked() {
		return unverified && !unverifiedFiles.isEmpty() && countdown.running();
	}

	private void updatePrimaryButton() {
		if (primaryButton == null) return;
		boolean locked = locked();
		primaryButton.active = !locked;
		if (locked) {
			primaryButton.setMessage(countdownLabel(primaryBaseLabel, countdown.secondsRemaining()));
		} else {
			primaryButton.setMessage(primaryBaseLabel);
		}
	}

	/**
	 * One dialog block: title and summary, the unverified jars in a capped list box, the explanation, the
	 * checkboxes, then the buttons. The jar list rides with the header so only the explanation ever scrolls.
	 */
	private void layoutBody(ActionRow footer, boolean notes) {
		int bodyLeft = dialogLeft();
		int bodyWidth = dialogWidth();
		List<MutableComponent> lines = bodyLines(bodyWidth);
		int jarListHeight = 0;
		if (unverified) {
			jarListHeight = Math.min(Math.max(1, unverifiedFiles.size()), JAR_ROWS) * UnverifiedJarList.ROW_HEIGHT + 2;
		}
		List<CheckboxWidget> stack = new ArrayList<>();
		if (leftoverCheckbox != null) stack.add(leftoverCheckbox);
		if (launchWritesCheckbox != null) stack.add(launchWritesCheckbox);
		existingModsLines = existingModsLines();
		int adviceHeight = existingModsLines.isEmpty() ? 0
				: existingModsLines.size() * LINE_HEIGHT + ActionAreaLayout.SEAM;
		int stackHeight = adviceHeight + checkboxStackHeight(stack);
		int header = 2 * LINE_HEIGHT + (jarListHeight > 0 ? LINE_HEIGHT + jarListHeight : 0);
		Dialog dialog = layoutDialog(header, lines.size() * LINE_HEIGHT, stackHeight, footer);
		titleTop = dialog.titleTop();
		historyWidth = 0;
		if (notes) {
			Component historyText = VersionedText.text("automodpack.management.history");
			historyWidth = Math.max(54, this.font.width(historyText) + 14);
			this.addRenderableWidget(
					ListControlButton.label(
							this.font, bodyLeft + bodyWidth - historyWidth, titleTop - 4, historyWidth, 16, historyText,
							button -> openHistory()));
		}
		if (jarListHeight > 0) {
			int listTop = titleTop + 3 * LINE_HEIGHT;
			this.addRenderableWidget(
					new UnverifiedJarList(
							this.minecraft, this.width, this.height, bodyWidth, listTop, listTop + jarListHeight,
							unverifiedFiles));
		}
		this.addDialogBody(dialog, lines);
		existingModsTop = dialog.stackTop();
		addCheckboxStack(stack, dialog.stackTop() + adviceHeight);
		this.addActionAreaAt(dialog.actionsTop(), footer);
	}

	private List<MutableComponent> bodyLines(int wrapWidth) {
		if (!unverified) {
			List<MutableComponent> lines = new ArrayList<>();
			appendVersionSwitchLines(lines, wrapWidth);
			appendGroupLines(lines, wrapWidth);
			appendVerificationLines(lines, wrapWidth);
			if (!lines.isEmpty()) lines.add(blankLine());
			lines.addAll(
					wrapParagraph(
							this.font, VersionedText.str("automodpack.confirm.matchedHonesty"), wrapWidth,
							ChatFormatting.WHITE));
			lines.add(blankLine());
			lines.addAll(
					wrapParagraph(
							this.font, VersionedText.str("automodpack.confirm.computerRisk"), wrapWidth,
							ChatFormatting.GRAY));
			lines.add(blankLine());
			lines.addAll(
					wrapParagraph(
							this.font, VersionedText.str("automodpack.confirm.commands"), wrapWidth,
							ChatFormatting.YELLOW));
			return lines;
		}

		List<MutableComponent> warningLines = new ArrayList<>();
		appendVersionSwitchLines(warningLines, wrapWidth);
		int jars = PackConfirmCopy.selectedJarCount(target());
		warningLines.addAll(
				wrapParagraph(
						this.font, PackConfirmCopy.unverifiedCount(unverifiedFiles.size(), jars), wrapWidth,
						ChatFormatting.RED));
		if (!unreachableProviders().isEmpty()) {
			warningLines.add(blankLine());
			warningLines.addAll(
					wrapParagraph(
							this.font, PackConfirmCopy.unreachableNotice(unreachableProviders()), wrapWidth,
							ChatFormatting.YELLOW));
		}
		warningLines.add(blankLine());
		warningLines.addAll(
				wrapParagraph(
						this.font, VersionedText.str("automodpack.confirm.unverifiedExplain"), wrapWidth,
						ChatFormatting.GRAY));
		warningLines.add(blankLine());
		warningLines.addAll(
				wrapParagraph(
						this.font, VersionedText.str("automodpack.confirm.computerRisk"), wrapWidth,
						ChatFormatting.RED));
		if (laterPreview != null && laterPreview.mode() == UpdatePreview.Mode.ROLLBACK) {
			warningLines.add(blankLine());
			warningLines.addAll(
					wrapParagraph(
							this.font, VersionedText.str("automodpack.update.rollbackDetaches"), wrapWidth,
							ChatFormatting.YELLOW));
		}
		List<MutableComponent> metaLines = new ArrayList<>();
		appendGroupLines(metaLines, wrapWidth);
		appendVerificationLines(metaLines, wrapWidth);
		if (!metaLines.isEmpty()) {
			warningLines.add(blankLine());
			warningLines.addAll(metaLines);
		}

		return warningLines;
	}

	private void appendVersionSwitchLines(List<MutableComponent> lines, int wrapWidth) {
		VersionSwitchNotice notice = firstInstall ? welcome.versionSwitch()
				: VersionSwitchNotice.of(laterPreview.restartReasons());
		String text = PackConfirmCopy.versionSwitch(notice, target());
		if (text.isEmpty()) return;
		lines.addAll(wrapParagraph(this.font, text, wrapWidth, ChatFormatting.YELLOW));
		lines.add(blankLine());
	}

	private void appendGroupLines(List<MutableComponent> lines, int wrapWidth) {
		if (target().manifest().hasChoosableGroups()) {
			String included = PackConfirmCopy.includedGroups(target());
			if (!included.isEmpty()) lines.addAll(wrapParagraph(this.font, included, wrapWidth, ChatFormatting.GREEN));
		}
		String stale = PackConfirmCopy.staleRequestedGroups(target());
		if (!stale.isEmpty()) lines.addAll(wrapParagraph(this.font, stale, wrapWidth, ChatFormatting.RED));
		String unavailable = PackConfirmCopy.requestedUnavailableGroups(target());
		if (!unavailable.isEmpty()) lines.addAll(wrapParagraph(this.font, unavailable, wrapWidth, ChatFormatting.RED));
	}

	/** What happens to the player's own mods, right above the checkbox that decides it so it never scrolls away. */
	private List<MutableComponent> existingModsLines() {
		if (leftoverCheckbox == null) return List.of();
		return wrapParagraph(
				this.font, PackConfirmCopy.existingMods(keepExistingMods, ownMods.size()), dialogWidth(),
				keepExistingMods ? ChatFormatting.YELLOW : ChatFormatting.GRAY);
	}

	private void appendVerificationLines(List<MutableComponent> lines, int wrapWidth) {
		SourceCounts counts = sourceCounts();
		if (counts == null) return;
		if (counts.modrinth() > 0) {
			lines.addAll(
					wrapParagraph(
							this.font, VersionedText.str("automodpack.confirm.matchedModrinth", counts.modrinth()),
							wrapWidth, ChatFormatting.GREEN));
		}
		if (counts.curseforge() > 0) {
			lines.addAll(
					wrapParagraph(
							this.font, VersionedText.str("automodpack.confirm.matchedCurseforge", counts.curseforge()),
							wrapWidth, ChatFormatting.GREEN));
		}
		if (counts.serverOnly() > 0) {
			lines.addAll(
					wrapParagraph(
							this.font, VersionedText.str("automodpack.confirm.matchedServerOnly", counts.serverOnly()),
							wrapWidth, ChatFormatting.YELLOW));
		}
	}

	private void confirm() {
		if (finished) return;
		if (unverified && !unverifiedFiles.isEmpty() && countdown.running()) return;
		if (firstInstall) {
			if (!actions.reviewActive().getAsBoolean()) return;
			finished = true;
			actions.setFirstInstallLocalModCleanup().accept(!keepExistingMods);
			ScreenManager.waiting(actions.cancelFromPlayer());
			actions.startConfirmedUpdate().run();
			return;
		}
		finished = true;
		ScreenManager.waiting(actions.cancelFromPlayer());
		laterContinue.run();
	}

	private void customize() {
		if (finished) return;
		Consumer<SelectionIntent> action = intent -> {
			try {
				if (!unverified && !actions.reviewActive().getAsBoolean()) {
					throw new IllegalStateException("Modpack confirmation is no longer active");
				}
				if (firstInstall) actions.setFirstInstallLocalModCleanup().accept(!keepExistingMods);
				actions.reselectAndPreview().accept(intent);
			} catch (RuntimeException e) {
				finished = false;
				ScreenManager.failure(
						FailureRequest.of(
								e, "automodpack.error.update", FailureCategory.UPDATE, FailureDestination.MULTIPLAYER,
								null));
			}
		};
		ScreenImpl.setScreen(
				GroupSelectionScreen.forReview(
						this, target(), originFull.isBlank() ? "" : PackConfirmCopy.displayOrigin(originFull),
						laterPreview == null ? Set.of() : laterPreview.groupConsequences().newGroups(), actions,
						action));
	}

	private void openFiles() {
		if (firstInstall) {
			ScreenImpl.setScreen(
					new ChangeBrowserScreen(
							this, VersionedText.text("automodpack.browser.previewTitle"),
							VersionedText.text("automodpack.firstConnect.description"), welcome.catalogue(),
							PackWorkspace.groupNames(target().manifest()), null, "",
							PackConfirmCopy.selectedBytes(target()), "").withMerged(target().manifest().mergedPaths()));
			return;
		}
		ChangeBrowserScreen browser = new ChangeBrowserScreen(
				this, VersionedText.text("automodpack.browser.previewTitle"),
				VersionedText.text(UpdatePreviewScreen.reviewKey(laterPreview.mode())), laterPreview.changeSet(),
				laterPreview.featureNames(), null, "", laterPreview.uncachedAcquisitionBytes(), "")
				.withMerged(laterPreview.mergedPaths());
		if (laterPreview.mode() == UpdatePreview.Mode.UPDATE || laterPreview.mode() == UpdatePreview.Mode.ROLLBACK) {
			browser.withAllFiles(laterPreview.finalContents());
		}
		ScreenImpl.setScreen(browser);
	}

	private void openHistory() {
		var history = firstInstall ? welcome.patchNotes() : laterPreview.journal();
		String name = target().manifest().modpackName();
		ScreenImpl.setScreen(new ContentHistoryScreen(this, new HistoryViewRequest(history, -1, name, () -> {})));
	}

	private void cancel() {
		if (firstInstall) {
			if (actions.reviewActive().getAsBoolean()) actions.cancelConfirmation().run();
			finished = true;
			ScreenImpl.multiplayer();
			return;
		}
		if (!finished) laterCancel.run();
		finished = true;
		ScreenImpl.setScreen(parent);
	}

	@Override
	public void tick() {
		super.tick();
		countdown.tick();
		updatePrimaryButton();
		if (actions.reviewClosed().getAsBoolean()) {
			finished = true;
			if (firstInstall) ScreenImpl.multiplayer();
			else ScreenImpl.setScreen(parent);
		}
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCenteredTextWithShadow(
				matrices, this.font, VersionedText.literal(truncateToWidth(this.font, headerTitle, titleWidth()))
						.withStyle(ChatFormatting.BOLD),
				this.width / 2, titleTop, TextColors.WHITE);
		drawCenteredTextWithShadow(
				matrices, this.font, VersionedText.literal(truncateToWidth(this.font, headerSubtitle, dialogWidth()))
						.withStyle(ChatFormatting.GRAY),
				this.width / 2, titleTop + LINE_HEIGHT, TextColors.WHITE);
		for (int line = 0; line < existingModsLines.size(); line++) {
			drawCenteredTextWithShadow(
					matrices, this.font, existingModsLines.get(line), this.width / 2,
					existingModsTop + line * LINE_HEIGHT, TextColors.WHITE);
		}
	}

	/** The title stays centered, so a History button on its row takes its width from both sides. */
	private int titleWidth() {
		return Math.max(1, dialogWidth() - (historyWidth > 0 ? 2 * (historyWidth + ActionAreaLayout.SEAM) : 0));
	}

	@Override
	public boolean onKeyPress(int keyCode, int scanCode, int modifiers) {
		if (unverified && isEnterKey(keyCode)) return true;
		return super.onKeyPress(keyCode, scanCode, modifiers);
	}

	@Override
	public void onClose() {
		cancel();
	}
}
