package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.Rc7ClientSelectionMigration;
import pl.skidam.automodpack_core.config.SelectionJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.DurableFiles;

/** The one-shot rc.1-rc.7 imports of {@code state.json} and {@code runtime.json}, kept apart from their ownership. */
final class ClientStateLegacyImport {
	private static final Logger LOGGER = LogManager.getLogger(ClientStateLegacyImport.class);

	private ClientStateLegacyImport() {}

	static void state(ClientStateFiles files, ClientStorage storage) throws IOException {
		Path gameDir = storage.gameDirectory();
		Path legacyActive = gameDir.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE).normalize();
		Path legacySelections = gameDir.resolve(StoragePaths.LEGACY_CLIENT_SELECTION_FILE).normalize();
		Path legacyRelay = gameDir.resolve(StoragePaths.LEGACY_CLIENT_RELAY_FILE).normalize();
		Path legacyPending = gameDir.resolve(StoragePaths.LEGACY_CLIENT_PENDING_INSTALL_FILE).normalize();
		List<Path> overlayFiles = legacyOverlayFiles(storage.overlaysDirectory());
		List<Path> compactionFiles = legacyCompactionFiles(storage.historyDirectory());

		boolean hasLegacy = Files.exists(legacyActive, LinkOption.NOFOLLOW_LINKS) || Files.exists(legacySelections, LinkOption.NOFOLLOW_LINKS)
				|| Files.exists(legacyRelay, LinkOption.NOFOLLOW_LINKS) || Files.exists(legacyPending, LinkOption.NOFOLLOW_LINKS)
				|| !overlayFiles.isEmpty() || !compactionFiles.isEmpty();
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

		ClientStorageJsons.ClientStateFields state = files.read();
		boolean changed = false;

		ClientStorageJsons.ClientGenerationStateFields active = ConfigTools.readUnique(legacyActive, ClientStorageJsons.ClientGenerationStateFields.class, "Client active state",
				ClientStateFiles::validatedActive).orElse(null);
		if (active != null && state.active == null) {
			state.active = active;
			changed = true;
		}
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
		ClientStorageJsons.RelayConsentFields relay = ConfigTools.readState(legacyRelay, ClientStorageJsons.RelayConsentFields.class, "Relay consent", fields -> fields).orElse(null);
		if (relay != null && relay.modpackIds != null) {
			for (String id : relay.modpackIds) {
				if (ModpackId.isValid(id) && state.relayedPacks.add(id)) changed = true;
			}
		}
		ClientConfigJsons.PendingInstallFields pending = ConfigTools.read(legacyPending, ClientConfigJsons.PendingInstallFields.class).orElse(null);
		if (pending != null && pending.modpackId != null && !pending.modpackId.isBlank() && state.pendingInstall.isBlank()) {
			state.pendingInstall = pending.modpackId;
			changed = true;
		}
		for (Path overlayJson : overlayFiles) {
			if (!Files.isRegularFile(overlayJson, LinkOption.NOFOLLOW_LINKS)) continue;
			String fileName = overlayJson.getFileName().toString();
			String packId = fileName.substring(0, fileName.length() - ".json".length());
			if (ModpackId.isValid(packId)) {
				ClientStorageJsons.ClientOverlayFields overlay = ConfigTools.readUnique(overlayJson, ClientStorageJsons.ClientOverlayFields.class, "Client overlay state", fields -> fields)
						.orElse(null);
				if (overlay != null && overlay.deletedPaths != null && !overlay.deletedPaths.isEmpty() && !state.overlayTombstones.containsKey(packId)) {
					state.overlayTombstones.put(packId, overlay.deletedPaths);
					changed = true;
				}
			}
		}
		for (Path compaction : compactionFiles) {
			String packId = compaction.getParent().getFileName().toString();
			if (!ModpackId.isValid(packId)) continue;
			ClientStorageJsons.ClientCompactionReceiptFields receipt = ConfigTools.readState(compaction, ClientStorageJsons.ClientCompactionReceiptFields.class, "Compaction receipt",
					fields -> fields).orElse(null);
			if (receipt != null && !state.compactionReceipts.containsKey(packId)) {
				state.compactionReceipts.put(packId, receipt);
				changed = true;
			}
		}

		if (changed) {
			ClientStateFiles.normalize(state);
			files.writeState(state);
			LOGGER.info("Migrated legacy client state files into {}", files.stateFile());
		}

