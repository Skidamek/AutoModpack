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
	private static final int BODY = 420;
	private static final int HEADER_BOTTOM = 44;
	private static final int TIMER_SECONDS = 10;
	private final ReviewPayload welcome;
	private final PreviewPayload later;
	private final ReviewConsent actions;
	private final boolean firstInstall;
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

	/** First-install confirm; every selected jar matched Modrinth or CurseForge unless unverified jars were picked. */
	public PackConfirmScreen(ReviewPayload payload) {
		super(VersionedText.text("automodpack.firstConnect.title"));
		this.welcome = Objects.requireNonNull(payload, "payload");
		this.later = null;
		this.actions = payload.actions();
		this.firstInstall = true;
		this.unverified = !payload.unverifiedJarPaths().isEmpty();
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

		boolean leftover = firstInstall && !welcome.firstInstallLocalModPaths().isEmpty();
		boolean customize = PackConfirmCopy.canCustomize(target().manifest())
				&& (firstInstall || actions.reviewActive().getAsBoolean());
		boolean notes = firstInstall ? Changelogs.hasNotes(welcome.patchNotes())
				: laterPreview != null && Changelogs.hasNotes(laterPreview.journal());

		int rightX = panelLeft(BODY) + panelWidth(BODY);
		if (notes) {
			Component historyText = VersionedText.text("automodpack.management.history");
			int w = Math.max(54, this.font.width(historyText) + 14);
			rightX -= w;
			this.addRenderableWidget(
					ListControlButton.label(this.font, rightX, 12, w, 16, historyText, button -> openHistory()));
			rightX -= 4;
		}

		Component cancelLabel = VersionedText
				.text(firstInstall ? "automodpack.firstConnect.cancel" : "automodpack.back");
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
		this.addActionArea(BODY, this.height - 28, footer);

		int bodyLeft = panelLeft(BODY);
		int bodyWidth = panelWidth(BODY);

		leftoverCheckbox = null;
		if (leftover) {
			leftoverCheckbox = new CheckboxWidget(
					this.font, bodyLeft, 0, bodyWidth,
					PackConfirmCopy.leftoverLabel(welcome.firstInstallLocalModPaths().size()), keepExistingMods,
					value -> {
						keepExistingMods = value;
						actions.setFirstInstallLocalModCleanup().accept(!keepExistingMods);
						rebuild();
					});
			String joined = String
					.join("\n", wrapToWidth(this.font, String.join(", ", welcome.firstInstallLocalModPaths()), 240, 8));
			VersionedScreen
					.setTooltip(leftoverCheckbox, VersionedText.text("automodpack.confirm.leftoverTooltip", joined));
			this.addRenderableWidget(leftoverCheckbox);
		}
		launchWritesCheckbox = null;
		if (actions != null && unverified) {
			launchWritesCheckbox = new CheckboxWidget(
					this.font, bodyLeft, 0, bodyWidth, PackConfirmCopy.launchWritesLabel(), launchWrites, value -> {
						launchWrites = value;
						actions.setLaunchWritesUnverified().accept(value);
					});
			VersionedScreen.setTooltip(launchWritesCheckbox, PackConfirmCopy.launchWritesTooltip());
			this.addRenderableWidget(launchWritesCheckbox);
		}

		cancelButton = cancelAction.widget();
		primaryButton = primaryDef.widget();
		updatePrimaryButton();
		if (unverified) this.setFocused(cancelButton);

		int footerTop = actionAreaTop(BODY, this.height - 28, footer);
		layoutBody(footerTop);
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

	private void updatePrimaryButton() {
		if (primaryButton == null) return;
		boolean locked = unverified && !unverifiedFiles.isEmpty() && countdown.running();
		primaryButton.active = !locked;
		if (locked) {
			primaryButton.setMessage(primaryBaseLabel.copy().append(" (" + countdown.secondsRemaining() + "s)"));
		} else {
			primaryButton.setMessage(primaryBaseLabel);
		}
	}

	private void layoutBody(int footerTop) {
		int bodyLeft = panelLeft(BODY);
		int bodyWidth = panelWidth(BODY);
		int wrapWidth = Math.max(1, bodyWidth - 16);

		// Pin checkboxes left-aligned above the footer rail so every box shares one clean left edge.
		int contentBottom = footerTop - 6;
		if (launchWritesCheckbox != null) {
			contentBottom -= launchWritesCheckbox.boxHeight();
			launchWritesCheckbox.moveTo(bodyLeft, contentBottom);
			contentBottom -= 6;
		}
		if (leftoverCheckbox != null) {
			contentBottom -= leftoverCheckbox.boxHeight();
			leftoverCheckbox.moveTo(bodyLeft, contentBottom);
			contentBottom -= 6;
		}

		if (!unverified) {
			List<MutableComponent> lines = new ArrayList<>();
			appendVersionSwitchLines(lines, wrapWidth);
			appendGroupLines(lines, wrapWidth);
			appendExistingModsLine(lines, wrapWidth);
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
			int bodyHeight = Math.min(contentBottom - HEADER_BOTTOM, lines.size() * LINE_HEIGHT + 8);
			int top = HEADER_BOTTOM + Math.max(0, (contentBottom - HEADER_BOTTOM - bodyHeight) / 2);
			this.addScrollBody(BODY, top, top + bodyHeight, lines, false);
			return;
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
		appendExistingModsLine(metaLines, wrapWidth);
		appendVerificationLines(metaLines, wrapWidth);
		if (!metaLines.isEmpty()) {
			warningLines.add(blankLine());
			warningLines.addAll(metaLines);
		}

		int available = Math.max(LINE_HEIGHT * 4, contentBottom - HEADER_BOTTOM);
		int jarRows = Math.min(Math.max(1, unverifiedFiles.size()), 5);
		int jarListHeight = jarRows * UnverifiedJarList.ROW_HEIGHT + 2;
		int gap = 14;
		int warningHeight = Math
				.min(Math.max(LINE_HEIGHT * 3, available - jarListHeight - gap), warningLines.size() * LINE_HEIGHT + 4);
		int totalHeight = jarListHeight + gap + warningHeight;
		int top = HEADER_BOTTOM + Math.max(0, (available - totalHeight) / 2);

		this.addRenderableWidget(
				new UnverifiedJarList(
						this.minecraft, this.width, this.height, bodyWidth, top, top + jarListHeight, unverifiedFiles));
		this.addScrollBody(BODY, top + jarListHeight + gap, top + totalHeight, warningLines, false);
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

	private void appendExistingModsLine(List<MutableComponent> lines, int wrapWidth) {
		if (!firstInstall) return;
		String existing = PackConfirmCopy.existingMods(keepExistingMods, welcome.firstInstallLocalModPaths().size());
		if (!existing.isEmpty()) {
			lines.addAll(
					wrapParagraph(
							this.font, existing, wrapWidth,
							keepExistingMods ? ChatFormatting.YELLOW : ChatFormatting.GRAY));
		}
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
						this, target(), originFull.isBlank() ? "" : PackConfirmCopy.displayOrigin(originFull), actions,
						action));
	}

	private void openFiles() {
		if (firstInstall) {
			ScreenImpl.setScreen(
					new ChangeBrowserScreen(
							this, VersionedText.text("automodpack.browser.previewTitle"),
							VersionedText.text("automodpack.firstConnect.description"), welcome.catalogue(),
							PackWorkspace.groupNames(target().manifest()), null, List.of(),
							PackConfirmCopy.selectedBytes(target()), ""));
			return;
		}
		ScreenImpl.setScreen(
				new ChangeBrowserScreen(
						this, VersionedText.text("automodpack.browser.previewTitle"),
						VersionedText.text(UpdatePreviewScreen.reviewKey(laterPreview.mode())),
						laterPreview.changeSet(), laterPreview.featureNames(), null, List.of(),
						laterPreview.uncachedAcquisitionBytes(), ""));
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
				matrices, this.font,
				VersionedText.literal(truncateToWidth(this.font, headerTitle, panelWidth(BODY) - 140))
						.withStyle(ChatFormatting.BOLD),
				this.width / 2, 12, TextColors.WHITE);
		drawCenteredTextWithShadow(
				matrices, this.font, VersionedText.literal(truncateToWidth(this.font, headerSubtitle, panelWidth(BODY)))
						.withStyle(ChatFormatting.GRAY),
				this.width / 2, 26, TextColors.WHITE);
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
