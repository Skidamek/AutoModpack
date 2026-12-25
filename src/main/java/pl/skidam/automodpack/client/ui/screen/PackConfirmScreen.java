package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.UiText;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack.client.ui.widget.Countdown;
import pl.skidam.automodpack.client.ui.widget.ListChrome;
import pl.skidam.automodpack.client.ui.widget.UnverifiedJarList;
import pl.skidam.automodpack_core.client.InstalledPacks;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.DialogLayout;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ReviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.VersionSwitchNotice;
import pl.skidam.automodpack_core.update.ActivePacks;
import pl.skidam.automodpack_core.update.UpdatePreview;

/** Confirm before an update starts; unverified jars show a list and gate the primary button behind a read countdown. */
public final class PackConfirmScreen extends ReviewScreen {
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
	private final boolean firstInstall;
	private final List<String> ownMods;
	private final boolean unverified;
	private final Screen parent;
	private final UpdatePreview laterPreview;
	private final SelectedModpackTarget target;
	private final Set<DownloadSource.Provider> unreachable;
	private final String origin;
	private final Runnable laterContinue;
	private final Runnable laterCancel;
	private final Countdown countdown = new Countdown(TIMER_SECONDS);
	private final List<UnverifiedJarList.UnverifiedFile> unverifiedFiles;
	private boolean keepExistingMods;
	private ActionDefinition primary;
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

	/** One row of the card: a label at the left and its value at the right. */
	private record Fact(MutableComponent label, MutableComponent value, int indent) {}

	/** First-install confirm; every selected jar matched Modrinth or CurseForge unless unverified jars were picked. */
	public PackConfirmScreen(ReviewPayload payload) {
		super(VersionedText.text("automodpack.firstConnect.title"), payload.actions(),
				payload.launchWritesUnverified());
		this.welcome = payload;
		this.firstInstall = true;
		this.target = payload.target();
		this.unreachable = Objects.requireNonNullElse(payload.unreachableProviders(), Set.of());
		this.origin = Objects.requireNonNullElse(payload.origin(), "");
		this.unverified = !payload.unverifiedJarPaths().isEmpty();
		this.unverifiedFiles = unverifiedFiles(payload.unverifiedJarPaths());
		this.ownMods = payload.firstInstallLocalModPaths();
		this.keepExistingMods = payload.keepExistingMods();
		this.parent = null;
		this.laterPreview = null;
		this.laterContinue = null;
		this.laterCancel = null;
	}

	/** Confirm before writing unverified jars on a later update or generation rollback. */
	public PackConfirmScreen(Screen parent, PreviewPayload payload) {
		super(VersionedText.literal(ModeText.of(payload.preview().mode()).title("")), payload.actions(),
				payload.launchWritesUnverified());
		this.welcome = null;
		this.firstInstall = false;
		this.target = payload.target();
		this.unreachable = Objects.requireNonNullElse(payload.unreachableProviders(), Set.of());
		this.origin = Objects.requireNonNullElse(payload.origin(), "");
		this.unverified = true;
		this.unverifiedFiles = unverifiedFiles(payload.unverifiedJarPaths());
		this.parent = parent;
		this.laterPreview = payload.preview();
		this.ownMods = laterPreview.mode() == UpdatePreview.Mode.UPDATE ? laterPreview.unownedLocalMods() : List.of();
		this.keepExistingMods = !actions.localModArchive().getAsBoolean();
		this.laterContinue = Objects.requireNonNull(payload.continueAction(), "continueAction");
		this.laterCancel = Objects.requireNonNull(payload.cancelAction(), "cancelAction");
	}

	private List<UnverifiedJarList.UnverifiedFile> unverifiedFiles(List<String> paths) {
		return paths.stream()
				.map(path -> new UnverifiedJarList.UnverifiedFile(path, PackConfirmCopy.selectedJarSize(target, path)))
				.toList();
	}

