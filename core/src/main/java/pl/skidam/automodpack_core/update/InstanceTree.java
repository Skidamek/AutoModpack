package pl.skidam.automodpack_core.update;

import static pl.skidam.automodpack_core.utils.HashUtils.isCanonicalSha1;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.SelectionJsons;
import pl.skidam.automodpack_core.modpack.group.LegacyGroupSelectionMigration;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/** One instance tree: live identity plus every tracked file. {@link ClientStateJournal} records them; file bytes stay in shared CAS. */
public final class InstanceTree {
	static final Comparator<TrackedFile> FILE_ORDER = Comparator.comparing((TrackedFile file) -> file.root().ordinal())
			.thenComparing(TrackedFile::overlayPackId)
			.thenComparing(TrackedFile::path);
	private static final String MODS_FOLDER = ModpackPathPolicy.MODS_ROOT + "/";
	private static final Comparator<Tombstone> TOMBSTONE_ORDER = Comparator.comparing(Tombstone::modpackId);

	/**
	 * One tracked file. {@code overlayPackId} is only parsed: rc.7 snapshots recorded overlay rows, and the snapshot hash
	 * covers them; {@link #instanceFiles()} leaves them out. Goes with the next timeline schema version.
	 */
	public record TrackedFile(Root root, String overlayPackId, String path, String sha1, long size) {
		public TrackedFile {
			Objects.requireNonNull(root, "root");
			overlayPackId = overlayPackId == null || overlayPackId.isBlank() ? ""
					: ModpackId.requireValid(overlayPackId);
			if (root == Root.OVERLAY && overlayPackId.isEmpty()) {
				throw new IllegalArgumentException("Overlay files need a pack id: " + path);
			}
			if (root != Root.OVERLAY && !overlayPackId.isEmpty()) {
				throw new IllegalArgumentException("Only overlay files carry a pack id: " + path);
			}
			path = LogicalPath.requireCanonical(path);
			if (!isCanonicalSha1(sha1)) throw new IllegalArgumentException("Invalid tree file hash for " + path);
			if (size < 0) throw new IllegalArgumentException("Negative tree file size for " + path);
		}

		public Key key() {
			return new Key(root, overlayPackId, path);
		}

		/** The key every spelling of this path shares; two files of one disk may still have it in common. */
		Key foldedKey() {
			return new Key(root, overlayPackId, PathFold.key(path));
		}
	}

	/** Where a tracked file lives: the root and the root-relative path; the pack is set only on an rc.7 overlay row. */
	public record Key(Root root, String overlayPackId, String path) {
		public static final Comparator<Key> ORDER = Comparator.comparing((Key key) -> key.root().ordinal())
				.thenComparing(Key::overlayPackId)
				.thenComparing(Key::path);

		public Key {
			Objects.requireNonNull(root, "root");
			overlayPackId = overlayPackId == null || overlayPackId.isBlank() ? ""
					: ModpackId.requireValid(overlayPackId);
			if (root == Root.OVERLAY && overlayPackId.isEmpty()) {
				throw new IllegalArgumentException("Overlay locations need a pack id: " + path);
			}
			if (root != Root.OVERLAY && !overlayPackId.isEmpty()) {
				throw new IllegalArgumentException("Only overlay locations carry a pack id: " + path);
			}
			path = LogicalPath.requireCanonical(path);
		}
	}

	public record Tombstone(String modpackId, List<String> deletedPaths) {
		public Tombstone {
			modpackId = ModpackId.requireValid(modpackId);
			deletedPaths = List.copyOf(new TreeSet<>(deletedPaths));
		}
	}

