package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;

import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.Key;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;

/**
 * Records the instance into the timeline: before a change so the player can go back, and after one so the timeline always
 * has the state they are in.
 */
public final class StateRecorder {
	private StateRecorder() {}

	/** Snapshots the instance if it differs from head. {@link Kind#LIVE} is what the player has now, so it also keeps what they wrote over an owed file. */
	public static void snapshotIfDirty(
			ClientStorage storage,
			Set<Key> extraPaths,
			Kind kind,
			String modpackId,
			String transactionId) throws IOException {
		snapshotIfDirty(storage, extraPaths, kind, modpackId, transactionId, null);
	}

	/**
	 * Same as {@link #snapshotIfDirty(ClientStorage, Set, Kind, String, String)} but skips a row when live already
	 * matches {@code toward} on every path that differs from head. Reconcile can move drifted files onto the pack
	 * version without a second timeline row; leftover player files that the plan will delete still snapshot.
	 */
	public static void snapshotIfDirty(
			ClientStorage storage,
			Set<Key> extraPaths,
			Kind kind,
			String modpackId,
			String transactionId,
			UpdatePlan toward) throws IOException {
		storage.apply(() -> {
			InstanceTree live = InstanceTree.observe(storage, extraPaths, kind == Kind.LIVE);
			append(
					storage, live,
					head -> live.sameAs(head) || toward != null && alreadyMovedTowardPlan(live, head, toward), kind,
					modpackId, transactionId);
		});
	}

	/**
	 * Records the instance as it is now, so the timeline always has the state the player is in. An empty timeline stays
	 * empty: a player who never installed a pack has nothing to go back to and pays nothing.
	 */
	public static void recordNow(ClientStorage storage) throws IOException {
		if (ClientStateJournal.open(storage).entries().isEmpty()) return;
		snapshotIfDirty(storage, Set.of(), Kind.LIVE, activeModpackId(storage), "now-" + UUID.randomUUID());
	}

	/**
	 * {@link #recordNow} when the player added, removed or replaced a mod since the last snapshot. Only the mods folder
	 * is looked at: the game rewrites its settings every session, and a row for each would bury the player's own changes.
	 */
	public static void recordModsFolder(ClientStorage storage) throws IOException {
		List<Snapshot> entries = ClientStateJournal.open(storage).entries();
		if (entries.isEmpty()) return;
		Snapshot head = entries.get(entries.size() - 1);
		Set<TrackedFile> recorded = new HashSet<>();
		for (TrackedFile file : head.tree().files()) {
			if (InstanceTree.inModsFolder(file)) recorded.add(file);
		}
		if (head.modsFolder() && recorded.equals(Set.copyOf(InstanceTree.observeModsFolder(storage)))) return;
		recordNow(storage);
	}

	private static String activeModpackId(ClientStorage storage) throws IOException {
		ActivePointerView active = storage.activePointer();
		return active == null ? "" : active.modpackId();
	}

	/** Records the state a journaled change leads to, whether or not every file of it is written yet. */
	static void snapshotApplied(
			ClientStorage storage,
			UpdatePlan plan,
			Kind kind,
			String modpackId,
			String transactionId) throws IOException {
		storage.apply(() -> {
			InstanceTree live = InstanceTree.observe(storage, planPaths(plan));
			append(storage, live, live::sameAs, kind, modpackId, transactionId);
		});
	}

	/**
	 * Records the tree unless the newest snapshot already matches, which is checked before its files are stored and again
	 * under the mutation lock. The files enter this instance's durable ownership receipt first: collection keeps them
	 * after the planning lease lapses.
	 */
	private static void append(
			ClientStorage storage,
			InstanceTree live,
			Predicate<InstanceTree> alreadyRecorded,
			Kind kind,
			String modpackId,
			String transactionId) throws IOException {
		ClientStateJournal observed = ClientStateJournal.open(storage);
		Map<String, Map<String, MergeReceipt>> merges = mergedInFiles(storage);
		Predicate<Snapshot> recorded = head -> head.merges().equals(merges) && alreadyRecorded.test(head.tree());
		if (!observed.entries().isEmpty() && recorded.test(observed.head())) return;
		acquireTreeBlobs(storage, live, storage.identity().files);
		Set<String> hashes = new HashSet<>();
		for (TrackedFile file : live.instanceFiles()) hashes.add(file.sha1());
		ClientObjectStore.publishOwnership(storage, hashes);
		ClientStorageMutation.run(storage, () -> {
			ClientStateJournal journal = ClientStateJournal.open(storage);
			if (!journal.entries().isEmpty() && recorded.test(journal.head())) return;
			journal.append(live, merges, kind, modpackId, transactionId);
		});
	}

	/** What packs have merged into config files now. What the player turned down is about the pack, not about a file's bytes. */
	private static Map<String, Map<String, MergeReceipt>> mergedInFiles(ClientStorage storage) throws IOException {
		Map<String, Map<String, MergeReceipt>> merges = new TreeMap<>();
		for (var pack : storage.mergeReceipts().entrySet()) {
			for (var file : pack.getValue().entrySet()) {
				if (!file.getValue().isMerged()) continue;
				merges.computeIfAbsent(pack.getKey(), ignored -> new TreeMap<>())
						.put(file.getKey(), file.getValue().inFile());
			}
		}
		return merges;
	}

	static Set<Key> planPaths(UpdatePlan plan) {
		Set<Key> paths = new TreeSet<>(Key.ORDER);
		for (FileEdit file : plan.files()) {
			paths.add(new Key(file.root(), "", file.relativePath()));
		}
		return paths;
	}

	/**
	 * Leases the tree's hashes before any copy, so a collection in this or another instance cannot delete a blob
	 * between its copy and the timeline append. The lease outlives the append until the next receipt names the tree.
	 */
	private static void acquireTreeBlobs(ClientStorage storage, InstanceTree tree, FileCache cache) throws IOException {
		Set<String> hashes = new HashSet<>();
		for (TrackedFile file : tree.instanceFiles()) hashes.add(file.sha1());
		ClientObjectStore.leaseForPlan(storage, hashes);
		for (TrackedFile file : tree.instanceFiles()) {
			Path object = storage.objectFile(file.sha1());
			if (FileIntegrity.matchesNamed(object, file.size(), file.sha1(), cache)) continue;
			Path live = storage.rootedPath(file.root(), file.path());
			if (!FileIntegrity.matchesNamed(live, file.size(), file.sha1(), cache)) {
				throw new IOException("Cannot pin instance tree file: " + file.path());
			}
			ClientObjectStore.storeCopy(storage, live, file.sha1(), file.size());
		}
	}

	private static boolean alreadyMovedTowardPlan(InstanceTree live, InstanceTree head, UpdatePlan plan) {
		Map<Key, FileEdit> projected = new HashMap<>();
		for (FileEdit file : plan.files()) {
			projected.put(new Key(file.root(), "", file.relativePath()), file);
		}
		Map<Key, TrackedFile> liveFiles = InstanceTree.byKey(live);
		Map<Key, TrackedFile> headFiles = InstanceTree.byKey(head);
		if (!liveFiles.keySet().equals(headFiles.keySet())) return false;
		for (Key key : liveFiles.keySet()) {
			TrackedFile now = liveFiles.get(key);
			if (InstanceTree.sameContents(now, headFiles.get(key))) continue;
			FileEdit wanted = projected.get(key);
			if (wanted == null || wanted.after() == null || !now.sha1().equalsIgnoreCase(wanted.expectedHash())
					|| now.size() != wanted.expectedSize()) {
				return false;
			}
		}
		return true;
	}
}
