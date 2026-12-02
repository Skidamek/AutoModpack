package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.launchers.LauncherAdapter;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.modpack.candidate.PackOwnedFiles;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.Key;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Operation;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.ProjectedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.PathFold;
import pl.skidam.automodpack_core.utils.VerifiedFileTransfer;
import pl.skidam.automodpack_core.utils.cache.FileCache;

public final class StateHistory {
	/** Generous retention tripwires for opt-out auto-pruning: keep at least the newest 10 snapshots or everything within 30 days, whichever keeps more. */
	public static final int AUTO_PRUNE_KEEP_SNAPSHOTS = 10;
	public static final Duration AUTO_PRUNE_MAX_AGE = Duration.ofDays(30);

	private StateHistory() {}

	public record AutoPruneResult(int prunedSnapshots, ClientObjectStore.CollectionResult collection) {}

	public enum Restorability {
		CURRENT, READY, NOT_KEPT, UPDATE_PENDING
	}

	public enum FileGate {
		AVAILABLE, NOT_GAME_DIR, OWNED, PROTECTED
	}

	public record FileDiff(TrackedFile before, TrackedFile after, boolean broughtBackToPack) {
		public JournalEntry.Change.Kind kind() {
			if (before == null) return JournalEntry.Change.Kind.ADDED;
			if (after == null) return JournalEntry.Change.Kind.REMOVED;
			return JournalEntry.Change.Kind.CHANGED;
		}
	}

	public record SnapshotView(Snapshot snapshot, InstanceTree tree, List<FileDiff> diffs, Restorability restorability) {}

	public record CheckoutResult(ChangeSet changes, RestartDemand restartDemand) {
		public CheckoutResult {
			Objects.requireNonNull(changes, "checkout changes");
			Objects.requireNonNull(restartDemand, "restart demand");
		}
	}

	public static List<Snapshot> entries(ClientStorage storage) throws IOException {
		return ClientStorageMutation.run(storage, () -> ClientStateJournal.open(storage).entries());
	}

	static Set<String> referencedModpackIdsLocked(ClientStorage storage) throws IOException {
		Set<String> referenced = new HashSet<>();
		for (Snapshot snapshot : ClientStateJournal.open(storage).entries()) {
			String modpackId = InstanceTree.read(storage, snapshot.treeSha1()).identity().activeModpackId();
			if (!modpackId.isEmpty()) referenced.add(modpackId);
		}
		return referenced;
	}

