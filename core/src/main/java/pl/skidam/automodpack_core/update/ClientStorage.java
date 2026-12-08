package pl.skidam.automodpack_core.update;

import static pl.skidam.automodpack_core.storage.StoragePaths.*;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigStore;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.group.ClientSelectionStore;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.LegacyGroupSelectionMigration;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.storage.StorageLeftovers;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The client's storage composition root: open and initialize one instance per game directory, own every path of the
 * layout, run locked mutations, and hold the active pack pointer and the editable overlay state.
 *
 * <p>
 * Every client entry point, including the detached helper, constructs this object from the game directory. The active
 * projection is deliberately a fixed path; content tokens identify immutable generations, not directories exposed to
 * the game.
 * </p>
 */
public final class ClientStorage {
	private static final Logger LOGGER = LogManager.getLogger(ClientStorage.class);

	private static final Map<Path, WeakReference<ClientStorage>> OPEN_STORAGE = new HashMap<>();
	private final DataRootResolver.Location dataLocation;
	private final DataRootResolver.Layout dataLayout;
	private final Path gameDirectory;
	private final Path clientDirectory;
	private final Path objectsDirectory;
	private final Path activeDirectory;
	private final ClientConfigStore clientConfig;
	private final Path fileCacheFile;
	private final Path modCacheFile;
	private final Path platformCacheFile;
	private final ClientStateFiles stateFiles;
	private final ClientSelectionStore selectionStore;

	private ClientStorage(DataRootResolver.Location dataLocation) {
		this.dataLocation = Objects.requireNonNull(dataLocation, "data location");
		this.dataLayout = dataLocation.layout();
		this.gameDirectory = requireDirectoryPath(dataLocation.ownerPath(), "game directory");
		this.clientDirectory = gameDirectory.resolve(CLIENT_DIR).normalize();
		this.objectsDirectory = dataLayout.objectsDirectory();
		this.activeDirectory = gameDirectory.resolve(CLIENT_ACTIVE_DIR).normalize();
		this.clientConfig = new ClientConfigStore(gameDirectory.resolve(CLIENT_CONFIG_FILE).normalize());
		this.fileCacheFile = dataLayout.fileCacheFile();
		this.modCacheFile = dataLayout.modCacheFile();
		this.platformCacheFile = dataLayout.platformCacheFile();
		this.stateFiles = new ClientStateFiles(
				gameDirectory.resolve(CLIENT_STATE_FILE).normalize(),
				gameDirectory.resolve(CLIENT_RUNTIME_FILE).normalize(),
				gameDirectory.resolve(CLIENT_MUTATION_LOCK_FILE).normalize());
		this.selectionStore = new ClientSelectionStore(new ClientSelectionStore.Backing() {
			@Override
			public Optional<SelectionIntent> get(String modpackId) throws IOException {
				return stateFiles.selection(modpackId);
			}

			@Override
			public void put(String modpackId, SelectionIntent target) throws IOException {
				stateFiles.putSelection(modpackId, target);
			}

			@Override
			public void remove(String modpackId) throws IOException {
				stateFiles.removeSelection(modpackId);
			}
		});
		validateLayout();
	}

	public static synchronized ClientStorage open(Path gameDirectory) {
		// The detached helper and unit tests run without a loader environment (null dist); there the check stays silent.
		if (Environment.sideKnown() && !Environment.current().isClient()) {
			throw new IllegalStateException(
					"Client storage belongs to the client role, but this process does not run as a client");
		}
		DataRootResolver.Location dataLocation = DataRootResolver
				.resolve(requireDirectoryPath(gameDirectory, "game directory"));
		Path canonicalGameDirectory = dataLocation.ownerPath();
		WeakReference<ClientStorage> reference = OPEN_STORAGE.get(canonicalGameDirectory);
		ClientStorage existing = reference == null ? null : reference.get();
		if (existing != null) return existing;
		OPEN_STORAGE.entrySet().removeIf(entry -> entry.getValue().get() == null);
		ClientStorage storage = new ClientStorage(dataLocation);
		try {
			storage.initialize();
		} catch (IOException e) {
			throw new IllegalStateException("Cannot initialize client storage for " + storage.gameDirectory, e);
		}
		// A dropped instance takes its in-memory copies with it; the reopened one starts from what the files say.
		storage.clientConfig().adoptFromDisk();
		// Republished on every open, not only when missing: another instance sharing this data root collects against
		// it, and a receipt left by an older build or an interrupted path may name too little. Receipt: 94ms for a
		// 200-snapshot timeline over 200 mirror generations (ClientObjectStoreTest), and unchanged bytes skip the write.
		try {
			ClientObjectStore.publishOwnership(storage);
		} catch (IOException e) {
			// The receipt is collection bookkeeping: every collection republishes it under the lock first, so a failed
			// publish only makes the next collection refuse to run - it must never cost the game its boot.
			LOGGER.error(
					"Could not publish the client object ownership receipt for {}; content collection stays refused until one publishes: {}",
					storage.gameDirectory, e.getMessage(), e);
		}
		OPEN_STORAGE.put(canonicalGameDirectory, new WeakReference<>(storage));
		// The boot gate may need to finish a deferred projection swap before this instance opens; register the shared
		// store now so a deletion restores the seal on the CAS inodes its files were hard-linked to.
		StagedProjection.registerStore(storage.gameDirectory(), storage.objectsDirectory(), storage.identity().files);
		StorageLeftovers.warnAbout(storage.automodpackDirectory(), storage.dataLocation().root());
		return storage;
	}

