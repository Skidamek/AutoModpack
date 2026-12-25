package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.Key;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * What the timeline shows: every state the instance was in, what each one changed and what going back to it would change. It
 * reads the recorded snapshots and writes nothing.
 */
public final class Timeline {
	private Timeline() {}

	public enum Restorability {
		CURRENT, READY, NOT_KEPT
	}

	public record FileDiff(TrackedFile before, TrackedFile after, boolean broughtBackToPack) {
		public JournalEntry.Change.Kind kind() {
			if (before == null) return JournalEntry.Change.Kind.ADDED;
			if (after == null) return JournalEntry.Change.Kind.REMOVED;
			return JournalEntry.Change.Kind.CHANGED;
		}
	}

	/**
	 * One timeline entry with everything a restore decision needs: what the entry changed, what restoring it would
	 * change now, how many of its objects are still on disk, and how large its tree is. {@code unchanged} says the
	 * instance was exactly the same at the entry before it.
	 */
	public record SnapshotView(
			Snapshot snapshot,
			List<FileDiff> diffs,
			boolean unchanged,
			Restorability restorability,
			List<FileDiff> restoreDiff,
			long missingObjects,
			long treeBytes) {
		public SnapshotView {
			diffs = List.copyOf(diffs);
			restoreDiff = List.copyOf(restoreDiff);
		}

		public InstanceTree tree() {
			return snapshot.tree();
		}

		public ChangeSet changes() {
			return toChangeSet(diffs, null);
		}

		public ChangeSet restoreChanges() {
			return toChangeSet(restoreDiff, null);
		}

		public ChangeSet allFiles() {
			return toChangeSet(diffs, tree());
		}
	}

	/**
	 * One state the timeline shows, however often the player went back to it, with every snapshot of it, oldest first:
	 * {@code origin} is the one that made it and {@code latest} the newest one.
	 */
	public record TimelineState(List<SnapshotView> views) {
		public TimelineState {
			views = List.copyOf(views);
		}

		public SnapshotView origin() {
			return views.get(0);
		}

		public SnapshotView latest() {
			return views.get(views.size() - 1);
		}
	}

	/** One pass over the timeline: trees, parent diffs, restore effects, and restorability, with a single live observation. */
	public static List<SnapshotView> views(ClientStorage storage) throws IOException {
		FileCache cache = storage.identity().files;
		ClientStateJournal journal = ClientStateJournal.open(storage);
		List<Snapshot> entries = journal.entries();
		Set<Key> extra = new HashSet<>();
		for (Snapshot snapshot : entries) {
			for (TrackedFile file : snapshot.tree().instanceFiles()) extra.add(file.key());
		}
		InstanceTree live = InstanceTree.observe(storage, extra);
		RecordedFiles recorded = new RecordedFiles(entries);
		Map<String, Set<String>> packVersions = packVersions(storage);
		// Exactly one entry is Current: the newest one whose tree still matches the running instance.
		int current = -1;
		for (int index = entries.size() - 1; index >= 0; index--) {
			if (live.sameRestorableState(recorded.againstNow(storage, entries.get(index), live))) {
				current = index;
				break;
			}
		}
		List<SnapshotView> views = new ArrayList<>(entries.size());
		Map<String, Boolean> objectKept = new HashMap<>();
		for (int index = 0; index < entries.size(); index++) {
			Snapshot snapshot = entries.get(index);
			InstanceTree tree = snapshot.tree();
			long treeBytes = 0;
			long missingObjects = 0;
			Set<String> counted = new HashSet<>();
			for (TrackedFile file : tree.instanceFiles()) {
				if (counted.add(file.sha1())) treeBytes += file.size();
				if (!objectKept.computeIfAbsent(
						file.sha1(),
						sha1 -> FileIntegrity.matchesNamed(storage.objectFile(sha1), file.size(), sha1, cache))) {
					missingObjects++;
				}
			}
			Restorability restorability = restorabilityOf(index, current, missingObjects);
			InstanceTree parent = index == 0 ? null : recorded.against(entries.get(index - 1), tree);
			views.add(
					new SnapshotView(
							snapshot, diff(parent, tree, packVersions, snapshot.kind() != Kind.INSTALL),
							parent != null && tree.sameRestorableState(parent), restorability,
							diff(live, recorded.againstNow(storage, snapshot, live), packVersions, false),
							missingObjects, treeBytes));
		}
		return List.copyOf(views);
	}

