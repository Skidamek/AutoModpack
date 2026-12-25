package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Predicate;

import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * A validated view of one pack's editable overlay: per path and per exact pack version (the base), what the player keeps
 * instead of that version. A row answers only while the pack ships its base at its path, so a server change sets an
 * edit aside instead of spending it, and the edit answers again whenever that version comes back. Paths match by
 * {@link PathFold#key}, so an edit follows the pack respelling a name.
 */
public record ClientOverlaySnapshot(Map<Key, Row> rows, String digest) {
	public static final FileState REMOVED = new FileState(null, -1, false);
	public static final ClientOverlaySnapshot EMPTY = of(List.of());

	/** Where a row answers: the folded path and the exact base it was made against; a legacy row has no base. */
	public record Key(String foldedPath, String baseSha1, long baseSize) {
		static final Comparator<Key> ORDER = Comparator.comparing(Key::foldedPath)
				.thenComparing(Key::baseSha1)
				.thenComparingLong(Key::baseSize);

		public static Key of(String path, String baseSha1, long baseSize) {
			return new Key(PathFold.key(LogicalPath.normalize(path)), base(baseSha1), baseSha1 == null ? -1 : baseSize);
		}

		boolean legacy() {
			return baseSha1.isEmpty();
		}
	}

	/**
	 * One answer: {@code state} is the player's bytes, or an absent state for a removal. {@code path} keeps the
	 * spelling the row was captured under.
	 */
	public record Row(String path, String baseSha1, long baseSize, FileState state) {
		public Row {
			path = LogicalPath.requireCanonical(path);
			baseSha1 = base(baseSha1);
			if (baseSha1.isEmpty() ? baseSize != -1 : baseSize < 0) {
				throw new IllegalArgumentException("Overlay row base is invalid: " + path);
			}
			Objects.requireNonNull(state, "state");
			state = content(state, "Overlay row", path);
		}

		/** The one parse of a stored row; unusable content fails this boot in place so an edit never silently vanishes. */
		static Row of(ClientStorageJsons.OverlayRowFields fields) {
			return new Row(
					fields.path, fields.baseSha1, fields.baseSize,
					fields.deleted ? REMOVED : new FileState(fields.sha1, fields.size, true));
		}

		ClientStorageJsons.OverlayRowFields toFields() {
			ClientStorageJsons.OverlayRowFields fields = new ClientStorageJsons.OverlayRowFields();
			fields.path = path;
			fields.baseSha1 = baseSha1;
			fields.baseSize = baseSize;
			fields.deleted = removal();
			fields.sha1 = removal() ? "" : state.sha1();
			fields.size = removal() ? -1 : state.size();
			return fields;
		}

		public Key key() {
			return Key.of(path, baseSha1, baseSize);
		}

		public boolean removal() {
			return !state.regularFile();
		}
	}

	public ClientOverlaySnapshot {
		rows = Map.copyOf(rows);
		if (!HashUtils.isCanonicalSha1(digest)) throw new IllegalArgumentException("Overlay digest is invalid");
	}

	public static ClientOverlaySnapshot of(Collection<Row> rows) {
		Map<Key, Row> keyed = new TreeMap<>(Key.ORDER);
		for (Row row : rows) keyed.put(row.key(), row);
		return new ClientOverlaySnapshot(keyed, digest(keyed));
	}

	public static ClientOverlaySnapshot capture(ClientStorage storage, String modpackId) throws IOException {
		return of(storage.readOverlayRows(modpackId));
	}

	/**
	 * What the player keeps instead of the pack's {@code baseSha1}/{@code baseSize} at {@code path}: their bytes, an
	 * absent state for a removal, or null when the pack version applies. A legacy row answers for any base.
	 */
	public FileState intent(String path, String baseSha1, long baseSize) {
		Row exact = rows.get(Key.of(path, baseSha1, baseSize));
		if (exact != null) return exact.state();
		Row legacy = rows.get(Key.of(path, "", -1));
		return legacy == null ? null : legacy.state();
	}

	/** The row answering for one path and base, a legacy one included. */
	public Row row(String path, String baseSha1, long baseSize) {
		Row exact = rows.get(Key.of(path, baseSha1, baseSize));
		return exact != null ? exact : rows.get(Key.of(path, "", -1));
	}

	/** Every row in key order. */
	public List<Row> list() {
		return rows.values().stream().sorted(Comparator.comparing(Row::key, Key.ORDER)).toList();
	}

	/** The bytes of the player's edits to every pack in {@code packs}; unreadable state refuses collection instead of dropping them. */
	static GcRoot root(ClientStorage storage, Predicate<String> packs) {
		return retained -> {
			for (var pack : storage.stateSnapshot().overlays().entrySet()) {
				if (!packs.test(pack.getKey())) continue;
				for (Row row : pack.getValue()) {
					FileState state = row.state();
					if (state.regularFile()) retained.optional(state.sha1(), state.size(), "client overlay");
				}
			}
		};
	}

	private static String digest(Map<Key, Row> rows) {
		MessageDigest digest = HashUtils.newSha1Digest();
		for (Row row : rows.values()) {
			FileState state = row.state();
			String line = row.path() + "\0" + row.baseSha1() + "\0" + row.baseSize() + "\0"
					+ (state.regularFile() ? state.sha1() + "\0" + state.size() : "D") + "\n";
			digest.update(line.getBytes(StandardCharsets.UTF_8));
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	/** {@code state} in its one stored form: canonical bytes, or {@link #REMOVED}. */
	static FileState content(FileState state, String owner, String path) {
		if (!state.regularFile()) return REMOVED;
		if (!HashUtils.isSha1(state.sha1()) || state.size() < 0) {
			throw new IllegalArgumentException(owner + " content is invalid: " + path);
		}
		return new FileState(HashUtils.normalizeSha1(state.sha1()), state.size(), true);
	}

	static String base(String sha1) {
		return sha1 == null || sha1.isEmpty() ? "" : HashUtils.normalizeSha1(sha1);
	}
}