	/** Test seam: one unit test stands in for several boots of the same game directory. */
	static void forget(Path gameDirectory) throws IOException {
		Path key = requireDirectoryPath(gameDirectory, "game directory").toRealPath();
		synchronized (ClientStorage.class) {
			OPEN_STORAGE.remove(key);
		}
	}

	public Path gameDirectory() {
		return gameDirectory;
	}

	public Path gamePath(String logicalPath) {
		return resolveLogical(gameDirectory, logicalPath);
	}

	public Path automodpackDirectory() {
		return gameDirectory.resolve(AUTOMODPACK_DIR).normalize();
	}

	public Path clientDirectory() {
		return clientDirectory;
	}

	public DataRootResolver.Location dataLocation() {
		return dataLocation;
	}

	/** The process-wide identity caches of this data root; one seam instead of per-call cache handles. */
	public Identity identity() {
		return Identity.of(dataLayout.root());
	}

	public Path objectsDirectory() {
		return objectsDirectory;
	}

	public Path objectFile(String sha1) {
		return DataRootResolver.objectFile(objectsDirectory, sha1);
	}

	public Path activeDirectory() {
		return activeDirectory;
	}

	/** The tree a commit stages, beside the live one so both renames stay on one volume. */
	public Path activeNextDirectory() {
		return gameDirectory.resolve(CLIENT_ACTIVE_NEXT_DIR).normalize();
	}

	/** The previous tree a swap keeps until its second rename lands. */
	public Path activePrevDirectory() {
		return gameDirectory.resolve(CLIENT_ACTIVE_PREV_DIR).normalize();
	}

	/** The completion marker that makes a staged {@code active.next/} trustworthy. */
	public Path activeNextMarkerFile() {
		return gameDirectory.resolve(CLIENT_ACTIVE_NEXT_MARKER_FILE).normalize();
	}

	public Path activePath(String logicalPath) {
		return resolveLogical(activeDirectory, logicalPath);
	}

	/** The one physical root directory of an update-plan root; overlay rows are state refs, so they share one virtual root. */
	public Path root(Root root, String modpackId) {
		return switch (root) {
			case PROJECTION -> activeDirectory;
			case OVERLAY -> clientDirectory.resolve("overlay-state");
			case GAME_DIR -> gameDirectory;
		};
	}

	/** The one physical file location of a root-relative logical path for the given modpack. */
	public Path rootedPath(Root root, String modpackId, String logicalPath) {
		return switch (root) {
			case GAME_DIR -> gamePath(logicalPath);
			case OVERLAY -> root(Root.OVERLAY, modpackId).resolve(LogicalPath.normalize(logicalPath)).normalize();
			case PROJECTION -> activePath(logicalPath);
		};
	}

	/**
	 * The two working directories of an older version's projection swap. Nothing writes them any more; they are read
	 * only to roll a journal that version left behind forward, and swept ({@link PublicationSweep#settleLegacyDirectories}).
	 */
	public Path legacyIncomingDirectory() {
		return gameDirectory.resolve(LEGACY_CLIENT_INCOMING_DIR).normalize();
	}

	public Path legacyBackupDirectory() {
		return gameDirectory.resolve(LEGACY_CLIENT_BACKUP_DIR).normalize();
	}

