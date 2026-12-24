package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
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
import pl.skidam.automodpack.client.ui.widget.ListChrome;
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
import pl.skidam.automodpack_core.screen.VersionSwitchNotice;
import pl.skidam.automodpack_core.update.ActivePacks;
import pl.skidam.automodpack_core.update.UpdatePreview;

/** Confirm before an update starts; unverified jars show a list and gate the primary button behind a read countdown. */
public final class PackConfirmScreen extends VersionedScreen {
	/** The unverified jar list shows at most five rows and scrolls past that. */
	private static final int JAR_ROWS = 5;
	private static final int TIMER_SECONDS = 10;
	private static final int FACT_HEIGHT = 12;
	/** The rows a short screen leaves in the list box before it takes room from anything else. */
	private static final int SHORT_JAR_ROWS = 3;
	private static final int LIST_GAP = 3;
	private static final int LIST_PADDING = 3;
	/** The notice text starts this far from its bar. */
	private static final int NOTICE_INDENT = 8;
	private static final int TIGHT_BUTTON_GAP = 6;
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
	private String headerSize = "";
	private List<Fact> facts = List.of();
	private int factsTop;
	/** Whether the notice would not fit between the usual gaps, so the card closes them up. */
	private boolean tight;
	private int modFacts;
	private int listTop;
	private int listBottom;
	private int noticeTop;
	private int noticeBottom;
	private List<MutableComponent> existingModsLines = List.of();
	private int existingModsTop;
	private int historyWidth;

	/** One row of the card: a label at the left and its value at the right. */
	private record Fact(MutableComponent label, MutableComponent value, int indent) {}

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

	@Override
	protected void init() {
		super.init();
		originFull = Objects.requireNonNullElse(firstInstall ? welcome.origin() : later.origin(), "");
		refreshUnverifiedFiles();
		if (unverified && !unverifiedFiles.isEmpty()) countdown.restart();
		else countdown.finish();

		headerTitle = buildTitle();
		headerSubtitle = PackConfirmCopy.displayOrigin(originFull);
		headerSize = buildSize();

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

	@Override
	protected boolean card() {
		return true;
	}

	@Override
	protected int buttonGap() {
		return tight ? TIGHT_BUTTON_GAP : super.buttonGap();
	}

	/** The space between the line under the header and the first number. */
	private int factsGap() {
		return tight ? ActionAreaLayout.SEAM : LINE_HEIGHT;
	}

	private String buildTitle() {
		String packName = target().manifest().modpackName();
		if (firstInstall) return packName.isBlank() ? this.title.getString() : packName;
		return UpdatePreviewScreen.title(laterPreview.mode(), packName);
	}

	private String buildSize() {
		OptionalLong download = firstInstall ? welcome.uncachedTargetBytes()
				: OptionalLong.of(laterPreview.uncachedAcquisitionBytes());
		if (download.isEmpty()) return UiFormat.formatSize(PackConfirmCopy.selectedBytes(target()));
		if (download.getAsLong() <= 0) return "";
		return VersionedText.str("automodpack.browser.downloadCost", UiFormat.formatSize(download.getAsLong()));
	}

	/** The pack in numbers, the most important rows first; a short screen joins the rows after the mods into one line. */
	private List<Fact> buildFacts() {
		List<Fact> rows = new ArrayList<>();
		int mods = PackConfirmCopy.selectedJarCount(target());
		int unlisted = unverifiedFiles.size();
		boolean lookedUp = unreachableProviders().isEmpty();
		rows.add(fact("automodpack.confirm.mods", mods));
		if (mods > 0) {
			if (mods > unlisted || lookedUp) {
				Fact listed = fact("automodpack.confirm.mods.listed", mods - unlisted);
				rows.add(
						new Fact(
								listed.label().withStyle(ChatFormatting.GRAY),
								listed.value().withStyle(ChatFormatting.GRAY), GAP_TEXT));
			}
			if (unlisted > 0) {
				// Only a finished lookup says that a file is nowhere else.
				Fact row = fact(
						lookedUp ? "automodpack.confirm.mods.unlisted" : "automodpack.confirm.mods.unchecked",
						unlisted);
				rows.add(new Fact(accented(row.label()), accented(row.value()), GAP_TEXT));
			}
		}
		modFacts = rows.size();
		int resourcePacks = resourcePacks();
		if (resourcePacks > 0) rows.add(fact("automodpack.confirm.resourcePacks", resourcePacks));
		int shaders = shaderPacks();
		if (shaders > 0) rows.add(fact("automodpack.confirm.shaders", shaders));
		int others = PackConfirmCopy.selectedOtherCount(target());
		if (others > 0) rows.add(fact("automodpack.confirm.otherFiles", others));
		String groups = PackConfirmCopy.selectedGroups(target());
		if (!groups.isEmpty()) rows.add(fact("automodpack.confirm.groups", groups));
		return rows;
	}

	/** "2 resource packs, 1 shader pack, 4 other files", for a screen without room for a row each. */
	private String otherContents() {
		List<String> parts = new ArrayList<>();
		addCount(parts, resourcePacks(), "automodpack.confirm.count.resourcePacks");
		addCount(parts, shaderPacks(), "automodpack.confirm.count.shaders");
		addCount(parts, PackConfirmCopy.selectedOtherCount(target()), "automodpack.stateHistory.otherFiles");
		return String.join(", ", parts);
	}

	private static void addCount(List<String> parts, int count, String key) {
		if (count > 0) parts.add(UiFormat.plural(count, key).getString());
	}

	private int resourcePacks() {
		return PackConfirmCopy.selectedPackCount(target(), ActivePacks::resourcePackName);
	}

	private int shaderPacks() {
		return PackConfirmCopy.selectedPackCount(target(), ActivePacks::shaderPackName);
	}

	private static Fact fact(String key, Object value) {
		return new Fact(VersionedText.text(key), VersionedText.literal(String.valueOf(value)), 0);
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
			primaryButton.setMessage(
					countdownLabel(
							this.font, primaryBaseLabel, countdown.secondsRemaining(), primaryButton.getWidth()));
		} else {
			primaryButton.setMessage(primaryBaseLabel);
		}
	}

