package pl.skidam.automodpack_core.update;

import static pl.skidam.automodpack_core.utils.HashUtils.isCanonicalSha1;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.Rc7ClientSelectionMigration;
import pl.skidam.automodpack_core.config.SelectionJsons;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * One instance tree: live identity plus every tracked file. Documents live per-instance under
 * {@code state-history/trees/<sha1>}; file bytes stay in shared CAS.
 */
public final class InstanceTree {
	static final Comparator<TrackedFile> FILE_ORDER = Comparator.comparing((TrackedFile file) -> file.root().ordinal()).thenComparing(TrackedFile::overlayPackId).thenComparing(TrackedFile::path);
	private static final Comparator<Tombstone> TOMBSTONE_ORDER = Comparator.comparing(Tombstone::modpackId);

	public record TrackedFile(Root root, String overlayPackId, String path, String sha1, long size) {
		public TrackedFile {
			Objects.requireNonNull(root, "root");
			overlayPackId = overlayPackId == null || overlayPackId.isBlank() ? "" : ModpackId.requireValid(overlayPackId);
			if (root == Root.OVERLAY && overlayPackId.isEmpty()) throw new IllegalArgumentException("Overlay files need a pack id: " + path);
			if (root != Root.OVERLAY && !overlayPackId.isEmpty()) throw new IllegalArgumentException("Only overlay files carry a pack id: " + path);
			path = LogicalPath.requireCanonical(path);
			if (!isCanonicalSha1(sha1)) throw new IllegalArgumentException("Invalid tree file hash for " + path);
			if (size < 0) throw new IllegalArgumentException("Negative tree file size for " + path);
		}

		public Key key() {
			return new Key(root, overlayPackId, path);
		}
	}

	/** Where a tracked file lives: the root, the pack owning an overlay row, and the root-relative path. */
	public record Key(Root root, String overlayPackId, String path) {
		public static final Comparator<Key> ORDER = Comparator.comparing((Key key) -> key.root().ordinal()).thenComparing(Key::overlayPackId).thenComparing(Key::path);

		public Key {
			Objects.requireNonNull(root, "root");
			overlayPackId = overlayPackId == null || overlayPackId.isBlank() ? "" : ModpackId.requireValid(overlayPackId);
			if (root == Root.OVERLAY && overlayPackId.isEmpty()) throw new IllegalArgumentException("Overlay locations need a pack id: " + path);
			if (root != Root.OVERLAY && !overlayPackId.isEmpty()) throw new IllegalArgumentException("Only overlay locations carry a pack id: " + path);
			path = LogicalPath.requireCanonical(path);
		}
	}

	public record Tombstone(String modpackId, List<String> deletedPaths) {
		public Tombstone {
			modpackId = ModpackId.requireValid(modpackId);
			deletedPaths = List.copyOf(new TreeSet<>(deletedPaths));
		}
	}

	public record LiveIdentity(String activeModpackId, String contentToken, boolean detached, SelectionIntent selection, List<Tombstone> tombstones, LauncherVersionSwapper.Versions launcherVersions) {
		public LiveIdentity {
			activeModpackId = activeModpackId == null || activeModpackId.isBlank() ? "" : ModpackId.requireValid(activeModpackId);
			contentToken = contentToken == null || contentToken.isBlank() ? "" : HashUtils.normalizeSha1(contentToken);
			if (!activeModpackId.isEmpty() && contentToken.isEmpty()) throw new IllegalArgumentException("Active pack is missing its content token");
			tombstones = tombstones == null ? List.of() : tombstones.stream().sorted(TOMBSTONE_ORDER).toList();
		}

		public LiveIdentity(String activeModpackId, String contentToken, boolean detached, SelectionIntent selection, List<Tombstone> tombstones) {
			this(activeModpackId, contentToken, detached, selection, tombstones, null);
		}

		static LiveIdentity empty() {
			return new LiveIdentity("", "", false, null, List.of(), null);
		}
	}

	private final String sha1;
	private final LiveIdentity identity;
	private final List<TrackedFile> files;

	private InstanceTree(String sha1, LiveIdentity identity, List<TrackedFile> files) {
		this.sha1 = sha1;
		this.identity = identity;
		this.files = files;
	}

