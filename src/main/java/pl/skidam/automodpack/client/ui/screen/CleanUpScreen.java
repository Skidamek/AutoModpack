package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;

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
import pl.skidam.automodpack.client.ui.widget.DropdownWidget;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.update.FreeableFile;

/**
 * Asks before stored files are deleted. The player picks how far back the timeline stays, and every point stays unless
 * they pick one; the text and the list of files always describe the current pick.
 */
final class CleanUpScreen extends VersionedScreen {
	/** One pick: keep {@code seq}'s point and everything newer, which forgets {@code forgotten} points. Null keeps all. */
	record Cutoff(Long seq, int forgotten, Component label) {}

	private final StateHistoryScreen timeline;
	private final PackWorkspace workspace;
	private final List<Cutoff> cutoffs;
	private Cutoff picked;
	/** What the pick frees, or null until it is measured. */
	private Long freeable;
	private int titleTop;

	CleanUpScreen(StateHistoryScreen timeline, PackWorkspace workspace, List<Cutoff> cutoffs, long freeable) {
		super(VersionedText.text("automodpack.storage.cleanupTitle"));
		this.timeline = timeline;
		this.workspace = workspace;
		this.cutoffs = List.copyOf(cutoffs);
		this.picked = cutoffs.get(0);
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
				picked.forgotten() == 0 ? VersionedText.text("automodpack.storage.cleanupKeepsAll")
						: UiFormat.plural(picked.forgotten(), "automodpack.storage.cleanupForgets"),
				picked.forgotten() == 0 ? ChatFormatting.WHITE : ChatFormatting.YELLOW);
		paragraph(body, freed(), ChatFormatting.GRAY);
		Dialog dialog = layoutDialog(LINE_HEIGHT, body.size() * LINE_HEIGHT, ActionAreaLayout.BUTTON_HEIGHT, footer);
		addDialogBody(dialog, body);
		this.titleTop = dialog.titleTop();
		List<AbstractWidget> buttons = addActionAreaAt(dialog.actionsTop(), footer);
		boolean frees = freeable != null && freeable > 0;
		buttons.get(1).active = frees;
		buttons.get(2).active = freeable != null && (frees || picked.forgotten() > 0);
		DropdownWidget keep = dropdownWidget(
				checkboxLeft(), dialog.stackTop(), checkboxWidth(), ActionAreaLayout.BUTTON_HEIGHT,
				VersionedText.text("automodpack.storage.cleanupKeep", picked.label().getString()));
		keep.setOptions(
				cutoffs.stream().map(Cutoff::label).toList(), cutoffs.indexOf(picked), this.height,
				index -> pick(cutoffs.get(index)));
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

	private void pick(Cutoff cutoff) {
		if (Objects.equals(cutoff, picked)) return;
		picked = cutoff;
		freeable = null;
		rebuild();
		task(
				() -> cutoff.seq() == null ? workspace.cleanUpBytes() : workspace.forgetOlderBytes(cutoff.seq()),
				bytes -> {
					if (picked != cutoff) return;
					freeable = bytes;
					rebuild();
				}, StateHistoryScreen::showFailure);
	}

	private void seeFiles() {
		Long seq = picked.seq();
		Callable<List<FreeableFile>> files = () -> seq == null ? workspace.cleanUpFiles()
				: workspace.forgetOlderFiles(seq);
		timeline.openFreeable(this, files);
	}

	private void cleanUp() {
		Long seq = picked.seq();
		timeline.free(() -> seq == null ? workspace.cleanUpStorage() : workspace.forgetOlder(seq));
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCenteredTextWithShadow(
				matrices, this.font, this.title.copy().withStyle(ChatFormatting.BOLD), this.width / 2, titleTop,
				TextColors.WHITE);
	}

	@Override
	public void onClose() {
		if (closeOpenMenus()) return;
		ScreenImpl.setScreen(timeline);
	}
}