	public record LiveIdentity(
			String activeModpackId,
			String contentToken,
			boolean detached,
			SelectionIntent selection,
			List<Tombstone> tombstones,
			LauncherVersionSwapper.Versions launcherVersions) {
		public LiveIdentity {
			activeModpackId = activeModpackId == null || activeModpackId.isBlank() ? ""
					: ModpackId.requireValid(activeModpackId);
			contentToken = contentToken == null || contentToken.isBlank() ? "" : HashUtils.normalizeSha1(contentToken);
			if (!activeModpackId.isEmpty() && contentToken.isEmpty()) {
				throw new IllegalArgumentException("Active pack is missing its content token");
			}
			tombstones = tombstones == null ? List.of() : tombstones.stream().sorted(TOMBSTONE_ORDER).toList();
		}

		public LiveIdentity(String activeModpackId, String contentToken, boolean detached, SelectionIntent selection,
				List<Tombstone> tombstones) {
			this(activeModpackId, contentToken, detached, selection, tombstones, null);
		}

		static LiveIdentity empty() {
			return new LiveIdentity("", "", false, null, List.of(), null);
		}
	}

	private volatile String sha1;
	private final LiveIdentity identity;
	private final List<TrackedFile> files;

	private InstanceTree(String sha1, LiveIdentity identity, List<TrackedFile> files) {
		this.sha1 = sha1;
		this.identity = identity;
		this.files = files;
	}

	public String sha1() {
		String computed = sha1;
		if (computed == null) {
			computed = canonicalSha1();
			sha1 = computed;
		}
		return computed;
	}