	public String sha1() {
		return sha1;
	}

	public LiveIdentity identity() {
		return identity;
	}

	public List<TrackedFile> files() {
		return files;
	}

	public Set<Key> keys() {
		Set<Key> keys = new TreeSet<>(Key.ORDER);
		for (TrackedFile file : files) keys.add(file.key());
		return keys;
	}

	public TrackedFile file(Root root, String overlayPackId, String path) {
		String pack = overlayPackId == null ? "" : overlayPackId;
		return files.stream().filter(file -> file.root() == root && file.overlayPackId().equals(pack) && file.path().equals(path)).findFirst().orElse(null);
	}

	public static InstanceTree of(LiveIdentity identity, List<TrackedFile> files) {
		List<TrackedFile> sorted = new ArrayList<>(files);
		sorted.sort(FILE_ORDER);
		for (int index = 1; index < sorted.size(); index++)
			if (FILE_ORDER.compare(sorted.get(index - 1), sorted.get(index)) == 0) throw new IllegalArgumentException("The instance tree repeats a path");
		LiveIdentity canonical = Objects.requireNonNull(identity, "identity");
		String sha1 = HashUtils.sha1(ConfigTools.COMPACT.toJson(toFields(canonical, List.copyOf(sorted))).getBytes(StandardCharsets.UTF_8));
		return new InstanceTree(sha1, canonical, List.copyOf(sorted));
	}

	/*
	 * Trees are content-addressed by file name and written atomically, so a parsed-and-verified tree stays valid while
	 * the file's (mtime, size) is unchanged. Sweeps read the same handful of trees per pass; without the memo every
	 * read re-serializes and re-hashes the whole tree just to re-prove what its atomic write already proved.
	 */
	private static final Map<String, VerifiedTree> VERIFIED_TREES = new ConcurrentHashMap<>();

	private record VerifiedTree(FileTime modified, long size, InstanceTree tree) {}

