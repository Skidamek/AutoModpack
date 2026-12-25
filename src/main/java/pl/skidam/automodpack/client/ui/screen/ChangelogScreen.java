package pl.skidam.automodpack.client.ui.screen;

import java.util.List;
import java.util.Map;

import net.minecraft.client.gui.screens.Screen;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.HistoryViewRequest;

/** Shows the latest patch notes above the applied file changes, in the same browser as previews and installed catalogues. */
public final class ChangelogScreen extends ChangeBrowserScreen {
	private boolean groupNamesLoaded;
	private boolean groupNamesRequested;

	public ChangelogScreen(Screen parent, Changelogs changelogs) {
		super(parent, VersionedText.text("automodpack.changelog.title"),
				VersionedText.text("automodpack.history.detailsDescription"), changelogs.changeSet(), Map.of(), null,
				changelogs.latestPatchNotes(), 0, "");
		List<JournalEntry> journal = changelogs.journal();
		withAction(
				new BrowserAction(
						VersionedText.text("automodpack.management.history"),
						journal.isEmpty() ? null
								: screen -> ScreenImpl.setScreen(
										new ContentHistoryScreen(
												screen,
												new HistoryViewRequest(journal, newestSeq(journal), "", () -> {})))));
	}

	@Override
	protected void init() {
		super.init();
		if (groupNamesLoaded || groupNamesRequested) return;
		groupNamesRequested = true;
		task(() -> new InstalledModpackController().workspace().activeGroupNames(), loaded -> {
			groupNamesLoaded = true;
			setGroupNames(loaded);
			rebuild();
		});
	}

	/** The applied update sits at the head of the journal, so it is the generation the game currently runs. */
	private static long newestSeq(List<JournalEntry> journal) {
		return journal.isEmpty() ? -1 : journal.get(journal.size() - 1).seq();
	}
}