	/** What the timeline screen shows, newest first. */
	public static List<TimelinePoint> points(ClientStorage storage) throws IOException {
		return TimelinePoint.read(storage);
	}

	/** Every distinct state in {@code views}, newest first by when it was first reached, so going back never moves one. */
	public static List<TimelineState> states(List<SnapshotView> views) {
		List<List<SnapshotView>> states = new ArrayList<>();
		Map<InstanceTree.StateKey, Integer> known = new HashMap<>();
		int state = -1;
		RecordedFiles recorded = new RecordedFiles(views.stream().map(SnapshotView::snapshot).toList());
		for (SnapshotView view : views) {
			InstanceTree.StateKey key = view.tree().stateKey();
			if (!view.unchanged()) {
				Integer reached = known.get(key);
				if (reached == null && view.snapshot().kind() == Kind.RESTORE) {
					reached = returnedTo(view, states, recorded);
				}
				state = reached == null ? states.size() : reached;
			}
			if (state == states.size()) states.add(new ArrayList<>());
			states.get(state).add(view);
			known.putIfAbsent(key, state);
		}
		Collections.reverse(states);
		return states.stream().map(TimelineState::new).toList();
	}

	/** The state a restore went back to, which may not have recorded files that later changes made known. */
	private static Integer returnedTo(SnapshotView restore, List<List<SnapshotView>> states, RecordedFiles recorded) {
		for (int state = states.size() - 1; state >= 0; state--) {
			for (SnapshotView view : states.get(state)) {
				if (restore.tree().sameRestorableState(recorded.against(view.snapshot(), restore.tree()))) return state;
			}
		}
		return null;
	}

	/**
	 * The states Forget older deletes when the player picks the one {@code seq} made: every state below it in
	 * {@code states}, but never the one the game is at or the one the newest snapshot recorded.
	 */
	public static List<TimelineState> older(List<TimelineState> states, long seq) {
		int picked = 0;
		while (picked < states.size() && states.get(picked).origin().snapshot().seq() != seq) picked++;
		if (picked == states.size()) return List.of();
		long newest = states.stream().mapToLong(state -> state.latest().snapshot().seq()).max().orElseThrow();
		return states.subList(picked + 1, states.size())
				.stream()
				.filter(
						state -> state.latest().restorability() != Restorability.CURRENT
								&& state.latest().snapshot().seq() != newest)
				.toList();
	}

	private static Restorability restorabilityOf(int index, int current, long missingObjects) {
		if (index == current) return Restorability.CURRENT;
		if (missingObjects == 0) return Restorability.READY;
		return Restorability.NOT_KEPT;
	}

	/** Per logical path, every sha1 any installed pack generation ever declared: the receipt that bytes match the pack, not the player. */
	private static Map<String, Set<String>> packVersions(ClientStorage storage) throws IOException {
		Map<String, Set<String>> versions = new HashMap<>();
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		PackMirror mirror = new PackMirror(storage);
		ClientGenerationCatalog catalog = new ClientGenerationCatalog(storage);
		for (String modpackId : generations.installedPackIds()) {
			for (JournalEntry entry : mirror.journalEntries(modpackId)) {
				try {
					ClientGenerationCatalog.GenerationLookup lookup = catalog
							.lookupPolicy(modpackId, entry.contentToken(), entry.policySha1());
					if (!lookup.found()) continue;
					ContentTree.fromManifest(lookup.generation().manifest())
							.forEach(
									(path, file) -> versions
											.computeIfAbsent(LogicalPath.normalize(path), ignored -> new HashSet<>())
											.add(HashUtils.normalizeSha1(file.sha1())));
				} catch (IOException unavailable) {
					// A generation whose record is unavailable contributes no labels; the timeline itself does not depend on it.
				}
			}
		}
		return versions;
	}