	/**
	 * One card: header, the pack in numbers, the unlisted jars in a list box, the notice with its bar, the checkboxes
	 * and the buttons. A short screen gives the notice its room first: the list shrinks and scrolls, then the
	 * numbers after the mods share one line. The mod counts always stay.
	 */
	private void layoutBody(ActionRow footer, boolean notes) {
		int bodyLeft = dialogLeft();
		int bodyWidth = dialogWidth();
		tight = false;
		List<MutableComponent> lines = noticeLines(bodyWidth - 2 * NOTICE_INDENT, false);
		List<CheckboxWidget> stack = new ArrayList<>();
		if (leftoverCheckbox != null) stack.add(leftoverCheckbox);
		if (launchWritesCheckbox != null) stack.add(launchWritesCheckbox);
		existingModsLines = existingModsLines();
		facts = new ArrayList<>(buildFacts());
		int jarRows = Math.min(unverifiedFiles.size(), JAR_ROWS);
		int noticeHeight = lines.size() * LINE_HEIGHT;
		int room = dialogRoom() - noticeHeight - dialogFrameHeight(stackHeight(stack), footer);
		while (contentHeight(jarRows) > room && jarRows > SHORT_JAR_ROWS) jarRows--;
		if (contentHeight(jarRows) > room) {
			// The checkbox tooltip says the same.
			room += adviceHeight();
			existingModsLines = List.of();
		}
		if (contentHeight(jarRows) > room && facts.size() > modFacts + 1) {
			// The rows after the mods say the same on one line.
			facts.subList(modFacts, facts.size()).clear();
			String line = otherContents();
			if (!line.isEmpty()) {
				MutableComponent label = VersionedText.literal(truncateToWidth(this.font, line, bodyWidth))
						.withStyle(ChatFormatting.GRAY);
				facts.add(new Fact(label, VersionedText.literal(""), 0));
			}
		}
		while (contentHeight(jarRows) > room && jarRows > 1) jarRows--;
		if (contentHeight(jarRows) > room && facts.size() > modFacts) facts.remove(facts.size() - 1);
		if (contentHeight(jarRows) > room) {
			tight = true;
			lines.removeIf(line -> line.getString().isEmpty());
			noticeHeight = lines.size() * LINE_HEIGHT;
		}

		Dialog dialog = layoutDialog(contentHeight(jarRows), noticeHeight, stackHeight(stack), footer);
		int titleTop = dialog.titleTop();
		historyWidth = 0;
		if (notes) {
			Component historyText = VersionedText.text("automodpack.management.history");
			historyWidth = Math.max(54, this.font.width(historyText) + 14);
			this.addRenderableWidget(
					ListControlButton.label(
							this.font, bodyLeft + bodyWidth - historyWidth, titleTop - 5, historyWidth, 16, historyText,
							button -> openHistory()));
		}
		factsTop = titleTop + cardHeaderHeight(!headerSubtitle.isEmpty()) + factsGap();
		listTop = factsTop + facts.size() * FACT_HEIGHT + LIST_GAP;
		listBottom = listTop;
		if (jarRows > 0) {
			listBottom += listHeight(jarRows);
			// Four pixels in from both edges of the box, with the scrollbar inside it.
			this.addRenderableWidget(
					new UnverifiedJarList(
							this.minecraft, this.width - CARD_SCROLLBAR, this.height, cardScrollWidth() - 8,
							listTop + LIST_PADDING, listBottom - LIST_PADDING, unverifiedFiles));
		}
		noticeTop = dialog.bodyTop();
		noticeBottom = noticeTop + Math.max(0, dialog.bodyBottom() - noticeTop) / LINE_HEIGHT * LINE_HEIGHT;
		if (noticeHeight > noticeBottom - noticeTop && !unverifiedFiles.isEmpty()) {
			lines = noticeLines(bodyWidth - 2 * NOTICE_INDENT, true);
			lines.removeIf(line -> line.getString().isEmpty());
		}
		addCardLines(NOTICE_INDENT, noticeTop, noticeBottom, lines);
		existingModsTop = dialog.stackTop();
		addCheckboxStack(stack, dialog.stackTop() + adviceHeight());
		this.addActionAreaAt(dialog.actionsTop(), footer);
	}

