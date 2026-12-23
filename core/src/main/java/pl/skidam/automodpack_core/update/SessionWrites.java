package pl.skidam.automodpack_core.update;

import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The game-directory files in-game commits wrote while the game kept running on what it loaded at launch. Until the
 * next boot, whatever that game writes over them is an edit against the version it launched with, never against the
 * new one: the boot puts the written bytes back and keeps the game's bytes as an edit of the launched version. The
 * first in-game commit of a session saves the editable versions the game launched with, so a later commit still knows
 * them after an earlier one moved the active pack, and {@code merges}, what packs had merged into its config files. Lives in {@code runtime.json}: losing it only means a stale write is
 * taken for an edit, as it was before this record existed.
 */
public record SessionWrites(
		boolean started,
		String pack,
		Map<String, Base> launched,
		Map<String, Map<String, MergeReceipt>> merges,
		Map<String, Entry> entries) {
	public static final SessionWrites NONE = new SessionWrites(false, "", Map.of(), Map.of(), Map.of());

	/** One editable version the launched game shipped. */
	public record Base(String path, String sha1, long size) {
		public Base {
			path = LogicalPath.requireCanonical(path);
			if (!HashUtils.isSha1(sha1) || size < 0) {
				throw new IllegalArgumentException("Launched base is invalid: " + path);
			}
			sha1 = HashUtils.normalizeSha1(sha1);
		}
	}

	/**
	 * One written path: {@code pack} and the base the launched game had there ({@code baseSha1} empty when it shipped no
	 * editable version there), {@code written}, the bytes the commit left, an absent state for a removal, and whether a
	 * pack had settings {@code merged} into the file since launch, even when none has now.
	 */
	public record Entry(
			String path,
			String pack,
			String baseSha1,
			long baseSize,
			UpdatePlan.FileState written,
			boolean merged) {
		public Entry {
			path = LogicalPath.requireCanonical(path);
			pack = pack == null || pack.isEmpty() ? "" : ModpackId.requireValid(pack);
			baseSha1 = baseSha1 == null || baseSha1.isEmpty() ? "" : HashUtils.normalizeSha1(baseSha1);
			if (baseSha1.isEmpty() ? baseSize != -1 : baseSize < 0 || pack.isEmpty()) {
				throw new IllegalArgumentException("Session write base is invalid: " + path);
			}
			Objects.requireNonNull(written, "written");
			if (written.regularFile()) {
				if (!HashUtils.isSha1(written.sha1()) || written.size() < 0) {
					throw new IllegalArgumentException("Session write content is invalid: " + path);
				}
				written = new UpdatePlan.FileState(HashUtils.normalizeSha1(written.sha1()), written.size(), true);
			} else {
				written = ClientOverlaySnapshot.REMOVED;
			}
		}

		/** Whether the launched game shipped an editable version here, so its writes are an edit worth keeping. */
		public boolean hasBase() {
			return !baseSha1.isEmpty();
		}

		/** Whether {@code observed} still holds exactly what the commit wrote. */
		public boolean holds(UpdatePlan.FileState observed) {
			if (!written.regularFile()) return observed == null || !observed.regularFile();
			return observed != null && observed.regularFile() && observed.size() == written.size()
					&& written.sha1().equalsIgnoreCase(observed.sha1());
		}
	}

	public SessionWrites {
		pack = pack == null || pack.isEmpty() ? "" : ModpackId.requireValid(pack);
		merges = Map.copyOf(MergeReceipt.requireComplete(merges));
		Map<String, Base> byKey = new TreeMap<>();
		for (Base base : launched.values()) byKey.put(PathFold.key(base.path()), base);
		launched = Map.copyOf(byKey);
		Map<String, Entry> entriesByKey = new TreeMap<>();
		for (Entry entry : entries.values()) entriesByKey.put(PathFold.key(entry.path()), entry);
		entries = Map.copyOf(entriesByKey);
		if (!started && (!pack.isEmpty() || !launched.isEmpty() || !entries.isEmpty())) {
			throw new IllegalArgumentException("Session writes need the launched versions first");
		}
	}

	/** The record the first in-game commit starts: what the game launched with, and nothing written yet. */
	public static SessionWrites launched(
			String pack,
			Collection<Base> bases,
			Map<String, Map<String, MergeReceipt>> merges) {
		Map<String, Base> byPath = new TreeMap<>();
		for (Base base : bases) byPath.put(base.path(), base);
		return new SessionWrites(true, pack, byPath, merges, Map.of());
	}

	/** Whether the launched game shipped an editable version at {@code path}. */
	public boolean launchedEditable(String path) {
		return launchedBase(path) != null;
	}

	/** The editable version the launched game shipped at {@code path}, or null when it shipped none. */
	public Base launchedBase(String path) {
		return launched.get(PathFold.key(LogicalPath.normalize(path)));
	}

	/** Keeps the launched versions and only the entries whose folded path is in {@code foldedKeys}. */
	public SessionWrites retainEntries(Set<String> foldedKeys) {
		if (!started) return NONE;
		Map<String, Entry> retained = new TreeMap<>();
		for (Entry entry : entries.values()) {
			String key = PathFold.key(entry.path());
			if (foldedKeys.contains(key)) retained.put(key, entry);
		}
		return new SessionWrites(true, pack, launched, merges, retained);
	}

	public Entry get(String path) {
		return entries.get(PathFold.key(LogicalPath.normalize(path)));
	}

	/** True when no commit this session wrote a file; a started session may still have none. */
	public boolean isEmpty() {
		return entries.isEmpty();
	}

	/**
	 * Adds one more commit's writes against the launched versions: a path written again keeps its launched base and takes
	 * the new bytes, since the running game still holds what it loaded at launch. {@code mergedKeys} are the folded paths
	 * a pack merges settings into, or stopped to.
	 */
	public SessionWrites plus(Map<String, UpdatePlan.FileState> writes, Set<String> mergedKeys) {
		if (!started) throw new IllegalStateException("Session writes need the launched versions first");
		Map<String, Entry> written = new TreeMap<>(entries);
		for (Map.Entry<String, UpdatePlan.FileState> write : writes.entrySet()) {
			String path = LogicalPath.requireCanonical(write.getKey());
			String key = PathFold.key(path);
			Base base = launched.get(key);
			Entry earlier = written.get(key);
			boolean merged = mergedKeys.contains(key) || earlier != null && earlier.merged();
			written.put(
					key, base == null ? new Entry(path, "", "", -1, write.getValue(), merged)
							: new Entry(path, pack, base.sha1(), base.size(), write.getValue(), merged));
		}
		return new SessionWrites(true, pack, launched, merges, written);
	}
}
