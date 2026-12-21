package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * The updates applied while the game keeps running on what it loaded at launch ({@link SessionWrites}): each in-game
 * commit records the editable files it wrote, and the next boot settles whatever the game wrote back over them as an
 * edit of the version it launched with.
 */
public final class InGameSession {
	private static final Logger LOGGER = LogManager.getLogger(InGameSession.class);

	private InGameSession() {}

	/**
	 * Remembers the editable game-directory files this in-game commit wrote: the running game still holds what it loaded
	 * at launch and may write it back over them before it exits. The session's first commit saves the editable versions
	 * the game launched with, the active generation before any commit of this session moved it.
	 */
	static void recordWrites(
			ClientStorage storage,
			UpdateTransaction transaction,
			SelectedModpackTarget resolved,
			Set<FileEdit> held) throws IOException {
		SessionWrites session = storage.sessionWrites();
		if (!session.started()) session = launchedSession(storage);
		Set<String> tracked = new HashSet<>();
		ModpackJsons.ModpackContentFields flat = resolved == null ? null : resolved.flatTarget();
		if (flat != null && flat.list != null) {
			for (var item : flat.list) {
				if (item != null && (item.editable || item.merge) && item.file != null) {
					tracked.add(PathFold.key(LogicalPath.normalize(item.file)));
				}
			}
		}
		addMergePaths(tracked, transaction.mergeReceiptPuts);
		addMergeRemovalPaths(tracked, transaction.mergeReceiptRemovals);
		Map<String, UpdatePlan.FileState> writes = new TreeMap<>();
		for (FileEdit operation : transaction.plan().operations()) {
			if (operation.root() != Root.GAME_DIR || held.contains(operation)) continue;
			String path = UpdateTransactionValidator.normalizeOperationPath(operation.relativePath());
			if (!session.launchedEditable(path) && !tracked.contains(PathFold.key(path))) continue;
			writes.put(
					path, operation.operation() == OperationType.DELETE ? ClientOverlaySnapshot.REMOVED
							: new UpdatePlan.FileState(operation.expectedHash(), operation.expectedSize(), true));
		}
		storage.writeSessionWrites(session.plus(writes));
	}

	/**
	 * Drops paths that a live reloader loaded into the running game's memory, so subsequent player edits on top of the
	 * reloaded state are not treated as stale launched-copy overwrites on the next boot.
	 */
	static void clearReloaded(ClientStorage storage, Set<String> reloadedPaths) throws IOException {
		if (reloadedPaths == null || reloadedPaths.isEmpty()) return;
		SessionWrites session = storage.sessionWrites();
		if (!session.started()) return;
		Set<String> reloadedKeys = new HashSet<>(reloadedPaths.size());
		for (String path : reloadedPaths) {
			if (path != null && !path.isBlank()) reloadedKeys.add(PathFold.key(LogicalPath.normalize(path)));
		}
		Set<String> kept = new HashSet<>();
		for (SessionWrites.Entry entry : session.entries().values()) {
			String key = PathFold.key(entry.path());
			if (!reloadedKeys.contains(key)) kept.add(key);
		}
		if (kept.size() == session.entries().size()) return;
		storage.writeSessionWrites(kept.isEmpty() ? SessionWrites.NONE : session.retainEntries(kept));
	}

	private static void addMergePaths(Set<String> tracked, Map<String, Map<String, MergeReceipt>> puts) {
		if (puts == null) return;
		for (var pack : puts.values()) {
			if (pack == null) continue;
			for (String path : pack.keySet()) {
				if (path != null) tracked.add(PathFold.key(LogicalPath.normalize(path)));
			}
		}
	}

	private static void addMergeRemovalPaths(Set<String> tracked, Map<String, Set<String>> removals) {
		if (removals == null) return;
		for (Set<String> paths : removals.values()) {
			if (paths == null) continue;
			for (String path : paths) {
				if (path != null) tracked.add(PathFold.key(LogicalPath.normalize(path)));
			}
		}
	}

