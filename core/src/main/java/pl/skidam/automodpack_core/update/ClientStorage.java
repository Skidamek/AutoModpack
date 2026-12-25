package pl.skidam.automodpack_core.update;

import static pl.skidam.automodpack_core.storage.StoragePaths.*;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigStore;
import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.group.ClientSelectionStore;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.LegacyGroupSelectionMigration;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.storage.StorageLeftovers;
import pl.skidam.automodpack_core.update.UpdatePlan.NestedCopy;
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
	/** Retained-generation collection claims per pack, owned by {@link ClientGenerationCatalog#retainedClaims}. */
	final Map<String, ClientGenerationCatalog.PackClaims> retainedClaims = new ConcurrentHashMap<>();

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
				return Optional.ofNullable(stateSnapshot().selections().get(ModpackId.requireValid(modpackId)));
			}

			@Override
			public void put(String modpackId, SelectionIntent target) throws IOException {
				ModpackId.requireValid(modpackId);
				stateFiles.mutate(state -> state.selections.put(modpackId, Objects.requireNonNull(target)));
			}

			@Override
			public void remove(String modpackId) throws IOException {
				if (get(modpackId).isPresent()) stateFiles.mutate(state -> state.selections.remove(modpackId));
			}
		});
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
			storage.openPhase();
		} catch (IOException e) {
			throw new IllegalStateException("Cannot initialize client storage for " + storage.gameDirectory, e);
		}
		OPEN_STORAGE.put(canonicalGameDirectory, new WeakReference<>(storage));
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
		return LogicalPath.resolve(gameDirectory, logicalPath);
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

	public Path activePath(String logicalPath) {
		return LogicalPath.resolve(activeDirectory, logicalPath);
	}

	/** The one physical root directory of an update-plan root. */
	public Path root(Root root) {
		return switch (root) {
			case PROJECTION -> activeDirectory;
			case GAME_DIR -> gameDirectory;
			case OVERLAY -> throw new IllegalArgumentException("Overlay rows have no files on disk");
		};
	}

	/** Resolves paths under a root without following links. The game directory is the player's own and may be relocated; app-owned roots must never redirect. */
	public FileTrees.Confinement confinement(Root root) {
		boolean player = root == Root.GAME_DIR;
		return FileTrees.Confinement.under(
				root(root), player ? FileTrees.RootTrust.PLAYER_CONFIGURED : FileTrees.RootTrust.MANAGED,
				player ? playerRedirects() : Set.of());
	}

	/** The one physical file location of a root-relative logical path. */
	public Path rootedPath(Root root, String logicalPath) {
		return switch (root) {
			case GAME_DIR -> gamePath(logicalPath);
			case PROJECTION -> activePath(logicalPath);
			case OVERLAY -> throw new IllegalArgumentException("Overlay rows have no files on disk");
		};
	}

	/**
	 * The two working directories of an older version's projection swap. Nothing writes them any more; they are read
	 * only to roll a journal that version left behind forward, and swept ({@link #settleLegacyDirectories}).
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

	/** The rebuildable runtime guards and generated-copy index. */
	public Path runtimeFile() {
		return gameDirectory.resolve(CLIENT_RUNTIME_FILE).normalize();
	}

	public Path mutationLockFile() {
		return gameDirectory.resolve(CLIENT_MUTATION_LOCK_FILE).normalize();
	}

	public Path applyLockFile() {
		return gameDirectory.resolve(CLIENT_APPLY_LOCK_FILE).normalize();
	}

	/**
	 * Runs one update, offline repair, or timeline restore under the single-flight apply lock. The global lock order is
	 * apply, then mutation, then AppendLog, then object owners, so taking apply while holding only the mutation lock throws.
	 */
	public void apply(ClientStorageMutation.Action action) throws IOException {
		apply(() -> {
			action.run();
			return null;
		});
	}

	public <T> T apply(ClientStorageMutation.Operation<T> operation) throws IOException {
		Path applyLock = applyLockFile();
		if (!ClientStorageMutation.holdsLock(applyLock) && ClientStorageMutation.holdsMutationLock(this)) {
			throw new IllegalStateException(
					"Lock order violation: the apply lock must be acquired before the mutation lock");
		}
		return ClientStorageMutation.run(applyLock, operation);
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
			ActivePointerView state = activePointer();
			return state == null ? "" : state.modpackId();
		} catch (IOException e) {
			throw new IllegalStateException("Cannot read client active state", e);
		}
	}

	public String pendingInstallId() {
		try {
			return stateSnapshot().pendingInstall();
		} catch (IOException e) {
			throw new IllegalStateException("Cannot read client pending install state", e);
		}
	}

	public void writePendingInstall(String modpackId) throws IOException {
		String id = modpackId == null || modpackId.isBlank() ? "" : modpackId;
		if (!id.equals(stateSnapshot().pendingInstall())) stateFiles.mutate(state -> state.pendingInstall = id);
	}

	public void clearPendingInstall() throws IOException {
		writePendingInstall("");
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

	public Path knownSignersFile() {
		return dataLayout.knownSignersFile();
	}

	public Path knownSignersLockFile() {
		return dataLayout.knownSignersLockFile();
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

	/** The durable local generation catalog: one directory per pack of exact retained generation records. */
	public Path generationsDirectory() {
		return gameDirectory.resolve(CLIENT_GENERATIONS_DIR).normalize();
	}

	public Path generationPackDirectory(String modpackId) {
		return generationsDirectory().resolve(ModpackId.requireValid(modpackId)).normalize();
	}

	public Path generationRecordFile(String modpackId, String policySha1) {
		return generationPackDirectory(modpackId).resolve(HashUtils.normalizeSha1(policySha1) + ".json").normalize();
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

	/** The documents of a shared pack that leaves groups out, rewritten each time hosting starts. */
	public Path sharedPackDirectory(String modpackId) {
		return clientDirectory.resolve("shared").resolve(ModpackId.requireValid(modpackId)).normalize();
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

	/** The pack's overlay rows, each answer pointing into CAS; empty when none was persisted. */
	public List<ClientOverlaySnapshot.Row> readOverlayRows(String modpackId) throws IOException {
		return stateSnapshot().overlays().getOrDefault(ModpackId.requireValid(modpackId), List.of());
	}

	/** What each pack merged into the player's config files, keyed by pack and logical path. */
	public Map<String, Map<String, MergeReceipt>> mergeReceipts() throws IOException {
		return stateSnapshot().merges();
	}

	/**
	 * Records and forgets overlay rows of one pack in one state.json mutation: a row replaces the one with its key, and a
	 * removed key forgets its row. A pass that captures many editable paths pays one durable write.
	 */
	public void applyOverlayRows(
			String modpackId,
			Collection<ClientOverlaySnapshot.Row> puts,
			Collection<ClientOverlaySnapshot.Key> removals) throws IOException {
		String pack = ModpackId.requireValid(modpackId);
		if (puts.isEmpty() && removals.isEmpty()) return;
		stateFiles.mutate(state -> {
			Map<ClientOverlaySnapshot.Key, ClientOverlaySnapshot.Row> rows = new TreeMap<>(
					ClientOverlaySnapshot.Key.ORDER);
			for (ClientOverlaySnapshot.Row row : state.overlays.getOrDefault(pack, List.of())) rows.put(row.key(), row);
			Map<ClientOverlaySnapshot.Key, ClientOverlaySnapshot.Row> before = new HashMap<>(rows);
			for (ClientOverlaySnapshot.Key key : removals) rows.remove(key);
			for (ClientOverlaySnapshot.Row row : puts) rows.put(row.key(), row);
			// An unchanged answer set pays no durable write: reconcile runs before every plan.
			if (rows.equals(before)) return;
			if (rows.isEmpty()) state.overlays.remove(pack);
			else state.overlays.put(pack, new ArrayList<>(rows.values()));
		});
	}

	/** The in-game session the next boot settles: what the game launched with and what commits wrote since; none before. */
	public SessionWrites sessionWrites() {
		return stateFiles.readSessionWrites();
	}

	/** Replaces the in-game session record; {@link SessionWrites#NONE} clears it. */
	public void writeSessionWrites(SessionWrites session) throws IOException {
		ClientStorageMutation.run(this, () -> {
			if (!session.equals(stateFiles.readSessionWrites())) stateFiles.writeSessionWrites(session);
		});
	}

	/** Forgets the player's edits to one pack's files and what they turned down in its merged ones. */
	public void forgetPlayerEdits(String modpackId) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		if (!stateSnapshot().overlays().containsKey(normalizedModpackId)
				&& !mergeReceipts().containsKey(normalizedModpackId)) {
			return;
		}
		stateFiles.mutate(state -> {
			state.overlays.remove(normalizedModpackId);
			state.merges.remove(normalizedModpackId);
		});
	}

	public String overlayDigest(String modpackId) throws IOException {
		return ClientOverlaySnapshot.capture(this, modpackId).digest();
	}

	public ClientOverlaySnapshot overlaySnapshot(String modpackId) throws IOException {
		return ClientOverlaySnapshot.capture(this, modpackId);
	}

	/**
	 * One open phase: create the layout, run every one-shot legacy import and migration, adopt the config, and publish
	 * the ownership receipt under one mutation hold, so the timeline receipt snapshot parsed after migration is the one
	 * the publish consumes.
	 */
	private void openPhase() throws IOException {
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
			// The only place a durable migration runs, under the mutation lock: a reader that rewrote state made every
			// unlocked caller a writer, and two processes racing the index dropped each other's entries.
			GeneratedCopyLegacyImport.migrate(this);
			new ClientGenerationCatalog(this).initializeExisting();
			// A dropped instance takes its in-memory copies with it; the reopened one starts from what the files say.
			clientConfig.adoptFromDisk();
		});
		// Republished on every open, not only when missing: another instance sharing this data root collects against
		// it, and a receipt left by an older build or an interrupted path may name too little. Receipt: 94ms for a
		// 200-snapshot timeline over 200 mirror generations (ClientObjectStoreTest), and unchanged bytes skip the write.
		// The receipt scan runs lock-free and acquires only object-owners.lock after its snapshot.
		try {
			ClientStateJournal.warmReceipt(this);
			ClientObjectStore.publishOwnership(this);
		} catch (IOException e) {
			// The receipt is collection bookkeeping: every collection republishes it under the lock first, so a failed
			// publish only makes the next collection refuse to run - it must never cost the game its boot.
			LOGGER.error(
					"Could not publish the client object ownership receipt for {}; content collection stays refused until one publishes: {}",
					gameDirectory, e.getMessage(), e);
		}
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
				ActivePointerView active = activePointer();
				if (!Files.exists(historyJournalFile(modpackId), LinkOption.NOFOLLOW_LINKS) && active != null
						&& modpackId.equals(active.modpackId()) && active.manifest() != null) {
					return active.manifest();
				}
				return generations.newestDocument(modpackId, null).manifest();
			}
		};
	}

	public StateSnapshot stateSnapshot() throws IOException {
		return stateFiles.snapshot();
	}

	public ActivePointerView activePointer() throws IOException {
		return stateFiles.snapshot().active();
	}

	/** The note of the active pack's visit, or null when the active pack is no visit. */
	public PackVisit openVisit() throws IOException {
		return stateSnapshot().openVisit();
	}

	/** Notes the visit the next commit starts; false when {@code modpackId} is where the open visit returns to anyway. */
	public boolean noteVisit(String modpackId) throws IOException {
		PackVisit open = openVisit();
		if (open != null && open.previousModpackId().equals(modpackId)) return false;
		// A visit that is still open passes on what it would have returned to.
		PackVisit next = open == null ? PackVisit.from(activePointer(), modpackId)
				: new PackVisit(
						modpackId, open.previousModpackId(), open.previousContentToken(), open.previousDetached());
		stateFiles.mutate(state -> state.visit = next);
		return true;
	}

	/** Forgets the visit note, so the active pack stays however the player leaves its server. */
	public void forgetVisit() throws IOException {
		if (stateSnapshot().visit() != null) stateFiles.mutate(state -> state.visit = null);
	}

	/** The active state as a fresh mutable DTO copy; internal reads use {@link #activePointer()}. */
	public ClientStorageJsons.ClientGenerationStateFields readActiveState() throws IOException {
		ActivePointerView active = activePointer();
		return active == null ? null : active.toFields();
	}

	public void writeActiveState(ActivePointer pointer) throws IOException {
		stateFiles.mutate(state -> state.writeActive(pointer));
	}

	/** One atomic state commit for an update: the active pointer and cleared pending install land together. */
	public void writeActiveStateClearingPending(ActivePointer pointer) throws IOException {
		stateFiles.mutate(state -> {
			state.pendingInstall = "";
			state.writeActive(pointer);
		});
	}

	/** The generated bundle the active pointer runs, or null when it runs none. */
	public NestedCopy activeBundle() throws IOException {
		ActivePointerView active = activePointer();
		if (active == null || !HashUtils.isSha1(active.bundleSha1())) return null;
		return new NestedCopy(ModpackPathPolicy.generatedBundlePath(), active.bundleSha1(), active.bundleSize());
	}

	public void clearActiveState() throws IOException {
		stateFiles.mutate(MutableClientState::clearActive);
	}

	/**
	 * Clears the active pointer under the state mutation lock and saves that pointer alone as its own JSON evidence
	 * file next to the state file, so every other section stays untouched. Returns the evidence file, or null when no
	 * pointer was active.
	 */
	public Path retireActivePointerForEvidence() throws IOException {
		return stateFiles.retireActivePointerForEvidence();
	}

	/** One atomic state commit for a removal or deactivation: the active pointer and pending install clear together. */
	public void clearActiveStateClearingPending() throws IOException {
		stateFiles.mutate(state -> {
			state.pendingInstall = "";
			state.clearActive();
		});
	}

	public boolean isDetached(String modpackId) throws IOException {
		ActivePointerView active = activePointer();
		return active != null && active.belongsTo(ModpackId.requireValid(modpackId)) && active.detached();
	}

	public void setDetached(String modpackId, boolean detached) throws IOException {
		ActivePointerView active = activePointer();
		if (active == null || !active.belongsTo(ModpackId.requireValid(modpackId)) || active.detached() == detached) {
			return;
		}
		stateFiles.mutate(state -> state.setDetached(modpackId, detached));
	}

	static Path requireDirectoryPath(Path path, String description) {
		return Objects.requireNonNull(path, description).toAbsolutePath().normalize();
	}

	/**
	 * Settles the two directories an older version's swap left behind: a crash between its moves left {@code backup/}
	 * as the only complete projection, which goes back to {@code active/}; otherwise both go.
	 */
	public void settleLegacyDirectories() throws IOException {
		apply(() -> {
			FileTrees.delete(legacyIncomingDirectory());
			Path backup = legacyBackupDirectory();
			if (Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) {
				if (Files.exists(activeDirectory(), LinkOption.NOFOLLOW_LINKS)) FileTrees.delete(backup);
				else FileTrees.moveRecoverableDirectory(backup, activeDirectory());
			}
		});
	}
}
