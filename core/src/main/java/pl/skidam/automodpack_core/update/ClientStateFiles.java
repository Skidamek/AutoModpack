package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonParseException;

import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.SelectionJsons;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Owns the two durable client documents and the one lock both are written under:
 * {@code automodpack/client/state.json} holds all unique client state (active pack pointer with its generated bundle,
 * group selections, relay consents, pending install, editable overlay rows, and compaction receipts), and
 * {@code automodpack/client/runtime.json} holds rebuildable runtime state (loop guards and the standard-mods
 * fingerprint). Every runtime section is rebuilt or advisory, so a missing or unusable document reads as empty and a
 * guard write may replace it.
 */
public final class ClientStateFiles {
	private static final Logger LOGGER = LogManager.getLogger(ClientStateFiles.class);
	private static final String ACTIVE_POINTER_EVIDENCE_INFIX = ".active-pointer-";

	private final Path stateFile;
	private final Path runtimeFile;
	private final Path mutationLockFile;
	private final Durable.Unique<ClientStorageJsons.ClientStateFields> stateDocument;
	private volatile Cached cached;

	private record Cached(FileCache.FileFingerprint fingerprint, StateSnapshot snapshot) {}

	public ClientStateFiles(Path stateFile, Path runtimeFile, Path mutationLockFile) {
		this.stateFile = Objects.requireNonNull(stateFile, "state file").toAbsolutePath().normalize();
		this.runtimeFile = Objects.requireNonNull(runtimeFile, "runtime file").toAbsolutePath().normalize();
		this.mutationLockFile = Objects.requireNonNull(mutationLockFile, "mutation lock file")
				.toAbsolutePath()
				.normalize();
		this.stateDocument = stateDocument(
				this.stateFile, Durable.Options.defaults().withLockPath(this.mutationLockFile));
	}

	Path stateFile() {
		return stateFile;
	}

	/** Compatibility view: a fresh mutable DTO copy of the full state. */
	ClientStorageJsons.ClientStateFields read() throws IOException {
		return toLegacyFields(snapshot());
	}

	/** Compatibility view: a fresh mutable DTO copy of the active state. */
	ClientStorageJsons.ClientGenerationStateFields readActive() throws IOException {
		ActiveState active = activeState();
		return active == null ? null : toLegacyActive(active);
	}

	ActiveState activeState() throws IOException {
		return snapshot().active();
	}

	public ActivePointerView activePointer() throws IOException {
		return snapshot().activePointer();
	}

	public StateSnapshot snapshot() throws IOException {
		FileCache.StatSnapshot stats;
		try {
			stats = FileCache.statSnapshot(stateFile);
		} catch (NoSuchFileException missing) {
			cached = null;
			return emptySnapshot();
		}
		FileCache.FileFingerprint fingerprint = stats.fingerprint();
		if (!stats.isTrackedRegularFile() || fingerprint.fileKey() == null || fingerprint.fileKey().isEmpty()) {
			return readSnapshotFromDisk(revisionOf(fingerprint));
		}
		Cached hit = cached;
		if (hit != null && hit.fingerprint.equals(fingerprint)) return hit.snapshot;
		ClientStorageJsons.ClientStateFields fields = stateDocument.readUnlocked()
				.orElseGet(ClientStateFiles::emptyFields);
		StateSnapshot snapshot = toSnapshot(fields, revisionOf(fingerprint));
		cached = new Cached(fingerprint, snapshot);
		return snapshot;
	}

	private StateSnapshot readSnapshotFromDisk(long revision) throws IOException {
		return toSnapshot(stateDocument.readUnlocked().orElseGet(ClientStateFiles::emptyFields), revision);
	}

	long revision() throws IOException {
		return snapshot().revision();
	}

	boolean isRelayed(String modpackId) throws IOException {
		return snapshot().relayedPacks().contains(ModpackId.requireValid(modpackId));
	}

	String pendingInstall() throws IOException {
		return snapshot().pendingInstall();
	}

	List<ClientOverlaySnapshot.Row> overlayRows(String modpackId) throws IOException {
		return snapshot().overlays().getOrDefault(ModpackId.requireValid(modpackId), List.of());
	}

	Map<String, MergeReceipt> mergeReceipts(String modpackId) throws IOException {
		return snapshot().merges().getOrDefault(ModpackId.requireValid(modpackId), Map.of());
	}

	Set<String> overlayPackIds() throws IOException {
		return snapshot().overlays().keySet();
	}

	Optional<StateCompactionReceipt> compactionReceipt(String modpackId) throws IOException {
		return Optional.ofNullable(snapshot().compactionReceipts().get(ModpackId.requireValid(modpackId)));
	}

