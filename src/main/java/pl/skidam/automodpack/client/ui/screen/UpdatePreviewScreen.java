package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.ChangeSummary;
import pl.skidam.automodpack.client.ui.MarkdownText;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.UiText;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.InstalledPacks;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.screen.DialogLayout;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.VersionSwitchNotice;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePreview;

/** A concise confirmation screen. Detailed file changes open in the shared browser. */
public final class UpdatePreviewScreen extends ReviewScreen {
	private final Screen parent;
	private final UpdatePreview preview;
	private final String modpackName;
	private final String origin;
	private final UpdatePreview.Mode mode;
	private final SelectedModpackTarget target;
	private final Runnable continueAction;
	private final Runnable cancelAction;
	private final boolean trustedOnOpen;
	private final int unverifiedPlanJarCount;

	public UpdatePreviewScreen(Screen parent, PreviewPayload payload) {
		super(VersionedText.literal(ModeText.of(payload.preview().mode()).title("")), payload.actions(),
				payload.launchWritesUnverified());
		this.parent = parent;
		this.preview = payload.preview();
		this.modpackName = payload.modpackName() == null ? "" : payload.modpackName();
		this.origin = payload.origin() == null ? "" : payload.origin();
		this.mode = preview.mode();
		this.target = payload.target();
		this.continueAction = Objects.requireNonNull(payload.continueAction(), "continueAction");
		this.cancelAction = Objects.requireNonNull(payload.cancelAction(), "cancelAction");
		this.trustedOnOpen = launchWrites;
		this.unverifiedPlanJarCount = payload.unverifiedPlanJarCount();
	}

	@Override
	protected void init() {
		super.init();
		List<ActionDefinition> buttons = new ArrayList<>();
		buttons.add(action("automodpack.back", this::cancel));
		if (canCustomize()) buttons.add(action("automodpack.confirm.customize", this::customize));
		buttons.add(action("automodpack.browser.reviewFiles", () -> openFiles(preview)));
		buttons.add(action(ModeText.of(mode).action(), this::continueUpdate));
		ActionRow footer = row(buttons);
		List<CheckboxWidget> stack = new ArrayList<>();
		if (showsLocalModsCheckbox()) {
			stack.add(
					leftoverBox(
							preview.unownedLocalMods(), actions.localModArchive().getAsBoolean(),
							actions.setLocalModCleanup()));
		}
		if (showsLaunchWritesCheckbox()) stack.add(launchWritesBox());
		List<MutableComponent> notes = MarkdownText
				.lines(this.font, preview.latestPatchNotes(), cardScrollWidth(), true);
		DialogLayout dialog = addDialogWithNotes(
				cardHeaderHeight(true), dialogWidth(), buildBodyLines(), notes, checkboxStackHeight(stack), footer);
		addHistoryButton(dialog.titleTop(), preview.journal(), modpackName);
		addCheckboxStack(stack, dialog.stackTop());
		addActionAreaAt(dialog.actionsTop(), footer);
		setTooltip(buttons.get(buttons.size() - 2).widget(), ChangeSummary.diffLegend());
	}

	/** Only an untrusted pack asks; a trusted one says so in the body, and Untrust lives on the modpack settings screen. */
	private boolean showsLaunchWritesCheckbox() {
		return writesPack(preview) && actions != null && target != null && unverifiedPlanJarCount > 0 && !trustedOnOpen;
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
		String versionSwitch = PackConfirmCopy.versionSwitch(VersionSwitchNotice.of(preview.restartReasons()), target);
		List<MutableComponent> lines = openingLines(versionSwitch, mode, wrapWidth);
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
					UiText.wrapParagraph(
							this.font,
							VersionedText.str(
									UiFormat.pluralKey(groups.newGroups().size(), "automodpack.update.newGroups"),
									names),
							wrapWidth, ChatFormatting.WHITE));
		}
		if (!preview.conflicts().isEmpty()) {
			lines.addAll(
					UiText.wrapParagraph(
							this.font,
							UiFormat.plural(preview.conflicts().size(), "automodpack.browser.conflicts").getString(),
							wrapWidth, ChatFormatting.RED));
			lines.addAll(
					UiText.wrapParagraph(
							this.font, conflictNames(preview.conflicts()), wrapWidth, ChatFormatting.GRAY));
		}
		if (unverifiedPlanJarCount > 0) {
			lines.addAll(
					accentParagraph(
							this.font,
							UiFormat.plural(unverifiedPlanJarCount, "automodpack.update.unverifiedTrusted").getString(),
							wrapWidth));
		}
		ChangeSet.Summary summary = preview.changeSet().summary();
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

	private static String conflictNames(List<UpdatePlan.Conflict> conflicts) {
		int shown = Math.min(conflicts.size(), 3);
		String joined = conflicts.subList(0, shown).stream().map(UpdatePlan.Conflict::sourcePath).map(path -> {
			int slash = path.lastIndexOf('/');
			return slash >= 0 ? path.substring(slash + 1) : path;
		}).collect(Collectors.joining(", "));
		return conflicts.size() > shown ? joined + " (+" + (conflicts.size() - shown) + ")" : joined;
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
		openGroups(target, origin, preview.groupConsequences().newGroups(), actions.reselectAndPreview());
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		ModeText words = ModeText.of(mode);
		String subtitle = origin.isBlank() ? VersionedText.str(words.review()) : InstalledPacks.displayOrigin(origin);
		drawCardHeader(matrices, words.title(modpackName), subtitle, downloadSize(), historyWidth);
	}

	private String downloadSize() {
		if (mode != UpdatePreview.Mode.UPDATE || preview.uncachedAcquisitionBytes() <= 0) return "";
		return VersionedText
				.str("automodpack.browser.downloadCost", UiFormat.formatSize(preview.uncachedAcquisitionBytes()));
	}

	@Override
	public void tick() {
		super.tick();
		if (actions == null || !actions.reviewClosed().getAsBoolean()) return;
		finished = true;
		ScreenImpl.setScreen(parent);
	}

	@Override
	public void onClose() {
		cancel();
	}
}