	/** The hash of exactly {@code COMPACT.toJson(toFields())}, streamed so a large tree never builds its JSON as one string. */
	private String canonicalSha1() {
		MessageDigest digest = HashUtils.newSha1Digest();
		try (Writer out = new BufferedWriter(
				new OutputStreamWriter(
						new DigestOutputStream(OutputStream.nullOutputStream(), digest), StandardCharsets.UTF_8),
				1 << 16)) {
			ConfigTools.COMPACT.toJson(toFields(), out);
		} catch (IOException e) {
			throw new UncheckedIOException("Hashing into memory cannot fail", e);
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	public LiveIdentity identity() {
		return identity;
	}

	public List<TrackedFile> files() {
		return files;
	}

	/** Where every instance file sits. */
	public Set<Key> keys() {
		Set<Key> keys = new TreeSet<>(Key.ORDER);
		for (TrackedFile file : instanceFiles()) keys.add(file.key());
		return keys;
	}

	public TrackedFile file(Root root, String path) {
		return instanceFiles().stream()
				.filter(file -> file.root() == root && file.path().equals(path))
				.findFirst()
				.orElse(null);
	}

	public static InstanceTree of(LiveIdentity identity, List<TrackedFile> files) {
		List<TrackedFile> sorted = new ArrayList<>(files);
		sorted.sort(FILE_ORDER);
		for (int index = 1; index < sorted.size(); index++) {
			if (FILE_ORDER.compare(sorted.get(index - 1), sorted.get(index)) == 0) {
				throw new IllegalArgumentException("The instance tree repeats a path");
			}
		}
		LiveIdentity canonical = Objects.requireNonNull(identity, "identity");
		return new InstanceTree(null, canonical, List.copyOf(sorted));
	}

	/** A tree whose stored form cannot be used, so the snapshot naming it cannot be restored. Physical read failures stay {@link IOException}. */
	static final class UnusableTreeException extends Exception {
		UnusableTreeException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	/**
	 * Folds one timeline line onto {@code base}: drops {@code removed}, then adds or replaces the line's rows. The
	 * result must hash to {@code recordedSha1}, so a line that folds to anything but the tree it was written from is
	 * corruption, never a silently different history; {@code proven} skips only that hash, for a line this process
	 * already proved on the same parent. Every failure is {@link IllegalArgumentException}.
	 */
	static InstanceTree recorded(
			ClientStorageJsons.InstanceTreeFields fields,
			List<TrackedFile> base,
			List<ClientStorageJsons.FileKeyFields> removed,
			String recordedSha1,
			boolean proven) {
		if (fields.files == null || fields.tombstones == null || removed == null) {
			throw new IllegalArgumentException("Snapshot tree is incomplete");
		}
		// The parent is sorted and unique and a line names few rows, so one merge walk replaces re-keying and re-sorting
		// every parent row. Receipt (TimelineScaleBenchTest): reading 60 snapshots of 4,000 rows went from 192 to 25 ms.
		List<Key> gone = new ArrayList<>(removed.size());
		for (ClientStorageJsons.FileKeyFields row : removed) {
			if (row == null) throw new IllegalArgumentException("Snapshot removes a missing row");
			gone.add(new Key(root(row.root), row.overlayPackId, present(row.path)));
		}
		gone.sort(Key.ORDER);
		List<TrackedFile> rows = new ArrayList<>(fields.files.size());
		for (ClientStorageJsons.InstanceTreeFields.FileFields row : fields.files) rows.add(tracked(row));
		rows.sort(FILE_ORDER);
		for (int index = 1; index < rows.size(); index++) {
			if (FILE_ORDER.compare(rows.get(index - 1), rows.get(index)) == 0) {
				throw new IllegalArgumentException("Snapshot repeats a row: " + rows.get(index).path());
			}
		}
		List<TrackedFile> merged = new ArrayList<>(base.size() + rows.size());
		int nextGone = 0;
		int nextRow = 0;
		for (TrackedFile file : base) {
			while (nextRow < rows.size() && FILE_ORDER.compare(rows.get(nextRow), file) < 0) {
				merged.add(rows.get(nextRow++));
			}
			if (nextGone < gone.size() && compare(gone.get(nextGone), file) < 0) throw untracked(gone.get(nextGone));
			boolean dropped = nextGone < gone.size() && compare(gone.get(nextGone), file) == 0;
			if (dropped) nextGone++;
			if (nextRow < rows.size() && FILE_ORDER.compare(rows.get(nextRow), file) == 0) {
				merged.add(rows.get(nextRow++));
			} else if (!dropped) {
				merged.add(file);
			}
		}
		while (nextRow < rows.size()) merged.add(rows.get(nextRow++));
		if (nextGone < gone.size()) throw untracked(gone.get(nextGone));
		InstanceTree tree = new InstanceTree(null, identity(fields), List.copyOf(merged));
		if (proven) {
			tree.sha1 = recordedSha1;
			return tree;
		}
		if (!tree.sha1().equals(recordedSha1)) {
			throw new IllegalArgumentException("Snapshot tree does not match its recorded hash " + recordedSha1);
		}
		return tree;
	}

	private static int compare(Key key, TrackedFile file) {
		int byRoot = Integer.compare(key.root().ordinal(), file.root().ordinal());
		if (byRoot != 0) return byRoot;
		int byPack = key.overlayPackId().compareTo(file.overlayPackId());
		return byPack != 0 ? byPack : key.path().compareTo(file.path());
	}

	private static IllegalArgumentException untracked(Key key) {
		return new IllegalArgumentException("Snapshot removes a row its parent does not track: " + key.path());
	}

	/**
	 * Reads an rc.1-rc.7 {@code state-history/trees/<name>} document for the one-shot timeline migration. Each rc named
	 * the file by the hash of the compact form of exactly what it wrote, so re-serializing the raw object proves the
	 * name in every rc; the rc.7 selection migration runs only after that proof.
	 */
	static InstanceTree readRc7(ClientStorage storage, String name) throws IOException, UnusableTreeException {
		if (!isCanonicalSha1(name)) throw new UnusableTreeException("Snapshot names no tree: " + name, null);
		String text;
		try {
			text = Files.readString(storage.stateHistoryTreeFile(name), StandardCharsets.UTF_8);
		} catch (NoSuchFileException missing) {
			throw new UnusableTreeException("Instance tree is missing: " + name, missing);
		}
		try {
			JsonElement parsed = JsonParser.parseString(text);
			if (!parsed.isJsonObject()) throw new IllegalArgumentException("Instance tree is not a JSON object");
			JsonObject document = parsed.getAsJsonObject();
			if (!HashUtils.sha1(ConfigTools.COMPACT.toJson(document).getBytes(StandardCharsets.UTF_8)).equals(name)) {
				throw new IllegalArgumentException("Instance tree does not match its file name");
			}
			LegacyGroupSelectionMigration.instanceTree(document, storage.rc7Policies());
			ClientStorageJsons.InstanceTreeFields fields = ConfigTools
					.parse(document, ClientStorageJsons.InstanceTreeFields.class);
			if (fields.files == null || fields.tombstones == null) {
				throw new IllegalArgumentException("Instance tree is incomplete");
			}
			List<TrackedFile> files = new ArrayList<>();
			for (ClientStorageJsons.InstanceTreeFields.FileFields row : fields.files) files.add(tracked(row));
			return of(identity(fields), files);
		} catch (JsonParseException | IllegalArgumentException | IllegalStateException
				| ConfigTools.ConfigException unusable) {
			throw new UnusableTreeException("Instance tree is unusable: " + name, unusable);
		}
	}

	private static LiveIdentity identity(ClientStorageJsons.InstanceTreeFields fields) {
		List<Tombstone> tombstones = new ArrayList<>();
		for (ClientStorageJsons.InstanceTreeFields.TombstoneFields row : fields.tombstones) {
			if (row == null) throw new IllegalArgumentException("Instance tree holds a missing tombstone");
			tombstones.add(
					new Tombstone(present(row.modpackId), row.deletedPaths == null ? List.of() : row.deletedPaths));
		}
		SelectionIntent selection = fields.selection == null ? null : fields.selection.toIntent();
		return new LiveIdentity(
				fields.activeModpackId, fields.contentToken, fields.detached, selection, tombstones,
				LauncherVersionSwapper.Versions.decode(fields.launcherVersions));
	}

	static TrackedFile tracked(ClientStorageJsons.InstanceTreeFields.FileFields row) {
		if (row == null) throw new IllegalArgumentException("Instance tree holds a missing row");
		return new TrackedFile(root(row.root), row.overlayPackId, present(row.path), row.sha1, row.size);
	}

	private static Root root(String name) {
		try {
			return Root.valueOf(present(name));
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("Unknown tree root '" + name + "'", e);
		}
	}

	private static String present(String value) {
		if (value == null) throw new IllegalArgumentException("Instance tree holds a missing value");
		return value;
	}

	/** A jar straight in the mods folder, which is what every loader runs next to the pack's own. */
	static boolean inModsFolder(TrackedFile file) {
		return file.root() == Root.GAME_DIR && file.path().startsWith(MODS_FOLDER)
				&& file.path().indexOf('/', MODS_FOLDER.length()) < 0 && JarUtils.hasJarExtension(file.path());
	}

	/** Every mod in the mods folder as it is now, but AutoModpack: it updates itself and no snapshot may bring an old one back. */
	static List<TrackedFile> observeModsFolder(ClientStorage storage) throws IOException {
		FileCache cache = storage.identity().files;
		ModFileCache mods = storage.identity().mods;
		List<TrackedFile> files = new ArrayList<>();
		FileCache.listRegularFiles(storage.modsDirectory(), (path, snapshot) -> {
			if (!JarUtils.hasJarExtension(path) || isRunningModJar(path)) return;
			// A backslash is a legal Linux name character no logical path can hold.
			if (path.getFileName().toString().indexOf('\\') >= 0) return;
			String hash = cache.getOrComputeHashEditable(path, snapshot);
			if (ModpackPathPolicy.isSelfMod(mods.inspect(path, hash, cache).ids())) return;
			String logical = MODS_FOLDER + path.getFileName();
			files.add(new TrackedFile(Root.GAME_DIR, "", logical, HashUtils.normalizeSha1(hash), snapshot.size()));
		});
		return files;
	}

	static InstanceTree observe(ClientStorage storage, Set<Key> extraPaths) throws IOException {
		return observe(storage, extraPaths, null);
	}

	static InstanceTree observe(ClientStorage storage, Set<Key> extraPaths, UpdatePlan published) throws IOException {
		FileCache cache = storage.identity().files;
		LiveIdentity identity = observeIdentity(storage);
		Set<Key> paths = new TreeSet<>(Key.ORDER);
		paths.addAll(extraPaths);
		ClientStateJournal journal = ClientStateJournal.open(storage);
		Set<Key> recorded = journal.entries().isEmpty() ? Set.of() : journal.head().tree().keys();
		paths.addAll(recorded);
		Map<String, UpdatePlan.FileEdit> publishedProjection = new HashMap<>();
		Map<Key, UpdatePlan.FileEdit> publishedLiveInstalls = new HashMap<>();
		if (published != null) {
			for (UpdatePlan.FileEdit file : published.files()) {
				if (file.root() == Root.PROJECTION) {
					publishedProjection.put(LogicalPath.normalize(file.relativePath()), file);
				} else if (file.hasWork() && file.after() != null) {
					publishedLiveInstalls
							.put(new Key(file.root(), "", LogicalPath.normalize(file.relativePath())), file);
				}
			}
		}
		// Bulk-walk active/ once when observing live projection rows so Windows avoids per-file CreateFileW opens.
		Map<String, FileCache.StatSnapshot> activeSnapshots = null;
		boolean needsLiveProjection = published == null
				&& paths.stream().anyMatch(key -> key.root() == Root.PROJECTION);
		if (needsLiveProjection) {
			activeSnapshots = new HashMap<>();
			Path activeDir = storage.activeDirectory();
			if (Files.isDirectory(activeDir, LinkOption.NOFOLLOW_LINKS)) {
				Map<String, FileCache.StatSnapshot> targetSnapshots = activeSnapshots;
				FileCache.walkRegularFiles(
						activeDir, (path, snapshot) -> targetSnapshots
								.put(LogicalPath.normalize(activeDir.relativize(path).toString()), snapshot));
			}
		}
		Map<String, Object> objectKeys = new HashMap<>();
		List<TrackedFile> files = new ArrayList<>(observeModsFolder(storage));
		for (TrackedFile mod : files) paths.remove(mod.key());
		for (Key key : paths) {
			if (key.root() == Root.PROJECTION) {
				UpdatePlan.FileEdit projected = publishedProjection.get(key.path());
				if (projected != null) {
					if (projected.after() != null) {
						files.add(
								new TrackedFile(
										Root.PROJECTION, "", key.path(), projected.expectedHash(),
										projected.expectedSize()));
					}
					continue;
				}
				if (activeSnapshots != null) {
					FileCache.StatSnapshot snapshot = activeSnapshots.get(key.path());
					if (snapshot == null) continue;
					Path disk = storage.activePath(key.path());
					if (isRunningModJar(disk)) continue;
					String hash = cachedProjectionHash(storage, cache, disk, snapshot, objectKeys);
					if (hash == null) hash = projectionHash(storage, cache, disk);
					files.add(
							new TrackedFile(
									Root.PROJECTION, "", key.path(), HashUtils.normalizeSha1(hash), snapshot.size()));
					continue;
				}
			}
			Path disk = storage.rootedPath(key.root(), key.path());
			if (!Files.isRegularFile(disk, LinkOption.NOFOLLOW_LINKS) || isRunningModJar(disk)) continue;
			long size = Files.size(disk);
			UpdatePlan.FileEdit installed = publishedLiveInstalls.get(key);
			if (installed != null && size == installed.expectedSize()) {
				files.add(
						new TrackedFile(
								key.root(), key.overlayPackId(), key.path(),
								HashUtils.normalizeSha1(installed.expectedHash()), size));
				continue;
			}
			String hash = key.root() == Root.PROJECTION ? projectionHash(storage, cache, disk)
					: cache.getOrComputeHashEditable(disk);
			files.add(
					new TrackedFile(key.root(), key.overlayPackId(), key.path(), HashUtils.normalizeSha1(hash), size));
		}
		Set<Key> written = published == null ? Set.of()
				: published.files()
						.stream()
						.filter(file -> file.after() != null)
						.map(file -> new Key(file.root(), "", LogicalPath.normalize(file.relativePath())))
						.collect(Collectors.toSet());
		return of(identity, oneNamePerFile(storage, files, List.of(written, extraPaths, recorded)));
	}

	/**
	 * A disk that ignores case answers for every spelling of a file, so a respelled path would be recorded as two files.
	 * The spelling of the first set in {@code preferred} that has one stays.
	 */
	private static List<TrackedFile> oneNamePerFile(
			ClientStorage storage,
			List<TrackedFile> files,
			List<Set<Key>> preferred) throws IOException {
		Map<Key, List<TrackedFile>> byFold = new LinkedHashMap<>();
		for (TrackedFile file : files) byFold.computeIfAbsent(file.foldedKey(), ignored -> new ArrayList<>()).add(file);
		if (byFold.size() == files.size()) return files;
		List<TrackedFile> named = new ArrayList<>();
		for (List<TrackedFile> spellings : byFold.values()) {
			spellings.sort(Comparator.comparingInt(file -> {
				int rank = 0;
				while (rank < preferred.size() && !preferred.get(rank).contains(file.key())) rank++;
				return rank;
			}));
			List<TrackedFile> kept = new ArrayList<>();
			for (TrackedFile file : spellings) {
				if (spelledAs(storage.root(file.root()), file.path(), kept) == null) kept.add(file);
			}
			named.addAll(kept);
		}
		return named;
	}

	/** The row for {@code path} under its own spelling, else under one the filesystem resolves to the same file. */
	static TrackedFile spelledAs(Path root, String path, List<TrackedFile> candidates) throws IOException {
		if (candidates == null) return null;
		for (TrackedFile file : candidates) {
			if (file.path().equals(path)) return file;
		}
		for (TrackedFile file : candidates) {
			if (PathFold.sameFile(root, path, file.path())) return file;
		}
		return null;
	}

	/**
	 * Fast path for bulk-walked {@code active/} files: hard-linked CAS objects carry the object's pre-link ctime in
	 * {@link FileCache}, so checking the immutable record + inode match first avoids ctime misses on every hardlink.
	 */
	private static String cachedProjectionHash(
			ClientStorage storage,
			FileCache cache,
			Path disk,
			FileCache.StatSnapshot snapshot,
			Map<String, Object> objectKeys) {
		String immutable = cache.getImmutableHashCachedOnly(disk, snapshot);
		if (HashUtils.isSha1(immutable)) {
			String normalized = HashUtils.normalizeSha1(immutable);
			Object diskKey = snapshot.fileKey();
			if (diskKey != null) {
				Object canonicalKey = objectKeys.computeIfAbsent(normalized, hash -> {
					try {
						FileCache.StatSnapshot canonical = FileCache.statSnapshot(storage.objectFile(hash));
						return canonical.isTrackedRegularFile() ? canonical.fileKey() : null;
					} catch (IOException e) {
						return null;
					}
				});
				if (diskKey.equals(canonicalKey)) return normalized;
			}
		}
		return cache.getEditableHashCachedOnly(disk, snapshot);
	}

	private static String projectionHash(ClientStorage storage, FileCache cache, Path disk) throws IOException {
		String hash = cache.getOrComputeHashImmutable(disk);
		if (HashUtils.isSha1(hash)
				&& FileIntegrity.sameInode(disk, storage.objectFile(HashUtils.normalizeSha1(hash)))) {
			return hash;
		}
		return cache.getOrComputeHashEditable(disk);
	}

	/** The running AutoModpack jar is the updater itself: it is never tracked, never restored over, and never deleted by a checkout. */
	static boolean isRunningModJar(Path absoluteFile) {
		Environment environment = Environment.installed();
		if (environment == null || environment.thisModJar() == null) return false;
		return absoluteFile.toAbsolutePath().normalize().equals(environment.thisModJar().toAbsolutePath().normalize());
	}

	static LiveIdentity observeIdentity(ClientStorage storage) throws IOException {
		ActivePointerView active = storage.activePointer();
		LauncherVersionSwapper.Versions launcherVersions = LauncherVersionSwapper
				.currentVersions(storage.gameDirectory());
		// Overlay tombstones are the player's intent, kept in state.json; only trees from older versions carry them.
		if (active == null) return new LiveIdentity("", "", false, null, List.of(), launcherVersions);
		SelectionIntent selection = new ClientGenerationStore(storage).appliedSelection(active.modpackId())
				.orElse(null);
		return new LiveIdentity(
				active.modpackId(), active.contentToken(), active.detached(), selection, List.of(), launcherVersions);
	}

	boolean sameAs(InstanceTree other) {
		return sha1().equals(other.sha1());
	}

	/** Equal instance state; overlay rows and tombstones an older tree recorded are intent, not state, and never compared. */
	boolean sameRestorableState(InstanceTree other) {
		if (!sameFiles(other)) return false;
		LiveIdentity left = identity;
		LiveIdentity right = other.identity;
		return left.activeModpackId().equals(right.activeModpackId())
				&& left.contentToken().equals(right.contentToken())
				&& Objects.equals(left.selection(), right.selection()) && (right.launcherVersions() == null
						|| Objects.equals(left.launcherVersions(), right.launcherVersions()));
	}

	/** What makes two snapshots one state to the player: equal files, pack version, groups and launcher versions; sync being on or off is not part of it. */
	record StateKey(
			String modpackId,
			String contentToken,
			SelectionIntent selection,
			LauncherVersionSwapper.Versions launcherVersions,
			Set<TrackedFile> files) {}

	StateKey stateKey() {
		return new StateKey(
				identity.activeModpackId(), identity.contentToken(), identity.selection(), identity.launcherVersions(),
				Set.copyOf(instanceFiles()));
	}

	boolean sameFiles(InstanceTree other) {
		List<TrackedFile> mine = instanceFiles();
		List<TrackedFile> theirs = other.instanceFiles();
		if (mine.size() != theirs.size()) return false;
		Map<Key, TrackedFile> right = new HashMap<>();
		for (TrackedFile file : theirs) right.put(file.key(), file);
		for (TrackedFile left : mine) {
			TrackedFile match = right.get(left.key());
			if (match == null || !left.sha1().equals(match.sha1()) || left.size() != match.size()) return false;
		}
		return true;
	}

	/** The files that make up the instance: every row but the overlay rows an older tree recorded. */
	public List<TrackedFile> instanceFiles() {
		return files.stream().filter(file -> file.root() != Root.OVERLAY).toList();
	}

	/** The canonical form {@link #sha1()} hashes; a timeline line stores exactly this for a whole tree. */
	ClientStorageJsons.InstanceTreeFields toFields() {
		ClientStorageJsons.InstanceTreeFields fields = new ClientStorageJsons.InstanceTreeFields();
		fields.activeModpackId = identity.activeModpackId();
		fields.contentToken = identity.contentToken();
		fields.detached = identity.detached();
		fields.selection = SelectionJsons.SelectionFields.from(identity.selection());
		fields.launcherVersions = identity.launcherVersions() == null ? null : identity.launcherVersions().encode();
		List<ClientStorageJsons.InstanceTreeFields.TombstoneFields> tombstones = new ArrayList<>();
		for (Tombstone tombstone : identity.tombstones()) {
			ClientStorageJsons.InstanceTreeFields.TombstoneFields row = new ClientStorageJsons.InstanceTreeFields.TombstoneFields();
			row.modpackId = tombstone.modpackId();
			row.deletedPaths = tombstone.deletedPaths();
			tombstones.add(row);
		}
		fields.tombstones = tombstones;
		List<ClientStorageJsons.InstanceTreeFields.FileFields> fileFields = new ArrayList<>();
		for (TrackedFile file : files) fileFields.add(fields(file));
		fields.files = fileFields;
		return fields;
	}

	static ClientStorageJsons.InstanceTreeFields.FileFields fields(TrackedFile file) {
		ClientStorageJsons.InstanceTreeFields.FileFields row = new ClientStorageJsons.InstanceTreeFields.FileFields();
		row.root = file.root().name();
		row.overlayPackId = file.overlayPackId();
		row.path = file.path();
		row.sha1 = file.sha1();
		row.size = file.size();
		return row;
	}
}
