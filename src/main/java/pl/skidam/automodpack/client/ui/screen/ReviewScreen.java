package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.versioned.UiText;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack.client.ui.widget.ListControlButton;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.HistoryViewRequest;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.UpdatePreview;

/** What the cards that ask before a pack changes share: their checkboxes, and the ways to the files, history and groups behind them. */
abstract class ReviewScreen extends VersionedScreen {
	/** Null for a change that asks nothing, such as a removal. */
	protected final ReviewConsent actions;
	protected boolean launchWrites;
	protected boolean finished;
	/** How much of the title row the history button takes. */
	protected int historyWidth;

	protected ReviewScreen(Component title, ReviewConsent actions, boolean launchWrites) {
		super(title);
		this.actions = actions;
		this.launchWrites = launchWrites;
	}

	@Override
	protected boolean card() {
		return true;
	}

	protected final CheckboxWidget leftoverBox(List<String> ownMods, boolean ticked, Consumer<Boolean> changed) {
		CheckboxWidget box = new CheckboxWidget(
				this.font, 0, 0, checkboxWidth(), PackConfirmCopy.leftoverLabel(ownMods.size()), ticked, changed);
		String joined = String.join("\n", UiText.wrapToWidth(this.font, String.join(", ", ownMods), 240, 8));
		setTooltip(box, VersionedText.text("automodpack.confirm.moveExistingTooltip", joined));
		return box;
	}

	protected final CheckboxWidget launchWritesBox() {
		return new CheckboxWidget(
				this.font, 0, 0, checkboxWidth(), VersionedText.text("automodpack.confirm.launchWrites"), launchWrites,
				value -> {
					launchWrites = value;
					actions.setLaunchWritesUnverified().accept(value);
				});
	}

	/** The warnings a review opens with: the game or loader switch it brings, and that going back ends syncing. */
	protected final List<MutableComponent> openingLines(String versionSwitch, UpdatePreview.Mode mode, int wrapWidth) {
		List<MutableComponent> lines = new ArrayList<>();
		if (!versionSwitch.isEmpty()) {
			lines.addAll(accentParagraph(this.font, versionSwitch, wrapWidth));
			lines.add(blankLine());
		}
		if (mode == UpdatePreview.Mode.ROLLBACK) {
			String detaches = VersionedText.str("automodpack.update.rollbackDetaches");
			lines.addAll(UiText.wrapParagraph(this.font, detaches, wrapWidth));
			lines.add(blankLine());
		}
		return lines;
	}

	/** The button at the right of the title, for a pack whose history says something. */
	protected final void addHistoryButton(int titleTop, List<JournalEntry> history, String modpackName) {
		historyWidth = 0;
		if (!Changelogs.hasNotes(history)) return;
		Component label = VersionedText.text("automodpack.management.history");
		historyWidth = Math.max(54, this.font.width(label) + 14);
		// The journal is the server's timeline, so no entry of a pending change is installed yet.
		HistoryViewRequest request = new HistoryViewRequest(history, -1, modpackName, () -> {});
		this.addRenderableWidget(
				ListControlButton.label(
						this.font, dialogLeft() + dialogWidth() - historyWidth, titleTop - 5, historyWidth, 16, label,
						button -> ScreenImpl.setScreen(new ContentHistoryScreen(this, request))));
	}

	protected final void openFiles(UpdatePreview preview) {
		ChangeBrowserScreen browser = new ChangeBrowserScreen(
				this, VersionedText.text("automodpack.browser.previewTitle"),
				VersionedText.text(ModeText.of(preview.mode()).review()), preview.changeSet(), preview.featureNames())
				.withDownload(preview.uncachedAcquisitionBytes())
				.withMerged(preview.mergedPaths());
		if (writesPack(preview)) browser.withAllFiles(preview.finalContents());
		ScreenImpl.setScreen(browser);
	}

	/** Whether the change installs a version of the pack rather than taking it away. */
	protected static boolean writesPack(UpdatePreview preview) {
		return preview.mode() == UpdatePreview.Mode.UPDATE || preview.mode() == UpdatePreview.Mode.ROLLBACK;
	}

	protected final void openGroups(
			SelectedModpackTarget target,
			String origin,
			Set<String> newGroups,
			Consumer<SelectionIntent> reselect) {
		ScreenImpl.setScreen(GroupSelectionScreen.forReview(this, target, origin, newGroups, actions, intent -> {
			try {
				reselect.accept(intent);
			} catch (RuntimeException e) {
				finished = false;
				ScreenManager.failure(
						FailureRequest.of(
								e, "automodpack.error.update", FailureCategory.UPDATE, FailureDestination.MULTIPLAYER,
								null));
			}
		}));
	}

	@Override
	protected void versionedRenderBehind(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCard(matrices, true);
	}

	/** The words of a change, by what it does. */
	enum ModeText {
		UPDATE("title", "updateNamed", "reviewUpdate", "apply"),
		DEACTIVATION("deactivationTitle", "deactivateNamed", "reviewDeactivation", "deactivate"),
		REMOVAL("removalTitle", "removeNamed", "reviewRemoval", "remove"),
		ROLLBACK("rollbackTitle", "rollbackNamed", "reviewRollback", "rollbackApply");

		private final String title;
		private final String named;
		private final String review;
		private final String action;

		ModeText(String title, String named, String review, String action) {
			this.title = title;
			this.named = named;
			this.review = review;
			this.action = action;
		}

		static ModeText of(UpdatePreview.Mode mode) {
			return valueOf(mode.name());
		}

		String title(String modpackName) {
			return modpackName.isBlank() ? VersionedText.str("automodpack.update." + title)
					: VersionedText.str("automodpack.update." + named, modpackName);
		}

		String review() {
			return "automodpack.update." + review;
		}

		String action() {
			return "automodpack.update." + action;
		}
	}
}