	/**
	 * One read-modify-write under the mutation lock: every section shares this file, so an unlocked writer of one
	 * section (a selection saved from the UI) would otherwise drop a concurrent write of another (the active pointer).
	 */
	public <T> T mutate(Function<MutableClientState, T> edit) throws IOException {
		Objects.requireNonNull(edit, "state edit");
		return ClientStorageMutation.run(mutationLockFile, () -> {
			StateSnapshot current = snapshot();
			MutableClientState state = mutableFromSnapshot(current);
			T result = edit.apply(state);
			normalizeMutable(state);
			if (isEmptyState(state)) {
				Files.deleteIfExists(stateFile);
				cached = null;
				return result;
			}
			ClientStorageJsons.ClientStateFields next = toStateFields(state);
			validatedState(next);
			if (ConfigTools.COMPACT.toJson(next).equals(ConfigTools.COMPACT.toJson(toLegacyFields(current)))) {
				return result;
			}
			stateDocument.writeUnlocked(next);
			FileCache.FileFingerprint fingerprint = fingerprintOrNull(stateFile);
			cached = fingerprint == null ? null : new Cached(fingerprint, toSnapshot(next, revisionOf(fingerprint)));
			return result;
		});
	}

	void writeActive(ActivePointer pointer) throws IOException {
		mutate(state -> {
			state.writeActive(pointer);
			return null;
		});
	}

	/** One atomic state commit for an update or removal: the active pointer and pending install land together. */
	void writeActiveAndClearPending(ActivePointer pointer) throws IOException {
		mutate(state -> {
			state.pendingInstall = "";
			if (pointer != null) state.writeActive(pointer);
			else state.clearActive();
			return null;
		});
	}

	void clearActive() throws IOException {
		mutate(state -> {
			state.clearActive();
			return null;
		});
	}

	/**
	 * Clears the active pointer under the mutation lock and writes the pointer it retired as its own JSON document
	 * next to the state file, so evidence of the pointer survives while every other section stays untouched. Returns
	 * the evidence file, or null when no pointer was active.
	 */
	Path retireActivePointerForEvidence() throws IOException {
		return ClientStorageMutation.run(mutationLockFile, () -> {
			ClientStorageJsons.ClientStateFields current = read();
			if (current.active == null) return null;
			Path file = stateFile.resolveSibling(
					stateFile.getFileName() + ACTIVE_POINTER_EVIDENCE_INFIX + UUID.randomUUID() + ".json");
			byte[] pointer = ConfigTools.GSON.toJson(current.active).getBytes(StandardCharsets.UTF_8);
			DurableFiles.writeAtomic(file, pointer);
			mutate(state -> {
				state.clearActive();
				return null;
			});
			return file;
		});
	}

	void clearActiveAndPending() throws IOException {
		writeActiveAndClearPending(null);
	}

	/** Attaches a bundle a legacy record named to the pointer that already names the same generation. */
	void attachBundle(String modpackId, String contentToken, String bundleSha1, long bundleSize) throws IOException {
		String pack = ModpackId.requireValid(modpackId);
		String token = HashUtils.requireDigest(contentToken, "generation ID");
		String hash = HashUtils.normalizeSha1(bundleSha1);
		if (bundleSize < 0) throw new IllegalArgumentException("Generated bundle size is invalid");
		mutate(state -> {
			state.attachBundle(pack, token, hash, bundleSize);
			return null;
		});
	}

	Optional<SelectionIntent> selection(String modpackId) throws IOException {
		ModpackId.requireValid(modpackId);
		return Optional.ofNullable(snapshot().selections().get(modpackId));
	}

	void putSelection(String modpackId, SelectionIntent target) throws IOException {
		ModpackId.requireValid(modpackId);
		Objects.requireNonNull(target);
		mutate(state -> {
			state.selections.put(modpackId, target);
			return null;
		});
	}

	void removeSelection(String modpackId) throws IOException {
		ModpackId.requireValid(modpackId);
		if (!snapshot().selections().containsKey(modpackId)) return;
		mutate(state -> {
			state.selections.remove(modpackId);
			return null;
		});
	}

	void writePendingInstall(String modpackId) throws IOException {
		mutate(state -> {
			state.pendingInstall = modpackId;
			return null;
		});
	}

	void clearPendingInstall() throws IOException {
		if (pendingInstall().isBlank()) return;
		mutate(state -> {
			state.pendingInstall = "";
			return null;
		});
	}

	void putRelayed(String modpackId, boolean relayed) throws IOException {
		String id = ModpackId.requireValid(modpackId);
		if (isRelayed(id) == relayed) return;
		mutate(state -> {
			if (relayed) state.relayedPacks.add(id);
			else state.relayedPacks.remove(id);
			return null;
		});
	}

	/** Whether the active pack runs detached: local sovereignty over server enforcement. Packs without the pointer never are. */
	boolean isDetached(String modpackId) throws IOException {
		ActivePointerView active = activePointer();
		return active != null && active.modpackId().equals(ModpackId.requireValid(modpackId)) && active.detached();
	}

