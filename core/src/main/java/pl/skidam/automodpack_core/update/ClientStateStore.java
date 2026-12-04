package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.Rc7ClientSelectionMigration;
import pl.skidam.automodpack_core.config.SelectionJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * Owns {@code automodpack/client/state.json}: all durable, unique client instance metadata in one atomic file
 * (active pack pointer, group selections, relay consents, pending install, overlay tombstones, and compaction receipts).
 */
final class ClientStateStore {
	private static final Logger LOGGER = LogManager.getLogger(ClientStateStore.class);

	private final Path stateFile;
	private final Path mutationLockFile;
	private volatile Cached cached;

	private record Cached(FileCache.FileFingerprint fingerprint, ClientStorageJsons.ClientStateFields state) {}

	ClientStateStore(Path stateFile, Path mutationLockFile) {
		this.stateFile = Objects.requireNonNull(stateFile, "state file");
		this.mutationLockFile = Objects.requireNonNull(mutationLockFile, "mutation lock file");
	}

	Path file() {
		return stateFile;
	}

	ClientStorageJsons.ClientStateFields read() throws IOException {
		return copy(readInternal());
	}

	/**
	 * One read-modify-write under the mutation lock: every section shares this file, so an unlocked writer of one
	 * section (a selection saved from the UI) would otherwise drop a concurrent write of another (the active pointer).
	 */
	void update(Consumer<ClientStorageJsons.ClientStateFields> mutator) throws IOException {
		ClientStorageMutation.run(mutationLockFile, () -> {
			ClientStorageJsons.ClientStateFields state = read();
			mutator.accept(state);
			normalize(state);
			cached = null;
			if (isEmpty(state)) {
				Files.deleteIfExists(stateFile);
				return null;
			}
			Files.createDirectories(stateFile.getParent());
			ConfigTools.writeAtomic(stateFile, state);
			cached = null;
			return null;
		});
	}

