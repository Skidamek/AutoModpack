package pl.skidam.automodpack.client.ui.screen;

import java.util.List;
import java.util.function.BooleanSupplier;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** The wait while a visited pack unloads; it closes by itself, and hiding it leaves the unload running. */
public class LeavingScreen extends VersionedScreen {
	private static final int BAR_GAP = 10;

	private final Screen parent;
	private final BooleanSupplier unloading;
	private List<MutableComponent> lines = List.of();
	private Dialog dialog;

	public LeavingScreen(Screen parent, String modpackName, BooleanSupplier unloading) {
		super(VersionedText.text("automodpack.visit.leaving.title", modpackName));
		this.parent = parent;
		this.unloading = unloading;
	}

	@Override
	protected void init() {
		super.init();
		lines = wrapParagraph(
				this.font, VersionedText.text("automodpack.visit.leaving.description").getString(), dialogWidth(),
				ChatFormatting.GRAY);
		ActionRow footer = actionRow(
				ActionAreaLayout.RowKind.FOOTER,
				secondaryAction(VersionedText.text("automodpack.visit.leaving.hide"), press -> onClose()));
		dialog = layoutDialog(LINE_HEIGHT, lines.size() * LINE_HEIGHT + BAR_GAP + ProgressBar.HEIGHT, 0, footer);
		addActionAreaAt(dialog.actionsTop(), footer);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCenteredTextWithShadow(
				matrices, this.font,
				VersionedText.literal(truncateToWidth(this.font, this.title.getString(), dialogWidth()))
						.withStyle(ChatFormatting.BOLD),
				this.width / 2, dialog.titleTop(), TextColors.WHITE);
		int bottom = drawCenteredLines(matrices, lines, dialog.bodyTop());
		ProgressBar.drawMoving(matrices, this.width / 2, bottom + BAR_GAP);
	}

	@Override
	public void tick() {
		super.tick();
		if (!unloading.getAsBoolean()) onClose();
	}

	@Override
	public void onClose() {
		ScreenImpl.setScreen(parent);
	}
}