	private static SessionWrites launchedSession(ClientStorage storage) throws IOException {
		ModpackJsons.ModpackContentFields active = new ClientGenerationStore(storage).readActiveTarget()
				.map(SelectedModpackTarget::flatTarget)
				.orElse(null);
		if (active == null || active.list == null) return SessionWrites.launched("", List.of());
		List<SessionWrites.Base> bases = new ArrayList<>();
		for (var item : active.list) {
			if (item != null && item.editable && !item.merge && item.file != null && item.sha1 != null) {
				bases.add(new SessionWrites.Base(LogicalPath.normalize(item.file), item.sha1, item.size));
			}
		}
		return SessionWrites.launched(active.modpackId, bases);
	}

	/**
	 * The boot's first step after a session whose in-game commits wrote editable files: the game that kept running may
	 * have written its launched copy back over them. Its bytes are kept as an edit of the version it launched with, the
	 * written bytes go back in place so this boot runs on the new version, and the record is cleared. A path the pending
	 * transaction still owes is left to its replay; a transaction that already published its live files never writes them
	 * again, so its paths are settled here.
	 */
	public static void settle(ClientStorage storage) throws IOException {
		Objects.requireNonNull(storage, "storage");
		if (!storage.sessionWrites().started()) return;
		storage.apply(() -> {
			SessionWrites current = storage.sessionWrites();
			if (!current.started()) return null;
			Set<String> owed = new HashSet<>();
			UpdateJournal.Cursor pending = new UpdateJournal(storage).read();
			if (pending != null && !pending.published()) {
				for (FileEdit operation : pending.transaction().plan().operations()) {
					if (operation.root() == Root.GAME_DIR) {
						owed.add(PathFold.key(LogicalPath.normalize(operation.relativePath())));
					}
				}
			}
			FileCache cache = storage.identity().files;
			OverlayCapture captures = new OverlayCapture(storage);
			Map<SessionWrites.Entry, FileState> diverged = new LinkedHashMap<>();
			for (SessionWrites.Entry written : current.entries().values()) {
				if (owed.contains(PathFold.key(written.path()))) continue;
				FileState live = observeLive(storage.gamePath(written.path()), cache);
				if (written.holds(live)) continue;
				FileState state = live == null ? ClientOverlaySnapshot.REMOVED : live;
				if (written.hasBase()) {
					captures.record(
							written.pack(), written.path(), written.baseSha1(), written.baseSize(), state, false);
				}
				diverged.put(written, state);
			}
			captures.persist();
			Set<String> retained = new HashSet<>(owed);
			if (!diverged.isEmpty()) {
				Set<InstanceTree.Key> keys = new TreeSet<>(InstanceTree.Key.ORDER);
				for (SessionWrites.Entry written : diverged.keySet()) {
					keys.add(new InstanceTree.Key(Root.GAME_DIR, "", written.path()));
				}
				String modpackId = activeModpackId(storage);
				StateHistory.snapshotIfDirty(
						storage, keys, ClientStateJournal.Kind.LIVE, modpackId, "before-session-settle");
				int restored = 0;
				for (SessionWrites.Entry written : diverged.keySet()) {
					if (restoreWritten(storage, cache, written)) {
						restored++;
					} else {
						retained.add(PathFold.key(written.path()));
					}
				}
				if (restored > 0) {
					StateHistory.snapshotIfDirty(
							storage, keys, ClientStateJournal.Kind.SYNC_BACK, modpackId, "session-settle-" + restored);
				}
			}
			storage.writeSessionWrites(retained.isEmpty() ? SessionWrites.NONE : current.retainEntries(retained));
			return null;
		});
	}

