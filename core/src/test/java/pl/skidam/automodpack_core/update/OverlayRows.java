package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Test shorthand for seeding and reading overlay rows. */
public final class OverlayRows {
	private OverlayRows() {}

	/** Keeps the player's bytes over the pack's {@code base} version at {@code path}; an empty base seeds a legacy row. */
	public static void put(
			ClientStorage storage,
			String pack,
			String path,
			String baseSha1,
			long baseSize,
			String sha1,
			long size) throws IOException {
		storage.applyOverlayRows(
				pack,
				List.of(
						new ClientOverlaySnapshot.Row(
								path, baseSha1, baseSize, new UpdatePlan.FileState(sha1, size, true))),
				Set.of());
	}

	/** Records a removal of the pack's {@code base} version at {@code path}; an empty base seeds a legacy row. */
	public static void remove(ClientStorage storage, String pack, String path, String baseSha1, long baseSize)
			throws IOException {
		storage.applyOverlayRows(
				pack, List.of(new ClientOverlaySnapshot.Row(path, baseSha1, baseSize, ClientOverlaySnapshot.REMOVED)),
				Set.of());
	}

	public static void putLegacy(ClientStorage storage, String pack, String path, String sha1, long size)
			throws IOException {
		put(storage, pack, path, "", -1, sha1, size);
	}

	public static void removeLegacy(ClientStorage storage, String pack, String path) throws IOException {
		remove(storage, pack, path, "", -1);
	}

	/** Every kept-bytes row by path, whatever its base. */
	public static Map<String, UpdatePlan.FileState> edits(ClientStorage storage, String pack) throws IOException {
		Map<String, UpdatePlan.FileState> edits = new TreeMap<>();
		for (ClientOverlaySnapshot.Row row : storage.readOverlayRows(pack)) {
			if (!row.removal()) edits.put(row.path(), row.state());
		}
		return edits;
	}

	/** Every removal row's path, whatever its base. */
	public static Set<String> removals(ClientStorage storage, String pack) throws IOException {
		Set<String> removals = new TreeSet<>();
		for (ClientOverlaySnapshot.Row row : storage.readOverlayRows(pack)) {
			if (row.removal()) removals.add(row.path());
		}
		return removals;
	}

	public static ClientOverlaySnapshot.Row row(
			ClientStorage storage,
			String pack,
			String path,
			String baseSha1,
			long baseSize) throws IOException {
		return storage.overlaySnapshot(pack).rows().get(ClientOverlaySnapshot.Key.of(path, baseSha1, baseSize));
	}
}