	/** One pass over the timeline: trees, parent diffs, and restorability, with a single live observation. */
	public static List<SnapshotView> views(ClientStorage storage) throws IOException {
		return ClientStorageMutation.run(storage, () -> {
			try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
				ClientStateJournal journal = ClientStateJournal.open(storage);
				Map<String, InstanceTree> trees = new HashMap<>();
				Set<Key> extra = new TreeSet<>(Key.ORDER);
				for (Snapshot snapshot : journal.entries()) {
					InstanceTree tree = InstanceTree.read(storage, snapshot.treeSha1());
					trees.put(snapshot.treeSha1(), tree);
					extra.addAll(tree.keys());
				}
				InstanceTree live = InstanceTree.observe(storage, extra, cache);
				Map<String, Set<String>> packVersions = packVersions(storage);
				List<SnapshotView> views = new ArrayList<>();
				for (Snapshot snapshot : journal.entries()) {
					InstanceTree tree = trees.get(snapshot.treeSha1());
					InstanceTree parent = snapshot.parentSeq() == ClientStateJournal.NO_PARENT ? null : trees.get(journal.require(snapshot.parentSeq()).treeSha1());
					views.add(new SnapshotView(snapshot, tree, diff(parent, tree, packVersions, snapshot.kind() != Kind.INSTALL),
							restorabilityOf(storage, tree, live, cache)));
				}
				return List.copyOf(views);
			}
		});
	}

	/**
	 * Every pack-held row of every snapshot: the bytes a pack layer projected, whichever pack and whatever kind of
	 * snapshot. Game-directory rows are the player's, even ones an apply put back. Removed packs stay known until the
	 * player forgets that history.
	 */
	static void addPackHeldRows(ClientStorage storage, PackOwnedFiles.Builder owned) throws IOException {
		ClientStorageMutation.run(storage, () -> {
			for (Snapshot snapshot : ClientStateJournal.open(storage).entries())
				for (TrackedFile file : InstanceTree.read(storage, snapshot.treeSha1()).files())
					if (file.root() == Root.PROJECTION) owned.historic(file.path(), file.sha1());
			return null;
		});
	}

	/** Per logical path, every sha1 any installed pack generation ever declared: the receipt that bytes match the pack, not the player. */
	private static Map<String, Set<String>> packVersions(ClientStorage storage) throws IOException {
		Map<String, Set<String>> versions = new HashMap<>();
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		for (String modpackId : generations.installedPackIds()) {
			for (JournalEntry entry : new JournalMirror(storage).entries(modpackId)) {
				try {
					ContentTree.fromManifest(generations.policyDocument(entry.policySha1()))
							.forEach((path, file) -> versions.computeIfAbsent(LogicalPath.normalize(path), ignored -> new HashSet<>()).add(HashUtils.normalizeSha1(file.sha1())));
				} catch (IOException unavailable) {
					// A generation whose policy is unavailable contributes no labels; the timeline itself does not depend on it.
				}
			}
		}
		return versions;
	}

	static List<FileDiff> diff(InstanceTree parent, InstanceTree current, Map<String, Set<String>> packVersions, boolean labelBroughtBack) {
		Map<Key, TrackedFile> before = new HashMap<>();
		if (parent != null) for (TrackedFile file : parent.files()) before.put(file.key(), file);
		Map<Key, TrackedFile> after = new HashMap<>();
		for (TrackedFile file : current.files()) after.put(file.key(), file);
		Set<Key> keys = new TreeSet<>(Key.ORDER);
		keys.addAll(before.keySet());
		keys.addAll(after.keySet());
		List<FileDiff> diffs = new ArrayList<>();
		for (Key key : keys) {
			TrackedFile left = before.get(key);
			TrackedFile right = after.get(key);
			if (left != null && right != null && left.sha1().equals(right.sha1()) && left.size() == right.size()) continue;
			Set<String> packSha1s = packVersions.getOrDefault(key.path(), Set.of());
			// The pack moving a path back to content it ships - over a local change or a removal - is the silent sync-back receipt.
			boolean broughtBack = labelBroughtBack && right != null && packSha1s.contains(right.sha1()) && (left == null || !packSha1s.contains(left.sha1()));
			diffs.add(new FileDiff(left, right, broughtBack));
		}
		return diffs;
	}

	public static FileGate fileRestoreGate(ClientStorage storage, Root root, String path) throws IOException {
		if (root != Root.GAME_DIR) return FileGate.NOT_GAME_DIR;
		if (InstanceTree.isRunningModJar(storage.gamePath(path))) return FileGate.PROTECTED;
		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		if (active == null) return FileGate.AVAILABLE;
		var target = new ClientGenerationStore(storage).readActiveTarget().orElse(null);
		if (target == null) return FileGate.AVAILABLE;
		String normalized = LogicalPath.normalize(path);
		if (target.flatTarget().list != null)
			for (var item : target.flatTarget().list)
				if (LogicalPath.normalize(item.file).equals(normalized)) return item.editable ? FileGate.AVAILABLE : FileGate.OWNED;
		return FileGate.AVAILABLE;
	}

	/** Snapshot live if it differs from head. Kind is LIVE when this is a dirty-before row. */
	public static void snapshotIfDirty(ClientStorage storage, Set<Key> extraPaths, Kind kind, String modpackId, String transactionId) throws IOException {
		snapshotIfDirty(storage, extraPaths, kind, modpackId, transactionId, null);
	}

	/**
	 * Same as {@link #snapshotIfDirty(ClientStorage, Set, Kind, String, String)} but skips a row when live already
	 * matches {@code toward} on every path that differs from head. Reconcile can move drifted files onto the pack
	 * version without a second timeline row; leftover player files that the plan will delete still snapshot.
	 */
	public static void snapshotIfDirty(ClientStorage storage, Set<Key> extraPaths, Kind kind, String modpackId, String transactionId, UpdatePlan toward) throws IOException {
		ClientStorageMutation.run(storage, () -> {
			try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
				InstanceTree live = InstanceTree.observe(storage, extraPaths, cache);
				ClientStateJournal journal = ClientStateJournal.open(storage);
				if (!journal.entries().isEmpty()) {
					InstanceTree head = InstanceTree.read(storage, journal.head().treeSha1());
					if (live.sameAs(head) || toward != null && alreadyMovedTowardPlan(live, head, toward)) return null;
				}
				acquireTreeBlobs(storage, live, cache);
				live.write(storage);
				journal.append(live.sha1(), kind, modpackId, transactionId);
				return null;
			}
		});
	}

	/**
	 * Records the state a finished apply produced: projection rows answer from the plan's verified final state, so the
	 * timeline checkpoint never re-reads pack content the publication just proved. Non-projection keys observe the
	 * worktree exactly like any other row.
	 */
	public static void snapshotApplied(ClientStorage storage, UpdatePlan plan, Kind kind, String modpackId, String transactionId) throws IOException {
		ClientStorageMutation.run(storage, () -> {
			try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
				InstanceTree live = InstanceTree.observe(storage, planPaths(plan), cache, plan);
				ClientStateJournal journal = ClientStateJournal.open(storage);
				if (!journal.entries().isEmpty() && live.sameAs(InstanceTree.read(storage, journal.head().treeSha1()))) return null;
				acquireTreeBlobs(storage, live, cache);
				live.write(storage);
				journal.append(live.sha1(), kind, modpackId, transactionId);
				return null;
			}
		});
	}

	public static CheckoutResult checkout(ClientStorage storage, long seq) throws IOException {
		requireNoPendingUpdate(storage);
		UpdatePlan committed = new UpdateCommit(storage).commit(
				() -> UpdateCommit.Built.of(buildRestoreTransaction(storage, seq)),
				cause -> UpdateCommit.Built.of(buildRestoreTransaction(storage, seq)));
		Set<String> changedPaths = new HashSet<>();
		for (ChangeSet.Change change : committed.consequences().changes()) changedPaths.add(change.logicalPath());
		return new CheckoutResult(committed.consequences(), RestartPolicy.inGame(committed.restartReasons(), changedPaths));
	}

	public static UpdateTransaction buildRestoreTransaction(ClientStorage storage, long seq) throws IOException {
		return ClientStorageMutation.run(storage, () -> {
			if (Files.exists(storage.repairJournalFile(), LinkOption.NOFOLLOW_LINKS))
				throw new IOException("An offline repair is pending; finish or discard it before restoring a timeline snapshot");
			try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
				Snapshot snapshot = ClientStateJournal.open(storage).require(seq);
				InstanceTree target = InstanceTree.read(storage, snapshot.treeSha1());
				if (!blobsPresent(storage, target, cache)) throw new IOException("Instance snapshot " + seq + " is missing file data on this computer");
				InstanceTree live = InstanceTree.observe(storage, target.keys(), cache);
				Map<Key, TrackedFile> liveMap = new HashMap<>();
				for (TrackedFile file : live.files()) liveMap.put(file.key(), file);
				Map<Key, TrackedFile> targetMap = new HashMap<>();
				List<Operation> operations = new ArrayList<>();
				List<ProjectedFile> projected = new ArrayList<>();
				for (TrackedFile file : target.files()) {
					if (InstanceTree.isRunningModJar(storage.rootedPath(file.root(), file.overlayPackId(), file.path()))) continue;
					targetMap.put(file.key(), file);
					projected.add(new ProjectedFile(file.root(), file.overlayPackId(), file.path(), true, file.sha1(), file.size()));
					if (file.root() == Root.PROJECTION) continue;
					TrackedFile current = liveMap.get(file.key());
					if (current == null || !current.sha1().equals(file.sha1()) || current.size() != file.size())
						operations.add(new Operation(file.root(), file.overlayPackId(), file.path(), OperationType.INSTALL_OBJECT, file.sha1(), file.size(), current == null ? null : current.sha1()));
				}
				for (TrackedFile file : live.files()) {
					if (file.root() == Root.PROJECTION || targetMap.containsKey(file.key())) continue;
					if (InstanceTree.isRunningModJar(storage.rootedPath(file.root(), file.overlayPackId(), file.path()))) continue;
					projected.add(new ProjectedFile(file.root(), file.overlayPackId(), file.path(), false, null, -1));
					operations.add(new Operation(file.root(), file.overlayPackId(), file.path(), OperationType.DELETE, null, -1, file.sha1()));
				}
				operations.sort(Operation.ORDER);
				projected.sort(Comparator.comparing((ProjectedFile f) -> f.root().ordinal()).thenComparing(ProjectedFile::overlayPackId).thenComparing(ProjectedFile::relativePath));
				UpdatePlan plan = UpdatePlan.forTimelineRestore(target.identity().activeModpackId(), operations, projected, Set.of(), changesBetween(live, target));
				LauncherVersionSwapper.Versions targetVersions = target.identity().launcherVersions();
				if (targetVersions != null && targetVersions.loader() != null && targetVersions.loaderVersion() != null && targetVersions.mcVersion() != null) {
					LauncherAdapter adapter = LauncherVersionSwapper.detect(storage.gameDirectory());
					if (adapter != null) {
						EnumSet<LauncherVersionSwapper.Axis> axes = adapter.requiredAxes(targetVersions.loader(), targetVersions.loaderVersion(), targetVersions.mcVersion());
						if (!axes.isEmpty()) plan = plan.withLauncherSwitch(new LauncherVersionSwapper.Switch(axes, targetVersions));
					}
				}
				return UpdateTransaction.createTimelineRestore(plan, seq, target.sha1());
			}
		});
	}

	public static void forgetOlderThan(ClientStorage storage, long seq) throws IOException {
		ClientStorageMutation.run(storage, () -> {
			requireNoPendingUpdate(storage);
			forgetOlderThanLocked(storage, seq);
			ClientObjectStore.collectUnreachableObjects(storage, Set.of());
			return null;
		});
	}

	/** Opt-out automatic maintenance: expires snapshots beyond both count and age retention, then reclaims unreachable cached objects and stale staging. */
	public static AutoPruneResult autoPrune(ClientStorage storage) throws IOException {
		var config = storage.clientConfig().current();
		int days = config == null ? (int) AUTO_PRUNE_MAX_AGE.toDays() : Math.max(0, config.autoPruneDays);
		return autoPrune(storage, Duration.ofDays(days), Instant.now());
	}

	public static AutoPruneResult autoPrune(ClientStorage storage, Instant now) throws IOException {
		return autoPrune(storage, AUTO_PRUNE_MAX_AGE, now);
	}

	public static AutoPruneResult autoPrune(ClientStorage storage, Duration maxAge, Instant now) throws IOException {
		Objects.requireNonNull(maxAge, "maxAge");
		Objects.requireNonNull(now, "now");
		return ClientStorageMutation.run(storage, () -> {
			if (Files.exists(storage.transactionFile(), LinkOption.NOFOLLOW_LINKS))
				return new AutoPruneResult(0, null);
			ClientStateJournal journal = ClientStateJournal.open(storage);
			List<Snapshot> entries = journal.entries();
			int pruned = 0;
			if (entries.size() > AUTO_PRUNE_KEEP_SNAPSHOTS) {
				Instant ageFloor = now.minus(maxAge);
				int cutoff = entries.size() - AUTO_PRUNE_KEEP_SNAPSHOTS;
				while (cutoff > 0 && entries.get(cutoff - 1).createdAt().isAfter(ageFloor)) cutoff--;
				if (cutoff > 0) {
					long keepFromSeq = entries.get(cutoff).seq();
					pruned = forgetOlderThanLocked(storage, keepFromSeq);
				}
			}
			ClientObjectStore.CollectionResult collection = ClientObjectStore.collectUnreachableObjects(storage, Set.of());
			return new AutoPruneResult(pruned, collection);
		});
	}

	private static int forgetOlderThanLocked(ClientStorage storage, long seq) throws IOException {
		ClientStateJournal journal = ClientStateJournal.open(storage);
		List<Snapshot> entries = journal.entries();
		List<Snapshot> remaining = entries.stream().filter(entry -> entry.seq() >= seq).toList();
		if (remaining.isEmpty()) throw new IOException("Forgetting that prefix would leave no snapshots");
		int pruned = entries.size() - remaining.size();
		if (pruned == 0) return 0;
		Set<String> forgottenPacks = new HashSet<>();
		for (Snapshot entry : entries)
			if (entry.seq() < seq) {
				String modpackId = InstanceTree.read(storage, entry.treeSha1()).identity().activeModpackId();
				if (!modpackId.isEmpty()) forgottenPacks.add(modpackId);
			}
		journal.replaceAll(remaining);
		Set<String> kept = new HashSet<>();
		for (Snapshot entry : remaining) kept.add(entry.treeSha1());
		InstanceTree.deleteUnused(storage, kept);
		new ClientGenerationStore(storage).pruneUnreferencedMirrorsLocked(forgottenPacks);
		return pruned;
	}

	public static Path restoreFile(ClientStorage storage, long seq, Root root, String path) throws IOException {
		return ClientStorageMutation.run(storage, () -> {
			requireNoPendingUpdate(storage);
			try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
				Snapshot snapshot = ClientStateJournal.open(storage).require(seq);
				InstanceTree tree = InstanceTree.read(storage, snapshot.treeSha1());
				FileGate gate = fileRestoreGate(storage, root, path);
				if (gate == FileGate.NOT_GAME_DIR) throw new IOException("Only game-directory files can be restored to their original path");
				if (gate == FileGate.OWNED) throw new IOException("The active modpack still owns " + path);
				if (gate == FileGate.PROTECTED) throw new IOException("The running AutoModpack jar cannot be restored over");
				TrackedFile file = requireFile(tree, root, "", path);
				Path destination = storage.gamePath(path);
				if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS) && FileIntegrity.matchesNamed(destination, file.size(), file.sha1(), cache)) return destination;
				Set<Key> extra = Set.of(file.key());
				String transactionId = "file-restore-" + seq;
				snapshotIfDirty(storage, extra, Kind.LIVE, snapshot.modpackId(), transactionId);
				copyWithoutOverwrite(storage.gameDirectory(), storage.objectFile(file.sha1()), destination, file.size(), file.sha1(), cache, storage.playerRedirects());
				snapshotIfDirty(storage, extra, Kind.FILE_RESTORE, snapshot.modpackId(), transactionId);
				return destination;
			}
		});
	}

	public static Path saveFileCopy(ClientStorage storage, long seq, Root root, String overlayPackId, String path) throws IOException {
		return ClientStorageMutation.run(storage, () -> {
			try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
				InstanceTree tree = InstanceTree.read(storage, ClientStateJournal.open(storage).require(seq).treeSha1());
				TrackedFile file = requireFile(tree, root, overlayPackId, path);
				Path destination = RecoveredFiles.destination(storage, path, file.sha1());
				copyWithoutOverwrite(storage.gameDirectory(), storage.objectFile(file.sha1()), destination, file.size(), file.sha1(), cache, storage.playerRedirects());
				return destination;
			}
		});
	}

	/**
	 * The player's own game-directory bytes under every {@code leaving} path the pack layer holds now: for each path, its row
	 * in the newest snapshot before the run of snapshots in which the pack layer held it, whichever packs those were, so bytes
	 * an earlier pack put there are never mistaken for the player's and a pack removed and reinstalled measures from the
	 * reinstall. Missing path means a pack created it. An older spelling counts as the path when the filesystem resolves both
	 * to the one file there now, as after a case-only rename on a folding disk. The walk ends once every path is resolved.
	 */
	public static Map<String, TrackedFile> priorGameDir(ClientStorage storage, Predicate<String> leaving) throws IOException {
		return ClientStorageMutation.run(storage, () -> {
			List<Snapshot> entries = ClientStateJournal.open(storage).entries();
			Set<String> held = new TreeSet<>();
			if (!entries.isEmpty())
				for (TrackedFile file : InstanceTree.read(storage, entries.get(entries.size() - 1).treeSha1()).files())
					if (file.root() == Root.PROJECTION && leaving.test(file.path())) held.add(file.path());
			Map<String, String> folded = new HashMap<>();
			Set<String> keys = new HashSet<>();
			for (String path : held) keys.add(folded.computeIfAbsent(path, PathFold::key));
			Map<String, TrackedFile> files = new TreeMap<>();
			for (int index = entries.size() - 2; index >= 0 && !held.isEmpty(); index--) {
				Map<String, List<TrackedFile>> holding = new HashMap<>();
				Map<String, List<TrackedFile>> game = new HashMap<>();
				for (TrackedFile file : InstanceTree.read(storage, entries.get(index).treeSha1()).files()) {
					if (file.root() != Root.PROJECTION && file.root() != Root.GAME_DIR) continue;
					String key = folded.computeIfAbsent(file.path(), PathFold::key);
					if (keys.contains(key)) (file.root() == Root.PROJECTION ? holding : game).computeIfAbsent(key, ignored -> new ArrayList<>()).add(file);
				}
				for (var released = held.iterator(); released.hasNext();) {
					String path = released.next();
					if (spelledAs(storage, path, holding.get(folded.get(path))) != null) continue;
					released.remove();
					TrackedFile prior = spelledAs(storage, path, game.get(folded.get(path)));
					if (prior != null) files.put(path, prior);
				}
			}
			return Map.copyOf(files);
		});
	}

	/** The row for {@code path} under its own spelling, else under one the filesystem resolves to the same file. */
	private static TrackedFile spelledAs(ClientStorage storage, String path, List<TrackedFile> candidates) throws IOException {
		if (candidates == null) return null;
		for (TrackedFile file : candidates) if (file.path().equals(path)) return file;
		for (TrackedFile file : candidates) if (PathFold.sameFile(storage.gameDirectory(), path, file.path())) return file;
		return null;
	}

	static Set<Key> planPaths(UpdatePlan plan) {
		Set<Key> paths = new TreeSet<>(Key.ORDER);
		for (UpdatePlan.ProjectedFile projected : plan.projectedFinalState()) paths.add(plannedKey(plan, projected.root(), projected.overlayPackId(), projected.relativePath()));
		for (UpdatePlan.Operation operation : plan.operations()) paths.add(plannedKey(plan, operation.root(), operation.overlayPackId(), operation.relativePath()));
		for (UpdatePlan.Preservation preservation : plan.preservations()) paths.add(plannedKey(plan, preservation.root(), "", preservation.relativePath()));
		return paths;
	}

	private static Key plannedKey(UpdatePlan plan, Root root, String explicitPackId, String relativePath) {
		if (root != Root.OVERLAY) return new Key(root, "", relativePath);
		return new Key(root, explicitPackId != null && !explicitPackId.isEmpty() ? explicitPackId : plan.modpackId(), relativePath);
	}

	/** {@code constrainedRoot} is the game directory: the player may have relocated it, every path inside stays checked. */
	static void copyWithoutOverwrite(Path constrainedRoot, Path source, Path destination, long size, String hash, FileCache cache,
			Collection<Path> trustedRedirects) throws IOException {
		FileTrees.requireNoSymbolicLinkDescendants(constrainedRoot, destination, "restore destination", FileTrees.RootTrust.PLAYER_CONFIGURED, trustedRedirects);
		if (!FileIntegrity.matchesNamed(source, size, hash, cache)) throw new IOException("Instance tree object is missing or corrupt: " + hash);
		if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
			if (!Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS) || !FileIntegrity.matchesNamed(destination, size, hash, cache))
				throw new IOException("Refusing to overwrite a different file at " + destination);
			return;
		}
		VerifiedFileTransfer.copyCreateOnly(source, destination, size, hash, cache);
		FileTrees.requireNoSymbolicLinkDescendants(constrainedRoot, destination, "restore destination", FileTrees.RootTrust.PLAYER_CONFIGURED, trustedRedirects);
		if (!FileIntegrity.matchesNamed(destination, size, hash, cache)) throw new IOException("Restored file failed verification: " + destination);
	}

	private static Restorability restorabilityOf(ClientStorage storage, InstanceTree target, InstanceTree live, FileCache cache) throws IOException {
		if (Files.exists(storage.transactionFile(), LinkOption.NOFOLLOW_LINKS)) return Restorability.UPDATE_PENDING;
		if (live.sameRestorableState(target)) return Restorability.CURRENT;
		if (!blobsPresent(storage, target, cache)) return Restorability.NOT_KEPT;
		return Restorability.READY;
	}

	private static void requireNoPendingUpdate(ClientStorage storage) throws IOException {
		if (Files.exists(storage.transactionFile(), LinkOption.NOFOLLOW_LINKS))
			throw new IOException("A modpack update is still pending; finish it or restart the game before changing the instance timeline");
	}

	private static void acquireTreeBlobs(ClientStorage storage, InstanceTree tree, FileCache cache) throws IOException {
		for (TrackedFile file : tree.files()) {
			Path object = storage.objectFile(file.sha1());
			if (FileIntegrity.matchesNamed(object, file.size(), file.sha1(), cache)) continue;
			Path live = storage.rootedPath(file.root(), file.overlayPackId(), file.path());
			if (!FileIntegrity.matchesNamed(live, file.size(), file.sha1(), cache)) throw new IOException("Cannot pin instance tree file: " + file.path());
			VerifiedFileTransfer.copyAtomicImmutable(live, object, file.size(), file.sha1(), cache);
		}
	}

	private static boolean blobsPresent(ClientStorage storage, InstanceTree tree, FileCache cache) {
		for (TrackedFile file : tree.files())
			if (!FileIntegrity.matchesNamed(storage.objectFile(file.sha1()), file.size(), file.sha1(), cache)) return false;
		return true;
	}

	private static boolean alreadyMovedTowardPlan(InstanceTree live, InstanceTree head, UpdatePlan plan) {
		Map<Key, UpdatePlan.ProjectedFile> projected = new HashMap<>();
		for (UpdatePlan.ProjectedFile file : plan.projectedFinalState()) projected.put(plannedKey(plan, file.root(), file.overlayPackId(), file.relativePath()), file);
		Map<Key, TrackedFile> liveFiles = new HashMap<>();
		for (TrackedFile file : live.files()) liveFiles.put(file.key(), file);
		Map<Key, TrackedFile> headFiles = new HashMap<>();
		for (TrackedFile file : head.files()) headFiles.put(file.key(), file);
		if (!liveFiles.keySet().equals(headFiles.keySet())) return false;
		for (Key key : liveFiles.keySet()) {
			TrackedFile now = liveFiles.get(key);
			TrackedFile before = headFiles.get(key);
			if (now.sha1().equals(before.sha1()) && now.size() == before.size()) continue;
			UpdatePlan.ProjectedFile wanted = projected.get(key);
			if (wanted == null || !wanted.present() || !now.sha1().equalsIgnoreCase(wanted.expectedHash()) || now.size() != wanted.expectedSize()) return false;
		}
		return true;
	}

	private static ChangeSet changesBetween(InstanceTree before, InstanceTree after) {
		Map<Key, TrackedFile> oldFiles = new HashMap<>();
		for (TrackedFile file : before.files()) oldFiles.put(file.key(), file);
		Map<Key, TrackedFile> newFiles = new HashMap<>();
		for (TrackedFile file : after.files()) newFiles.put(file.key(), file);
		Set<Key> keys = new TreeSet<>(Key.ORDER);
		keys.addAll(oldFiles.keySet());
		keys.addAll(newFiles.keySet());
		List<ChangeSet.Change> changes = new ArrayList<>();
		for (Key key : keys) {
			TrackedFile oldFile = oldFiles.get(key);
			TrackedFile newFile = newFiles.get(key);
			if (oldFile != null && newFile != null && oldFile.sha1().equals(newFile.sha1()) && oldFile.size() == newFile.size()) continue;
			TrackedFile file = newFile == null ? oldFile : newFile;
			ChangeSet.Kind kind = oldFile == null ? ChangeSet.Kind.ADDED : newFile == null ? ChangeSet.Kind.REMOVED : ChangeSet.Kind.MODIFIED;
			String location = file.root().name() + (file.overlayPackId().isEmpty() ? "" : ":" + file.overlayPackId());
			ChangeSet.Occurrence occurrence = new ChangeSet.Occurrence(location, file.path(), file.size(), oldFile == null ? null : oldFile.size(),
					oldFile == null ? null : oldFile.sha1(), newFile == null ? null : newFile.sha1(), null, List.of(), List.of());
			changes.add(new ChangeSet.Change(file.path(), kind, List.of(occurrence)));
		}
		return ChangeSet.of(changes);
	}

	private static TrackedFile requireFile(InstanceTree tree, Root root, String overlayPackId, String path) throws IOException {
		TrackedFile file = tree.file(root, overlayPackId, path);
		if (file == null) throw new IOException("Instance tree does not track " + path);
		return file;
	}
}
