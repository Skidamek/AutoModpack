package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;

import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.modpack.candidate.PackOwnedFiles;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * What the recorded snapshots say about the past of one pack or one file: what last ran here, beside which local mods, and
 * which files were the player's before a pack replaced them.
 */
public final class StateHistory {
	private StateHistory() {}

	static Set<String> referencedModpackIdsLocked(ClientStorage storage) throws IOException {
		Set<String> referenced = new HashSet<>();
		for (Snapshot snapshot : ClientStateJournal.open(storage).entries()) {
			String modpackId = snapshot.tree().identity().activeModpackId();
			if (!modpackId.isEmpty()) referenced.add(modpackId);
		}
		return referenced;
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

	/** The version of {@code modpackId} this instance ran last, or empty when no kept snapshot ran the pack. */
	public static Optional<String> lastContentToken(ClientStorage storage, String modpackId) throws IOException {
		return lastTree(storage, modpackId).map(tree -> tree.identity().contentToken());
	}

	/** Whether each of these game-directory files was there, with the same bytes, when {@code modpackId} last ran here. */
	public static boolean lastRanWith(ClientStorage storage, String modpackId, Map<String, FileState> files)
			throws IOException {
		if (files.isEmpty()) return true;
		InstanceTree tree = lastTree(storage, modpackId).orElse(null);
		return tree != null && files.entrySet().stream().allMatch(file -> holds(tree, file));
	}

	/**
	 * Whether each of these game-directory files, with the same bytes, was there right before {@code modpackId} last
	 * arrived here, went away as it arrived, and never came back while it ran.
	 */
	public static boolean lastArrivalMovedAway(ClientStorage storage, String modpackId, Map<String, FileState> files)
			throws IOException {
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

	private static boolean holds(InstanceTree tree, Map.Entry<String, FileState> file) {
		return UpdatePlanner.matches(file.getValue(), tree.file(Root.GAME_DIR, file.getKey()));
	}

	private static Optional<InstanceTree> lastTree(ClientStorage storage, String modpackId) throws IOException {
		return lastTree(ClientStateJournal.open(storage).entries(), modpackId);
	}

	/** The newest tree of {@code entries} that ran {@code modpackId}. */
	static Optional<InstanceTree> lastTree(List<Snapshot> entries, String modpackId) {
		for (int index = entries.size() - 1; index >= 0; index--) {
			InstanceTree tree = entries.get(index).tree();
			if (ran(tree, modpackId)) return Optional.of(tree);
		}
		return Optional.empty();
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
		if (!InstanceTree.sameContents(prior, finished.tree().file(Root.PROJECTION, path))) return false;
		return !InstanceTree.sameContents(prior, entries.get(index - 2).tree().file(Root.GAME_DIR, path));
	}
}