	private int contentHeight(int jarRows) {
		int height = cardHeaderHeight(!headerSubtitle.isEmpty()) + factsGap() + facts.size() * FACT_HEIGHT;
		return jarRows > 0 ? height + LIST_GAP + listHeight(jarRows) : height - (FACT_HEIGHT - LINE_HEIGHT);
	}

	private static int listHeight(int jarRows) {
		return jarRows * UnverifiedJarList.ROW_HEIGHT + 2 * LIST_PADDING;
	}

	private int adviceHeight() {
		return existingModsLines.isEmpty() ? 0 : existingModsLines.size() * LINE_HEIGHT + ActionAreaLayout.SEAM;
	}

	private int stackHeight(List<CheckboxWidget> stack) {
		return adviceHeight() + checkboxStackHeight(stack);
	}

	/**
	 * What the player has to know before they press Install, next to the bar. The malware warning comes last, or first
	 * when the rest has to scroll.
	 */
	private List<MutableComponent> noticeLines(int wrapWidth, boolean malwareFirst) {
		List<MutableComponent> lines = new ArrayList<>();
		if (malwareFirst) {
			lines.addAll(malwareLines(wrapWidth));
			lines.add(blankLine());
		}
		appendVersionSwitchLines(lines, wrapWidth);
		if (laterPreview != null && laterPreview.mode() == UpdatePreview.Mode.ROLLBACK) {
			lines.addAll(wrapParagraph(this.font, VersionedText.str("automodpack.update.rollbackDetaches"), wrapWidth));
			lines.add(blankLine());
		}
		int before = lines.size();
		appendGroupLines(lines, wrapWidth);
		if (lines.size() > before) lines.add(blankLine());
		if (unverifiedFiles.isEmpty()) {
			lines.addAll(wrapParagraph(this.font, VersionedText.str("automodpack.confirm.listed"), wrapWidth));
			return lines;
		}
		lines.addAll(
				wrapParagraph(
						this.font,
						unreachableProviders().isEmpty() ? PackConfirmCopy.unlistedNotice(unverifiedFiles.size())
								: PackConfirmCopy.unreachableNotice(unreachableProviders()),
						wrapWidth));
		if (!malwareFirst) {
			lines.add(blankLine());
			lines.addAll(malwareLines(wrapWidth));
		}
		return lines;
	}

	private List<MutableComponent> malwareLines(int wrapWidth) {
		return accentParagraph(this.font, VersionedText.str("automodpack.confirm.malware"), wrapWidth);
	}

	private void appendVersionSwitchLines(List<MutableComponent> lines, int wrapWidth) {
		VersionSwitchNotice notice = firstInstall ? welcome.versionSwitch()
				: VersionSwitchNotice.of(laterPreview.restartReasons());
		String text = PackConfirmCopy.versionSwitch(notice, target());
		if (text.isEmpty()) return;
		lines.addAll(accentParagraph(this.font, text, wrapWidth));
		lines.add(blankLine());
	}

	private void appendGroupLines(List<MutableComponent> lines, int wrapWidth) {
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
				ChatFormatting.GRAY);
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
	protected void versionedRenderBehind(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCard(matrices, !headerSubtitle.isEmpty());
		int left = dialogLeft();
		if (listBottom > listTop) {
			ListChrome.drawPanel(matrices, left, listTop, left + dialogWidth(), listBottom, 0);
		}
		matrices.fill(
				left, noticeTop - 1, left + 2, noticeBottom,
				unverifiedFiles.isEmpty() ? ListChrome.ACCENT_INACTIVE : CARD_ACCENT);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCardHeader(matrices, headerTitle, headerSubtitle, headerSize, historyWidth);
		int left = dialogLeft();
		int right = left + dialogWidth();
		int y = factsTop;
		for (Fact fact : facts) {
			drawTextWithShadow(matrices, this.font, fact.label(), left + fact.indent(), y, TextColors.WHITE);
			drawTextWithShadow(
					matrices, this.font, fact.value(), right - this.font.width(fact.value()), y, TextColors.WHITE);
			y += FACT_HEIGHT;
		}
		for (int line = 0; line < existingModsLines.size(); line++) {
			drawTextWithShadow(
					matrices, this.font, existingModsLines.get(line), left, existingModsTop + line * LINE_HEIGHT,
					TextColors.WHITE);
		}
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
