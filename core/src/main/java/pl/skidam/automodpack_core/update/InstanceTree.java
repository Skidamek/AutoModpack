package pl.skidam.automodpack_core.update;

import static pl.skidam.automodpack_core.utils.HashUtils.isCanonicalSha1;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.Rc7ClientSelectionMigration;
import pl.skidam.automodpack_core.config.SelectionJsons;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionResolver;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.ResolvedSelection;
import pl.skidam.automodpack_core.modpack.group.SelectedTreeComposer;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * One instance tree: live identity plus every tracked file. Snapshots are embedded directly in
 * {@code state-history/journal.jsonl} (compacting manifest-defined projection rows); file bytes stay in shared CAS.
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
			computed = HashUtils.sha1(ConfigTools.COMPACT.toJson(toFields(identity, files)).getBytes(StandardCharsets.UTF_8));
			sha1 = computed;
		}
		return computed;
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
		return new InstanceTree(null, canonical, List.copyOf(sorted));
	}

	/** Per-sweep memoization of expanded manifest projections so history walks never re-parse or re-resolve the same generation repeatedly. */
	static final class ProjectionCache {
		private record ProjectionKey(String modpackId, String contentToken, SelectionIntent selection) {}

		private ClientStorageJsons.ClientGenerationStateFields activeState;
		private boolean activeStateLoaded;
		private final Map<String, GroupManifest> manifests = new HashMap<>();
		private final Map<ProjectionKey, Map<String, TrackedFile>> projections = new HashMap<>();

		Map<String, TrackedFile> projection(ClientStorage storage, LiveIdentity identity) {
			if (storage == null || identity == null || identity.activeModpackId().isEmpty() || identity.contentToken().isEmpty() || identity.selection() == null) return null;
			ProjectionKey key = new ProjectionKey(identity.activeModpackId(), identity.contentToken(), identity.selection());
			if (projections.containsKey(key)) return projections.get(key);
			Map<String, TrackedFile> computed = computeProjection(storage, identity);
			projections.put(key, computed);
			return computed;
		}

		private Map<String, TrackedFile> computeProjection(ClientStorage storage, LiveIdentity identity) {
			try {
				String manifestKey = identity.activeModpackId() + "/" + identity.contentToken();
				GroupManifest manifest = manifests.get(manifestKey);
				if (manifest == null) {
					if (!activeStateLoaded) {
						activeState = storage.readActiveState();
						activeStateLoaded = true;
					}
					if (activeState != null && identity.activeModpackId().equals(activeState.modpackId) && identity.contentToken().equals(activeState.contentToken)
							&& activeState.manifest != null) {
						manifest = GroupManifestValidator.validate(activeState.manifest);
					} else {
						manifest = new ClientGenerationStore(storage).manifestForGeneration(identity.activeModpackId(), identity.contentToken());
					}
					manifests.put(manifestKey, manifest);
				}
				ClientPlatform platform = identity.selection().platform() != null ? identity.selection().platform() : ClientPlatform.current();
				ResolvedSelection resolved = GroupSelectionResolver.resolve(manifest, identity.selection(), platform);
				ModpackJsons.ModpackContentFields flat = SelectedTreeComposer.compose(manifest, resolved);
				Map<String, TrackedFile> rows = new TreeMap<>();
				if (flat.list != null) {
					for (ModpackJsons.ModpackContentFields.ModpackContentItem item : flat.list) {
						if (item == null || item.file == null || !HashUtils.isSha1(item.sha1) || item.size < 0) continue;
						String path = LogicalPath.requireCanonical(item.file);
						rows.put(path, new TrackedFile(Root.PROJECTION, "", path, HashUtils.normalizeSha1(item.sha1), item.size));
					}
				}
				return rows;
			} catch (IOException | RuntimeException e) {
				return null;
			}
		}
	}

	/** Reads the tree for a snapshot, preferring its inline payload and falling back to legacy tree files. */
	public static InstanceTree read(ClientStorage storage, ClientStateJournal.Snapshot snapshot) throws IOException {
		return read(storage, snapshot, null);
	}

	static InstanceTree read(ClientStorage storage, ClientStateJournal.Snapshot snapshot, ProjectionCache cache) throws IOException {
		if (snapshot.inlineTree() != null) return fromFields(storage, snapshot.inlineTree(), cache);
		return readLegacyTreeFile(storage, snapshot.treeSha1(), cache);
	}

	/** Reads a tree by hash from the journal's inline snapshots, or from legacy {@code state-history/trees/<sha1>}. */
	public static InstanceTree read(ClientStorage storage, String sha1) throws IOException {
		String normalized = HashUtils.normalizeSha1(sha1);
		ClientStateJournal journal = ClientStateJournal.open(storage);
		for (int i = journal.entries().size() - 1; i >= 0; i--) {
			ClientStateJournal.Snapshot entry = journal.entries().get(i);
			if (normalized.equals(entry.treeSha1()) && entry.inlineTree() != null) return fromFields(storage, entry.inlineTree(), null);
		}
		return readLegacyTreeFile(storage, normalized, null);
	}

	/**
	 * Reads a legacy {@code state-history/trees/<sha1>} file (rc.1-rc.7), running rc.7 selection migration in memory
	 * without failing on raw-JSON-byte re-hash mismatches across schema versions.
	 */
	static InstanceTree readLegacyTreeFile(ClientStorage storage, String storedName) throws IOException {
		return readLegacyTreeFile(storage, storedName, null);
	}

	static InstanceTree readLegacyTreeFile(ClientStorage storage, String storedName, ProjectionCache cache) throws IOException {
		String normalized = HashUtils.normalizeSha1(storedName);
		Path file = storage.stateHistoryTreeFile(normalized);
		JsonObject document = document(file, normalized);
		try {
			Rc7ClientSelectionMigration.instanceTree(document, storage.rc7Policies());
			return fromFields(storage, ConfigTools.parse(document, ClientStorageJsons.InstanceTreeFields.class), cache);
		} catch (RuntimeException unusable) {
			throw new IOException("Instance tree is unusable: " + normalized, unusable);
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

	/** No-op for new inline snapshots; kept only for legacy callers/tests that explicitly stage external tree files. */
	public void write(ClientStorage storage) throws IOException {
		Path file = storage.stateHistoryTreeFile(sha1());
		if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
		Files.createDirectories(file.getParent());
		ConfigTools.writeAtomic(file, toFields(identity, files));
	}

	static InstanceTree observe(ClientStorage storage, Set<Key> extraPaths, FileCache cache) throws IOException {
		return observe(storage, extraPaths, cache, null);
	}

	static InstanceTree observe(ClientStorage storage, Set<Key> extraPaths, FileCache cache, UpdatePlan published) throws IOException {
		LiveIdentity identity = observeIdentity(storage);
		Set<Key> paths = new TreeSet<>(Key.ORDER);
		paths.addAll(extraPaths);
		ClientStateJournal journal = ClientStateJournal.open(storage);
		if (!journal.entries().isEmpty()) paths.addAll(read(storage, journal.head()).keys());
		Map<String, UpdatePlan.ProjectedFile> publishedProjection = new HashMap<>();
		Map<Key, UpdatePlan.Operation> publishedLiveInstalls = new HashMap<>();
		if (published != null) {
			for (UpdatePlan.ProjectedFile projected : published.projectedFinalState())
				if (projected != null && projected.root() == Root.PROJECTION) publishedProjection.put(LogicalPath.normalize(projected.relativePath()), projected);
			for (UpdatePlan.Operation operation : published.operations()) {
				if (operation.root() == Root.PROJECTION || operation.operation() != UpdatePlan.OperationType.INSTALL_OBJECT) continue;
				String overlayPackId = operation.root() == Root.OVERLAY ? published.modpackId() : "";
				publishedLiveInstalls.put(new Key(operation.root(), overlayPackId, LogicalPath.normalize(operation.relativePath())), operation);
			}
		}
		// Bulk-walk active/ once when observing live projection rows so Windows avoids per-file CreateFileW opens.
		Map<String, FileCache.StatSnapshot> activeSnapshots = null;
		boolean needsLiveProjection = published == null && paths.stream().anyMatch(key -> key.root() == Root.PROJECTION);
		if (needsLiveProjection) {
			activeSnapshots = new HashMap<>();
			Path activeDir = storage.activeDirectory();
			if (Files.isDirectory(activeDir, LinkOption.NOFOLLOW_LINKS)) {
				Map<String, FileCache.StatSnapshot> targetSnapshots = activeSnapshots;
				FileCache.walkRegularFiles(activeDir, (path, snapshot) -> targetSnapshots.put(LogicalPath.normalize(activeDir.relativize(path).toString()), snapshot));
			}
		}
		Map<String, Object> objectKeys = new HashMap<>();
		List<TrackedFile> files = new ArrayList<>();
		for (Key key : paths) {
			if (key.root() == Root.PROJECTION) {
				UpdatePlan.ProjectedFile projected = publishedProjection.get(key.path());
				if (projected != null) {
					if (projected.present()) files.add(new TrackedFile(Root.PROJECTION, "", key.path(), projected.expectedHash(), projected.expectedSize()));
					continue;
				}
				if (activeSnapshots != null) {
					FileCache.StatSnapshot snapshot = activeSnapshots.get(key.path());
					if (snapshot == null) continue;
					Path disk = storage.activePath(key.path());
					if (isRunningModJar(disk)) continue;
					String hash = cachedProjectionHash(storage, cache, disk, snapshot, objectKeys);
					if (hash == null) hash = projectionHash(storage, cache, disk);
					files.add(new TrackedFile(Root.PROJECTION, "", key.path(), HashUtils.normalizeSha1(hash), snapshot.size()));
					continue;
				}
			}
			Path disk = storage.rootedPath(key.root(), key.overlayPackId(), key.path());
			if (!Files.isRegularFile(disk, LinkOption.NOFOLLOW_LINKS) || isRunningModJar(disk)) continue;
			long size = Files.size(disk);
			UpdatePlan.Operation installed = publishedLiveInstalls.get(key);
			if (installed != null && size == installed.expectedSize()) {
				files.add(new TrackedFile(key.root(), key.overlayPackId(), key.path(), HashUtils.normalizeSha1(installed.expectedObjectHash()), size));
				continue;
			}
			String hash = key.root() == Root.PROJECTION ? projectionHash(storage, cache, disk) : cache.getOrComputeHashEditable(disk);
			files.add(new TrackedFile(key.root(), key.overlayPackId(), key.path(), HashUtils.normalizeSha1(hash), size));
		}
		return of(identity, files);
	}

	/**
	 * Fast path for bulk-walked {@code active/} files: hard-linked CAS objects carry the object's pre-link ctime in
	 * {@link FileCache}, so checking the immutable record + inode match first avoids ctime misses on every hardlink.
	 */
	private static String cachedProjectionHash(ClientStorage storage, FileCache cache, Path disk, FileCache.StatSnapshot snapshot, Map<String, Object> objectKeys) {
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
		return cache.getWorktreeHashCachedOnly(disk, snapshot, true);
	}

	private static String projectionHash(ClientStorage storage, FileCache cache, Path disk) throws IOException {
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
		return sha1().equals(other.sha1());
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

	/** Serializes this tree compactly for inline journal storage, omitting manifest-identical projection rows when the manifest is known. */
	ClientStorageJsons.InstanceTreeFields toCompactFields(ClientStorage storage) {
		Map<String, TrackedFile> baseline = manifestProjection(storage, identity);
		if (baseline == null) return toFields(identity, files);
		Map<String, TrackedFile> actualProjection = new HashMap<>();
		List<TrackedFile> deltaFiles = new ArrayList<>();
		for (TrackedFile file : files) {
			if (file.root() != Root.PROJECTION) {
				deltaFiles.add(file);
			} else {
				actualProjection.put(file.path(), file);
				TrackedFile expected = baseline.get(file.path());
				if (expected == null || !expected.sha1().equals(file.sha1()) || expected.size() != file.size()) deltaFiles.add(file);
			}
		}
		List<String> removed = new ArrayList<>();
		for (String expectedPath : baseline.keySet()) {
			if (!actualProjection.containsKey(expectedPath)) removed.add(expectedPath);
		}
		ClientStorageJsons.InstanceTreeFields fields = toFields(identity, deltaFiles);
		fields.compactProjection = true;
		fields.removedProjectionPaths = removed;
		return fields;
	}

	private static Map<String, TrackedFile> manifestProjection(ClientStorage storage, LiveIdentity identity) {
		return new ProjectionCache().projection(storage, identity);
	}

	private static InstanceTree fromFields(ClientStorage storage, ClientStorageJsons.InstanceTreeFields fields, ProjectionCache cache) {
		if (fields.files == null || fields.tombstones == null) throw new IllegalArgumentException("Instance tree is incomplete");
		List<Tombstone> tombstones = new ArrayList<>();
		for (ClientStorageJsons.InstanceTreeFields.TombstoneFields row : fields.tombstones)
			tombstones.add(new Tombstone(row.modpackId, row.deletedPaths == null ? List.of() : row.deletedPaths));
		SelectionIntent selection = fields.selection == null ? null : fields.selection.toIntent();
		LiveIdentity identity = new LiveIdentity(fields.activeModpackId, fields.contentToken, fields.detached, selection, tombstones, LauncherVersionSwapper.Versions.decode(fields.launcherVersions));
		if (!fields.compactProjection) {
			List<TrackedFile> files = new ArrayList<>();
			for (ClientStorageJsons.InstanceTreeFields.FileFields file : fields.files)
				files.add(new TrackedFile(Root.valueOf(file.root), file.overlayPackId, file.path, file.sha1, file.size));
			return of(identity, files);
		}
		Map<Key, TrackedFile> merged = new HashMap<>();
		Map<String, TrackedFile> baseline = cache != null ? cache.projection(storage, identity) : manifestProjection(storage, identity);
		if (baseline != null) {
			Set<String> removed = fields.removedProjectionPaths == null ? Set.of() : new HashSet<>(fields.removedProjectionPaths);
			for (Map.Entry<String, TrackedFile> entry : baseline.entrySet()) {
				if (!removed.contains(entry.getKey())) merged.put(entry.getValue().key(), entry.getValue());
			}
		}
		for (ClientStorageJsons.InstanceTreeFields.FileFields file : fields.files) {
			TrackedFile tracked = new TrackedFile(Root.valueOf(file.root), file.overlayPackId, file.path, file.sha1, file.size);
			merged.put(tracked.key(), tracked);
		}
		return of(identity, new ArrayList<>(merged.values()));
	}
}