	/** Sets the detachment flag; a no-op for packs without the pointer, since the flag lives there. */
	void setDetached(String modpackId, boolean detached) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		ActivePointerView active = activePointer();
		if (active == null || !active.modpackId().equals(normalizedModpackId) || active.detached() == detached) return;
		mutate(state -> {
			state.setDetached(normalizedModpackId, detached);
			return null;
		});
	}

	/** Reads the active pack pointer directly for pre-preload loader gates, falling back to legacy active-state.json before first migration. */
	static ClientStorageJsons.ClientGenerationStateFields readActiveForBootGate(Path gameDirectory) throws IOException {
		Path stateFile = gameDirectory.resolve(StoragePaths.CLIENT_STATE_FILE).normalize();
		if (Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
			ClientStorageJsons.ClientStateFields state = stateDocument(stateFile, Durable.Options.defaults())
					.readUnlocked()
					.orElse(null);
			return state == null ? null : state.active;
		}
		Path legacy = gameDirectory.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE).normalize();
		return Durable
				.unique(
						legacy, ClientStorageJsons.ClientGenerationStateFields.class, "Client active state",
						ClientStateFiles::validatedActive)
				.readUnlocked()
				.orElse(null);
	}

	private static Durable.Unique<ClientStorageJsons.ClientStateFields> stateDocument(
			Path stateFile,
			Durable.Options options) {
		return Durable.unique(
				stateFile, ClientStorageJsons.ClientStateFields.class, "Client state", ClientStateFiles::validatedState,
				options);
	}

	private static FileCache.FileFingerprint fingerprintOrNull(Path file) throws IOException {
		try {
			FileCache.StatSnapshot snapshot = FileCache.statSnapshot(file);
			if (!snapshot.isTrackedRegularFile()) return null;
			return snapshot.fingerprint();
		} catch (NoSuchFileException missing) {
			return null;
		}
	}

	private static StateSnapshot emptySnapshot() {
		return new StateSnapshot(0L, null, Map.of(), Set.of(), "", Map.of(), Map.of());
	}

	private static long revisionOf(FileCache.FileFingerprint fingerprint) {
		if (fingerprint == null) return 0L;
		return Objects.hash(
				fingerprint.lastModifiedNanos(), fingerprint.creationTimeNanos(), fingerprint.changeTimeNanos(),
				fingerprint.size(), fingerprint.fileKey());
	}

	private static ClientStorageJsons.ClientStateFields emptyFields() {
		return new ClientStorageJsons.ClientStateFields();
	}

	private static StateSnapshot toSnapshot(ClientStorageJsons.ClientStateFields fields, long revision) {
		Map<String, SelectionIntent> selections = new TreeMap<>();
		for (var entry : fields.selections.entrySet()) {
			selections.put(entry.getKey(), entry.getValue().toIntent());
		}
		Set<String> relayed = new TreeSet<>(fields.relayedPacks);
		Map<String, List<ClientOverlaySnapshot.Row>> overlays = new TreeMap<>();
		for (var pack : fields.overlays.entrySet()) {
			List<ClientOverlaySnapshot.Row> rows = new ArrayList<>(pack.getValue().size());
			for (ClientStorageJsons.OverlayRowFields row : pack.getValue()) rows.add(row(row));
			overlays.put(pack.getKey(), List.copyOf(rows));
		}
		Map<String, Map<String, MergeReceipt>> merges = new TreeMap<>();
		if (fields.merges != null) {
			for (var pack : fields.merges.entrySet()) {
				Map<String, MergeReceipt> paths = new TreeMap<>();
				for (var pathEntry : pack.getValue().entrySet()) {
					if (pathEntry.getValue() != null) paths.put(pathEntry.getKey(), pathEntry.getValue().copy());
				}
				if (!paths.isEmpty()) merges.put(pack.getKey(), paths);
			}
		}
		Map<String, StateCompactionReceipt> receipts = new TreeMap<>();
		for (var entry : fields.compactionReceipts.entrySet()) {
			receipts.put(entry.getKey(), receipt(entry.getValue()));
		}
		ActiveState active = fields.active == null ? null : activeStateFromLegacy(fields.active);
		return new StateSnapshot(
				revision, active, selections, relayed, fields.pendingInstall, overlays, merges, receipts);
	}

	private static MutableClientState mutableFromSnapshot(StateSnapshot snapshot) {
		MutableClientState mutable = new MutableClientState();
		mutable.selections = new TreeMap<>(snapshot.selections());
		mutable.relayedPacks = new TreeSet<>(snapshot.relayedPacks());
		mutable.pendingInstall = snapshot.pendingInstall();
		for (var pack : snapshot.overlays().entrySet()) {
			mutable.overlays.put(pack.getKey(), new ArrayList<>(pack.getValue()));
		}
		for (var pack : snapshot.merges().entrySet()) {
			Map<String, MergeReceipt> paths = new TreeMap<>();
			for (var pathEntry : pack.getValue().entrySet()) {
				paths.put(pathEntry.getKey(), pathEntry.getValue().copy());
			}
			mutable.merges.put(pack.getKey(), paths);
		}
		mutable.compactionReceipts = new TreeMap<>(snapshot.compactionReceipts());
		ActiveState active = snapshot.active();
		if (active != null) {
			ActivePointerView pointer = active.pointer();
			MutableClientState.Active next = new MutableClientState.Active();
			next.modpackId = pointer.modpackId();
			next.contentToken = pointer.contentToken();
			next.status = pointer.status();
			next.manifestSha1 = pointer.manifestSha1();
			next.createdAt = pointer.createdAt();
			next.selection = pointer.selection();
			next.bundleSha1 = pointer.bundleSha1();
			next.bundleSize = pointer.bundleSize();
			next.detached = pointer.detached();
			next.manifest = active.manifest();
			next.ownershipLedger = active.ownershipLedger();
			mutable.active = next;
		}
		return mutable;
	}

	private static ClientStorageJsons.ClientStateFields toStateFields(MutableClientState state) {
		ClientStorageJsons.ClientStateFields fields = new ClientStorageJsons.ClientStateFields();
		fields.schemaVersion = 1;
		if (state.active != null) {
			ClientStorageJsons.ClientGenerationStateFields active = new ClientStorageJsons.ClientGenerationStateFields();
			active.modpackId = state.active.modpackId;
			active.contentToken = state.active.contentToken;
			active.status = state.active.status;
			active.manifestSha1 = state.active.manifestSha1 == null ? "" : state.active.manifestSha1;
			active.createdAt = state.active.createdAt == null ? "" : state.active.createdAt;
			active.selection = state.active.selection == null ? null
					: SelectionJsons.SelectionFields.from(state.active.selection);
			active.bundleSha1 = state.active.bundleSha1 == null ? "" : state.active.bundleSha1;
			active.bundleSize = state.active.bundleSize;
			active.detached = state.active.detached;
			active.manifest = state.active.manifest == null ? null : state.active.manifest.toFields();
			active.ownershipLedger = state.active.ownershipLedger.toFields();
			fields.active = active;
		}
		for (var entry : state.selections.entrySet()) {
			fields.selections.put(entry.getKey(), SelectionJsons.SelectionFields.from(entry.getValue()));
		}
		fields.relayedPacks = new TreeSet<>(state.relayedPacks);
		fields.pendingInstall = state.pendingInstall == null ? "" : state.pendingInstall;
		for (var pack : state.overlays.entrySet()) {
			List<ClientStorageJsons.OverlayRowFields> rows = new ArrayList<>(pack.getValue().size());
			for (ClientOverlaySnapshot.Row row : pack.getValue()) rows.add(fields(row));
			fields.overlays.put(pack.getKey(), rows);
		}
		Map<String, Map<String, MergeReceipt>> serializedMerges = new LinkedHashMap<>();
		for (var pack : state.merges.entrySet()) {
			Map<String, MergeReceipt> paths = new LinkedHashMap<>();
			for (var pathEntry : pack.getValue().entrySet()) {
				if (pathEntry.getValue() != null) paths.put(pathEntry.getKey(), pathEntry.getValue().copy());
			}
			if (!paths.isEmpty()) serializedMerges.put(pack.getKey(), paths);
		}
		fields.merges = serializedMerges.isEmpty() ? null : serializedMerges;
		for (var entry : state.compactionReceipts.entrySet()) {
			fields.compactionReceipts.put(entry.getKey(), fields(entry.getValue()));
		}
		return fields;
	}

	private static void normalizeMutable(MutableClientState state) {
		Map<String, SelectionIntent> selections = new TreeMap<>();
		for (var entry : state.selections.entrySet()) {
			String id = ModpackId.requireValid(entry.getKey());
			if (entry.getValue() == null) throw new IllegalArgumentException("Selection entry for " + id + " is null");
			selections.put(id, validatedSelection(entry.getValue()));
		}
		state.selections = selections;

		Set<String> relayed = new TreeSet<>();
		for (String id : state.relayedPacks) relayed.add(ModpackId.requireValid(id));
		state.relayedPacks = relayed;
		state.pendingInstall = state.pendingInstall == null ? "" : state.pendingInstall;

		Map<String, List<ClientOverlaySnapshot.Row>> overlays = new TreeMap<>();
		for (var pack : new TreeMap<>(state.overlays).entrySet()) {
			String id = ModpackId.requireValid(pack.getKey());
			if (pack.getValue() == null) throw new IllegalArgumentException("Overlay of " + id + " is null");
			Map<ClientOverlaySnapshot.Key, ClientOverlaySnapshot.Row> rows = new TreeMap<>(
					ClientOverlaySnapshot.Key.ORDER);
			for (ClientOverlaySnapshot.Row row : pack.getValue()) {
				if (row == null) throw new IllegalArgumentException("Overlay row is null");
				rows.put(row.key(), row);
			}
			if (!rows.isEmpty()) overlays.put(id, List.copyOf(rows.values()));
		}
		state.overlays = overlays;

		Map<String, Map<String, MergeReceipt>> merges = new TreeMap<>();
		for (var pack : new TreeMap<>(state.merges).entrySet()) {
			String id = ModpackId.requireValid(pack.getKey());
			if (pack.getValue() == null) throw new IllegalArgumentException("Merges of " + id + " is null");
			Map<String, MergeReceipt> paths = new TreeMap<>();
			for (var pathEntry : new TreeMap<>(pack.getValue()).entrySet()) {
				if (pathEntry.getValue() != null && !pathEntry.getValue().isEmpty()) {
					paths.put(pathEntry.getKey(), pathEntry.getValue().copy());
				}
			}
			if (!paths.isEmpty()) merges.put(id, paths);
		}
		state.merges = merges;

		Map<String, StateCompactionReceipt> receipts = new TreeMap<>();
		for (var entry : new TreeMap<>(state.compactionReceipts).entrySet()) {
			String id = ModpackId.requireValid(entry.getKey());
			if (entry.getValue() == null) {
				throw new IllegalArgumentException("Compaction receipt for " + id + " is null");
			}
			receipts.put(id, entry.getValue());
		}
		state.compactionReceipts = receipts;

		if (state.active != null) normalizeActive(state.active);
	}

	private static SelectionIntent validatedSelection(SelectionIntent selection) {
		if (selection == null) throw new IllegalArgumentException("Selection is null");
		return new SelectionIntent(selection.enabled(), selection.disabled(), selection.platform());
	}

	private static void normalizeActive(MutableClientState.Active active) {
		if (!ModpackId.isValid(active.modpackId) || !HashUtils.isSha1(active.contentToken)
				|| !"ACTIVE".equals(active.status)) {
			throw new IllegalArgumentException("Client active state identity is invalid");
		}
		active.contentToken = HashUtils.normalizeSha1(active.contentToken);
		active.manifestSha1 = active.manifestSha1 == null ? "" : active.manifestSha1;
		active.createdAt = active.createdAt == null ? "" : active.createdAt;
		if (!active.createdAt.isBlank()) Instant.parse(active.createdAt);
		if (active.selection != null) active.selection = validatedSelection(active.selection);
		active.bundleSha1 = active.bundleSha1 == null ? "" : active.bundleSha1;
		if (active.bundleSha1.isEmpty()) {
			if (active.bundleSize != -1) {
				throw new IllegalArgumentException("A generation without a generated bundle has no bundle size");
			}
		} else {
			if (!HashUtils.isSha1(active.bundleSha1) || active.bundleSize < 0) {
				throw new IllegalArgumentException("Client active state bundle is invalid");
			}
			active.bundleSha1 = HashUtils.normalizeSha1(active.bundleSha1);
		}
		if (active.ownershipLedger == null) {
			throw new IllegalArgumentException("Client active state ownership ledger is missing");
		}
		if (!active.modpackId.equals(active.ownershipLedger.modpackId())) {
			throw new IllegalArgumentException("Client active state and its ledger belong to different modpacks");
		}
		if (active.manifest != null && !ContentTree.fromManifest(active.manifest).token().equals(active.contentToken)) {
			throw new IllegalArgumentException("Client active state carries a manifest that is not its own generation");
		}
	}

	private static boolean isEmptyState(MutableClientState state) {
		return state.active == null && state.selections.isEmpty() && state.relayedPacks.isEmpty()
				&& (state.pendingInstall == null || state.pendingInstall.isBlank()) && state.overlays.isEmpty()
				&& state.merges.isEmpty() && state.compactionReceipts.isEmpty();
	}

	static ClientStorageJsons.ClientStateFields validatedState(ClientStorageJsons.ClientStateFields state) {
		if (state == null || state.schemaVersion != 1) {
			throw new IllegalArgumentException("Client state schema version is not supported");
		}
		if (state.active != null) validatedActive(state.active);
		if (state.selections == null) state.selections = new LinkedHashMap<>();
		for (var entry : state.selections.entrySet()) {
			ModpackId.requireValid(entry.getKey());
			SelectionJsons.SelectionFields value = entry.getValue();
			if (value == null || value.enabled == null || value.disabled == null) {
				throw new IllegalArgumentException("Selection entry for " + entry.getKey() + " is incomplete");
			}
			value.toIntent();
		}
		if (state.relayedPacks == null) state.relayedPacks = new TreeSet<>();
		for (String id : state.relayedPacks) ModpackId.requireValid(id);
		if (state.pendingInstall == null) state.pendingInstall = "";
		if (state.overlays == null) state.overlays = new LinkedHashMap<>();
		for (var pack : state.overlays.entrySet()) {
			ModpackId.requireValid(pack.getKey());
			if (pack.getValue() == null) throw new IllegalArgumentException("Overlay of " + pack.getKey() + " is null");
			for (ClientStorageJsons.OverlayRowFields row : pack.getValue()) row(row);
		}
		if (state.merges != null) {
			for (var pack : state.merges.entrySet()) {
				ModpackId.requireValid(pack.getKey());
				if (pack.getValue() == null) {
					throw new IllegalArgumentException("Merges of " + pack.getKey() + " is null");
				}
			}
		}
		if (state.compactionReceipts == null) state.compactionReceipts = new LinkedHashMap<>();
		for (var entry : state.compactionReceipts.entrySet()) {
			ModpackId.requireValid(entry.getKey());
			if (entry.getValue() == null) {
				throw new IllegalArgumentException("Compaction receipt for " + entry.getKey() + " is null");
			}
		}
		return state;
	}

	private static StateCompactionReceipt receipt(ClientStorageJsons.ClientCompactionReceiptFields fields) {
		return new StateCompactionReceipt(
				fields.modpackId, fields.boundarySeq, fields.compactedAt, fields.reclaimedObjectCount,
				fields.reclaimedObjectBytes);
	}

	private static ClientStorageJsons.ClientCompactionReceiptFields fields(StateCompactionReceipt receipt) {
		ClientStorageJsons.ClientCompactionReceiptFields fields = new ClientStorageJsons.ClientCompactionReceiptFields();
		fields.modpackId = receipt.modpackId();
		fields.boundarySeq = receipt.boundarySeq();
		fields.compactedAt = receipt.compactedAt();
		fields.reclaimedObjectCount = receipt.reclaimedObjectCount();
		fields.reclaimedObjectBytes = receipt.reclaimedObjectBytes();
		return fields;
	}

	/** The one parse of a stored overlay row; unusable content fails this boot in place so an edit never silently vanishes. */
	static ClientOverlaySnapshot.Row row(ClientStorageJsons.OverlayRowFields row) {
		if (row == null) throw new IllegalArgumentException("Overlay row is null");
		UpdatePlan.FileState state = row.deleted ? ClientOverlaySnapshot.REMOVED
				: new UpdatePlan.FileState(row.sha1, row.size, true);
		return new ClientOverlaySnapshot.Row(
				row.path, row.baseSha1 == null || row.baseSha1.isEmpty() ? "" : row.baseSha1, row.baseSize, state);
	}

	static ClientStorageJsons.OverlayRowFields fields(ClientOverlaySnapshot.Row row) {
		ClientStorageJsons.OverlayRowFields fields = new ClientStorageJsons.OverlayRowFields();
		fields.path = row.path();
		fields.baseSha1 = row.baseSha1();
		fields.baseSize = row.baseSize();
		fields.deleted = row.removal();
		fields.sha1 = row.removal() ? "" : row.state().sha1();
		fields.size = row.removal() ? -1 : row.state().size();
		return fields;
	}

	private static ActiveState legacyActiveState(ClientStorageJsons.ClientGenerationStateFields active) {
		validatedActive(active);
		GroupManifest manifest = active.manifest == null ? null : GroupManifestValidator.validate(active.manifest);
		if (manifest != null && !ContentTree.fromManifest(manifest).token().equals(active.contentToken)) {
			throw new IllegalArgumentException("Client active state carries a manifest that is not its own generation");
		}
		OwnershipLedger ledger = OwnershipLedger.fromFields(active.ownershipLedger);
		if (!ledger.modpackId().equals(active.modpackId)) {
			throw new IllegalArgumentException("Client active state and its ledger belong to different modpacks");
		}
		SelectionIntent selection = active.selection == null ? null : active.selection.toIntent();
		ActivePointerView pointer = new ActivePointerView(
				active.modpackId, active.contentToken, active.status, active.manifestSha1, active.createdAt, selection,
				active.bundleSha1, active.bundleSize, active.detached);
		return new ActiveState(pointer, manifest, ledger);
	}

	static ActiveState activeStateFromLegacy(ClientStorageJsons.ClientGenerationStateFields active) {
		return legacyActiveState(active);
	}

	static void setLegacyActive(MutableClientState state, ClientStorageJsons.ClientGenerationStateFields active) {
		ActiveState parsed = legacyActiveState(active);
		state.writeLegacyActive(
				parsed.modpackId(), parsed.contentToken(), parsed.status(), parsed.manifestSha1(), parsed.createdAt(),
				parsed.selection(), parsed.bundleSha1(), parsed.bundleSize(), parsed.detached(), parsed.manifest(),
				parsed.ownershipLedger());
	}

	private static ClientStorageJsons.ClientGenerationStateFields toLegacyActive(ActiveState active) {
		ClientStorageJsons.ClientGenerationStateFields fields = new ClientStorageJsons.ClientGenerationStateFields();
		fields.modpackId = active.modpackId();
		fields.contentToken = active.contentToken();
		fields.status = active.status();
		fields.ownershipLedger = active.ownershipLedger().toFields();
		fields.manifest = active.manifest() == null ? null : active.manifest().toFields();
		fields.manifestSha1 = active.manifestSha1();
		fields.createdAt = active.createdAt();
		fields.selection = active.selection() == null ? null : SelectionJsons.SelectionFields.from(active.selection());
		fields.bundleSha1 = active.bundleSha1();
		fields.bundleSize = active.bundleSize();
		fields.detached = active.detached();
		return fields;
	}

	private static ClientStorageJsons.ClientStateFields toLegacyFields(StateSnapshot snapshot) {
		ClientStorageJsons.ClientStateFields fields = new ClientStorageJsons.ClientStateFields();
		fields.schemaVersion = 1;
		fields.active = snapshot.active() == null ? null : toLegacyActive(snapshot.active());
		for (var entry : snapshot.selections().entrySet()) {
			fields.selections.put(entry.getKey(), SelectionJsons.SelectionFields.from(entry.getValue()));
		}
		fields.relayedPacks = new TreeSet<>(snapshot.relayedPacks());
		fields.pendingInstall = snapshot.pendingInstall();
		for (var pack : snapshot.overlays().entrySet()) {
			fields.overlays.put(pack.getKey(), pack.getValue().stream().map(ClientStateFiles::fields).toList());
		}
		Map<String, Map<String, MergeReceipt>> legacyMerges = new LinkedHashMap<>();
		for (var pack : snapshot.merges().entrySet()) {
			Map<String, MergeReceipt> paths = new LinkedHashMap<>();
			for (var pathEntry : pack.getValue().entrySet()) {
				paths.put(pathEntry.getKey(), pathEntry.getValue().copy());
			}
			if (!paths.isEmpty()) legacyMerges.put(pack.getKey(), paths);
		}
		fields.merges = legacyMerges.isEmpty() ? null : legacyMerges;
		for (var entry : snapshot.compactionReceipts().entrySet()) {
			fields.compactionReceipts.put(entry.getKey(), fields(entry.getValue()));
		}
		return fields;
	}

	static ClientStorageJsons.ClientGenerationStateFields validatedActive(
			ClientStorageJsons.ClientGenerationStateFields state) {
		if (!ModpackId.isValid(state.modpackId) || !HashUtils.isSha1(state.contentToken)
				|| !"ACTIVE".equals(state.status)) {
			throw new IllegalArgumentException("Client active state identity is invalid");
		}
		OwnershipLedger.fromFields(state.ownershipLedger);
		if (!state.modpackId.equals(state.ownershipLedger.modpackId)) {
			throw new IllegalArgumentException("Client active state and its ledger belong to different modpacks");
		}
		if (state.bundleSha1 == null) state.bundleSha1 = "";
		if (state.bundleSha1.isEmpty()) {
			if (state.bundleSize != -1) {
				throw new IllegalArgumentException("A generation without a generated bundle has no bundle size");
			}
		} else {
			if (!HashUtils.isSha1(state.bundleSha1) || state.bundleSize < 0) {
				throw new IllegalArgumentException("Client active state bundle is invalid");
			}
			state.bundleSha1 = HashUtils.normalizeSha1(state.bundleSha1);
		}
		if (state.manifest != null && !ContentTree.fromManifest(GroupManifestValidator.validate(state.manifest))
				.token()
				.equals(state.contentToken)) {
			throw new IllegalArgumentException("Client active state carries a manifest that is not its own generation");
		}
		if (state.createdAt != null && !state.createdAt.isBlank()) Instant.parse(state.createdAt);
		return state;
	}

	/** Lenient read for rebuildable guards/indexes: missing or corrupt content reads as empty. */
	ClientStorageJsons.ClientRuntimeFields readRuntimeLenient() {
		try {
			return parseRuntime(Files.readString(runtimeFile, StandardCharsets.UTF_8));
		} catch (NoSuchFileException missing) {
			return new ClientStorageJsons.ClientRuntimeFields();
		} catch (IOException | JsonParseException | IllegalStateException e) {
			LOGGER.debug("Runtime state {} could not be read leniently: {}", runtimeFile, e.toString());
			return new ClientStorageJsons.ClientRuntimeFields();
		}
	}

	/**
	 * Updates one section of {@code runtime.json} atomically, preserving all other sections, under the mutation lock so
	 * two writers of different sections never drop each other's write. Every section is rebuildable or advisory, so an
	 * unusable document reads as empty and the write replaces it.
	 */
	void updateRuntime(Consumer<ClientStorageJsons.ClientRuntimeFields> mutator) throws IOException {
		// Boot gates may write before ClientStorage initialized client/; the lock file lives there too.
		Files.createDirectories(runtimeFile.getParent());
		ClientStorageMutation.run(mutationLockFile, () -> {
			ClientStorageJsons.ClientRuntimeFields fields = readRuntimeLenient();
			mutator.accept(fields);
			fields.schemaVersion = 1;
			if (isEmpty(fields)) {
				Files.deleteIfExists(runtimeFile);
				return null;
			}
			Files.createDirectories(runtimeFile.getParent());
			DurableFiles.writeAtomic(runtimeFile, ConfigTools.COMPACT.toJson(fields).getBytes(StandardCharsets.UTF_8));
			return null;
		});
	}

	ClientStorageJsons.ClientRuntimeFields readForUpdate() {
		return readRuntimeLenient();
	}

	private ClientStorageJsons.ClientRuntimeFields parseRuntime(String text) throws JsonParseException {
		ClientStorageJsons.ClientRuntimeFields fields = ConfigTools.COMPACT
				.fromJson(text, ClientStorageJsons.ClientRuntimeFields.class);
		if (fields == null || fields.schemaVersion != 1) {
			throw new JsonParseException("Client runtime state is invalid: " + runtimeFile);
		}
		return fields;
	}

	String readStandardModsFingerprint() {
		String value = readRuntimeLenient().standardModsFingerprint;
		return value == null ? "" : value;
	}

	void writeStandardModsFingerprint(String fingerprint) throws IOException {
		String value = fingerprint == null ? "" : fingerprint;
		if (value.equals(readStandardModsFingerprint())) return;
		updateRuntime(runtime -> runtime.standardModsFingerprint = value);
	}

	private static boolean isEmpty(ClientStorageJsons.ClientRuntimeFields fields) {
		return fields.restartLoop == null && fields.stuckTransactionLoop == null
				&& (fields.standardModsFingerprint == null || fields.standardModsFingerprint.isEmpty())
				&& fields.session == null;
	}

	/** The in-game session the next boot settles; an unusable record reads as none, as a lost one would. */
	SessionWrites readSessionWrites() {
		ClientStorageJsons.SessionFields fields = readRuntimeLenient().session;
		if (fields == null) return SessionWrites.NONE;
		try {
			List<SessionWrites.Base> launched = new ArrayList<>();
			for (ClientStorageJsons.ClientPathRefFields row : fields.launched) {
				launched.add(new SessionWrites.Base(row.path, row.sha1, row.size));
			}
			Map<String, UpdatePlan.FileState> writes = new TreeMap<>();
			for (ClientStorageJsons.SessionWriteFields row : fields.writes) {
				writes.put(
						row.path, row.deleted ? ClientOverlaySnapshot.REMOVED
								: new UpdatePlan.FileState(row.sha1, row.size, true));
			}
			return SessionWrites.launched(fields.launchedModpackId, launched).plus(writes);
		} catch (RuntimeException unusable) {
			LOGGER.warn("Ignoring an unusable record of files written in game in {}", runtimeFile, unusable);
			return SessionWrites.NONE;
		}
	}

	void writeSessionWrites(SessionWrites session) throws IOException {
		if (!session.started()) {
			updateRuntime(runtime -> runtime.session = null);
			return;
		}
		ClientStorageJsons.SessionFields fields = new ClientStorageJsons.SessionFields();
		fields.launchedModpackId = session.pack();
		List<ClientStorageJsons.ClientPathRefFields> launched = new ArrayList<>();
		for (SessionWrites.Base base : new TreeMap<>(session.launched()).values()) {
			ClientStorageJsons.ClientPathRefFields row = new ClientStorageJsons.ClientPathRefFields();
			row.path = base.path();
			row.sha1 = base.sha1();
			row.size = base.size();
			launched.add(row);
		}
		fields.launched = launched;
		List<ClientStorageJsons.SessionWriteFields> writes = new ArrayList<>();
		for (SessionWrites.Entry entry : new TreeMap<>(session.entries()).values()) {
			ClientStorageJsons.SessionWriteFields row = new ClientStorageJsons.SessionWriteFields();
			row.path = entry.path();
			row.deleted = !entry.written().regularFile();
			row.sha1 = row.deleted ? "" : entry.written().sha1();
			row.size = row.deleted ? -1 : entry.written().size();
			writes.add(row);
		}
		fields.writes = writes;
		updateRuntime(runtime -> runtime.session = fields);
	}
}
