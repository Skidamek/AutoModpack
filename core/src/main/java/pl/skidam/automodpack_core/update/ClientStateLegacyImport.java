package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.SelectionJsons;
import pl.skidam.automodpack_core.modpack.group.LegacyGroupSelectionMigration;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The one-shot rc.1-rc.7 imports of {@code state.json} and {@code runtime.json}, kept apart from their ownership. */
final class ClientStateLegacyImport {
	private static final Logger LOGGER = LogManager.getLogger(ClientStateLegacyImport.class);

	private ClientStateLegacyImport() {}

	/**
	 * rc.1-rc.7 kept a second repair journal at client/repair.json. Repair is idempotent from analysis now, so the file is
	 * only stale intent: recover the bytes it archived, say so loudly, and remove it. Runs before the open publishes this
	 * instance's ownership receipt, because that receipt no longer pins the bytes the rc receipt pinned.
	 */
	static void repairJournal(ClientStorage storage) throws IOException {
		Path legacy = storage.gameDirectory().resolve(StoragePaths.CLIENT_REPAIR_FILE).normalize();
		if (!Files.exists(legacy, LinkOption.NOFOLLOW_LINKS)) return;
		LOGGER.warn(
				"Discarding the legacy offline repair journal {}; repair is now a normal update transaction and can be re-run from the installed-pack screen",
				legacy);
		keepLegacyArchivedBytes(storage, legacy);
		Files.deleteIfExists(legacy);
	}

	/**
	 * rc.7 could crash after deleting a source file but before deleting its journal, and its GC root is gone now. Recover
	 * any journaled bytes the live tree no longer holds and the store still matches, so deleting the journal loses
	 * nothing the player could have kept.
	 */
	private static void keepLegacyArchivedBytes(ClientStorage storage, Path legacy) {
		Map<?, ?> journal;
		try {
			journal = ConfigTools.GSON.fromJson(Files.readString(legacy, StandardCharsets.UTF_8), Map.class);
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Cannot read the legacy repair journal; its archived bytes stay where the store keeps them", e);
			return;
		}
		if (journal == null) return;
		keepLegacyRows(storage, journal.get("unownedMods"), "objectHash", "size", false);
		keepLegacyRows(storage, journal.get("editableResets"), "currentHash", "currentSize", true);
	}

	private static void keepLegacyRows(
			ClientStorage storage,
			Object rows,
			String hashKey,
			String sizeKey,
			boolean editable) {
		if (!(rows instanceof List<?> list)) return;
		for (Object row : list) {
			if (!(row instanceof Map<?, ?> fields)) continue;
			try {
				if (editable && Boolean.TRUE.equals(fields.get("absent"))) continue;
				if (!(fields.get("logicalPath") instanceof String logicalPath)
						|| !(fields.get(hashKey) instanceof String hash)
						|| !(fields.get(sizeKey) instanceof Number size)) {
					continue;
				}
				long bytes = size.longValue();
				Path live = storage.gamePath(logicalPath);
				Path object = storage.objectFile(hash);
				if (!FileIntegrity.matchesSize(object, bytes)) continue;
				boolean liveStillHoldsIt = editable ? FileIntegrity.matches(live, bytes, hash, null)
						: Files.exists(live, LinkOption.NOFOLLOW_LINKS);
				if (liveStillHoldsIt) continue;
				RecoveredFiles.keepFile(storage, object, logicalPath, hash, bytes);
			} catch (IOException | RuntimeException e) {
				LOGGER.warn("Cannot recover a file the legacy repair journal archived", e);
			}
		}
	}

