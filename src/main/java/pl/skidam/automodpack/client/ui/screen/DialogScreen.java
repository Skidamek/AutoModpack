package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.versioned.UiText;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.DialogLayout;

/** A small question over another screen: a bold title, centered words, and the buttons under them. */
abstract class DialogScreen extends VersionedScreen {
	protected final Screen parent;
	private List<MutableComponent> body = new ArrayList<>();
	private int titleTop;

	protected DialogScreen(Screen parent, Component title) {
		super(title);
		this.parent = parent;
	}

	@Override
	protected void init() {
		super.init();
		body = new ArrayList<>();
	}

	/** Adds words to the body right under the last ones. */
	protected final void say(Component text, ChatFormatting color) {
		body.addAll(UiText.wrapParagraph(this.font, text.getString(), dialogWidth(), color));
	}

	/** Adds words to the body after an empty line. */
	protected final void paragraph(Component text, ChatFormatting color) {
		if (!body.isEmpty()) body.add(blankLine());
		say(text, color);
	}

	protected final void line(MutableComponent line) {
		body.add(line);
	}

	/** Pads the body to this many lines, so the dialog keeps its size, and an empty one has room for the busy status. */
	protected final void fillTo(int lines) {
		while (body.size() < lines) body.add(blankLine());
	}

	/** The lines under the title. */
	protected List<Component> subtitles() {
		return List.of();
	}

	/** Lays the dialog out with checkboxes over its buttons. */
	protected final void show(List<CheckboxWidget> boxes, ActionRow... rows) {
		show(checkboxStackHeight(boxes), top -> addCheckboxStack(boxes, top), rows);
	}

	/** Lays the dialog out; {@code stack} adds what sits between the words and the buttons, from the top edge it gets. */
	protected final void show(int stackHeight, IntConsumer stack, ActionRow... rows) {
		int header = (1 + subtitles().size()) * LINE_HEIGHT;
		DialogLayout dialog = layoutDialog(header, body.size() * LINE_HEIGHT, stackHeight, rows);
		titleTop = dialog.titleTop();
		addDialogBody(dialog, body);
		stack.accept(dialog.stackTop());
		addActionAreaAt(dialog.actionsTop(), rows);
	}

	/** The one text field a dialog asks with, as wide as its buttons. */
	protected final EditBox dialogField(int top, String labelKey, int maxLength) {
		int rail = Math.min(ActionAreaLayout.RAIL, dialogWidth());
		return fieldWidget((this.width - rail) / 2, top, rail, VersionedText.text(labelKey), null, maxLength);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		matrices.centeredText(this.title.copy().withStyle(ChatFormatting.BOLD), this.width / 2, titleTop);
		drawCenteredLines(matrices, subtitles(), titleTop + LINE_HEIGHT);
		// A dialog waiting for its answer keeps an empty line here.
		drawBusyStatus(matrices, titleTop + 2 * LINE_HEIGHT);
	}

	@Override
	public void onClose() {
		ScreenImpl.setScreen(parent);
	}
}