	@Override
	protected void init() {
		super.init();
		if (unverifiedFiles.isEmpty()) countdown.finish();
		else countdown.restart();

		String packName = target.manifest().modpackName();
		headerTitle = firstInstall ? packName : ModeText.of(laterPreview.mode()).title(packName);
		if (headerTitle.isBlank()) headerTitle = this.title.getString();
		headerSubtitle = InstalledPacks.displayOrigin(origin);
		headerSize = buildSize();

		List<ActionDefinition> buttons = new ArrayList<>();
		buttons.add(action("automodpack.back", this::cancel));
		if (PackConfirmCopy.canCustomize(target.manifest())
				&& (firstInstall || actions.reviewActive().getAsBoolean())) {
			buttons.add(action("automodpack.confirm.customize", this::customize));
		}
		buttons.add(action("automodpack.browser.reviewFiles", this::openFiles));
		primary = action(
				firstInstall ? "automodpack.firstConnect.download" : ModeText.of(laterPreview.mode()).action(),
				this::confirm);
		buttons.add(primary);

		List<CheckboxWidget> stack = new ArrayList<>();
		if (!ownMods.isEmpty()) {
			stack.add(leftoverBox(ownMods, !keepExistingMods, value -> {
				keepExistingMods = !value;
				(firstInstall ? actions.setFirstInstallLocalModCleanup() : actions.setLocalModCleanup()).accept(value);
				rebuild();
			}));
		}
		if (unverified) {
			CheckboxWidget launchWritesBox = launchWritesBox();
			setTooltip(launchWritesBox, VersionedText.text("automodpack.confirm.launchWritesTooltip"));
			stack.add(launchWritesBox);
		}
		layoutBody(row(buttons), stack);
		updatePrimaryButton();
		if (unverified) this.setFocused(buttons.get(0).widget());
	}

	@Override
	protected int buttonGap() {
		return tight ? TIGHT_BUTTON_GAP : super.buttonGap();
	}

	/** The space between the line under the header and the first number. */
	private int factsGap() {
		return tight ? ActionAreaLayout.SEAM : LINE_HEIGHT;
	}

	private String buildSize() {
		OptionalLong download = firstInstall ? welcome.uncachedTargetBytes()
				: OptionalLong.of(laterPreview.uncachedAcquisitionBytes());
		if (download.isEmpty()) return UiFormat.formatSize(PackConfirmCopy.selectedBytes(target));
		if (download.getAsLong() <= 0) return "";
		return VersionedText.str("automodpack.browser.downloadCost", UiFormat.formatSize(download.getAsLong()));
	}

	/** The pack in numbers, the most important rows first; a short screen joins the rows after the mods into one line. */
	private List<Fact> buildFacts() {
		List<Fact> rows = new ArrayList<>();
		int mods = PackConfirmCopy.selectedJarCount(target);
		int unlisted = unverifiedFiles.size();
		boolean lookedUp = unreachable.isEmpty();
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
		addFact(rows, "automodpack.confirm.resourcePacks", resourcePacks());
		addFact(rows, "automodpack.confirm.shaders", shaderPacks());
		addFact(rows, "automodpack.confirm.otherFiles", PackConfirmCopy.selectedOtherCount(target));
		String groups = PackConfirmCopy.selectedGroups(target);
		if (!groups.isEmpty()) rows.add(fact("automodpack.confirm.groups", groups));
		return rows;
	}

	/** "2 resource packs, 1 shader pack, 4 other files", for a screen without room for a row each. */
	private String otherContents() {
		List<String> parts = new ArrayList<>();
		UiFormat.addCount(parts, resourcePacks(), "automodpack.confirm.count.resourcePacks");
		UiFormat.addCount(parts, shaderPacks(), "automodpack.confirm.count.shaders");
		UiFormat.addCount(parts, PackConfirmCopy.selectedOtherCount(target), "automodpack.stateHistory.otherFiles");
		return String.join(", ", parts);
	}

	private int resourcePacks() {
		return PackConfirmCopy.selectedPackCount(target, ActivePacks::resourcePackName);
	}

	private int shaderPacks() {
		return PackConfirmCopy.selectedPackCount(target, ActivePacks::shaderPackName);
	}

	private static void addFact(List<Fact> rows, String key, int count) {
		if (count > 0) rows.add(fact(key, count));
	}

	private static Fact fact(String key, Object value) {
		return new Fact(VersionedText.text(key), VersionedText.literal(String.valueOf(value)), 0);
	}

	private boolean locked() {
		return !unverifiedFiles.isEmpty() && countdown.running();
	}

	private void updatePrimaryButton() {
		AbstractWidget button = primary.widget();
		button.active = !locked();
		button.setMessage(
				locked() ? countdownLabel(this.font, primary.label(), countdown.secondsRemaining(), button.getWidth())
						: primary.label());
	}