	static void state(ClientStateFiles files, ClientStorage storage) throws IOException {
		Path gameDir = storage.gameDirectory();
		Path legacyActive = gameDir.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE).normalize();
		Path legacySelections = gameDir.resolve(StoragePaths.LEGACY_CLIENT_SELECTION_FILE).normalize();
		Path legacyRelay = gameDir.resolve(StoragePaths.LEGACY_CLIENT_RELAY_FILE).normalize();
		Path legacyPending = gameDir.resolve(StoragePaths.LEGACY_CLIENT_PENDING_INSTALL_FILE).normalize();
		Path overlaysRoot = gameDir.resolve(StoragePaths.CLIENT_OVERLAYS_DIR).normalize();
		List<Path> overlayFiles = children(overlaysRoot, file -> file.getFileName().toString().endsWith(".json"));
		// rc.7 held player-edited bytes as loose files in one tree per pack; each is ingested into CAS once.
		List<Path> overlayTrees = children(overlaysRoot, tree -> Files.isDirectory(tree, LinkOption.NOFOLLOW_LINKS));
		List<Path> compactionFiles = legacyCompactionFiles(storage.historyDirectory());

		List<Path> sidecars = List.of(legacyActive, legacySelections, legacyRelay, legacyPending);
		if (sidecars.stream().noneMatch(file -> Files.exists(file, LinkOption.NOFOLLOW_LINKS)) && overlayFiles.isEmpty()
				&& overlayTrees.isEmpty() && compactionFiles.isEmpty()) {
			return;
		}

		LegacyGroupSelectionMigration.PolicyLookup policies = storage.rc7Policies();
		LegacyGroupSelectionMigration.migrateActiveState(legacyActive, policies);
		try {
			LegacyGroupSelectionMigration.migrateClientSelections(legacySelections, policies);
		} catch (ConfigTools.ConfigException | IllegalArgumentException unusable) {
			DurableFiles.setAside(legacySelections, "Legacy rc.7 client group selections", unusable);
		}

		ActivePointerView active = ClientStateFiles.legacyActive(gameDir).map(ActivePointerView::of).orElse(null);
		SelectionJsons.ClientSelectionStoreFields selections = Durable.rebuildable(
				legacySelections, SelectionJsons.ClientSelectionStoreFields.class, "Client group selection", fields -> {
					if (fields.schemaVersion != 2) {
						throw new IllegalArgumentException(
								"Unsupported legacy selection schema " + fields.schemaVersion);
					}
					return fields;
				}).readUnlocked().orElse(null);
		ClientStorageJsons.RelayConsentFields relay = Durable
				.rebuildable(legacyRelay, ClientStorageJsons.RelayConsentFields.class, "Relay consent")
				.readUnlocked()
				.orElse(null);
		ClientConfigJsons.PendingInstallFields pending = ConfigTools
				.read(legacyPending, ClientConfigJsons.PendingInstallFields.class)
				.orElse(null);
		List<LegacyOverlayRow> overlayRows = new ArrayList<>();
		for (Path overlayJson : overlayFiles) {
			if (!Files.isRegularFile(overlayJson, LinkOption.NOFOLLOW_LINKS)) continue;
			String fileName = overlayJson.getFileName().toString();
			String packId = fileName.substring(0, fileName.length() - ".json".length());
			if (ModpackId.isValid(packId)) {
				ClientStorageJsons.ClientOverlayFields overlay = Durable
						.unique(overlayJson, ClientStorageJsons.ClientOverlayFields.class, "Client overlay state")
						.readUnlocked()
						.orElse(null);
				if (overlay != null && overlay.deletedPaths != null && !overlay.deletedPaths.isEmpty()) {
					for (String path : overlay.deletedPaths) {
						overlayRows.add(
								new LegacyOverlayRow(
										packId, new ClientOverlaySnapshot.Row(
												LogicalPath.normalize(path), "", -1, ClientOverlaySnapshot.REMOVED)));
					}
				}
			}
		}
		List<Path> importedOverlayTrees = new ArrayList<>();
		for (Path overlayTree : overlayTrees) {
			String packId = overlayTree.getFileName().toString();
			if (!ModpackId.isValid(packId)) continue;
			Map<String, FileState> refs = ingestOverlayTree(storage, overlayTree);
			importedOverlayTrees.add(overlayTree);
			for (var ref : refs.entrySet()) {
				overlayRows.add(
						new LegacyOverlayRow(
								packId, new ClientOverlaySnapshot.Row(ref.getKey(), "", -1, ref.getValue())));
			}
		}

