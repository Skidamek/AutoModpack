package pl.skidam.automodpack_core.update;

import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The game-directory files an in-game commit wrote while the game kept running on what it loaded at launch. Until the
 * next boot, whatever that game writes over them is an edit against the version it launched with, never against the
 * new one: the boot puts the written bytes back and keeps the game's bytes as an edit of the launched version. Lives in
 * {@code runtime.json}: losing it only means a stale write is taken for an edit, as it was before this record existed.
 */
public record SessionWrites(Map<String, Entry> entries) {
	public static final SessionWrites NONE = new SessionWrites(Map.of());

	/**
	 * One written path: {@code pack} and the base the launched game had there ({@code baseSha1} empty when it shipped no
	 * editable version there), and {@code written}, the bytes the commit left, an absent state for a removal.
	 */
	public record Entry(String path, String pack, String baseSha1, long baseSize, UpdatePlan.FileState written) {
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
		entries = Map.copyOf(entries);
	}

	public static SessionWrites of(Collection<Entry> entries) {
		Map<String, Entry> byPath = new TreeMap<>();
		for (Entry entry : entries) byPath.put(entry.path(), entry);
		return new SessionWrites(byPath);
	}

	public Entry get(String path) {
		return entries.get(LogicalPath.normalize(path));
	}

	public boolean isEmpty() {
		return entries.isEmpty();
	}

	/**
	 * Adds one more commit's writes: a path this session already wrote keeps the base it launched with and takes the new
	 * bytes, since the running game still holds what it loaded at launch.
	 */
	public SessionWrites plus(Collection<Entry> writes) {
		Map<String, Entry> merged = new TreeMap<>(entries);
		for (Entry write : writes) {
			Entry first = merged.get(write.path());
			merged.put(
					write.path(),
					first == null ? write
							: new Entry(
									write.path(), first.pack(), first.baseSha1(), first.baseSize(), write.written()));
		}
		return new SessionWrites(merged);
	}
}