	public Path recoveredDirectory() {
		return gameDirectory.resolve(RECOVERED_DIR).normalize();
	}

	public Path stagingDirectory() {
		return dataLocation.stagingDirectory();
	}

	public Path stateFile() {
		return gameDirectory.resolve(CLIENT_STATE_FILE).normalize();
	}

	ClientStateFiles stateFiles() {
		return stateFiles;
	}

	public String standardModsFingerprint() {
		return stateFiles.readStandardModsFingerprint();
	}

	public void writeStandardModsFingerprint(String fingerprint) throws IOException {
		stateFiles.writeStandardModsFingerprint(fingerprint);
	}

	public ClientSelectionStore selections() {
		return selectionStore;
	}

	public Path transactionFile() {
		return gameDirectory.resolve(CLIENT_TRANSACTION_FILE).normalize();
	}

	/** The rebuildable runtime guards and generated-copy index; the projection has no marker any more. */
	public Path runtimeFile() {
		return gameDirectory.resolve(CLIENT_RUNTIME_FILE).normalize();
	}

	public Path mutationLockFile() {
		return gameDirectory.resolve(CLIENT_MUTATION_LOCK_FILE).normalize();
	}

	public Path clientConfigFile() {
		return gameDirectory.resolve(CLIENT_CONFIG_FILE).normalize();
	}

	/** The document this instance runs on: the only door to reading or changing the client config. */
	public ClientConfigStore clientConfig() {
		return clientConfig;
	}

	public static ClientStorage current() {
		return open(GameDirectory.current());
	}

	public String activeModpackId() {
		try {
			ClientStorageJsons.ClientGenerationStateFields state = readActiveState();
			return state == null || state.modpackId == null ? "" : state.modpackId;
		} catch (IOException e) {
			throw new IllegalStateException("Cannot read client active state", e);
		}
	}

	public String pendingInstallId() {
		try {
			String id = stateFiles.read().pendingInstall;
			return id == null ? "" : id;
		} catch (IOException e) {
			throw new IllegalStateException("Cannot read client pending install state", e);
		}
	}

	public void writePendingInstall(String modpackId) throws IOException {
		if (modpackId == null || modpackId.isBlank()) {
			clearPendingInstall();
			return;
		}
		stateFiles.update(fields -> fields.pendingInstall = modpackId);
	}

	public void clearPendingInstall() throws IOException {
		if (pendingInstallId().isBlank()) return;
		stateFiles.update(fields -> fields.pendingInstall = "");
	}

	public Path fileCacheFile() {
		return fileCacheFile;
	}

	public Path modCacheFile() {
		return modCacheFile;
	}

	public Path platformCacheFile() {
		return platformCacheFile;
	}

	public Path packsDirectory() {
		return dataLayout.packsDirectory();
	}

	public Path knownHostsFile() {
		return dataLayout.knownHostsFile();
	}

	public Path knownHostsLockFile() {
		return dataLayout.knownHostsLockFile();
	}

	public Path modpackContentTempFile() {
		return dataLocation.stagingDirectory().resolve("incoming-manifest.json.temp").normalize();
	}

	public Path historyDirectory() {
		return gameDirectory.resolve(CLIENT_HISTORY_DIR).normalize();
	}

	/** The instance timeline journal: one small line per snapshot. */
	public Path stateHistoryJournalFile() {
		return gameDirectory.resolve(CLIENT_STATE_HISTORY_DIR).resolve("journal.jsonl").normalize();
	}

	public Path stateHistoryTreesDirectory() {
		return gameDirectory.resolve(CLIENT_STATE_HISTORY_DIR).resolve("trees").normalize();
	}

	public Path stateHistoryTreeFile(String sha1) {
		return stateHistoryTreesDirectory().resolve(HashUtils.normalizeSha1(sha1)).normalize();
	}

	public Path historyPackDirectory(String modpackId) {
		return historyDirectory().resolve(ModpackId.requireValid(modpackId)).normalize();
	}

	/** The per-pack replica of the server journal file; a pure server artifact the client only swaps atomically. */
	public Path historyJournalFile(String modpackId) {
		return historyPackDirectory(modpackId).resolve(SERVER_JOURNAL_FILE.getFileName().toString()).normalize();
	}

	/** The per-pack replica of the server head document; like the journal mirror, a pure server artifact the client only swaps atomically. */
	public Path historyHeadFile(String modpackId) {
		return historyPackDirectory(modpackId).resolve("head.json").normalize();
	}