	public static InstanceTree read(ClientStorage storage, String sha1) throws IOException {
		String normalized = HashUtils.normalizeSha1(sha1);
		Path file = storage.stateHistoryTreeFile(normalized);
		BasicFileAttributes attributes;
		try {
			attributes = Files.getFileAttributeView(file, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
		} catch (IOException missing) {
			throw new IOException("Instance tree is missing: " + normalized);
		}
		if (!attributes.isRegularFile()) throw new IOException("Instance tree is missing: " + normalized);
		VerifiedTree memo = VERIFIED_TREES.get(normalized);
		if (memo != null && memo.modified().equals(attributes.lastModifiedTime()) && memo.size() == attributes.size()) return memo.tree();
		InstanceTree tree = readVerified(storage, file, normalized);
		VERIFIED_TREES.put(normalized, new VerifiedTree(attributes.lastModifiedTime(), attributes.size(), tree));
		return tree;
	}

	/**
	 * A tree is named by the compact serialization of the document its write persisted, and rc.7 persisted the selection
	 * as three legacy fields. So the name is proven against the document exactly as stored, and only then does the rc.7
	 * migration rewrite it in memory: the file keeps its bytes, because every snapshot already points at this name.
	 */
	private static InstanceTree readVerified(ClientStorage storage, Path file, String storedName) throws IOException {
		JsonObject document = document(file, storedName);
		if (!HashUtils.sha1(ConfigTools.COMPACT.toJson(document).getBytes(StandardCharsets.UTF_8)).equals(storedName))
			throw new IOException("Instance tree hash does not match its file: " + storedName);
		try {
			Rc7ClientSelectionMigration.instanceTree(document, storage.rc7Policies());
			return fromFields(ConfigTools.parse(document, ClientStorageJsons.InstanceTreeFields.class));
		} catch (RuntimeException unusable) {
			throw new IOException("Instance tree is unusable: " + storedName, unusable);
		}
	}

	private static JsonObject document(Path file, String storedName) throws IOException {
		JsonElement tree;
		try {
			tree = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
		} catch (NoSuchFileException missing) {
			throw new IOException("Instance tree is missing: " + storedName, missing);
		} catch (JsonParseException invalid) {
			throw new IOException("Instance tree is not valid JSON: " + storedName, invalid);
		}
		if (!tree.isJsonObject()) throw new IOException("Instance tree is not a JSON object: " + storedName);
		return tree.getAsJsonObject();
	}

	public void write(ClientStorage storage) throws IOException {
		Path file = storage.stateHistoryTreeFile(sha1);
		if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
		Files.createDirectories(file.getParent());
		ConfigTools.writeAtomic(file, toFields(identity, files));
	}

	static void deleteUnused(ClientStorage storage, Set<String> keptHashes) throws IOException {
		Path directory = storage.stateHistoryTreesDirectory();
		if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return;
		FileTrees.requireDirectory(directory, "instance trees");
		try (var paths = Files.list(directory)) {
			for (Path path : paths.toList()) {
				FileTrees.requireNoSymbolicLink(path, "instance tree");
				if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
				String name = path.getFileName().toString();
				if (!keptHashes.contains(name)) Files.deleteIfExists(path);
			}
		}
	}

	static InstanceTree observe(ClientStorage storage, Set<Key> extraPaths, FileCache cache) throws IOException {
		return observe(storage, extraPaths, cache, null);
	}

	static InstanceTree observe(ClientStorage storage, Set<Key> extraPaths, FileCache cache, UpdatePlan published) throws IOException {
		Set<Key> paths = new TreeSet<>(Key.ORDER);
		paths.addAll(extraPaths);
		ClientStateJournal journal = ClientStateJournal.open(storage);
		if (!journal.entries().isEmpty()) paths.addAll(read(storage, journal.head().treeSha1()).keys());
		Map<String, UpdatePlan.ProjectedFile> publishedProjection = new HashMap<>();
		if (published != null)
			for (UpdatePlan.ProjectedFile projected : published.projectedFinalState())
				if (projected != null && projected.root() == Root.PROJECTION) publishedProjection.put(LogicalPath.normalize(projected.relativePath()), projected);
		List<TrackedFile> files = new ArrayList<>();
		for (Key key : paths) {
			UpdatePlan.ProjectedFile projected = key.root() == Root.PROJECTION ? publishedProjection.get(key.path()) : null;
			if (projected != null) {
				// The publication just proved these bytes on disk; recording the tree takes the plan's word instead of re-reading the pack.
				if (projected.present()) files.add(new TrackedFile(Root.PROJECTION, "", key.path(), projected.expectedHash(), projected.expectedSize()));
				continue;
			}
			Path disk = storage.rootedPath(key.root(), key.overlayPackId(), key.path());
			if (!Files.isRegularFile(disk, LinkOption.NOFOLLOW_LINKS) || isRunningModJar(disk)) continue;
			long size = Files.size(disk);
			// What makes a row immutable content is the file itself: the sealed CAS inode. Our own link()/chmod() bumps
			// the ctime of such a row, so identity answers from size, mtime and file key. Every other row - a player's
			// file, and the private copy an edit left behind when a detached pack was attached again - is editable, so it
			// takes the editable tripwire, which also treats a same-tick ctime as racy (Windows can keep every stat field
			// across a rewrite that restores the mtime).
			String hash = key.root() == Root.PROJECTION ? projectionHash(storage, cache, disk) : cache.getOrComputeHashEditable(disk);
			files.add(new TrackedFile(key.root(), key.overlayPackId(), key.path(), HashUtils.normalizeSha1(hash), size));
		}
		return of(observeIdentity(storage), files);
	}

	/**
	 * The identity of one projection row, and with it which tripwire may answer it next time. Only a row that is the
	 * sealed CAS inode can skip the ctime half of the tripwire: it cannot be rewritten in place, because its bytes are
	 * the object's and detach took the link away deliberately. Anything else is the player's file or a copy the store
	 * cannot link, so it is hashed as one even when the read-only policy is set.
	 */
	private static String projectionHash(ClientStorage storage, FileCache cache, Path disk) throws IOException {
		if (!ImmutableFiles.isProtected(disk)) return cache.getOrComputeHashEditable(disk);
		String hash = cache.getOrComputeHashImmutable(disk);
		if (HashUtils.isSha1(hash) && FileIntegrity.sameInode(disk, storage.objectFile(HashUtils.normalizeSha1(hash)))) return hash;
		return cache.getOrComputeHashEditable(disk);
	}

	/** The running AutoModpack jar is the updater itself: it is never tracked, never restored over, and never deleted by a checkout. */
	static boolean isRunningModJar(Path absoluteFile) {
		Environment environment = Environment.installed();
		if (environment == null || environment.thisModJar() == null) return false;
		return absoluteFile.toAbsolutePath().normalize().equals(environment.thisModJar().toAbsolutePath().normalize());
	}

	static LiveIdentity observeIdentity(ClientStorage storage) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		List<Tombstone> tombstones = new ArrayList<>();
		for (String modpackId : new ClientGenerationStore(storage).installedPackIds()) {
			List<String> deleted = storage.readOverlayState(modpackId).deletedPaths;
			if (!deleted.isEmpty()) tombstones.add(new Tombstone(modpackId, deleted));
		}
		LauncherVersionSwapper.Versions launcherVersions = LauncherVersionSwapper.currentVersions(storage.gameDirectory());
		if (active == null) return new LiveIdentity("", "", false, null, tombstones, launcherVersions);
		SelectionIntent selection = new ClientGenerationStore(storage).appliedSelection(active.modpackId).orElse(null);
		return new LiveIdentity(active.modpackId, active.contentToken, active.detached, selection, tombstones, launcherVersions);
	}

