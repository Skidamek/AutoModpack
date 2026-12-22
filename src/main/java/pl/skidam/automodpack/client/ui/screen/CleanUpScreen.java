package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/**
 * Asks before stored files are deleted. Every point stays unless the player ticks the box that also deletes the ones
 * older than the point they selected on the timeline; the text and the list of files always describe that choice.
 */
final class CleanUpScreen extends VersionedScreen {
	/** The selected point: its snapshot, its name, and how many points are older than it. */
	record Cutoff(long seq, String name, int older) {}

	private final StateHistoryScreen timeline;
	private final PackWorkspace workspace;
	private final Cutoff cutoff;
	private boolean forgetsOlder;
	/** What this deletes in bytes, or null until it is measured. */
	private Long freeable;
	private int titleTop;

	CleanUpScreen(StateHistoryScreen timeline, PackWorkspace workspace, Cutoff cutoff, long freeable) {
		super(VersionedText.text("automodpack.storage.cleanupTitle"));
		this.timeline = timeline;
		this.workspace = workspace;
		this.cutoff = cutoff;
		this.freeable = freeable;
	}

	@Override
	protected void init() {
		super.init();
		ActionRow footer = actionRow(
				ActionAreaLayout.RowKind.FOOTER,
				secondaryAction(VersionedText.text("automodpack.cancel"), button -> onClose()),
				optionalAction(VersionedText.text("automodpack.storage.seeFiles"), button -> seeFiles()),
				primaryAction(VersionedText.text("automodpack.storage.cleanupShort"), button -> cleanUp()));
		List<MutableComponent> body = new ArrayList<>(
				wrapParagraph(this.font, VersionedText.str("automodpack.storage.cleanupDeletes"), dialogWidth()));
		paragraph(
				body,
				forgetsOlder ? UiFormat.plural(cutoff.older(), "automodpack.storage.cleanupForgets")
						: VersionedText.text("automodpack.storage.cleanupKeepsAll"),
				forgetsOlder ? ChatFormatting.YELLOW : ChatFormatting.WHITE);
		paragraph(body, freed(), ChatFormatting.GRAY);
		List<CheckboxWidget> stack = cutoff.older() == 0 ? List.of()
				: List.of(
						new CheckboxWidget(
								this.font, checkboxLeft(), 0, checkboxWidth(),
								VersionedText.text("automodpack.storage.cleanupOlder", cutoff.name()), forgetsOlder,
								this::forgetOlder));
		Dialog dialog = layoutDialog(LINE_HEIGHT, body.size() * LINE_HEIGHT, checkboxStackHeight(stack), footer);
		addDialogBody(dialog, body);
		this.titleTop = dialog.titleTop();
		addCheckboxStack(stack, dialog.stackTop());
		List<AbstractWidget> buttons = addActionAreaAt(dialog.actionsTop(), footer);
		boolean frees = freeable != null && freeable > 0;
		buttons.get(1).active = frees;
		buttons.get(2).active = freeable != null && (frees || forgetsOlder);
	}

	private Component freed() {
		if (freeable == null) return VersionedText.text("automodpack.storage.measuring");
		return freeable == 0 ? VersionedText.text("automodpack.storage.cleanupNothing")
				: VersionedText.text("automodpack.storage.frees", UiFormat.formatSize(freeable));
	}

	private void paragraph(List<MutableComponent> body, Component text, ChatFormatting color) {
		body.add(blankLine());
		body.addAll(wrapParagraph(this.font, text.getString(), dialogWidth(), color));
	}

	private void forgetOlder(boolean forgets) {
		forgetsOlder = forgets;
		freeable = null;
		rebuild();
		task(() -> forgets ? workspace.forgetOlderBytes(cutoff.seq()) : workspace.cleanUpBytes(), bytes -> {
			if (forgetsOlder != forgets) return;
			freeable = bytes;
			rebuild();
		}, StateHistoryScreen::showFailure);
	}

	private void seeFiles() {
		boolean forgets = forgetsOlder;
		timeline.openFreeable(
				this, () -> forgets ? workspace.forgetOlderFiles(cutoff.seq()) : workspace.cleanUpFiles());
	}

	private void cleanUp() {
		boolean forgets = forgetsOlder;
		timeline.free(() -> forgets ? workspace.forgetOlder(cutoff.seq()) : workspace.cleanUpStorage());
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCenteredTextWithShadow(
				matrices, this.font, this.title.copy().withStyle(ChatFormatting.BOLD), this.width / 2, titleTop,
				TextColors.WHITE);
	}

	@Override
	public void onClose() {
		ScreenImpl.setScreen(timeline);
	}
}