	public Path journalTempFile() {
		return dataLocation.stagingDirectory().resolve("incoming-journal.jsonl.temp").normalize();
	}

	public Path bootstrapFile() {
		return gameDirectory.resolve(BOOTSTRAP_FILE).normalize();
	}

	public Path modsDirectory() {
		return gamePath(ModpackPathPolicy.MODS_ROOT);
	}

	/**
	 * The directories the player configures that may themselves be a junction or symbolic link because they were
	 * relocated. Only the directory itself is trusted; every entry inside it is still checked on its own.
	 */
	public Set<Path> playerRedirects() {
		return Set.of(modsDirectory());
	}

	public Path connectionFile(String modpackId) {
		return packsDirectory().resolve(ModpackId.requireValid(modpackId)).resolve("connection.json").normalize();
	}

	public Path connectionLockFile(String modpackId) {
		return connectionFile(modpackId).resolveSibling("connection.json.lock");
	}

	/** The pack's overlay refs, each pointing into CAS; empty when none was persisted. */
	public Map<String, ClientStorageJsons.ClientFileRefFields> readOverlayFiles(String modpackId) throws IOException {
		return Map.copyOf(stateFiles.read().overlayFiles.getOrDefault(ModpackId.requireValid(modpackId), Map.of()));
	}

	/** Records one overlay ref and clears the matching tombstone, in one state.json write. */
	public void writeOverlayFile(String modpackId, String logicalPath, String sha1, long size) throws IOException {
		ClientStorageJsons.ClientFileRefFields ref = new ClientStorageJsons.ClientFileRefFields();
		ref.sha1 = sha1;
		ref.size = size;
		applyOverlayChanges(modpackId, Map.of(logicalPath, ref), Set.of());
	}

	/** Forgets one overlay ref and its tombstone; a no-op when neither exists. */
	public void removeOverlayFile(String modpackId, String logicalPath) throws IOException {
		applyOverlayChanges(modpackId, Map.of(), Set.of(logicalPath));
	}

	/**
	 * Applies a whole batch of overlay rows in one state.json mutation: every ref of the batch is recorded and every
	 * tombstone cleared together, so a commit that changes many editable paths pays one durable write instead of one per
	 * file.
	 */
	public void applyOverlayChanges(
			String modpackId,
			Map<String, ClientStorageJsons.ClientFileRefFields> writes,
			Set<String> removals) throws IOException {
		String pack = ModpackId.requireValid(modpackId);
		Map<String, ClientStorageJsons.ClientFileRefFields> refs = new LinkedHashMap<>();
		for (var entry : writes.entrySet()) {
			String path = requireLogicalPath(entry.getKey());
			ClientStorageJsons.ClientFileRefFields ref = entry.getValue();
			if (ref == null || !HashUtils.isSha1(ref.sha1) || ref.size < 0) {
				throw new IllegalArgumentException("Overlay file reference is invalid: " + path);
			}
			ClientStorageJsons.ClientFileRefFields copy = new ClientStorageJsons.ClientFileRefFields();
			copy.sha1 = HashUtils.normalizeSha1(ref.sha1);
			copy.size = ref.size;
			refs.put(path, copy);
		}
		TreeSet<String> canonicalRemovals = new TreeSet<>();
		for (String path : removals) canonicalRemovals.add(requireLogicalPath(path));
		if (refs.isEmpty() && canonicalRemovals.isEmpty()) return;
		stateFiles.update(fields -> {
			if (!canonicalRemovals.isEmpty()) {
				Map<String, ClientStorageJsons.ClientFileRefFields> files = fields.overlayFiles.get(pack);
				if (files != null) {
					files.keySet().removeAll(canonicalRemovals);
					if (files.isEmpty()) fields.overlayFiles.remove(pack);
				}
				for (String path : canonicalRemovals) removeTombstone(fields, pack, path);
			}
			if (!refs.isEmpty()) {
				fields.overlayFiles.computeIfAbsent(pack, ignored -> new LinkedHashMap<>()).putAll(refs);
				for (String path : refs.keySet()) removeTombstone(fields, pack, path);
			}
		});
	}

