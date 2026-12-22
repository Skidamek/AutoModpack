package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import pl.skidam.automodpack_core.storage.RetentionPolicy;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * The one decision of how much local history stays: which snapshots, which versions of each pack, and which packs at
 * all. Auto-prune, Forget older and Clean up differ only in where the kept history starts, and the Clean up preview
 * measures the same decision {@link #apply} carries out, so a button frees what it says. Whatever is trimmed, the
 * active version, every version a kept snapshot names and the player's files the pack replaced stay. Deciding and
 * applying both belong under one hold of the mutation lock.
 */
final class HistoryTrim {
	private final ClientStorage storage;
	private final List<Snapshot> entries;
	private final List<Snapshot> kept;
	private final Set<String> droppedPacks;
	private final Map<String, Set<String>> keptVersions;

	private HistoryTrim(ClientStorage storage, List<Snapshot> entries, int firstKept, RetentionPolicy versions,
			Collection<String> droppable) throws IOException {
		this.storage = storage;
		this.entries = entries;
		this.kept = keepFrom(storage, entries, firstKept);
		Map<String, Set<String>> named = new HashMap<>();
		for (Snapshot snapshot : kept) {
			InstanceTree.LiveIdentity identity = snapshot.tree().identity();
			if (identity.activeModpackId().isEmpty()) continue;
			named.computeIfAbsent(identity.activeModpackId(), ignored -> new HashSet<>()).add(identity.contentToken());
		}
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		Set<String> dropped = new HashSet<>();
		for (String modpackId : droppable) {
			if (!named.containsKey(modpackId) && !generations.hasLocalState(modpackId)) dropped.add(modpackId);
		}
		this.droppedPacks = Set.copyOf(dropped);
		this.keptVersions = new ClientGenerationCatalog(storage).retained(versions, named);
	}

	/** Keeps the newest snapshots and pack versions, and everything replaced less than {@code maxAge} ago. */
	static HistoryTrim expired(ClientStorage storage, Duration maxAge, Instant now) throws IOException {
		Objects.requireNonNull(maxAge, "maxAge");
		Objects.requireNonNull(now, "now");
		List<Snapshot> entries = ClientStateJournal.open(storage).entries();
		int firstKept = RetentionPolicy.newestOrRecent(StateHistory.AUTO_PRUNE_KEEP_SNAPSHOTS, maxAge, now)
				.firstKept(entries, entry -> entry.tree().stateKey(), Snapshot::createdAt);
		Set<String> forgotten = new HashSet<>();
		for (Snapshot snapshot : entries.subList(0, firstKept)) {
			forgotten.add(snapshot.tree().identity().activeModpackId());
		}
		forgotten.remove("");
		// A pack fetched but never installed stays: its server may still be waiting for the player's answer.
		return new HistoryTrim(
				storage, entries, firstKept, RetentionPolicy.newestOrRecent(RetentionPolicy.PACK_VERSIONS, maxAge, now),
				forgotten);
	}

	/** Keeps only the snapshots from {@code seq} on, with the pack versions they name and each pack's newest one. */
	static HistoryTrim before(ClientStorage storage, long seq) throws IOException {
		List<Snapshot> entries = ClientStateJournal.open(storage).entries();
		int firstKept = 0;
		while (firstKept < entries.size() && entries.get(firstKept).seq() < seq) firstKept++;
		if (firstKept == entries.size()) throw new IOException("Forgetting that prefix would leave no snapshots");
		return explicit(storage, entries, firstKept);
	}

	/** Keeps only the instance as it is now. */
	static HistoryTrim beforeNewest(ClientStorage storage) throws IOException {
		List<Snapshot> entries = ClientStateJournal.open(storage).entries();
		return explicit(storage, entries, Math.max(0, entries.size() - 1));
	}

	private static HistoryTrim explicit(ClientStorage storage, List<Snapshot> entries, int firstKept)
			throws IOException {
		return new HistoryTrim(
				storage, entries, firstKept, RetentionPolicy.newest(1), new PackMirror(storage).mirroredPackIds());
	}

	private static List<Snapshot> keepFrom(ClientStorage storage, List<Snapshot> entries, int firstKept)
			throws IOException {
		if (firstKept == 0) return entries;
		Map<String, TrackedFile> replaced = new TreeMap<>();
		StateHistory.priorGameDir(storage, entries.subList(0, firstKept + 1), path -> true)
				.forEach(
						(path, file) -> replaced
								.put(path, new TrackedFile(Root.GAME_DIR, "", path, file.sha1(), file.size())));
		List<Snapshot> kept = new ArrayList<>(entries.subList(firstKept, entries.size()));
		kept.set(0, kept.get(0).replacing(replaced.values()));
		return List.copyOf(kept);
	}

	List<Snapshot> keptSnapshots() {
		return kept;
	}

	boolean drops(String modpackId) {
		return droppedPacks.contains(modpackId);
	}

	/** The policy hashes of the versions of {@code modpackId} that stay. */
	Set<String> keptVersions(String modpackId) {
		return keptVersions.getOrDefault(modpackId, Set.of());
	}

	/** Forgets everything this decision does not keep and returns how many snapshots went; collection frees the files after. */
	int apply() throws IOException {
		int forgotten = entries.size() - kept.size();
		if (forgotten > 0) ClientStateJournal.open(storage).replaceAll(kept);
		ClientGenerationCatalog catalog = new ClientGenerationCatalog(storage);
		for (String modpackId : droppedPacks) new PackLifecycle(storage).dropHistory(modpackId);
		for (var pack : keptVersions.entrySet()) {
			if (!drops(pack.getKey())) catalog.retainOnly(pack.getKey(), pack.getValue());
		}
		return forgotten;
	}
}
