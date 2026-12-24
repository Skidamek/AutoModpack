package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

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
import pl.skidam.automodpack_core.storage.SharedObjectOwnership.MissingInstance;
import pl.skidam.automodpack_core.update.StateHistory.CleanUpChoice;

/**
 * Asks before stored files are deleted. Every point stays unless the player ticks the box that also deletes the ones
 * older than the point they selected on the timeline, and so does everything a missing instance kept unless they pick
 * that instance; the text and the list of files always describe that choice.
 */
final class CleanUpScreen extends VersionedScreen {
	/** The selected point: its snapshot, its name, and how many points are older than it. */
	record Cutoff(long seq, String name, int older) {}

	private final StateHistoryScreen timeline;
	private final PackWorkspace workspace;
	private final Cutoff cutoff;
	private final List<MissingInstance> missingInstances;
	private final Set<String> forgottenInstances = new TreeSet<>();
	private boolean forgetsOlder;
	/** The choice {@link #freeable} is for, or null after measuring failed. */
	private CleanUpChoice measured = CleanUpChoice.ONLY_UNNEEDED;
	/** What the {@link #measured} choice deletes in bytes, or null until that is known. */
	private Long freeable;
	private int titleTop;

	CleanUpScreen(StateHistoryScreen timeline, PackWorkspace workspace, Cutoff cutoff,
			PackWorkspace.StorageUse storage) {
		super(VersionedText.text("automodpack.storage.cleanupTitle"));
		this.timeline = timeline;
		this.workspace = workspace;
		this.cutoff = cutoff;
		this.missingInstances = storage.missingInstances();
		this.freeable = storage.freeableBytes();
	}

	@Override
	protected void init() {
		super.init();
		// Also runs on the way back from the list of missing instances, where the choice may have changed.
		measure();
		List<ActionRow> rows = new ArrayList<>();
		if (!missingInstances.isEmpty()) {
			rows.add(
					actionRow(
							ActionAreaLayout.RowKind.AUXILIARY,
							secondaryAction(
									VersionedText.text("automodpack.storage.missingInstances"),
									button -> chooseInstances())));
		}
		ActionRow footer = actionRow(
				ActionAreaLayout.RowKind.FOOTER,
				secondaryAction(VersionedText.text("automodpack.cancel"), button -> onClose()),
				optionalAction(VersionedText.text("automodpack.storage.seeFiles"), button -> seeFiles()),
				primaryAction(VersionedText.text("automodpack.storage.cleanupShort"), button -> cleanUp()));
		rows.add(footer);
		ActionRow[] actions = rows.toArray(ActionRow[]::new);
		List<MutableComponent> body = new ArrayList<>(
				wrapParagraph(this.font, VersionedText.str("automodpack.storage.cleanupDeletes"), dialogWidth()));
		paragraph(
				body,
				forgetsOlder ? UiFormat.plural(cutoff.older(), "automodpack.storage.cleanupForgets")
						: VersionedText.text("automodpack.storage.cleanupKeepsAll"),
				forgetsOlder ? ChatFormatting.YELLOW : ChatFormatting.WHITE);
		if (!forgottenInstances.isEmpty()) {
			paragraph(
					body, UiFormat.plural(forgottenInstances.size(), "automodpack.storage.forgetsInstances"),
					ChatFormatting.YELLOW);
		}
		paragraph(body, freed(), ChatFormatting.GRAY);
		List<CheckboxWidget> stack = cutoff.older() == 0 ? List.of()
				: List.of(
						new CheckboxWidget(
								this.font, checkboxLeft(), 0, checkboxWidth(),
								VersionedText.text("automodpack.storage.cleanupOlder", cutoff.name()), forgetsOlder,
								forgets -> {
									forgetsOlder = forgets;
									rebuild();
								}));
		Dialog dialog = layoutDialog(LINE_HEIGHT, body.size() * LINE_HEIGHT, checkboxStackHeight(stack), actions);
		addDialogBody(dialog, body);
		this.titleTop = dialog.titleTop();
		addCheckboxStack(stack, dialog.stackTop());
		List<AbstractWidget> buttons = addActionAreaAt(dialog.actionsTop(), actions);
		buttons = buttons.subList(buttons.size() - footer.actions().size(), buttons.size());
		boolean frees = freeable != null && freeable > 0;
		buttons.get(1).active = frees;
		buttons.get(2).active = freeable != null && (frees || !choice().equals(CleanUpChoice.ONLY_UNNEEDED));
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

	private void chooseInstances() {
		ScreenImpl.setScreen(
				new KeepListScreen(
						this, VersionedText.text("automodpack.storage.missingInstances"),
						VersionedText.text("automodpack.storage.missingInstancesHint"),
						missingInstances.stream().map(MissingInstance::folder).toList(), this::instanceNote,
						forgottenInstances, VersionedText.text("automodpack.storage.badgeDeleted")));
	}

	private Component instanceNote(String folder) {
		boolean replaced = missingInstances.stream()
				.anyMatch(missing -> missing.folder().equals(folder) && missing.replaced());
		return replaced ? VersionedText.text("automodpack.storage.replacedInstance") : null;
	}

	private CleanUpChoice choice() {
		return new CleanUpChoice(forgetsOlder ? cutoff.seq() : null, forgottenInstances);
	}

	private void measure() {
		CleanUpChoice choice = choice();
		if (choice.equals(measured)) return;
		measured = choice;
		freeable = null;
		task(() -> workspace.cleanUpBytes(choice), bytes -> {
			if (!choice.equals(measured)) return;
			freeable = bytes;
			rebuild();
		}, failure -> {
			// Coming back from the failure measures again.
			if (choice.equals(measured)) measured = null;
			StateHistoryScreen.showFailure(failure);
		});
	}

	private void seeFiles() {
		CleanUpChoice choice = choice();
		timeline.openFreeable(this, () -> workspace.cleanUpFiles(choice));
	}

	private void cleanUp() {
		CleanUpChoice choice = choice();
		timeline.free(() -> workspace.cleanUp(choice));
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
