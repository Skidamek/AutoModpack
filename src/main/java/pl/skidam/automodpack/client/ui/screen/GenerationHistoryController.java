package pl.skidam.automodpack.client.ui.screen;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack_core.client.ModpackUpdater;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.HistoryViewRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ClientStorageJsons;

/**
 * Builds the history projection from the pack's journal mirror, the client's replica of the server journal.
 * Screens receive only immutable display data; every journal entry already carries its own diff. The locally
 * active generation is the current one, and only its older locally restorable generations at or after the last
 * compaction boundary offer a restore - the cleanup retired everything older on this computer.
 */
final class GenerationHistoryController {
	private GenerationHistoryController() {}

	static void open(ClientStorage storage, String modpackId, String modpackName, Runnable closed) {
		open(null, storage, modpackId, modpackName, closed);
	}

	static void open(Screen parent, ClientStorage storage, String modpackId, String modpackName, Runnable closed) {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(modpackId, "modpack id");
		Objects.requireNonNull(closed, "closed callback");
		VersionedScreen.backgroundTask(() -> {
			try {
				if (!Files.exists(storage.historyJournalFile(modpackId), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Installed modpack journal is missing: " + modpackId);
				List<JournalEntry> journal = new ClientGenerationStore(storage).journalEntries(modpackId);
				ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
				boolean activePack = active != null && active.modpackId.equals(modpackId);
				long currentSeq = -1;
				Set<Long> restorableSeqs = new TreeSet<>();
				if (activePack) {
					ClientGenerationStore generations = new ClientGenerationStore(storage);
					long boundarySeq = generations.compactionReceipt(modpackId).map(ClientGenerationStore.CompactionReceipt::boundarySeq).orElse(0L);
					for (JournalEntry entry : journal) {
						if (entry.contentToken().equals(active.contentToken)) currentSeq = entry.seq();
						else if (entry.seq() >= boundarySeq && generations.locallyRestorable(modpackId, entry)) restorableSeqs.add(entry.seq());
					}
				}
				Consumer<JournalEntry> restore = activePack
						? entry -> ModpackUpdater.rollbackInstalled(storage, modpackId, entry, modpackName, closed, LoaderServices.modpackLoader())
						: null;
				HistoryViewRequest request = new HistoryViewRequest(journal, currentSeq, modpackName, closed, restorableSeqs, restore);
				if (parent == null) ScreenManager.history(request);
				else Minecraft.getInstance().execute(() -> ScreenImpl.setScreen(new ContentHistoryScreen(parent, request)));
			} catch (Exception e) {
				Minecraft.getInstance().execute(closed);
				ScreenManager.failure(FailureRequest.of(e, "automodpack.error.storage", FailureCategory.STORAGE, FailureDestination.CURRENT_SCREEN, null));
			}
		});
	}
}
