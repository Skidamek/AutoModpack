package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.merge.ConfigMerger;
import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.Key;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Content;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * The way back on the timeline: the transaction that restores a whole state, one file put back where it was, or a copy of
 * it beside the game.
 */
public final class StateRestore {
	private StateRestore() {}

	public enum FileGate {
		AVAILABLE, OWNED, PROTECTED
	}

	/** The gates for many game-directory paths, with the active target read once instead of once per path. */
	public static Map<String, FileGate> fileRestoreGates(ClientStorage storage, Collection<String> gameDirPaths)
			throws IOException {
		Map<String, FileGate> gates = new HashMap<>();
		ActivePointerView active = storage.activePointer();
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

	/** The versions the instance ran at snapshot {@code seq}, or null when it does not name all of them. */
	public static LauncherVersionSwapper.Versions versionsAt(ClientStorage storage, long seq) throws IOException {
		return versionsOf(ClientStateJournal.open(storage).require(seq));
	}

	private static LauncherVersionSwapper.Versions versionsOf(Snapshot snapshot) {
		LauncherVersionSwapper.Versions ran = snapshot.tree().identity().launcherVersions();
		return ran == null || ran.loader() == null || ran.loaderVersion() == null || ran.mcVersion() == null ? null
				: ran;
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
		Map<Key, TrackedFile> liveMap = InstanceTree.byKey(live);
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
						target.identity().activeModpackId(), files, Set.of(), Timeline.changesBetween(live, restored))
				.withRestartReasons(UpdatePlanner.standardModsMutations(files));
		plan = VersionSwitches.planReturn(storage, plan, versionsOf(snapshot), owed.launcherSwitch());
		UpdateTransaction transaction = UpdateTransaction.createTimelineRestore(owed.rebased(plan), seq, target.sha1())
				.supersedes(owed.transactionId());
		returnMerges(storage, transaction, snapshot, path -> true);
		return transaction;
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

	private static TrackedFile requireFile(InstanceTree tree, Root root, String path) throws IOException {
		TrackedFile file = tree.file(root, path);
		if (file == null) throw new IOException("Instance tree does not track " + path);
		return file;
	}
}
