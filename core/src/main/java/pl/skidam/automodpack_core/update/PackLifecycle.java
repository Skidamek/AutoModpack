package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.util.Objects;

import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.modpack.ModpackId;

/** Removal of one pack's local data. */
public final class PackLifecycle {
	private final ClientStorage storage;

	public PackLifecycle(ClientStorage storage) {
		this.storage = Objects.requireNonNull(storage);
	}

	/** Deletes every retained local artifact for one inactive modpack and collects objects no longer referenced by another pack. */
	public void forgetModpack(String modpackId) throws IOException {
		storage.apply(() -> {
			ClientStorageMutation.run(storage, () -> {
				forgetModpackLocked(modpackId);
				return null;
			});
			ClientObjectStore.pruneUnreachableObjects(storage);
			return null;
		});
	}

	private void forgetModpackLocked(String modpackId) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		UpdateCommit
				.requireNoTransactionPending(storage, "Cannot forget a modpack while an update transaction is active");
		ActivePointerView activeState = storage.activePointer();
		if (activeState != null && normalizedModpackId.equals(activeState.modpackId())) {
			throw new IOException("Cannot forget the active modpack");
		}
		storage.stateFiles().mutate(state -> {
			state.relayedPacks.remove(normalizedModpackId);
			state.selections.remove(normalizedModpackId);
			if (normalizedModpackId.equals(state.pendingInstall)) state.pendingInstall = "";
			return null;
		});
		// The player's edits live as long as the pack's history: a timeline that can still restore the pack keeps them.
		if (!StateHistory.referencedModpackIdsLocked(storage).contains(normalizedModpackId)) {
			dropHistory(normalizedModpackId);
		}
		FileTrees.delete(storage.connectionFile(normalizedModpackId).getParent());
	}

	/** Drops the pack's mirror, retained versions and the player's edits to it, once no snapshot can restore it. */
	void dropHistory(String modpackId) throws IOException {
		storage.forgetPlayerEdits(modpackId);
		FileTrees.delete(storage.historyPackDirectory(modpackId));
		new ClientGenerationCatalog(storage).forgetPack(modpackId);
	}
}
