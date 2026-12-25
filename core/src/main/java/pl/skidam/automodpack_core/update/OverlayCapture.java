package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The overlay rows one reconcile pass changes, per pack, written in one state mutation each. */
final class OverlayCapture {
	private final ClientStorage storage;
	private final FileCache cache;
	private final Map<String, ClientOverlaySnapshot> overlays = new HashMap<>();
	private final Map<String, Map<ClientOverlaySnapshot.Key, ClientOverlaySnapshot.Row>> puts = new TreeMap<>();
	private final Map<String, Set<ClientOverlaySnapshot.Key>> removals = new TreeMap<>();

	OverlayCapture(ClientStorage storage) {
		this.storage = storage;
		this.cache = storage.identity().files;
	}

	/**
	 * Records {@code state} as the player's answer to {@code base} at {@code path}. {@code settlesLegacy} is set for the
	 * installed pack's own capture, which is the version an rc.7 row of the path was made against, so the legacy row
	 * is replaced by this exact one.
	 */
	void record(String pack, String path, String baseSha1, long baseSize, FileState state, boolean settlesLegacy)
			throws IOException {
		ClientOverlaySnapshot overlay = overlays.get(pack);
		if (overlay == null) {
			overlay = storage.overlaySnapshot(pack);
			overlays.put(pack, overlay);
		}
		ClientOverlaySnapshot.Key key = ClientOverlaySnapshot.Key.of(path, baseSha1, baseSize);
		ClientOverlaySnapshot.Row existing = overlay.rows().get(key);
		if (settlesLegacy) {
			ClientOverlaySnapshot.Key legacy = ClientOverlaySnapshot.Key.of(path, "", -1);
			if (overlay.rows().containsKey(legacy)) {
				removals.computeIfAbsent(pack, ignored -> new TreeSet<>(ClientOverlaySnapshot.Key.ORDER)).add(legacy);
			}
		}
		boolean packVersion = state.regularFile() && state.size() == baseSize
				&& baseSha1.equalsIgnoreCase(state.sha1());
		if (packVersion) {
			Map<ClientOverlaySnapshot.Key, ClientOverlaySnapshot.Row> packPuts = puts.get(pack);
			if (packPuts != null) packPuts.remove(key);
			if (existing != null) {
				removals.computeIfAbsent(pack, ignored -> new TreeSet<>(ClientOverlaySnapshot.Key.ORDER)).add(key);
			}
			return;
		}
		if (state.regularFile() && (!HashUtils.isSha1(state.sha1()) || state.size() < 0)) return;
		ClientOverlaySnapshot.Row row = new ClientOverlaySnapshot.Row(path, baseSha1, baseSize, state);
		Map<ClientOverlaySnapshot.Key, ClientOverlaySnapshot.Row> packPuts = puts.get(pack);
		ClientOverlaySnapshot.Row effective = packPuts != null && packPuts.containsKey(key) ? packPuts.get(key)
				: existing;
		if (effective != null && effective.state().equals(row.state())) return;
		if (state.regularFile()) {
			Path object = storage.objectFile(state.sha1());
			// A planned object is unpinned until the overlay row names it: hold a planning lease across the write so a
			// concurrent shared-root collection cannot delete it in the window before the row lands.
			ClientObjectStore.leaseForPlan(storage, Set.of(state.sha1()));
			if (!FileIntegrity.matchesNamed(object, state.size(), state.sha1(), cache)) {
				VerifiedFileTransfer.publish(
						VerifiedFileTransfer.Request
								.of(
										storage.gamePath(path), object, state.size(), state.sha1(),
										VerifiedFileTransfer.How.COPY, VerifiedFileTransfer.Collision.REPLACE,
										VerifiedFileTransfer.Protection.IMMUTABLE)
								.cache(cache));
			}
		}
		Set<ClientOverlaySnapshot.Key> packRemovals = removals.get(pack);
		if (packRemovals != null) packRemovals.remove(key);
		puts.computeIfAbsent(pack, ignored -> new TreeMap<>(ClientOverlaySnapshot.Key.ORDER)).put(key, row);
	}

	/**
	 * Gives every rc.7 row the version it was made against, once: rc.7 kept a pack's rows current against what that pack
	 * last had installed, which is the projection of the newest timeline snapshot taken with that pack active. A row
	 * whose pack the timeline no longer shows keeps answering any version, as it did in rc.7.
	 */
	static void settleLegacyBases(ClientStorage storage) throws IOException {
		Map<String, List<ClientOverlaySnapshot.Row>> legacy = new TreeMap<>();
		for (var pack : storage.stateSnapshot().overlays().keySet()) {
			for (ClientOverlaySnapshot.Row row : storage.readOverlayRows(pack)) {
				if (row.baseSha1().isEmpty()) legacy.computeIfAbsent(pack, ignored -> new ArrayList<>()).add(row);
			}
		}
		if (legacy.isEmpty()) return;
		List<ClientStateJournal.Snapshot> entries = ClientStateJournal.open(storage).entries();
		for (var pack : legacy.entrySet()) {
			InstanceTree last = null;
			for (int index = entries.size() - 1; index >= 0 && last == null; index--) {
				InstanceTree tree = entries.get(index).tree();
				if (pack.getKey().equals(tree.identity().activeModpackId())) last = tree;
			}
			if (last == null) continue;
			Map<String, TrackedFile> projected = new HashMap<>();
			for (TrackedFile file : last.instanceFiles()) {
				if (file.root() == Root.PROJECTION) projected.put(PathFold.key(file.path()), file);
			}
			List<ClientOverlaySnapshot.Row> puts = new ArrayList<>();
			Set<ClientOverlaySnapshot.Key> removals = new TreeSet<>(ClientOverlaySnapshot.Key.ORDER);
			ClientOverlaySnapshot overlay = storage.overlaySnapshot(pack.getKey());
			for (ClientOverlaySnapshot.Row row : pack.getValue()) {
				TrackedFile base = projected.get(PathFold.key(row.path()));
				if (base == null) continue;
				removals.add(row.key());
				ClientOverlaySnapshot.Key exact = ClientOverlaySnapshot.Key.of(row.path(), base.sha1(), base.size());
				// A row already made against that version is newer than the rc.7 one.
				if (!overlay.rows().containsKey(exact)) {
					puts.add(new ClientOverlaySnapshot.Row(row.path(), base.sha1(), base.size(), row.state()));
				}
			}
			storage.applyOverlayRows(pack.getKey(), puts, removals);
		}
	}

	void persist() throws IOException {
		Set<String> packs = new TreeSet<>(puts.keySet());
		packs.addAll(removals.keySet());
		for (String pack : packs) {
			Map<ClientOverlaySnapshot.Key, ClientOverlaySnapshot.Row> packPuts = puts.get(pack);
			List<ClientOverlaySnapshot.Row> rows = packPuts == null ? List.of() : new ArrayList<>(packPuts.values());
			storage.applyOverlayRows(pack, rows, removals.getOrDefault(pack, Set.of()));
		}
	}
}
