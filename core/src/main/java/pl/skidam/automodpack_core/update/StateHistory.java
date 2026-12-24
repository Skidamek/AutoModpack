package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.config.merge.ConfigMerger;
import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.launchers.LauncherAdapter;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.modpack.candidate.PackOwnedFiles;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership.MissingInstance;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.Key;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Content;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

public final class StateHistory {
	/** Generous retention tripwires for opt-out auto-pruning: keep at least the newest 10 distinct states or everything still in use within 30 days, whichever keeps more. */
	public static final int AUTO_PRUNE_KEEP_SNAPSHOTS = 10;
	public static final Duration AUTO_PRUNE_MAX_AGE = Duration.ofDays(30);

	private StateHistory() {}

	public record AutoPruneResult(int prunedSnapshots, ClientObjectStore.PruneResult collection) {}

	public enum Restorability {
		CURRENT, READY, NOT_KEPT
	}

	public enum FileGate {
		AVAILABLE, OWNED, PROTECTED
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

	static Set<String> referencedModpackIdsLocked(ClientStorage storage) throws IOException {
		Set<String> referenced = new HashSet<>();
		for (Snapshot snapshot : ClientStateJournal.open(storage).entries()) {
			String modpackId = snapshot.tree().identity().activeModpackId();
			if (!modpackId.isEmpty()) referenced.add(modpackId);
		}
		return referenced;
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
	public static List<TimelinePoint> timeline(ClientStorage storage) throws IOException {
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

	/**
	 * Every pack-held row of every snapshot: the bytes a pack layer projected, whichever pack and whatever kind of
	 * snapshot. Game-directory rows are the player's, even ones an apply put back. Removed packs stay known until the
	 * player forgets that history.
	 */
	static void addPackHeldRows(ClientStorage storage, PackOwnedFiles.Builder owned) throws IOException {
		for (Snapshot snapshot : ClientStateJournal.open(storage).entries()) {
			for (TrackedFile file : snapshot.tree().files()) {
				if (file.root() == Root.PROJECTION) owned.historic(file.path(), file.sha1());
			}
		}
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

	private static Map<Key, TrackedFile> filesByKey(InstanceTree tree) {
		Map<Key, TrackedFile> files = new HashMap<>();
		if (tree != null) {
			for (TrackedFile file : tree.instanceFiles()) files.put(file.key(), file);
		}
		return files;
	}

	/** Only what differs is sorted: the timeline compares whole trees of which almost every file is the same. */
	private static Set<Key> changedKeys(Map<Key, TrackedFile> before, Map<Key, TrackedFile> after) {
		Set<Key> keys = new TreeSet<>(Key.ORDER);
		before.forEach((key, file) -> { if (!sameContents(file, after.get(key))) keys.add(key); });
		for (Key key : after.keySet()) {
			if (!before.containsKey(key)) keys.add(key);
		}
		return keys;
	}

	private static boolean sameContents(TrackedFile before, TrackedFile after) {
		return before != null && after != null && before.sha1().equals(after.sha1()) && before.size() == after.size();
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
		Map<Key, TrackedFile> before = filesByKey(parent);
		Map<Key, TrackedFile> after = filesByKey(current);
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

	/** The gates for many game-directory paths, with the active target read once instead of once per path. */
	public static Map<String, FileGate> fileRestoreGates(ClientStorage storage, Collection<String> gameDirPaths)
			throws IOException {
		Map<String, FileGate> gates = new HashMap<>();
		ActiveState active = storage.activeState();
		var target = active == null ? null
				: new ClientGenerationStore(storage).readActiveTargetState(active).orElse(null);
		Map<String, Boolean> owned = new HashMap<>();
		if (target != null && target.flatTarget().list != null) {
			for (var item : target.flatTarget().list) {
				owned.put(LogicalPath.normalize(item.file), item.editable || item.merge);
			}
		}
		for (String path : gameDirPaths) {
			if (InstanceTree.isRunningModJar(storage.gamePath(path))) {
				gates.put(path, FileGate.PROTECTED);
				continue;
			}
			Boolean editable = owned.get(LogicalPath.normalize(path));
			gates.put(path, editable == null || editable ? FileGate.AVAILABLE : FileGate.OWNED);
		}
		return Map.copyOf(gates);
	}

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
			return null;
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

	/** The version of {@code modpackId} this instance ran last, or empty when no kept snapshot ran the pack. */
	public static Optional<String> lastContentToken(ClientStorage storage, String modpackId) throws IOException {
		return lastTree(storage, modpackId).map(tree -> tree.identity().contentToken());
	}

	/** Whether each of these game-directory files was there, with the same bytes, when {@code modpackId} last ran here. */
	public static boolean lastRanWith(ClientStorage storage, String modpackId, Map<String, UpdatePlan.FileState> files)
			throws IOException {
		if (files.isEmpty()) return true;
		InstanceTree tree = lastTree(storage, modpackId).orElse(null);
		return tree != null && files.entrySet().stream().allMatch(file -> holds(tree, file));
	}

	/**
	 * Whether each of these game-directory files, with the same bytes, was there right before {@code modpackId} last
	 * arrived here, went away as it arrived, and never came back while it ran.
	 */
	public static boolean lastArrivalMovedAway(
			ClientStorage storage,
			String modpackId,
			Map<String, UpdatePlan.FileState> files) throws IOException {
		List<InstanceTree> trees = ClientStateJournal.open(storage).entries().stream().map(Snapshot::tree).toList();
		int last = trees.size() - 1;
		while (last >= 0 && !ran(trees.get(last), modpackId)) last--;
		int arrival = last;
		while (arrival > 0 && ran(trees.get(arrival - 1), modpackId)) arrival--;
		if (arrival < 1 || files.isEmpty()) return false;
		InstanceTree before = trees.get(arrival - 1);
		List<InstanceTree> ranWith = trees.subList(arrival, last + 1);
		return files.entrySet()
				.stream()
				.allMatch(file -> holds(before, file) && ranWith.stream().noneMatch(tree -> holds(tree, file)));
	}

	private static boolean ran(InstanceTree tree, String modpackId) {
		return tree.identity().activeModpackId().equals(modpackId);
	}

	private static boolean holds(InstanceTree tree, Map.Entry<String, UpdatePlan.FileState> file) {
		return UpdatePlanner.matches(file.getValue(), tree.file(Root.GAME_DIR, file.getKey()));
	}

	private static Optional<InstanceTree> lastTree(ClientStorage storage, String modpackId) throws IOException {
		List<Snapshot> entries = ClientStateJournal.open(storage).entries();
		for (int index = entries.size() - 1; index >= 0; index--) {
			InstanceTree tree = entries.get(index).tree();
			if (ran(tree, modpackId)) return Optional.of(tree);
		}
		return Optional.empty();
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
			return null;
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
			if (!journal.entries().isEmpty() && recorded.test(journal.head())) return null;
			journal.append(live, merges, kind, modpackId, transactionId);
			return null;
		});
	}

	/** The transaction that puts the whole instance back to snapshot {@code seq}, planned on top of any change still being written. */
	public static UpdateTransaction buildRestoreTransaction(ClientStorage storage, long seq) throws IOException {
		FileCache cache = storage.identity().files;
		OwedFiles owed = OwedFiles.observe(storage);
		ClientStateJournal journal = ClientStateJournal.open(storage);
		Snapshot snapshot = journal.require(seq);
		InstanceTree target = snapshot.tree();
		InstanceTree live = InstanceTree.observe(storage, target.keys());
		InstanceTree restored = new RecordedFiles(journal.entries()).againstNow(storage, snapshot, live);
		Map<Key, TrackedFile> liveMap = filesByKey(live);
		Set<Key> recorded = target.keys();
		List<FileEdit> files = new ArrayList<>();
		for (TrackedFile file : restored.instanceFiles()) {
			if (!recorded.contains(file.key()) && file.equals(liveMap.get(file.key()))) continue;
			if (!FileIntegrity.matchesNamed(storage.objectFile(file.sha1()), file.size(), file.sha1(), cache)) {
				throw new IOException("Instance snapshot " + seq + " is missing file data on this computer");
			}
			if (InstanceTree.isRunningModJar(storage.rootedPath(file.root(), file.path()))) {
				continue;
			}
			TrackedFile current = liveMap.get(file.key());
			Content before = current == null ? null : new Content(current.sha1(), current.size());
			files.add(
					new FileEdit(
							file.root(), file.path(), before, new Content(file.sha1(), file.size()), Boolean.TRUE, null,
							null, null));
		}
		Map<Key, List<TrackedFile>> restoredByFold = new HashMap<>();
		for (TrackedFile file : restored.instanceFiles()) {
			restoredByFold.computeIfAbsent(file.foldedKey(), ignored -> new ArrayList<>()).add(file);
		}
		for (TrackedFile file : live.instanceFiles()) {
			// A restored file under another spelling is this same file on a disk that ignores case, so it does not leave.
			List<TrackedFile> spellings = restoredByFold.get(file.foldedKey());
			if (InstanceTree.spelledAs(storage.root(file.root()), file.path(), spellings) != null) continue;
			if (InstanceTree.isRunningModJar(storage.rootedPath(file.root(), file.path()))) {
				continue;
			}
			files.add(
					new FileEdit(
							file.root(), file.path(), new Content(file.sha1(), file.size()), null, Boolean.TRUE, null,
							null, null));
		}
		files.sort(
				Comparator.comparingInt((FileEdit file) -> file.root().ordinal())
						.thenComparing(FileEdit::relativePath));
		UpdatePlan plan = UpdatePlan
				.forTimelineRestore(
						target.identity().activeModpackId(), files, Set.of(), changesBetween(live, restored))
				.withRestartReasons(UpdatePlanner.standardModsMutations(files));
		LauncherVersionSwapper.Versions targetVersions = target.identity().launcherVersions();
		if (targetVersions != null && targetVersions.loader() != null && targetVersions.loaderVersion() != null
				&& targetVersions.mcVersion() != null) {
			LauncherAdapter adapter = LauncherVersionSwapper.detect(storage.gameDirectory());
			if (adapter != null) {
				EnumSet<LauncherVersionSwapper.Axis> axes = adapter.requiredAxes(
						targetVersions.loader(), targetVersions.loaderVersion(), targetVersions.mcVersion());
				if (!axes.isEmpty()) {
					plan = plan.withLauncherSwitch(new LauncherVersionSwapper.Switch(axes, targetVersions));
				}
			}
		} else {
			// The snapshot does not say which versions it ran, so the ones the owed change leads to stay.
			plan = plan.withLauncherSwitch(owed.launcherSwitch());
		}
		UpdateTransaction transaction = UpdateTransaction.createTimelineRestore(owed.rebased(plan), seq, target.sha1())
				.supersedes(owed.transactionId());
		returnMerges(storage, transaction, snapshot, path -> true);
		return transaction;
	}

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
		for (TimelineState state : older(states(views(storage)), seq)) {
			for (SnapshotView view : state.views()) forgotten.add(view.snapshot().seq());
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

	/**
	 * Puts one file of snapshot {@code seq} back where it was, unless the active pack or another file is there now. Returns
	 * whether it goes back only once the game closes, because a file in use is in its way.
	 */
	public static boolean restoreFile(ClientStorage storage, long seq, Root root, String path) throws IOException {
		return restoreFile(storage, new UpdateCommit(storage), seq, root, path);
	}

	static boolean restoreFile(ClientStorage storage, UpdateCommit commit, long seq, Root root, String path)
			throws IOException {
		return storage.apply(() -> {
			if (root != Root.GAME_DIR) {
				throw new IOException("Only game-directory files can be restored to their original path");
			}
			Snapshot snapshot = ClientStateJournal.open(storage).require(seq);
			TrackedFile file = requireFile(snapshot.tree(), root, path);
			if (inPlace(storage, file)) return false;
			UpdateCommit.Outcome outcome = commit.run(
					new UpdateCommit.Fresh(
							() -> UpdateCommit.Built.of(fileRestore(storage, snapshot, file)),
							cause -> UpdateCommit.Built.of(fileRestore(storage, snapshot, file))));
			if (outcome instanceof UpdateCommit.Deferred) return OwedFiles.observe(storage).row(root, path) != null;
			outcome.requireApplied();
			return false;
		});
	}

	/** Whether the file is where it was already; refuses a path that belongs to something else now. */
	private static boolean inPlace(ClientStorage storage, TrackedFile file) throws IOException {
		String path = file.path();
		FileGate gate = fileRestoreGates(storage, List.of(path)).get(path);
		if (gate == FileGate.OWNED) throw new IOException("The active modpack still owns " + path);
		if (gate == FileGate.PROTECTED) throw new IOException("The running AutoModpack jar cannot be restored over");
		Path present = OwedFiles.observe(storage).file(file.root(), path);
		if (present == null || !Files.exists(present, LinkOption.NOFOLLOW_LINKS)) return false;
		if (FileIntegrity.matchesNamed(present, file.size(), file.sha1(), storage.identity().files)) return true;
		throw new IOException("Refusing to overwrite a different file at " + storage.gamePath(path));
	}

	/** The transaction that only brings {@code file} back. The active pack, if any, stays the one it is. */
	private static UpdateTransaction fileRestore(ClientStorage storage, Snapshot snapshot, TrackedFile file)
			throws IOException {
		Content content = new Content(file.sha1(), file.size());
		List<FileEdit> rows = List
				.of(new FileEdit(file.root(), file.path(), inPlace(storage, file) ? content : null, content));
		OwedFiles owed = OwedFiles.observe(storage);
		SelectedModpackTarget active = new ClientGenerationStore(storage).readActiveTarget().orElse(null);
		UpdateTransaction transaction;
		if (active != null) {
			transaction = OfflineRepair.changing(storage, owed, active, rows);
		} else {
			Snapshot now = ClientStateJournal.open(storage).head();
			UpdatePlan plan = UpdatePlan
					.forTimelineRestore("", rows, UpdatePlanner.standardModsMutations(rows), ChangeSet.empty())
					.withLauncherSwitch(owed.launcherSwitch());
			transaction = UpdateTransaction.createTimelineRestore(owed.rebased(plan), now.seq(), now.treeSha1())
					.supersedes(owed.transactionId());
		}
		transaction.stateKind = Kind.FILE_RESTORE.name();
		returnMerges(storage, transaction, snapshot, file.path()::equals);
		return transaction;
	}

	/** Gives the config files {@code considered} accepts the receipts they had in {@code snapshot} instead of the ones they have now. */
	private static void returnMerges(
			ClientStorage storage,
			UpdateTransaction transaction,
			Snapshot snapshot,
			Predicate<String> considered) throws IOException {
		Map<String, Set<String>> replaced = new TreeMap<>();
		for (var pack : storage.mergeReceipts().entrySet()) {
			for (String path : pack.getValue().keySet()) {
				if (considered.test(path)) {
					replaced.computeIfAbsent(pack.getKey(), ignored -> new TreeSet<>()).add(path);
				}
			}
		}
		transaction.setMergeReceiptChanges(returnedMerges(storage, snapshot, considered), replaced);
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

	/**
	 * The receipts that go with the config files of {@code snapshot}. The player keeps turning down what they turn down
	 * now, like a whole editable file keeps their edit wherever they go on the timeline.
	 */
	private static Map<String, Map<String, MergeReceipt>> returnedMerges(
			ClientStorage storage,
			Snapshot snapshot,
			Predicate<String> considered) throws IOException {
		Map<String, Map<String, MergeReceipt>> now = storage.mergeReceipts();
		OwedFiles owed = OwedFiles.observe(storage);
		Set<String> packs = new TreeSet<>(now.keySet());
		packs.addAll(snapshot.merges().keySet());
		Map<String, Map<String, MergeReceipt>> returned = new TreeMap<>();
		for (String pack : packs) {
			Map<String, MergeReceipt> before = snapshot.merges().getOrDefault(pack, Map.of());
			Map<String, MergeReceipt> current = now.getOrDefault(pack, Map.of());
			Set<String> paths = new TreeSet<>(before.keySet());
			paths.addAll(current.keySet());
			paths.removeIf(considered.negate());
			for (String path : paths) {
				MergeReceipt receipt = current.get(path);
				Path live = owed.file(Root.GAME_DIR, path);
				byte[] content = live != null && Files.isRegularFile(live, LinkOption.NOFOLLOW_LINKS)
						? Files.readAllBytes(live)
						: null;
				MergeReceipt declined = receipt == null ? null : ConfigMerger.revert(path, content, receipt).receipt();
				MergeReceipt back = MergeReceipt.returned(before.get(path), declined);
				if (!back.isEmpty()) returned.computeIfAbsent(pack, ignored -> new TreeMap<>()).put(path, back);
			}
		}
		return returned;
	}

	public static Path saveFileCopy(ClientStorage storage, long seq, Root root, String path) throws IOException {
		InstanceTree tree = ClientStateJournal.open(storage).require(seq).tree();
		TrackedFile file = requireFile(tree, root, path);
		return saveCopy(storage, path, file.sha1(), file.size());
	}

	/** Copies a stored file into the recovered folder, where nothing AutoModpack deletes reaches it. */
	public static Path saveFileCopy(ClientStorage storage, FreeableFile file) throws IOException {
		return saveCopy(storage, file.path(), file.sha1(), file.size());
	}

	private static Path saveCopy(ClientStorage storage, String path, String sha1, long size) throws IOException {
		Path destination = RecoveredFiles.destination(storage, path, sha1);
		copyWithoutOverwrite(
				storage.gameDirectory(), storage.objectFile(sha1), destination, size, sha1, storage.identity().files,
				storage.playerRedirects());
		return destination;
	}

	/**
	 * The player's own game-directory bytes under every {@code leaving} path the pack layer holds now: for each path, its row
	 * in the newest snapshot before the run of snapshots in which the pack layer held it, whichever packs those were, so bytes
	 * an earlier pack put there are never mistaken for the player's and a pack removed and reinstalled measures from the
	 * reinstall. Missing path means a pack created it. At a snapshot whose predecessors are forgotten, every path still
	 * held answers from what it remembers of them. An older spelling counts as the path when the filesystem resolves both to
	 * the one file there now, as after a case-only rename on a folding disk. The walk ends once every path is resolved.
	 */
	public static Map<String, TrackedFile> priorGameDir(ClientStorage storage, Predicate<String> leaving)
			throws IOException {
		return priorGameDir(storage, ClientStateJournal.open(storage).entries(), leaving);
	}

	static Map<String, TrackedFile> priorGameDir(
			ClientStorage storage,
			List<Snapshot> entries,
			Predicate<String> leaving) throws IOException {
		Set<String> held = new TreeSet<>();
		if (!entries.isEmpty()) {
			for (TrackedFile file : entries.get(entries.size() - 1).tree().files()) {
				if (file.root() == Root.PROJECTION && leaving.test(file.path())) held.add(file.path());
			}
		}
		Path root = storage.gameDirectory();
		Map<String, String> folded = new HashMap<>();
		Set<String> keys = new HashSet<>();
		for (String path : held) keys.add(folded.computeIfAbsent(path, PathFold::key));
		Map<String, TrackedFile> files = new TreeMap<>();
		for (int index = entries.size() - 1; index >= 0 && !held.isEmpty(); index--) {
			List<TrackedFile> replaced = entries.get(index).replaced();
			if (replaced == null && index == 0) break;
			Map<String, List<TrackedFile>> holding = new HashMap<>();
			Map<String, List<TrackedFile>> game = new HashMap<>();
			for (TrackedFile file : replaced == null ? entries.get(index - 1).tree().files() : replaced) {
				if (file.root() != Root.PROJECTION && file.root() != Root.GAME_DIR) continue;
				String key = folded.computeIfAbsent(file.path(), PathFold::key);
				if (keys.contains(key)) {
					(file.root() == Root.PROJECTION ? holding : game).computeIfAbsent(key, ignored -> new ArrayList<>())
							.add(file);
				}
			}
			for (var released = held.iterator(); released.hasNext();) {
				String path = released.next();
				if (InstanceTree.spelledAs(root, path, holding.get(folded.get(path))) != null) continue;
				released.remove();
				TrackedFile prior = InstanceTree.spelledAs(root, path, game.get(folded.get(path)));
				if (prior != null && landedEarly(entries, index, path, prior)) {
					prior = entries.get(index - 2).tree().file(Root.GAME_DIR, path);
				}
				if (prior != null) files.put(path, prior);
			}
		}
		return Map.copyOf(files);
	}

	/**
	 * Whether {@code prior}, the file before snapshot {@code index} brought the pack layer in, is that change's own. Up to
	 * v5.0.0-rc.10 a change that waited for held files recorded what it had already written as the player's, right before
	 * the snapshot of the finished change and under the same transaction.
	 */
	private static boolean landedEarly(List<Snapshot> entries, int index, String path, TrackedFile prior) {
		if (index < 2) return false;
		Snapshot finished = entries.get(index);
		Snapshot before = entries.get(index - 1);
		// Newer builds record the whole mods folder, and they journal a change before they write any of it.
		if (before.kind() != Kind.LIVE || before.modsFolder()
				|| !before.transactionId().equals(finished.transactionId())) {
			return false;
		}
		if (!sameContents(prior, finished.tree().file(Root.PROJECTION, path))) return false;
		return !sameContents(prior, entries.get(index - 2).tree().file(Root.GAME_DIR, path));
	}

	static Set<Key> planPaths(UpdatePlan plan) {
		Set<Key> paths = new TreeSet<>(Key.ORDER);
		for (FileEdit file : plan.files()) {
			paths.add(new Key(file.root(), "", file.relativePath()));
		}
		return paths;
	}

	/** {@code constrainedRoot} is the game directory: the player may have relocated it, every path inside stays checked. */
	private static void copyWithoutOverwrite(
			Path constrainedRoot,
			Path source,
			Path destination,
			long size,
			String hash,
			FileCache cache,
			Collection<Path> trustedRedirects) throws IOException {
		FileTrees.requireNoSymbolicLinkDescendants(
				constrainedRoot, destination, "restore destination", FileTrees.RootTrust.PLAYER_CONFIGURED,
				trustedRedirects);
		if (!FileIntegrity.matchesNamed(source, size, hash, cache)) {
			throw new IOException("Instance tree object is missing or corrupt: " + hash);
		}
		if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
			if (!Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)
					|| !FileIntegrity.matchesNamed(destination, size, hash, cache)) {
				throw new IOException("Refusing to overwrite a different file at " + destination);
			}
			return;
		}
		VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request
						.of(
								source, destination, size, hash, VerifiedFileTransfer.How.COPY,
								VerifiedFileTransfer.Collision.KEEP_EXISTING, VerifiedFileTransfer.Protection.MUTABLE)
						.cache(cache));
		FileTrees.requireNoSymbolicLinkDescendants(
				constrainedRoot, destination, "restore destination", FileTrees.RootTrust.PLAYER_CONFIGURED,
				trustedRedirects);
		if (!FileIntegrity.matchesNamed(destination, size, hash, cache)) {
			throw new IOException("Restored file failed verification: " + destination);
		}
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
			VerifiedFileTransfer.publish(
					VerifiedFileTransfer.Request
							.of(
									live, object, file.size(), file.sha1(), VerifiedFileTransfer.How.COPY,
									VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
							.cache(cache));
		}
	}

	private static boolean alreadyMovedTowardPlan(InstanceTree live, InstanceTree head, UpdatePlan plan) {
		Map<Key, FileEdit> projected = new HashMap<>();
		for (FileEdit file : plan.files()) {
			projected.put(new Key(file.root(), "", file.relativePath()), file);
		}
		Map<Key, TrackedFile> liveFiles = new HashMap<>();
		for (TrackedFile file : live.instanceFiles()) liveFiles.put(file.key(), file);
		Map<Key, TrackedFile> headFiles = new HashMap<>();
		for (TrackedFile file : head.instanceFiles()) headFiles.put(file.key(), file);
		if (!liveFiles.keySet().equals(headFiles.keySet())) return false;
		for (Key key : liveFiles.keySet()) {
			TrackedFile now = liveFiles.get(key);
			TrackedFile before = headFiles.get(key);
			if (now.sha1().equals(before.sha1()) && now.size() == before.size()) continue;
			FileEdit wanted = projected.get(key);
			if (wanted == null || wanted.after() == null || !now.sha1().equalsIgnoreCase(wanted.expectedHash())
					|| now.size() != wanted.expectedSize()) {
				return false;
			}
		}
		return true;
	}

	private static ChangeSet changesBetween(InstanceTree before, InstanceTree after) {
		return toChangeSet(diff(before, after, Map.of(), false), null);
	}

	private static TrackedFile requireFile(InstanceTree tree, Root root, String path) throws IOException {
		TrackedFile file = tree.file(root, path);
		if (file == null) throw new IOException("Instance tree does not track " + path);
		return file;
	}
}