	/** Replaces a pack's whole ref set with the regular files of {@code files}, in one state.json write. */
	public void replaceOverlayFiles(String modpackId, Map<String, UpdatePlan.FileState> files) throws IOException {
		String pack = ModpackId.requireValid(modpackId);
		Map<String, ClientStorageJsons.ClientFileRefFields> refs = new LinkedHashMap<>();
		for (var entry : new TreeMap<>(files).entrySet()) {
			UpdatePlan.FileState state = entry.getValue();
			if (state == null || !state.regularFile()) continue;
			ClientStorageJsons.ClientFileRefFields ref = new ClientStorageJsons.ClientFileRefFields();
			ref.sha1 = HashUtils.normalizeSha1(state.sha1());
			ref.size = state.size();
			refs.put(requireLogicalPath(entry.getKey()), ref);
		}
		if (sameRefs(readOverlayFiles(pack), refs)) return;
		stateFiles.update(fields -> {
			if (refs.isEmpty()) fields.overlayFiles.remove(pack);
			else fields.overlayFiles.put(pack, refs);
		});
	}

	private static boolean sameRefs(
			Map<String, ClientStorageJsons.ClientFileRefFields> left,
			Map<String, ClientStorageJsons.ClientFileRefFields> right) {
		if (!left.keySet().equals(right.keySet())) return false;
		for (var entry : left.entrySet()) {
			ClientStorageJsons.ClientFileRefFields a = entry.getValue();
			ClientStorageJsons.ClientFileRefFields b = right.get(entry.getKey());
			if (b == null || !a.sha1.equals(b.sha1) || a.size != b.size) return false;
		}
		return true;
	}

	private static void removeTombstone(ClientStorageJsons.ClientStateFields fields, String pack, String path) {
		List<String> deleted = fields.overlayTombstones.get(pack);
		if (deleted == null || !deleted.contains(path)) return;
		List<String> remaining = deleted.stream().filter(value -> !value.equals(path)).toList();
		if (remaining.isEmpty()) fields.overlayTombstones.remove(pack);
		else fields.overlayTombstones.put(pack, remaining);
	}