		boolean[] changed = {false};
		files.mutate(state -> {
			if (active != null && state.active == null) {
				state.active = active;
				changed[0] = true;
			}
			if (selections != null && selections.selections != null) {
				for (var entry : selections.selections.entrySet()) {
					if (ModpackId.isValid(entry.getKey()) && entry.getValue() != null
							&& !state.selections.containsKey(entry.getKey())) {
						state.selections.put(entry.getKey(), entry.getValue().toIntent());
						changed[0] = true;
					}
				}
			}
			if (relay != null && relay.modpackIds != null) {
				for (String id : relay.modpackIds) {
					if (ModpackId.isValid(id) && state.relayedPacks.add(id)) changed[0] = true;
				}
			}
			if (pending != null && pending.modpackId != null && !pending.modpackId.isBlank()
					&& state.pendingInstall.isBlank()) {
				state.pendingInstall = pending.modpackId;
				changed[0] = true;
			}
			for (LegacyOverlayRow entry : overlayRows) {
				changed[0] |= putLegacyRow(state, entry.packId, entry.row);
			}
		});

		if (changed[0]) {
			LOGGER.info("Migrated legacy client state files into {}", files.stateFile());
		}

		// Delete migrated legacy files only after state.json durably holds every overlay ref; the bytes are in CAS.
		for (Path sidecar : sidecars) Files.deleteIfExists(sidecar);
		for (Path overlayJson : overlayFiles) Files.deleteIfExists(overlayJson);
		for (Path overlayTree : importedOverlayTrees) FileTrees.delete(overlayTree);
		if (Files.isDirectory(overlaysRoot, LinkOption.NOFOLLOW_LINKS)) {
			if (children(overlaysRoot, any -> true).isEmpty()) Files.deleteIfExists(overlaysRoot);
		}
		for (Path compaction : compactionFiles) Files.deleteIfExists(compaction);
	}

	private record LegacyOverlayRow(String packId, ClientOverlaySnapshot.Row row) {}

	/**
	 * rc.7 recorded no version an edit was made against, so its rows land as legacy rows; an existing row for the path
	 * is newer and wins, which keeps a repeated interrupted import from overwriting a capture made since.
	 */
	private static boolean putLegacyRow(MutableClientState state, String packId, ClientOverlaySnapshot.Row row) {
		List<ClientOverlaySnapshot.Row> rows = state.overlays.computeIfAbsent(packId, ignored -> new ArrayList<>());
		for (ClientOverlaySnapshot.Row existing : rows) {
			if (PathFold.key(existing.path()).equals(row.key().foldedPath())) return false;
		}
		rows = new ArrayList<>(rows);
		rows.add(row);
		state.overlays.put(packId, rows);
		return true;
	}

	/**
	 * Copies every file of one rc.7 overlay tree into CAS and returns its refs. The tree is only deleted after the refs
	 * are durably in {@code state.json}, so an interrupted boot can repeat the import without losing an edit.
	 */
	private static Map<String, FileState> ingestOverlayTree(ClientStorage storage, Path root) throws IOException {
		List<Path> ordered = new ArrayList<>();
		Files.walkFileTree(root, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
					throws IOException {
				if (!directory.equals(root) && FileTrees.isRedirectingLink(directory)) {
					throw new IOException("Client overlay contains a symbolic link: " + directory);
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
				if (FileTrees.isRedirectingLink(file) || !attributes.isRegularFile()) {
					throw new IOException("Client overlay contains an unsupported entry: " + file);
				}
				ordered.add(file);
				return FileVisitResult.CONTINUE;
			}
		});
		ordered.sort(Path::compareTo);
		Map<String, FileState> refs = new TreeMap<>();
		for (Path file : ordered) {
			long size = Files.size(file);
			String hash = HashUtils.normalizeSha1(HashUtils.hashFile(file));
			Path object = storage.objectFile(hash);
			if (!FileIntegrity.matchesSize(object, size)) {
				VerifiedFileTransfer.publish(
						VerifiedFileTransfer.Request.of(
								file, object, size, hash, VerifiedFileTransfer.How.COPY,
								VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE));
			}
			refs.put(LogicalPath.normalize(root.relativize(file).toString()), new FileState(hash, size, true));
		}
		return refs;
	}

	static void runtime(ClientStateFiles files, ClientStorage storage) throws IOException {
		Path gameDir = storage.gameDirectory();
		Path legacyRestart = gameDir.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE).normalize();
		Path legacyStuck = gameDir.resolve(StoragePaths.LEGACY_CLIENT_STUCK_TRANSACTION_STATE_FILE).normalize();

		ClientStorageJsons.ClientRuntimeFields current = files.readRuntimeLenient();

		// Unusable sidecar content is set aside as evidence by the rebuildable fate; real IO trouble propagates so the next boot retries.
		ClientStorageJsons.LoopGuardFields restartLoop = current.restartLoop == null
				? readLegacyLoop(legacyRestart, "rc.7 restart loop guard")
				: null;
		ClientStorageJsons.LoopGuardFields stuckLoop = current.stuckTransactionLoop == null
				? readLegacyLoop(legacyStuck, "rc.7 stuck transaction guard")
				: null;
		if (restartLoop != null || stuckLoop != null) {
			files.updateRuntime(runtime -> {
				if (runtime.restartLoop == null) runtime.restartLoop = restartLoop;
				if (runtime.stuckTransactionLoop == null) runtime.stuckTransactionLoop = stuckLoop;
			});
		}

		Files.deleteIfExists(legacyRestart);
		Files.deleteIfExists(legacyStuck);
		Files.deleteIfExists(gameDir.resolve(StoragePaths.LEGACY_CLIENT_HOST_VALIDATORS_FILE));
		Files.deleteIfExists(gameDir.resolve(StoragePaths.LEGACY_CLIENT_CONTENT_TEMP_FILE));
		Files.deleteIfExists(gameDir.resolve(StoragePaths.LEGACY_CLIENT_JOURNAL_TEMP_FILE));
	}

	/** An exhausted or blank guard has nothing to carry over; an unknown schema is unusable content. */
	private static ClientStorageJsons.LoopGuardFields readLegacyLoop(Path file, String description) throws IOException {
		ClientStorageJsons.LoopGuardFields parsed = Durable
				.rebuildable(file, ClientStorageJsons.LoopGuardFields.class, description, fields -> {
					if (fields.schemaVersion != 1) {
						throw new IllegalArgumentException("Unsupported loop guard schema " + fields.schemaVersion);
					}
					return fields;
				})
				.readUnlocked()
				.orElse(null);
		return parsed != null && parsed.fingerprint != null && !parsed.fingerprint.isBlank()
				&& parsed.allowedRestarts > 0 ? parsed : null;
	}

	/** The marker an old Clean up left per pack; nothing reads it, so it is only deleted. */
	private static List<Path> legacyCompactionFiles(Path historyDir) throws IOException {
		return children(historyDir, pack -> Files.isDirectory(pack, LinkOption.NOFOLLOW_LINKS)).stream()
				.map(pack -> pack.resolve("compaction.json"))
				.filter(file -> Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
				.toList();
	}

	private static List<Path> children(Path directory, Predicate<Path> wanted) throws IOException {
		if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return List.of();
		try (Stream<Path> entries = Files.list(directory)) {
			return entries.filter(wanted).sorted().toList();
		}
	}
}