	boolean sameAs(InstanceTree other) {
		return sha1.equals(other.sha1);
	}

	boolean sameRestorableState(InstanceTree other) {
		if (!sameFiles(other)) return false;
		LiveIdentity left = identity;
		LiveIdentity right = other.identity;
		return left.activeModpackId().equals(right.activeModpackId())
				&& left.contentToken().equals(right.contentToken())
				&& Objects.equals(left.selection(), right.selection())
				&& left.tombstones().equals(right.tombstones())
				&& (right.launcherVersions() == null || Objects.equals(left.launcherVersions(), right.launcherVersions()));
	}

	boolean sameFiles(InstanceTree other) {
		if (files.size() != other.files.size()) return false;
		Map<Key, TrackedFile> right = new HashMap<>();
		for (TrackedFile file : other.files) right.put(file.key(), file);
		for (TrackedFile left : files) {
			TrackedFile match = right.get(left.key());
			if (match == null || !left.sha1().equals(match.sha1()) || left.size() != match.size()) return false;
		}
		return true;
	}

	private static ClientStorageJsons.InstanceTreeFields toFields(LiveIdentity identity, List<TrackedFile> files) {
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
		for (TrackedFile file : files) {
			ClientStorageJsons.InstanceTreeFields.FileFields row = new ClientStorageJsons.InstanceTreeFields.FileFields();
			row.root = file.root().name();
			row.overlayPackId = file.overlayPackId();
			row.path = file.path();
			row.sha1 = file.sha1();
			row.size = file.size();
			fileFields.add(row);
		}
		fields.files = fileFields;
		return fields;
	}

	private static InstanceTree fromFields(ClientStorageJsons.InstanceTreeFields fields) {
		if (fields.files == null || fields.tombstones == null) throw new IllegalArgumentException("Instance tree is incomplete");
		List<TrackedFile> files = new ArrayList<>();
		for (ClientStorageJsons.InstanceTreeFields.FileFields file : fields.files)
			files.add(new TrackedFile(Root.valueOf(file.root), file.overlayPackId, file.path, file.sha1, file.size));
		List<Tombstone> tombstones = new ArrayList<>();
		for (ClientStorageJsons.InstanceTreeFields.TombstoneFields row : fields.tombstones)
			tombstones.add(new Tombstone(row.modpackId, row.deletedPaths == null ? List.of() : row.deletedPaths));
		SelectionIntent selection = fields.selection == null ? null : fields.selection.toIntent();
		return of(new LiveIdentity(fields.activeModpackId, fields.contentToken, fields.detached, selection, tombstones, LauncherVersionSwapper.Versions.decode(fields.launcherVersions)), files);
	}
}