	/**
	 * A commit that finished while the game is stopped wrote the final bytes of its paths, so no session write over them
	 * is owed anymore and a later boot must not put one back.
	 */
	static void supersede(ClientStorage storage, UpdateTransaction transaction) throws IOException {
		SessionWrites session = storage.sessionWrites();
		if (!session.started()) return;
		Set<String> written = new HashSet<>();
		for (FileEdit file : transaction.plan().files()) {
			if (file.root() == Root.GAME_DIR && file.hasWork()) {
				written.add(PathFold.key(LogicalPath.normalize(file.relativePath())));
			}
		}
		Set<String> kept = new HashSet<>();
		for (SessionWrites.Entry entry : session.entries().values()) {
			String key = PathFold.key(entry.path());
			if (!written.contains(key)) kept.add(key);
		}
		if (kept.isEmpty()) {
			storage.writeSessionWrites(SessionWrites.NONE);
		} else if (kept.size() < session.entries().size()) {
			storage.writeSessionWrites(session.retainEntries(kept));
		}
	}

	/**
	 * Before replaying an owed in-game transaction after the game has exited (either in boot recovery or the detached
	 * helper), captures any live edits the exiting game made to owed editable files against the version it launched
	 * with, before replay overwrites them.
	 */
	static void captureOwedBeforeReplay(ClientStorage storage, UpdateTransaction transaction) throws IOException {
		SessionWrites session = storage.sessionWrites();
		if (!session.started() || session.pack().isEmpty()) return;
		FileCache cache = storage.identity().files;
		OverlayCapture captures = new OverlayCapture(storage);
		for (FileEdit operation : transaction.plan().operations()) {
			if (operation.root() != Root.GAME_DIR) continue;
			String path = UpdateTransactionValidator.normalizeOperationPath(operation.relativePath());
			SessionWrites.Base base = session.launchedBase(path);
			if (base == null) continue;
			FileState live = observeLive(storage.gamePath(path), cache);
			FileState destination = operation.operation() == OperationType.DELETE ? ClientOverlaySnapshot.REMOVED
					: new FileState(operation.expectedHash(), operation.expectedSize(), true);
			if (matchesState(destination, live)) continue;
			FileState state = live == null ? ClientOverlaySnapshot.REMOVED : live;
			captures.record(session.pack(), path, base.sha1(), base.size(), state, false);
		}
		captures.persist();
	}

	private static boolean matchesState(FileState expected, FileState observed) {
		if (!expected.regularFile()) return observed == null || !observed.regularFile();
		return observed != null && observed.regularFile() && observed.size() == expected.size()
				&& expected.sha1().equalsIgnoreCase(observed.sha1());
	}

	private static FileState observeLive(Path live, FileCache cache) throws IOException {
		FileCache.StatSnapshot snapshot;
		try {
			snapshot = FileCache.statSnapshot(live);
		} catch (NoSuchFileException missing) {
			return null;
		}
		if (!snapshot.isTrackedRegularFile()) return null;
		return new FileState(cache.getOrComputeHashEditable(live, snapshot), snapshot.size(), true);
	}

	private static boolean restoreWritten(ClientStorage storage, FileCache cache, SessionWrites.Entry written)
			throws IOException {
		Path live = storage.gamePath(written.path());
		if (!written.written().regularFile()) {
			if (Files.deleteIfExists(live)) {
				LOGGER.info("Removed {} again: the running game wrote it back", written.path());
			}
			return true;
		}
		Path object = storage.objectFile(written.written().sha1());
		if (!FileIntegrity.matchesNamed(object, written.written().size(), written.written().sha1(), cache)) {
			LOGGER.warn(
					"The updated version of {} is unavailable locally; keeping what the game wrote", written.path());
			return false;
		}
		ClientObjectStore.leaseForPlan(storage, Set.of(written.written().sha1()));
		VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request.of(
						object, live, written.written().size(), written.written().sha1(), VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE).cache(cache));
		LOGGER.info("Put the updated {} back: the running game wrote its launched copy over it", written.path());
		return true;
	}

	private static String activeModpackId(ClientStorage storage) throws IOException {
		ActivePointerView active = storage.activePointer();
		return active == null ? null : active.modpackId();
	}
}
