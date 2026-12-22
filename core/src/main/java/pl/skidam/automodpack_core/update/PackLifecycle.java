package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.storage.RetentionPolicy;

/** Removal and manual compaction of one client's retained pack history; every mutation runs under the client apply lock. */
public final class PackLifecycle {
	private final ClientStorage storage;
	private final ClientGenerationStore generations;
	private final PackMirror mirror;
	private final ClientGenerationCatalog catalog;

	public PackLifecycle(ClientStorage storage) {
		this.storage = Objects.requireNonNull(storage);
		this.generations = new ClientGenerationStore(storage);
		this.mirror = new PackMirror(storage);
		this.catalog = new ClientGenerationCatalog(storage);
	}

	/** Deletes every retained local artifact for one inactive modpack and collects objects no longer referenced by another pack. */
	public void forgetModpack(String modpackId) throws IOException {
		storage.apply(() -> {
			ClientStorageMutation.run(storage, () -> {
				forgetModpackLocked(modpackId);
				return null;
			});
			ClientObjectStore.pruneUnreachableObjects(storage, StateHistory.retentionPolicy(storage));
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
		// The player's edits live as long as the pack's history: a timeline that can still restore the pack keeps them.
		boolean historyKept = StateHistory.referencedModpackIdsLocked(storage).contains(normalizedModpackId);
		// Every removed section lives in the one state document: one locked write drops them together.
		storage.stateFiles().mutate(state -> {
			state.relayedPacks.remove(normalizedModpackId);
			state.compactionReceipts.remove(normalizedModpackId);
			if (!historyKept) state.overlays.remove(normalizedModpackId);
			state.selections.remove(normalizedModpackId);
			if (normalizedModpackId.equals(state.pendingInstall)) state.pendingInstall = "";
			return null;
		});
		if (!historyKept) {
			FileTrees.delete(storage.historyPackDirectory(normalizedModpackId));
			catalog.forgetPack(normalizedModpackId);
		}
		FileTrees.delete(storage.connectionFile(normalizedModpackId).getParent());
	}

	Set<String> pruneUnreferencedMirrorsLocked(Set<String> candidates) throws IOException {
		Set<String> timelinePacks = StateHistory.referencedModpackIdsLocked(storage);
		Set<String> archived = new TreeSet<>();
		for (String modpackId : candidates) {
			if (!Files.exists(storage.historyPackDirectory(modpackId), LinkOption.NOFOLLOW_LINKS)) continue;
			if (generations.hasLocalState(modpackId)) continue;
			if (timelinePacks.contains(modpackId)) {
				archived.add(modpackId);
			} else {
				storage.clearOverlay(modpackId);
				FileTrees.delete(storage.historyPackDirectory(modpackId));
				catalog.forgetPack(modpackId);
			}
		}
		return Set.copyOf(archived);
	}

	/** The boundary marker of one pack's last manual compaction; purely informational state for the storage UI. */
	public record CompactionReceipt(
			String modpackId,
			long boundarySeq,
			Instant compactedAt,
			long reclaimedObjectCount,
			long reclaimedObjectBytes) {
		public CompactionReceipt {
			modpackId = ModpackId.requireValid(modpackId);
			compactedAt = Objects.requireNonNull(compactedAt, "compactedAt");
			if (boundarySeq < 1 || reclaimedObjectCount < 0 || reclaimedObjectBytes < 0) {
				throw new IllegalArgumentException("Client compaction receipt values are invalid");
			}
		}
	}

	/** The receipt of one explicitly requested compaction pass: the shared object collection plus every pack's new boundary marker. */
	public record CompactionResult(ClientObjectStore.PruneResult collection, List<CompactionReceipt> receipts) {
		public CompactionResult {
			collection = Objects.requireNonNull(collection, "collection");
			receipts = List.copyOf(receipts);
		}
	}

	/**
	 * Manually compacts the local history per decision 11: per pack it keeps the active and the newest generation's
	 * content objects plus every mirror entry's policy document, and deletes the content objects only older generations
	 * still name, together with the trimmed generations' generated-copy state. The mirror, the active state, overlays,
	 * and every instance state-history pin are never touched, so a checkpoint the timeline still names cannot lose its
	 * bytes. Refuses while an update transaction is active, and writes each pack's boundary marker after the objects
	 * are reclaimed.
	 */
	public CompactionResult compact() throws IOException {
		return storage.apply(() -> {
			CompactionInput input = ClientStorageMutation.run(storage, this::prepareCompaction);
			ClientObjectStore.PruneResult collection = CasCollector.collectPrepared(storage);
			List<CompactionReceipt> receipts = new ArrayList<>();
			for (KeptPack pack : input.packs) {
				receipts.add(
						new CompactionReceipt(
								pack.modpackId, pack.boundarySeq, Instant.now(), collection.deletedObjectCount(),
								collection.deletedObjectBytes()));
			}
			List<CompactionReceipt> written = List.copyOf(receipts);
			storage.stateFiles().mutate(state -> {
				for (CompactionReceipt receipt : written) {
					state.compactionReceipts.put(
							receipt.modpackId(),
							new StateCompactionReceipt(
									receipt.modpackId(), receipt.boundarySeq(), receipt.compactedAt().toString(),
									receipt.reclaimedObjectCount(), receipt.reclaimedObjectBytes()));
				}
				return null;
			});
			return new CompactionResult(collection, written);
		});
	}

	private record CompactionInput(List<KeptPack> packs) {}

	private CompactionInput prepareCompaction() throws IOException {
		UpdateCommit.requireNoTransactionPending(
				storage,
				"Cannot compact client history while an update transaction is active: " + storage.transactionFile());
		// Fetch caches can go, but a removed pack's mirror is the identity record its retained instance snapshots restore.
		pruneUnreferencedMirrorsLocked(Set.copyOf(mirror.mirroredPackIds()));
		catalog.applyPolicy(RetentionPolicy.newest(1));
		List<KeptPack> keptPacks = new ArrayList<>();
		for (String modpackId : generations.installedPackIds()) {
			List<JournalEntry> entries = mirror.journalEntries(modpackId);
			if (!entries.isEmpty()) {
				keptPacks.add(new KeptPack(modpackId, entries.get(entries.size() - 1).seq()));
			}
		}
		return new CompactionInput(List.copyOf(keptPacks));
	}

	public Optional<CompactionReceipt> compactionReceipt(String modpackId) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		StateCompactionReceipt fields = storage.stateFiles().compactionReceipt(normalizedModpackId).orElse(null);
		if (fields == null) return Optional.empty();
		if (!normalizedModpackId.equals(fields.modpackId())) {
			throw new IOException("Client compaction receipt identity is invalid for " + normalizedModpackId);
		}
		try {
			return Optional.of(
					new CompactionReceipt(
							normalizedModpackId, fields.boundarySeq(), Instant.parse(fields.compactedAt()),
							fields.reclaimedObjectCount(), fields.reclaimedObjectBytes()));
		} catch (RuntimeException e) {
			throw new IOException("Client compaction receipt is invalid for " + normalizedModpackId, e);
		}
	}

	private record KeptPack(String modpackId, long boundarySeq) {}
}
