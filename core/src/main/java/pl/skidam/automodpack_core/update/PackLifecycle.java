package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;

/** Removal and manual compaction of one client's retained pack history; every mutation runs under the client mutation lock. */
public final class PackLifecycle {
	private final ClientStorage storage;
	private final ClientGenerationStore generations;
	private final PackMirror mirror;

	public PackLifecycle(ClientStorage storage) {
		this.storage = Objects.requireNonNull(storage);
		this.generations = new ClientGenerationStore(storage);
		this.mirror = new PackMirror(storage);
	}

	/** Deletes every retained local artifact for one inactive modpack and collects objects no longer referenced by another pack. */
	public void forgetModpack(String modpackId) throws IOException {
		ClientStorageMutation.run(storage, () -> {
			forgetModpackLocked(modpackId);
			return null;
		});
	}

	private void forgetModpackLocked(String modpackId) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		UpdateCommit
				.requireNoTransactionPending(storage, "Cannot forget a modpack while an update transaction is active");
		ClientStorageJsons.ClientGenerationStateFields activeState = storage.readActiveState();
		if (activeState != null && normalizedModpackId.equals(activeState.modpackId)) {
			throw new IOException("Cannot forget the active modpack");
		}
		// The player's edits live as long as the pack's history: a timeline that can still restore the pack keeps them.
		boolean historyKept = StateHistory.referencedModpackIdsLocked(storage).contains(normalizedModpackId);
		// Every removed section lives in the one state document: one locked write drops them together.
		storage.stateFiles().update(state -> {
			state.relayedPacks.remove(normalizedModpackId);
			state.compactionReceipts.remove(normalizedModpackId);
			if (!historyKept) state.overlays.remove(normalizedModpackId);
			state.selections.remove(normalizedModpackId);
		});
		if (!historyKept) FileTrees.delete(storage.historyPackDirectory(normalizedModpackId));
		FileTrees.delete(storage.connectionFile(normalizedModpackId).getParent());
		ClientObjectStore.pruneUnreachableObjects(storage);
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
		return ClientStorageMutation.run(storage, this::compactLocked);
	}

	private CompactionResult compactLocked() throws IOException {
		UpdateCommit.requireNoTransactionPending(
				storage,
				"Cannot compact client history while an update transaction is active: " + storage.transactionFile());
		// Fetch caches can go, but a removed pack's mirror is the identity record its retained instance snapshots restore.
		Set<String> archivedMirrors = pruneUnreferencedMirrorsLocked(Set.copyOf(mirror.mirroredPackIds()));
		ExpectedSizes kept = new ExpectedSizes();
		List<KeptPack> keptPacks = new ArrayList<>();
		ClientStorageJsons.ClientGenerationStateFields activeState = storage.readActiveState();
		for (String modpackId : generations.installedPackIds()) {
			List<JournalEntry> entries = mirror.journalEntries(modpackId);
			for (JournalEntry entry : entries) {
				if (ClientObjectStore.holdsObject(storage, entry.policySha1())) {
					kept.optional(entry.policySha1(), -1, "kept policy document");
				}
			}
			if (!entries.isEmpty()) {
				JournalEntry newest = entries.get(entries.size() - 1);
				retainGenerationContent(mirror.policyDocument(newest.policySha1()), kept);
				keptPacks.add(new KeptPack(modpackId, newest.seq()));
			}
			if (activeState != null && activeState.modpackId.equals(modpackId) && activeState.manifest == null) {
				// The sweep pins the active generation from the pointer; only a pointer written before it carried its
				// manifest still needs the mirror to say which objects those are.
				retainGenerationContent(
						mirror.policyDocument(mirror.mirrorEntry(modpackId, activeState.contentToken).policySha1()),
						kept);
			}
		}
		// Local receipts are the strict half and win: server-authored archive claims are folded forgivingly, so a
		// contradictory mirror size can never fail the compaction.
		Map<String, Long> archiveClaims = ClientObjectStore.collectMirrorClaims(storage, archivedMirrors);
		ClientObjectStore.collectNonHistoryReferences(storage, kept);
		ClientObjectStore.mergeHistoryClaims(kept, archiveClaims);
		ClientObjectStore.PruneResult collection = ClientObjectStore.collectUnreachableObjects(storage, kept);
		List<CompactionReceipt> receipts = new ArrayList<>();
		for (KeptPack pack : keptPacks) {
			receipts.add(writeCompactionReceipt(pack.modpackId(), pack.boundarySeq(), collection));
		}
		return new CompactionResult(collection, receipts);
	}

	/** The content objects of one kept generation: every file of its folded policy tree. */
	private void retainGenerationContent(GroupManifest manifest, ExpectedSizes kept) throws IOException {
		ClientGenerationStore.retainGeneration(ContentTree.fromManifest(manifest), kept, "kept generation content");
	}

	private CompactionReceipt writeCompactionReceipt(
			String modpackId,
			long boundarySeq,
			ClientObjectStore.PruneResult collection) throws IOException {
		CompactionReceipt receipt = new CompactionReceipt(
				modpackId, boundarySeq, Instant.now(), collection.deletedObjectCount(),
				collection.deletedObjectBytes());
		ClientStorageJsons.ClientCompactionReceiptFields fields = new ClientStorageJsons.ClientCompactionReceiptFields();
		fields.modpackId = receipt.modpackId();
		fields.boundarySeq = receipt.boundarySeq();
		fields.compactedAt = receipt.compactedAt().toString();
		fields.reclaimedObjectCount = receipt.reclaimedObjectCount();
		fields.reclaimedObjectBytes = receipt.reclaimedObjectBytes();
		storage.stateFiles().update(state -> state.compactionReceipts.put(modpackId, fields));
		return receipt;
	}

	public Optional<CompactionReceipt> compactionReceipt(String modpackId) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		ClientStorageJsons.ClientCompactionReceiptFields fields = storage.stateFiles().read().compactionReceipts
				.get(normalizedModpackId);
		if (fields == null) return Optional.empty();
		if (!normalizedModpackId.equals(fields.modpackId)) {
			throw new IOException("Client compaction receipt identity is invalid for " + normalizedModpackId);
		}
		try {
			return Optional.of(
					new CompactionReceipt(
							normalizedModpackId, fields.boundarySeq, Instant.parse(fields.compactedAt),
							fields.reclaimedObjectCount, fields.reclaimedObjectBytes));
		} catch (RuntimeException e) {
			throw new IOException("Client compaction receipt is invalid for " + normalizedModpackId, e);
		}
	}

	private record KeptPack(String modpackId, long boundarySeq) {}
}
