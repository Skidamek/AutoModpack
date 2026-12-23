package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.Key;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * What the timeline knows about the player's files. A game file is recorded from the first change that touches it on, so
 * a snapshot from before that says nothing about it, and unknown is never shown as removed or removed by going back.
 * Before 5.0.0-rc.11 that held for the mods folder too; since then every snapshot has all of it.
 */
final class RecordedFiles {
	private final List<Snapshot> entries;
	private final Map<String, First> first = new HashMap<>();
	/** The mods folder jars that the snapshots without the whole mods folder recorded: the ones a pack touched. */
	private final Set<Key> touchedMods = new HashSet<>();

	/** The index of the snapshot that first recorded a file, and whether the player had the file before any change made it. */
	private record First(int index, boolean players) {}

	RecordedFiles(List<Snapshot> entries) {
		this.entries = entries;
		for (int index = 0; index < entries.size(); index++) {
			Snapshot snapshot = entries.get(index);
			for (var file : snapshot.recordedBefore().entrySet()) {
				first.putIfAbsent(file.getKey(), new First(index, file.getValue()));
			}
			for (TrackedFile file : snapshot.tree().files()) {
				if (file.root() != Root.GAME_DIR) continue;
				if (!InstanceTree.inModsFolder(file)) {
					first.putIfAbsent(file.path(), new First(index, snapshot.kind() == Kind.LIVE));
				} else if (!snapshot.modsFolder()) {
					touchedMods.add(file.key());
				}
			}
		}
	}

	/**
	 * The files first recorded after snapshot {@code from} and before snapshot {@code to}, which forgets the ones between,
	 * and whether the player had each before any change made it. What {@code to} says by itself is left out.
	 */
	Map<String, Boolean> firstRecordedBetween(int from, int to) {
		Snapshot next = entries.get(to);
		Map<String, Boolean> between = new TreeMap<>(next.recordedBefore());
		for (var file : first.entrySet()) {
			First recorded = file.getValue();
			if (recorded.index() > from && recorded.index() < to) between.put(file.getKey(), recorded.players());
		}
		for (TrackedFile file : next.tree().files()) {
			if (file.root() != Root.GAME_DIR) continue;
			// Nothing older stays that could say nothing about a file the oldest snapshot has.
			between.computeIfPresent(
					file.path(), (path, players) -> from < 0 || players == (next.kind() == Kind.LIVE) ? null : players);
		}
		return between;
	}

	private boolean unknown(Snapshot snapshot, TrackedFile file) {
		if (InstanceTree.inModsFolder(file)) return !snapshot.modsFolder() && !touchedMods.contains(file.key());
		First recorded = first.get(file.path());
		return recorded != null && recorded.players() && entries.get(recorded.index()).seq() > snapshot.seq();
	}

	/** {@code snapshot}'s tree as {@code other} can be compared with it: with the files of {@code other} the snapshot says nothing about. */
	InstanceTree against(Snapshot snapshot, InstanceTree other) {
		return with(snapshot.tree(), unknownOf(snapshot, other));
	}

	/** {@link #against} for the instance as it is now, where a file the pack holds counts as the one the player had before that pack. */
	InstanceTree againstNow(ClientStorage storage, Snapshot snapshot, InstanceTree live) throws IOException {
		Map<Key, TrackedFile> unknown = unknownOf(snapshot, live);
		Set<String> held = new HashSet<>();
		for (TrackedFile file : live.files()) {
			if (file.root() != Root.PROJECTION) continue;
			if (unknown.remove(new Key(Root.GAME_DIR, "", file.path())) != null) held.add(file.path());
		}
		if (!held.isEmpty()) {
			for (TrackedFile prior : StateHistory.priorGameDir(storage, entries, held::contains).values()) {
				unknown.put(prior.key(), prior);
			}
		}
		return with(snapshot.tree(), unknown);
	}

	private Map<Key, TrackedFile> unknownOf(Snapshot snapshot, InstanceTree other) {
		Map<Key, TrackedFile> unknown = new HashMap<>();
		for (TrackedFile file : other.files()) {
			if (file.root() == Root.GAME_DIR && unknown(snapshot, file)) unknown.put(file.key(), file);
		}
		if (!unknown.isEmpty()) {
			for (TrackedFile file : snapshot.tree().files()) unknown.remove(file.key());
		}
		return unknown;
	}

	private static InstanceTree with(InstanceTree tree, Map<Key, TrackedFile> unknown) {
		if (unknown.isEmpty()) return tree;
		List<TrackedFile> files = new ArrayList<>(tree.files());
		files.addAll(unknown.values());
		return InstanceTree.of(tree.identity(), files);
	}
}