	/** Only what differs is sorted: the timeline compares whole trees of which almost every file is the same. */
	private static Set<Key> changedKeys(Map<Key, TrackedFile> before, Map<Key, TrackedFile> after) {
		Set<Key> keys = new TreeSet<>(Key.ORDER);
		before.forEach((key, file) -> { if (!InstanceTree.sameContents(file, after.get(key))) keys.add(key); });
		for (Key key : after.keySet()) {
			if (!before.containsKey(key)) keys.add(key);
		}
		return keys;
	}

	private static ChangeSet.Change changeOf(TrackedFile before, TrackedFile after, ChangeSet.Kind kind) {
		TrackedFile present = after == null ? before : after;
		String location = present.root().name();
		ChangeSet.Occurrence occurrence = new ChangeSet.Occurrence(
				location, present.path(), present.size(), before == null ? null : before.size(),
				before == null ? null : before.sha1(), after == null ? null : after.sha1(), null, List.of(), List.of());
		return new ChangeSet.Change(present.path(), kind, List.of(occurrence));
	}

	private static ChangeSet toChangeSet(List<FileDiff> diffs, InstanceTree wholeTree) {
		Map<Key, FileDiff> byKey = new HashMap<>();
		for (FileDiff diff : diffs) {
			TrackedFile side = diff.after() == null ? diff.before() : diff.after();
			if (side != null) byKey.put(side.key(), diff);
		}
		List<ChangeSet.Change> changes = new ArrayList<>();
		if (wholeTree != null) {
			for (TrackedFile file : wholeTree.instanceFiles()) {
				FileDiff diff = byKey.get(file.key());
				changes.add(
						changeOf(
								diff == null ? null : diff.before(), diff == null ? file : diff.after(),
								diff == null ? ChangeSet.Kind.PRESERVED : toChangeSetKind(diff.kind())));
			}
		} else {
			for (FileDiff diff : diffs) {
				TrackedFile side = diff.after() == null ? diff.before() : diff.after();
				if (side != null) changes.add(changeOf(diff.before(), diff.after(), toChangeSetKind(diff.kind())));
			}
		}
		return ChangeSet.of(changes);
	}

	private static ChangeSet.Kind toChangeSetKind(JournalEntry.Change.Kind kind) {
		return switch (kind) {
			case ADDED -> ChangeSet.Kind.ADDED;
			case REMOVED -> ChangeSet.Kind.REMOVED;
			case CHANGED -> ChangeSet.Kind.MODIFIED;
		};
	}

	static List<FileDiff> diff(
			InstanceTree parent,
			InstanceTree current,
			Map<String, Set<String>> packVersions,
			boolean labelBroughtBack) {
		Map<Key, TrackedFile> before = InstanceTree.byKey(parent);
		Map<Key, TrackedFile> after = InstanceTree.byKey(current);
		List<FileDiff> diffs = new ArrayList<>();
		for (Key key : changedKeys(before, after)) {
			TrackedFile left = before.get(key);
			TrackedFile right = after.get(key);
			Set<String> packSha1s = packVersions.getOrDefault(key.path(), Set.of());
			// The pack moving a path back to content it ships - over a local change or a removal - is the silent sync-back receipt.
			boolean broughtBack = labelBroughtBack && right != null && packSha1s.contains(right.sha1())
					&& (left == null || !packSha1s.contains(left.sha1()));
			diffs.add(new FileDiff(left, right, broughtBack));
		}
		return diffs;
	}

	static ChangeSet changesBetween(InstanceTree before, InstanceTree after) {
		return toChangeSet(diff(before, after, Map.of(), false), null);
	}
}
