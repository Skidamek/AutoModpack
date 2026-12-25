package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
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
 * all. Auto-prune, Forget older and Clean up differ only in which snapshots they keep, and what a question
 * says it frees is measured on the same decision {@link #apply} carries out. Whatever is trimmed, the
 * active version, every version a kept snapshot names, the version a visit returns to and the player's files the pack
 * replaced stay. Deciding and applying both belong under one hold of the mutation lock.
 */
final class HistoryTrim {
	private final ClientStorage storage;
	private final List<Snapshot> entries;
	private final List<Snapshot> kept;
	private final Set<String> droppedPacks;
	private final Map<String, Set<String>> keptVersions;

	private HistoryTrim(ClientStorage storage, List<Snapshot> entries, Set<Snapshot> keep, RetentionPolicy versions,
			Collection<String> droppable) throws IOException {
		this.storage = storage;
		this.entries = entries;
		this.kept = kept(storage, entries, keep);
		Map<String, Set<String>> named = new HashMap<>();
		for (Snapshot snapshot : kept) {
			InstanceTree.LiveIdentity identity = snapshot.tree().identity();
			if (identity.activeModpackId().isEmpty()) continue;
			named.computeIfAbsent(identity.activeModpackId(), ignored -> new HashSet<>()).add(identity.contentToken());
		}
		PackVisit visit = storage.openVisit();
		if (visit != null && visit.hasPrevious()) {
			named.computeIfAbsent(visit.previousModpackId(), ignored -> new HashSet<>())
					.add(visit.previousContentToken());
		}
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		Set<String> dropped = new HashSet<>();
		for (String modpackId : droppable) {
			if (!named.containsKey(modpackId) && !generations.hasLocalState(modpackId)) dropped.add(modpackId);
		}
		this.droppedPacks = Set.copyOf(dropped);
		this.keptVersions = new ClientGenerationCatalog(storage).retained(versions, named);
	}

	/**
	 * Keeps the newest snapshots and pack versions, and everything replaced less than {@code maxAge} ago. The last state
	 * without a pack and the last one of every installed pack stay however old they are: they are where turning a pack off
	 * or switching to one goes back to.
	 */
	static HistoryTrim expired(ClientStorage storage, Duration maxAge, Instant now) throws IOException {
		Objects.requireNonNull(maxAge, "maxAge");
		Objects.requireNonNull(now, "now");
		List<Snapshot> entries = ClientStateJournal.open(storage).entries();
		int firstKept = RetentionPolicy.newestOrRecent(StorageCleanUp.AUTO_PRUNE_KEEP_SNAPSHOTS, maxAge, now)
				.firstKept(entries, entry -> entry.tree().stateKey(), Snapshot::createdAt);
		Set<Snapshot> keep = identities(entries.subList(firstKept, entries.size()));
		Set<String> forgotten = new HashSet<>();
		Set<String> newestSeen = new HashSet<>();
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		for (int index = entries.size() - 1; index >= 0; index--) {
			Snapshot snapshot = entries.get(index);
			String modpackId = snapshot.tree().identity().activeModpackId();
			boolean newest = newestSeen.add(modpackId);
			if (index >= firstKept) continue;
			if (newest && (modpackId.isEmpty() || generations.hasLocalState(modpackId))) {
				keep.add(snapshot);
			} else if (!modpackId.isEmpty()) {
				forgotten.add(modpackId);
			}
		}
		// A pack fetched but never installed stays: its server may still be waiting for the player's answer.
		return new HistoryTrim(
				storage, entries, keep, RetentionPolicy.newestOrRecent(RetentionPolicy.PACK_VERSIONS, maxAge, now),
				forgotten);
	}

	/** Keeps every snapshot, and only the pack versions they name besides each pack's newest one. */
	static HistoryTrim unneeded(ClientStorage storage) throws IOException {
		List<Snapshot> entries = ClientStateJournal.open(storage).entries();
		return requested(storage, entries, identities(entries));
	}

	/** Forgets the snapshots with these numbers, and every pack version only they name but each pack's newest one. */
	static HistoryTrim without(ClientStorage storage, Set<Long> forgotten) throws IOException {
		List<Snapshot> entries = ClientStateJournal.open(storage).entries();
		return requested(
				storage, entries,
				identities(entries.stream().filter(entry -> !forgotten.contains(entry.seq())).toList()));
	}

	private static HistoryTrim requested(ClientStorage storage, List<Snapshot> entries, Set<Snapshot> keep)
			throws IOException {
		return new HistoryTrim(
				storage, entries, keep, RetentionPolicy.newest(1), new PackMirror(storage).mirroredPackIds());
	}

	private static Set<Snapshot> identities(Collection<Snapshot> snapshots) {
		Set<Snapshot> set = Collections.newSetFromMap(new IdentityHashMap<>());
		set.addAll(snapshots);
		return set;
	}

	/** Every snapshot of {@code keep}; one whose predecessor goes remembers the player's files its pack replaced before it and what was recorded there. */
	private static List<Snapshot> kept(ClientStorage storage, List<Snapshot> entries, Set<Snapshot> keep)
			throws IOException {
		List<Snapshot> kept = new ArrayList<>(keep.size());
		RecordedFiles recorded = new RecordedFiles(entries);
		int last = -1;
		for (int index = 0; index < entries.size(); index++) {
			Snapshot snapshot = entries.get(index);
			if (!keep.contains(snapshot)) continue;
			if (index > 0 && !keep.contains(entries.get(index - 1))) {
				Map<String, TrackedFile> replaced = new TreeMap<>();
				StateHistory.priorGameDir(storage, entries.subList(0, index + 1), path -> true)
						.forEach(
								(path, file) -> replaced
										.put(path, new TrackedFile(Root.GAME_DIR, "", path, file.sha1(), file.size())));
				snapshot = snapshot.remembering(replaced.values(), recorded.firstRecordedBetween(last, index));
			}
			kept.add(snapshot);
			last = index;
		}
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