	/** The pack's overlay tombstones, or an empty overlay state when none was persisted. Unusable content fails this boot in place so deleted overlay files cannot silently return. */
	public ClientStorageJsons.ClientOverlayFields readOverlayState(String modpackId) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		List<String> deleted = stateFiles.read().overlayTombstones.getOrDefault(normalizedModpackId, List.of());
		ClientStorageJsons.ClientOverlayFields fields = new ClientStorageJsons.ClientOverlayFields();
		fields.modpackId = normalizedModpackId;
		fields.deletedPaths = List.copyOf(deleted);
		return fields;
	}

	public void writeOverlayState(String modpackId, Set<String> deletedPaths) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		TreeSet<String> canonical = new TreeSet<>();
		for (String path : deletedPaths) canonical.add(requireLogicalPath(path));
		ClientStorageJsons.ClientOverlayFields current = readOverlayState(normalizedModpackId);
		if (current.deletedPaths.equals(List.copyOf(canonical))) return;
		stateFiles.update(fields -> {
			if (canonical.isEmpty()) fields.overlayTombstones.remove(normalizedModpackId);
			else fields.overlayTombstones.put(normalizedModpackId, List.copyOf(canonical));
		});
	}

	public void clearOverlay(String modpackId) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		if (!stateFiles.read().overlayFiles.containsKey(normalizedModpackId)
				&& !stateFiles.read().overlayTombstones.containsKey(normalizedModpackId)) {
			return;
		}
		stateFiles.update(fields -> {
			fields.overlayFiles.remove(normalizedModpackId);
			fields.overlayTombstones.remove(normalizedModpackId);
		});
	}

	public String overlayDigest(String modpackId) throws IOException {
		return ClientOverlaySnapshot.capture(this, modpackId).digest();
	}

	public ClientOverlaySnapshot overlaySnapshot(String modpackId) throws IOException {
		return ClientOverlaySnapshot.capture(this, modpackId);
	}

	/** Creates the complete client storage layout during application bootstrap, and imports legacy rc.1-rc.7 layouts once. */
	private void initialize() throws IOException {
		FileTrees.createManagedDirectory(clientDirectory, "client state root");
		FileTrees.createManagedDirectory(objectsDirectory, "client object store");
		FileTrees.createManagedDirectory(packsDirectory(), "shared pack state");
		FileTrees.createManagedDirectory(stagingDirectory(), "client download staging");
		FileTrees.createManagedDirectory(historyDirectory(), "client journal mirrors");
		FileTrees.createManagedDirectory(
				gameDirectory.resolve(CLIENT_STATE_HISTORY_DIR).normalize(), "client state history");
		ClientStorageMutation.run(this, () -> {
			ClientStateLegacyImport.repairJournal(this);
			ClientStateLegacyImport.state(stateFiles, this);
			ClientStateLegacyImport.runtime(stateFiles, this);
			ClientStateJournal.migrateRc7(this);
			return null;
		});
		// The only place a durable migration runs, under the mutation lock: a reader that rewrote state made every
		// unlocked caller a writer, and two processes racing the index dropped each other's entries.
		GeneratedCopyLegacyImport.migrate(this);
	}

	/**
	 * The generation catalogues the rc.7 read migrations answer from: the generation a document names, else the pack's
	 * newest. One definition, because the active pointer and every legacy instance tree ask the same question.
	 */
	LegacyGroupSelectionMigration.PolicyLookup rc7Policies() {
		ClientGenerationStore generations = new ClientGenerationStore(this);
		return new LegacyGroupSelectionMigration.PolicyLookup() {
			@Override
			public GroupManifest generation(String modpackId, String contentToken) throws IOException {
				return new PackMirror(ClientStorage.this).manifestForGeneration(modpackId, contentToken);
			}

			@Override
			public GroupManifest latest(String modpackId) throws IOException {
				ClientStorageJsons.ClientGenerationStateFields active = readActiveState();
				if (!Files.exists(historyJournalFile(modpackId), LinkOption.NOFOLLOW_LINKS) && active != null
						&& modpackId.equals(active.modpackId) && active.manifest != null) {
					return GroupManifestValidator.validate(active.manifest);
				}
				return generations.newestDocument(modpackId, null).manifest();
			}
		};
	}

	public ClientStorageJsons.ClientGenerationStateFields readActiveState() throws IOException {
		return stateFiles.readActive();
	}

	public void writeActiveState(ActivePointer pointer) throws IOException {
		stateFiles.writeActive(pointer);
	}

	/** The generated bundle the active pointer runs, or null when it runs none. */
	public UpdatePlan.NestedCopy activeBundle() throws IOException {
		ClientStorageJsons.ClientGenerationStateFields active = readActiveState();
		if (active == null || !HashUtils.isSha1(active.bundleSha1)) return null;
		return new UpdatePlan.NestedCopy(ModpackPathPolicy.generatedBundlePath(), active.bundleSha1, active.bundleSize);
	}

	public void clearActiveState() throws IOException {
		stateFiles.clearActive();
	}

	public boolean isDetached(String modpackId) throws IOException {
		return stateFiles.isDetached(modpackId);
	}

	public void setDetached(String modpackId, boolean detached) throws IOException {
		stateFiles.setDetached(modpackId, detached);
	}

	private void validateLayout() {
		validateWithin(gameDirectory, automodpackDirectory());
		validateWithin(
				automodpackDirectory(), clientDirectory, clientConfigFile(), bootstrapFile(),
				gameDirectory.resolve(RECOVERED_DIR));
		validateWithin(
				clientDirectory, activeDirectory, activeNextDirectory(), activePrevDirectory(), activeNextMarkerFile(),
				legacyIncomingDirectory(), legacyBackupDirectory(), historyDirectory(),
				gameDirectory.resolve(CLIENT_STATE_HISTORY_DIR).normalize(), stateFile(), runtimeFile(),
				transactionFile(), mutationLockFile());
		validateWithin(
				dataLocation.root(), objectsDirectory, fileCacheFile, modCacheFile, platformCacheFile, packsDirectory(),
				stagingDirectory(), modpackContentTempFile(), journalTempFile(), knownHostsFile(),
				knownHostsLockFile());
	}

	private static void validateWithin(Path parent, Path... children) {
		for (Path child : children) {
			if (!child.startsWith(parent)) {
				throw new IllegalArgumentException("Client storage path escaped " + parent + ": " + child);
			}
		}
	}

	static Path requireDirectoryPath(Path path, String description) {
		return Objects.requireNonNull(path, description).toAbsolutePath().normalize();
	}

	private static Path resolveLogical(Path root, String logicalPath) {
		return LogicalPath.resolve(root, logicalPath);
	}

	private static String requireLogicalPath(String value) {
		return LogicalPath.requireCanonical(value);
	}
}
