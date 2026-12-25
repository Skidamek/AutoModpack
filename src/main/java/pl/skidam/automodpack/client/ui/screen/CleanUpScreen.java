package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership.MissingInstance;
import pl.skidam.automodpack_core.update.StorageCleanUp.CleanUpChoice;

/**
 * Asks before stored files are deleted. Every point stays unless the player ticks the box that also deletes the ones
 * older than the point they selected on the timeline, and so does everything a missing instance kept unless they pick
 * that instance; the text and the list of files always describe that choice.
 */
final class CleanUpScreen extends DialogScreen {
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

	CleanUpScreen(StateHistoryScreen timeline, PackWorkspace workspace, Cutoff cutoff,
			PackWorkspace.StorageUse storage) {
		super(timeline, VersionedText.text("automodpack.storage.cleanupTitle"));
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
		ActionDefinition seeFiles = action("automodpack.storage.seeFiles", this::seeFiles);
		ActionDefinition cleanUp = action("automodpack.storage.cleanupShort", this::cleanUp);
		List<ActionRow> rows = new ArrayList<>();
		if (!missingInstances.isEmpty()) {
			rows.add(row(action("automodpack.storage.missingInstances", this::chooseInstances)));
		}
		rows.add(row(action("automodpack.cancel", this::onClose), seeFiles, cleanUp));
		paragraph(VersionedText.text("automodpack.storage.cleanupDeletes"), ChatFormatting.WHITE);
		if (forgetsOlder) {
			paragraph(UiFormat.plural(cutoff.older(), "automodpack.storage.cleanupForgets"), ChatFormatting.YELLOW);
		} else {
			paragraph(VersionedText.text("automodpack.storage.cleanupKeepsAll"), ChatFormatting.WHITE);
		}
		if (!forgottenInstances.isEmpty()) {
			paragraph(
					UiFormat.plural(forgottenInstances.size(), "automodpack.storage.forgetsInstances"),
					ChatFormatting.YELLOW);
		}
		paragraph(freed(), ChatFormatting.GRAY);
		List<CheckboxWidget> stack = cutoff.older() == 0 ? List.of()
				: List.of(
						new CheckboxWidget(
								this.font, 0, 0, checkboxWidth(),
								VersionedText.text("automodpack.storage.cleanupOlder", cutoff.name()), forgetsOlder,
								forgets -> {
									forgetsOlder = forgets;
									rebuild();
								}));
		show(stack, rows.toArray(ActionRow[]::new));
		boolean frees = freeable != null && freeable > 0;
		seeFiles.widget().active = frees;
		cleanUp.widget().active = freeable != null && (frees || !choice().equals(CleanUpChoice.ONLY_UNNEEDED));
	}

	private Component freed() {
		if (freeable == null) return VersionedText.text("automodpack.storage.measuring");
		return freeable == 0 ? VersionedText.text("automodpack.storage.cleanupNothing")
				: VersionedText.text("automodpack.storage.frees", UiFormat.formatSize(freeable));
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
			InstalledModpackController.storageFailure(failure);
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
}