		// Delete migrated legacy files only after state.json is durably written.
		Files.deleteIfExists(legacyActive);
		Files.deleteIfExists(legacySelections);
		Files.deleteIfExists(legacyRelay);
		Files.deleteIfExists(legacyPending);
		for (Path overlayJson : overlayFiles) Files.deleteIfExists(overlayJson);
		for (Path compaction : compactionFiles) Files.deleteIfExists(compaction);
	}

	static void runtime(ClientStateFiles files, ClientStorage storage) throws IOException {
		Path gameDir = storage.gameDirectory();
		Path legacyRestart = gameDir.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE).normalize();
		Path legacyStuck = gameDir.resolve(StoragePaths.LEGACY_CLIENT_STUCK_TRANSACTION_STATE_FILE).normalize();
		Path legacyGenerated = gameDir.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_FILE).normalize();

		ClientStorageJsons.ClientRuntimeFields current;
		try {
			current = files.readForUpdate();
		} catch (ProjectionMarker.UnreadableException unreadable) {
			LOGGER.warn("Deferring the rc.7 client runtime migration until the runtime state can be read: {}", unreadable.getMessage());
			return;
		}

		// Unusable sidecar content is set aside as evidence by readState; real IO trouble propagates so the next boot retries.
		ClientStorageJsons.LoopGuardFields restartLoop = current.restartLoop == null ? readLegacyLoop(legacyRestart, "rc.7 restart loop guard") : null;
		ClientStorageJsons.LoopGuardFields stuckLoop = current.stuckTransactionLoop == null ? readLegacyLoop(legacyStuck, "rc.7 stuck transaction guard") : null;
		List<ClientStorageJsons.ClientGeneratedCopyFields> generated = current.generatedCopies.isEmpty() ? GeneratedCopyLegacyImport.rc7Sidecar(legacyGenerated) : null;
		if (restartLoop != null || stuckLoop != null || generated != null && !generated.isEmpty()) {
			// The strict update: a lenient empty read written back would erase a dirty projection marker.
			files.updateRuntime(runtime -> {
				if (runtime.restartLoop == null) runtime.restartLoop = restartLoop;
				if (runtime.stuckTransactionLoop == null) runtime.stuckTransactionLoop = stuckLoop;
				if (runtime.generatedCopies.isEmpty() && generated != null) runtime.generatedCopies = new ArrayList<>(generated);
			});
		}

		Files.deleteIfExists(legacyRestart);
		Files.deleteIfExists(legacyStuck);
		Files.deleteIfExists(legacyGenerated);
		Files.deleteIfExists(gameDir.resolve(StoragePaths.LEGACY_CLIENT_HOST_VALIDATORS_FILE));
		Files.deleteIfExists(gameDir.resolve(StoragePaths.LEGACY_CLIENT_CONTENT_TEMP_FILE));
		Files.deleteIfExists(gameDir.resolve(StoragePaths.LEGACY_CLIENT_JOURNAL_TEMP_FILE));
	}

	/** An exhausted or blank guard has nothing to carry over; an unknown schema is unusable content. */
	private static ClientStorageJsons.LoopGuardFields readLegacyLoop(Path file, String description) throws IOException {
		ClientStorageJsons.LoopGuardFields parsed = ConfigTools.readState(file, ClientStorageJsons.LoopGuardFields.class, description, fields -> {
			if (fields.schemaVersion != 1) throw new IllegalArgumentException("Unsupported loop guard schema " + fields.schemaVersion);
			return fields;
		}).orElse(null);
		return parsed != null && parsed.fingerprint != null && !parsed.fingerprint.isBlank() && parsed.allowedRestarts > 0 ? parsed : null;
	}

	private static List<Path> legacyOverlayFiles(Path overlaysDir) throws IOException {
		if (!Files.isDirectory(overlaysDir, LinkOption.NOFOLLOW_LINKS)) return List.of();
		List<Path> files = new ArrayList<>();
		try (DirectoryStream<Path> entries = Files.newDirectoryStream(overlaysDir, "*.json")) {
			for (Path entry : entries) files.add(entry);
		}
		return List.copyOf(files);
	}

	private static List<Path> legacyCompactionFiles(Path historyDir) throws IOException {
		if (!Files.isDirectory(historyDir, LinkOption.NOFOLLOW_LINKS)) return List.of();
		List<Path> files = new ArrayList<>();
		try (DirectoryStream<Path> packs = Files.newDirectoryStream(historyDir)) {
			for (Path pack : packs) {
				if (!Files.isDirectory(pack, LinkOption.NOFOLLOW_LINKS)) continue;
				Path compaction = pack.resolve("compaction.json");
				if (Files.isRegularFile(compaction, LinkOption.NOFOLLOW_LINKS)) files.add(compaction);
			}
		}
		return List.copyOf(files);
	}
}