	/** Reads the active pack pointer directly for pre-preload loader gates, falling back to legacy active-state.json before first migration. */
	static ClientStorageJsons.ClientGenerationStateFields readActiveForBootGate(Path gameDirectory) throws IOException {
		Path stateFile = gameDirectory.resolve(StoragePaths.CLIENT_STATE_FILE).normalize();
		if (Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
			ClientStorageJsons.ClientStateFields state = ConfigTools.readUnique(stateFile, ClientStorageJsons.ClientStateFields.class, "Client state", ClientStateStore::validated).orElse(null);
			return state == null ? null : state.active;
		}
		Path legacy = gameDirectory.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE).normalize();
		return ConfigTools.readUnique(legacy, ClientStorageJsons.ClientGenerationStateFields.class, "Client active state", ActivePackPointer::validated).orElse(null);
	}

	private ClientStorageJsons.ClientStateFields readInternal() throws IOException {
		FileCache.FileFingerprint fingerprint;
		try {
			FileCache.StatSnapshot stats = FileCache.statSnapshot(stateFile);
			if (!stats.isTrackedRegularFile()) return readFromDisk();
			fingerprint = stats.fingerprint();
		} catch (NoSuchFileException e) {
			cached = null;
			return empty();
		}
		if (fingerprint.fileKey() == null || fingerprint.fileKey().isEmpty()) return readFromDisk();
		Cached hit = cached;
		if (hit != null && hit.fingerprint().equals(fingerprint)) return hit.state();
		ClientStorageJsons.ClientStateFields state = readFromDisk();
		cached = new Cached(fingerprint, state);
		return state;
	}

	private ClientStorageJsons.ClientStateFields readFromDisk() throws IOException {
		return ConfigTools.readUnique(stateFile, ClientStorageJsons.ClientStateFields.class, "Client state", ClientStateStore::validated).orElseGet(ClientStateStore::empty);
	}

	static ClientStorageJsons.ClientStateFields validated(ClientStorageJsons.ClientStateFields state) {
		if (state == null || state.schemaVersion != 1) throw new IllegalArgumentException("Client state schema version is not supported");
		if (state.active != null) ActivePackPointer.validated(state.active);
		if (state.selections == null) state.selections = new LinkedHashMap<>();
		for (var entry : state.selections.entrySet()) {
			ModpackId.requireValid(entry.getKey());
			SelectionJsons.SelectionFields value = entry.getValue();
			if (value == null || value.enabled == null || value.disabled == null)
				throw new IllegalArgumentException("Selection entry for " + entry.getKey() + " is incomplete");
			value.toIntent();
		}
		if (state.relayedPacks == null) state.relayedPacks = new TreeSet<>();
		for (String id : state.relayedPacks) ModpackId.requireValid(id);
		if (state.pendingInstall == null) state.pendingInstall = "";
		if (state.overlayTombstones == null) state.overlayTombstones = new LinkedHashMap<>();
		for (var entry : state.overlayTombstones.entrySet()) {
			ModpackId.requireValid(entry.getKey());
			if (entry.getValue() == null) throw new IllegalArgumentException("Overlay tombstones for " + entry.getKey() + " are null");
			for (String path : entry.getValue()) LogicalPath.requireCanonical(path);
		}
		if (state.compactionReceipts == null) state.compactionReceipts = new LinkedHashMap<>();
		for (var entry : state.compactionReceipts.entrySet()) {
			ModpackId.requireValid(entry.getKey());
			if (entry.getValue() == null) throw new IllegalArgumentException("Compaction receipt for " + entry.getKey() + " is null");
		}
		return state;
	}

	private static void normalize(ClientStorageJsons.ClientStateFields state) {
		state.schemaVersion = 1;
		state.selections = state.selections == null ? new LinkedHashMap<>() : new LinkedHashMap<>(new TreeMap<>(state.selections));
		state.relayedPacks = state.relayedPacks == null ? new TreeSet<>() : new TreeSet<>(state.relayedPacks);
		state.pendingInstall = state.pendingInstall == null ? "" : state.pendingInstall;
		if (state.overlayTombstones == null) {
			state.overlayTombstones = new LinkedHashMap<>();
		} else {
			Map<String, List<String>> sorted = new LinkedHashMap<>();
			for (var entry : new TreeMap<>(state.overlayTombstones).entrySet()) {
				if (entry.getValue() == null || entry.getValue().isEmpty()) continue;
				sorted.put(entry.getKey(), entry.getValue().stream().map(LogicalPath::requireCanonical).distinct().sorted().toList());
			}
			state.overlayTombstones = sorted;
		}
		state.compactionReceipts = state.compactionReceipts == null ? new LinkedHashMap<>() : new LinkedHashMap<>(new TreeMap<>(state.compactionReceipts));
	}

	private static boolean isEmpty(ClientStorageJsons.ClientStateFields state) {
		return state.active == null && (state.selections == null || state.selections.isEmpty()) && (state.relayedPacks == null || state.relayedPacks.isEmpty())
				&& (state.pendingInstall == null || state.pendingInstall.isBlank()) && (state.overlayTombstones == null || state.overlayTombstones.isEmpty())
				&& (state.compactionReceipts == null || state.compactionReceipts.isEmpty());
	}

	private static ClientStorageJsons.ClientStateFields empty() {
		return new ClientStorageJsons.ClientStateFields();
	}

	private static ClientStorageJsons.ClientStateFields copy(ClientStorageJsons.ClientStateFields source) {
		ClientStorageJsons.ClientStateFields copy = new ClientStorageJsons.ClientStateFields();
		copy.schemaVersion = source.schemaVersion;
		copy.active = ActivePackPointer.copy(source.active);
		copy.selections = new LinkedHashMap<>();
		if (source.selections != null) for (var entry : source.selections.entrySet()) copy.selections.put(entry.getKey(), entry.getValue().copy());
		copy.relayedPacks = source.relayedPacks == null ? new TreeSet<>() : new TreeSet<>(source.relayedPacks);
		copy.pendingInstall = source.pendingInstall == null ? "" : source.pendingInstall;
		copy.overlayTombstones = new LinkedHashMap<>();
		if (source.overlayTombstones != null) for (var entry : source.overlayTombstones.entrySet()) copy.overlayTombstones.put(entry.getKey(), List.copyOf(entry.getValue()));
		copy.compactionReceipts = new LinkedHashMap<>();
		if (source.compactionReceipts != null) copy.compactionReceipts.putAll(source.compactionReceipts);
		return copy;
	}

	Optional<SelectionIntent> selection(String modpackId) throws IOException {
		ModpackId.requireValid(modpackId);
		SelectionJsons.SelectionFields fields = readInternal().selections.get(modpackId);
		return fields == null ? Optional.empty() : Optional.of(fields.toIntent());
	}

	void putSelection(String modpackId, SelectionIntent target) throws IOException {
		ModpackId.requireValid(modpackId);
		Objects.requireNonNull(target);
		update(state -> state.selections.put(modpackId, SelectionJsons.SelectionFields.from(target)));
	}

	void removeSelection(String modpackId) throws IOException {
		ModpackId.requireValid(modpackId);
		if (!readInternal().selections.containsKey(modpackId)) return;
		update(state -> state.selections.remove(modpackId));
	}

	/** One-shot migration from rc.1-rc.7 split JSON files into unified {@code client/state.json}. */
	void migrateLegacy(ClientStorage storage) throws IOException {
		Path gameDir = storage.gameDirectory();
		Path legacyActive = gameDir.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE).normalize();
		Path legacySelections = gameDir.resolve(StoragePaths.LEGACY_CLIENT_SELECTION_FILE).normalize();
		Path legacyRelay = gameDir.resolve(StoragePaths.LEGACY_CLIENT_RELAY_FILE).normalize();
		Path legacyPending = gameDir.resolve(StoragePaths.LEGACY_CLIENT_PENDING_INSTALL_FILE).normalize();

		boolean hasLegacy = Files.exists(legacyActive, LinkOption.NOFOLLOW_LINKS) || Files.exists(legacySelections, LinkOption.NOFOLLOW_LINKS)
				|| Files.exists(legacyRelay, LinkOption.NOFOLLOW_LINKS) || Files.exists(legacyPending, LinkOption.NOFOLLOW_LINKS)
				|| hasLegacyOverlayFiles(storage.overlaysDirectory()) || hasLegacyCompactionFiles(storage.historyDirectory());
		if (!hasLegacy) return;

		Rc7ClientSelectionMigration.PolicyLookup policies = storage.rc7Policies();
		try {
			Rc7ClientSelectionMigration.migrateActiveState(legacyActive, policies);
		} catch (ConfigTools.ConfigException | IllegalArgumentException unusable) {
			DurableFiles.setAside(legacyActive, "Legacy rc.7 client active state", unusable);
		}
		try {
			Rc7ClientSelectionMigration.migrateClientSelections(legacySelections, policies);
		} catch (ConfigTools.ConfigException | IllegalArgumentException unusable) {
			DurableFiles.setAside(legacySelections, "Legacy rc.7 client group selections", unusable);
		}

		ClientStorageJsons.ClientStateFields state = read();
		boolean changed = false;

		if (Files.exists(legacyActive, LinkOption.NOFOLLOW_LINKS)) {
			ClientStorageJsons.ClientGenerationStateFields active = ConfigTools.readUnique(legacyActive, ClientStorageJsons.ClientGenerationStateFields.class, "Client active state",
					ActivePackPointer::validated).orElse(null);
			if (active != null && state.active == null) {
				state.active = active;
				changed = true;
			}
		}
		if (Files.exists(legacySelections, LinkOption.NOFOLLOW_LINKS)) {
			SelectionJsons.ClientSelectionStoreFields selections = ConfigTools.readState(legacySelections, SelectionJsons.ClientSelectionStoreFields.class, "Client group selection", fields -> {
				if (fields.schemaVersion != 2) throw new IllegalArgumentException("Unsupported legacy selection schema " + fields.schemaVersion);
				return fields;
			}).orElse(null);
			if (selections != null && selections.selections != null) {
				for (var entry : selections.selections.entrySet()) {
					if (ModpackId.isValid(entry.getKey()) && entry.getValue() != null && !state.selections.containsKey(entry.getKey())) {
						state.selections.put(entry.getKey(), entry.getValue());
						changed = true;
					}
				}
			}
		}
		if (Files.exists(legacyRelay, LinkOption.NOFOLLOW_LINKS)) {
			ClientStorageJsons.RelayConsentFields relay = ConfigTools.readState(legacyRelay, ClientStorageJsons.RelayConsentFields.class, "Relay consent", fields -> fields).orElse(null);
			if (relay != null && relay.modpackIds != null) {
				for (String id : relay.modpackIds) {
					if (ModpackId.isValid(id) && state.relayedPacks.add(id)) changed = true;
				}
			}
		}
		if (Files.exists(legacyPending, LinkOption.NOFOLLOW_LINKS)) {
			ClientConfigJsons.PendingInstallFields pending = ConfigTools.read(legacyPending, ClientConfigJsons.PendingInstallFields.class).orElse(null);
			if (pending != null && pending.modpackId != null && !pending.modpackId.isBlank() && state.pendingInstall.isBlank()) {
				state.pendingInstall = pending.modpackId;
				changed = true;
			}
		}
		if (Files.isDirectory(storage.overlaysDirectory(), LinkOption.NOFOLLOW_LINKS)) {
			try (DirectoryStream<Path> entries = Files.newDirectoryStream(storage.overlaysDirectory(), "*.json")) {
				for (Path overlayJson : entries) {
					if (!Files.isRegularFile(overlayJson, LinkOption.NOFOLLOW_LINKS)) continue;
					String fileName = overlayJson.getFileName().toString();
					String packId = fileName.substring(0, fileName.length() - ".json".length());
					if (!ModpackId.isValid(packId)) continue;
					ClientStorageJsons.ClientOverlayFields overlay = ConfigTools.readUnique(overlayJson, ClientStorageJsons.ClientOverlayFields.class, "Client overlay state", fields -> fields)
							.orElse(null);
					if (overlay != null && overlay.deletedPaths != null && !overlay.deletedPaths.isEmpty() && !state.overlayTombstones.containsKey(packId)) {
						state.overlayTombstones.put(packId, overlay.deletedPaths);
						changed = true;
					}
				}
			}
		}
		if (Files.isDirectory(storage.historyDirectory(), LinkOption.NOFOLLOW_LINKS)) {
			try (DirectoryStream<Path> packs = Files.newDirectoryStream(storage.historyDirectory())) {
				for (Path packDir : packs) {
					if (!Files.isDirectory(packDir, LinkOption.NOFOLLOW_LINKS)) continue;
					String packId = packDir.getFileName().toString();
					if (!ModpackId.isValid(packId)) continue;
					Path compaction = packDir.resolve("compaction.json");
					if (!Files.isRegularFile(compaction, LinkOption.NOFOLLOW_LINKS)) continue;
					ClientStorageJsons.ClientCompactionReceiptFields receipt = ConfigTools.readState(compaction, ClientStorageJsons.ClientCompactionReceiptFields.class, "Compaction receipt",
							fields -> fields).orElse(null);
					if (receipt != null && !state.compactionReceipts.containsKey(packId)) {
						state.compactionReceipts.put(packId, receipt);
						changed = true;
					}
				}
			}
		}

		if (changed) {
			normalize(state);
			Files.createDirectories(stateFile.getParent());
			ConfigTools.writeAtomic(stateFile, state);
			cached = null;
			LOGGER.info("Migrated legacy client state files into {}", stateFile);
		}

		// Delete migrated legacy files only after state.json is durably written.
		Files.deleteIfExists(legacyActive);
		Files.deleteIfExists(legacySelections);
		Files.deleteIfExists(legacyRelay);
		Files.deleteIfExists(legacyPending);
		deleteLegacyOverlayFiles(storage.overlaysDirectory());
		deleteLegacyCompactionFiles(storage.historyDirectory());
	}

	private static boolean hasLegacyOverlayFiles(Path overlaysDir) throws IOException {
		if (!Files.isDirectory(overlaysDir, LinkOption.NOFOLLOW_LINKS)) return false;
		try (DirectoryStream<Path> entries = Files.newDirectoryStream(overlaysDir, "*.json")) {
			return entries.iterator().hasNext();
		}
	}

	private static void deleteLegacyOverlayFiles(Path overlaysDir) throws IOException {
		if (!Files.isDirectory(overlaysDir, LinkOption.NOFOLLOW_LINKS)) return;
		try (DirectoryStream<Path> entries = Files.newDirectoryStream(overlaysDir, "*.json")) {
			for (Path entry : entries) Files.deleteIfExists(entry);
		}
	}

	private static boolean hasLegacyCompactionFiles(Path historyDir) throws IOException {
		if (!Files.isDirectory(historyDir, LinkOption.NOFOLLOW_LINKS)) return false;
		try (DirectoryStream<Path> packs = Files.newDirectoryStream(historyDir)) {
			for (Path pack : packs) {
				if (Files.isRegularFile(pack.resolve("compaction.json"), LinkOption.NOFOLLOW_LINKS)) return true;
			}
		}
		return false;
	}

	private static void deleteLegacyCompactionFiles(Path historyDir) throws IOException {
		if (!Files.isDirectory(historyDir, LinkOption.NOFOLLOW_LINKS)) return;
		try (DirectoryStream<Path> packs = Files.newDirectoryStream(historyDir)) {
			for (Path pack : packs) Files.deleteIfExists(pack.resolve("compaction.json"));
		}
	}
}