	/**
	 * One card: header, the pack in numbers, the unlisted jars in a list box, the notice with its bar, the checkboxes
	 * and the buttons. A short screen gives the notice its room first: the list shrinks and scrolls, then the
	 * numbers after the mods share one line. The mod counts always stay.
	 */
	private void layoutBody(ActionRow footer, List<CheckboxWidget> stack) {
		int bodyWidth = dialogWidth();
		tight = false;
		List<MutableComponent> lines = noticeLines(bodyWidth - 2 * NOTICE_INDENT, false);
		existingModsLines = existingModsLines();
		facts = buildFacts();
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
				MutableComponent label = VersionedText.literal(UiText.truncateToWidth(this.font, line, bodyWidth))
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

		DialogLayout dialog = layoutDialog(contentHeight(jarRows), noticeHeight, stackHeight(stack), footer);
		int titleTop = dialog.titleTop();
		addHistoryButton(
				titleTop, firstInstall ? welcome.patchNotes() : laterPreview.journal(),
				target.manifest().modpackName());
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
		VersionSwitchNotice notice = firstInstall ? welcome.versionSwitch()
				: VersionSwitchNotice.of(laterPreview.restartReasons());
		lines.addAll(
				openingLines(
						PackConfirmCopy.versionSwitch(notice, target), firstInstall ? null : laterPreview.mode(),
						wrapWidth));
		int before = lines.size();
		for (String groups : List
				.of(PackConfirmCopy.staleRequestedGroups(target), PackConfirmCopy.requestedUnavailableGroups(target))) {
			lines.addAll(UiText.wrapParagraph(this.font, groups, wrapWidth, ChatFormatting.RED));
		}
		if (lines.size() > before) lines.add(blankLine());
		if (unverifiedFiles.isEmpty()) {
			lines.addAll(UiText.wrapParagraph(this.font, VersionedText.str("automodpack.confirm.listed"), wrapWidth));
			return lines;
		}
		lines.addAll(
				UiText.wrapParagraph(
						this.font, unreachable.isEmpty() ? PackConfirmCopy.unlistedNotice(unverifiedFiles.size())
								: PackConfirmCopy.unreachableNotice(unreachable),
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

	/** What happens to the player's own mods, right above the checkbox that decides it so it never scrolls away. */
	private List<MutableComponent> existingModsLines() {
		if (ownMods.isEmpty()) return List.of();
		return UiText.wrapParagraph(
				this.font, PackConfirmCopy.existingMods(keepExistingMods, ownMods.size()), dialogWidth(),
				ChatFormatting.GRAY);
	}

	private void confirm() {
		if (finished || locked()) return;
		if (firstInstall && !actions.reviewActive().getAsBoolean()) return;
		finished = true;
		if (firstInstall) actions.setFirstInstallLocalModCleanup().accept(!keepExistingMods);
		ScreenManager.waiting(actions.cancelFromPlayer());
		(firstInstall ? actions.startConfirmedUpdate() : laterContinue).run();
	}

	private void customize() {
		if (finished) return;
		Set<String> newGroups = firstInstall ? Set.of() : laterPreview.groupConsequences().newGroups();
		openGroups(target, headerSubtitle, newGroups, intent -> {
			if (!unverified && !actions.reviewActive().getAsBoolean()) {
				throw new IllegalStateException("Modpack confirmation is no longer active");
			}
			if (firstInstall) actions.setFirstInstallLocalModCleanup().accept(!keepExistingMods);
			actions.reselectAndPreview().accept(intent);
		});
	}

	private void openFiles() {
		if (!firstInstall) {
			openFiles(laterPreview);
			return;
		}
		ScreenImpl.setScreen(
				new ChangeBrowserScreen(
						this, VersionedText.text("automodpack.browser.previewTitle"),
						VersionedText.text("automodpack.firstConnect.description"), welcome.catalogue(),
						PackWorkspace.groupNames(target.manifest())).withDownload(PackConfirmCopy.selectedBytes(target))
						.withMerged(target.manifest().mergedPaths()));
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
			matrices.text(fact.label(), left + fact.indent(), y);
			matrices.text(fact.value(), right - this.font.width(fact.value()), y);
			y += FACT_HEIGHT;
		}
		drawLines(matrices, existingModsLines, left, existingModsTop);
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
