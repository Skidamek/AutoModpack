package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership.MissingInstance;

/**
 * Frees what this computer no longer needs to keep: by the player's choice, or on its own once states are old enough.
 */
public final class StorageCleanUp {
	/** Generous retention tripwires for opt-out auto-pruning: keep at least the newest 10 distinct states or everything still in use within 30 days, whichever keeps more. */
	public static final int AUTO_PRUNE_KEEP_SNAPSHOTS = 10;
	public static final Duration AUTO_PRUNE_MAX_AGE = Duration.ofDays(30);

	private StorageCleanUp() {}

	public record AutoPruneResult(int prunedSnapshots, ClientObjectStore.PruneResult collection) {}

	/**
	 * What {@link #cleanUp} deletes besides what no state needs: every state older than the one {@code oldestKept} made,
	 * unless it is null, and what the {@code missingInstances} kept, by the folders {@link #missingInstances} names.
	 */
	public record CleanUpChoice(Long oldestKept, Set<String> missingInstances) {
		public static final CleanUpChoice ONLY_UNNEEDED = new CleanUpChoice(null, Set.of());

		public CleanUpChoice {
			missingInstances = Set.copyOf(missingInstances);
		}
	}

	/** The instances that share this storage and are not there now: deleted, moved, or on a drive that is gone. */
	public static List<MissingInstance> missingInstances(ClientStorage storage) throws IOException {
		return SharedObjectOwnership.missingInstances(storage.dataLocation());
	}

	/** The bytes {@link #cleanUp} would free now. */
	public static long cleanUpBytes(ClientStorage storage, CleanUpChoice choice) throws IOException {
		return CasCollector.freeableBytes(storage, rootsAfter(storage, choice), ownersOf(storage, choice));
	}

	/** The stored files {@link #cleanUp} would delete now. */
	public static List<FreeableFile> cleanUpFiles(ClientStorage storage, CleanUpChoice choice) throws IOException {
		return CasCollector.freeableFiles(storage, rootsAfter(storage, choice), ownersOf(storage, choice));
	}

	/** Deletes every pack version and cached file the timeline does not need, and what {@code choice} adds to them. */
	public static ClientObjectStore.PruneResult cleanUp(ClientStorage storage, CleanUpChoice choice)
			throws IOException {
		return storage.apply(() -> {
			ClientStorageMutation.run(storage, () -> trim(storage, choice).apply());
			return CasCollector.collect(
					storage, SharedObjectOwnership.forgetInstances(storage.dataLocation(), choice.missingInstances()));
		});
	}

	private static ExpectedSizes rootsAfter(ClientStorage storage, CleanUpChoice choice) throws IOException {
		return ClientStorageMutation.run(storage, () -> CasCollector.roots(storage, trim(storage, choice)));
	}

	private static HistoryTrim trim(ClientStorage storage, CleanUpChoice choice) throws IOException {
		return choice.oldestKept() == null ? HistoryTrim.unneeded(storage) : withoutOlder(storage, choice.oldestKept());
	}

	private static Set<String> ownersOf(ClientStorage storage, CleanUpChoice choice) throws IOException {
		if (choice.missingInstances().isEmpty()) return Set.of();
		Set<String> owners = new HashSet<>();
		for (MissingInstance missing : missingInstances(storage)) {
			if (choice.missingInstances().contains(missing.folder())) owners.addAll(missing.ownerIds());
		}
		return owners;
	}

	private static HistoryTrim withoutOlder(ClientStorage storage, long seq) throws IOException {
		ClientStateJournal.open(storage).require(seq);
		Set<Long> forgotten = new HashSet<>();
		for (Timeline.TimelineState state : Timeline.older(Timeline.states(Timeline.views(storage)), seq)) {
			for (Timeline.SnapshotView view : state.views()) forgotten.add(view.snapshot().seq());
		}
		return HistoryTrim.without(storage, forgotten);
	}

	/** Opt-out automatic maintenance: expires snapshots and pack versions beyond both count and age retention, then reclaims unreachable cached objects and stale staging. */
	public static AutoPruneResult autoPrune(ClientStorage storage) throws IOException {
		ClientConfigFieldsV3 config = storage.clientConfig().current();
		return autoPrune(
				storage, config == null ? AUTO_PRUNE_MAX_AGE : Duration.ofDays(Math.max(0, config.autoPruneDays)),
				Instant.now());
	}

	public static AutoPruneResult autoPrune(ClientStorage storage, Instant now) throws IOException {
		return autoPrune(storage, AUTO_PRUNE_MAX_AGE, now);
	}

	public static AutoPruneResult autoPrune(ClientStorage storage, Duration maxAge, Instant now) throws IOException {
		return storage.apply(() -> {
			int pruned = ClientStorageMutation.run(storage, () -> HistoryTrim.expired(storage, maxAge, now).apply());
			return new AutoPruneResult(pruned, ClientObjectStore.pruneUnreachableObjects(storage));
		});
	}
}
