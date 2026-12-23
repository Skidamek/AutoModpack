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

import pl.skidam.automodpack_core.config.merge.ConfigMerger;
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
 * edit of the version it launched with. A config file packs merge settings into is the player's own whatever the game
 * launched with, so what the game wrote stays and the settings are merged into it again.
 */
public final class InGameSession {
	private static final Logger LOGGER = LogManager.getLogger(InGameSession.class);

	private InGameSession() {}

	/** Saves the editable versions the game launched with, before the session's first commit moves the active generation. */
	static void start(ClientStorage storage) throws IOException {
		if (!storage.sessionWrites().started()) storage.writeSessionWrites(launchedSession(storage));
	}

	/**
	 * Remembers the editable game-directory files this in-game commit wrote: the running game still holds what it loaded
	 * at launch and may write it back over them before it exits.
	 */
	static void recordWrites(ClientStorage storage, UpdateTransaction transaction, List<FileEdit> landed)
			throws IOException {
		SessionWrites session = storage.sessionWrites();
		Set<String> tracked = new HashSet<>(session.entries().keySet());
		Set<String> merged = new HashSet<>();
		ModpackJsons.ModpackContentFields flat = null;
		try {
			flat = activeTarget(storage);
		} catch (MissingGenerationContentException gone) {
			LOGGER.warn(
					"The active modpack's records are gone; only files from earlier in this session are watched", gone);
		}
		if (flat != null && flat.list != null) {
			for (var item : flat.list) {
				if (item == null || item.file == null) continue;
				if (item.editable || item.merge) {
					(item.merge ? merged : tracked).add(PathFold.key(LogicalPath.normalize(item.file)));
				}
			}
		}
		for (String path : receiptPaths(transaction.mergeReceiptPuts)) merged.add(PathFold.key(path));
		addMergeRemovalPaths(merged, transaction.mergeReceiptRemovals);
		tracked.addAll(merged);
		Map<String, UpdatePlan.FileState> writes = new TreeMap<>();
		for (FileEdit operation : landed) {
			if (operation.root() != Root.GAME_DIR) continue;
			String path = UpdateTransactionValidator.normalizeOperationPath(operation.relativePath());
			if (!session.launchedEditable(path) && !tracked.contains(PathFold.key(path))) continue;
			writes.put(
					path, operation.operation() == OperationType.DELETE ? ClientOverlaySnapshot.REMOVED
							: new UpdatePlan.FileState(operation.expectedHash(), operation.expectedSize(), true));
		}
		storage.writeSessionWrites(session.plus(writes, merged));
	}

	/** The player brought {@code path} back, so that is what the next boot leaves there when a commit of this session wrote or removed it. */
	static void recordRestored(ClientStorage storage, String path, UpdatePlan.Content content) throws IOException {
		SessionWrites session = storage.sessionWrites();
		SessionWrites.Entry written = session.get(path);
		if (written == null) return;
		storage.writeSessionWrites(
				session.plus(
						Map.of(written.path(), new UpdatePlan.FileState(content.sha1(), content.size(), true)),
						Set.of()));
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
		ModpackJsons.ModpackContentFields active = activeTarget(storage);
		Map<String, Map<String, MergeReceipt>> merges = storage.mergeReceipts();
		if (active == null || active.list == null) return SessionWrites.launched("", List.of(), merges);
		List<SessionWrites.Base> bases = new ArrayList<>();
		for (var item : active.list) {
			if (item != null && item.editable && !item.merge && item.file != null && item.sha1 != null) {
				bases.add(new SessionWrites.Base(LogicalPath.normalize(item.file), item.sha1, item.size));
			}
		}
		return SessionWrites.launched(active.modpackId, bases, merges);
	}

	private static ModpackJsons.ModpackContentFields activeTarget(ClientStorage storage) throws IOException {
		return new ClientGenerationStore(storage).readActiveTarget()
				.map(SelectedModpackTarget::flatTarget)
				.orElse(null);
	}

	/**
	 * The boot's first step after a session whose in-game commits wrote editable files: the game that kept running may
	 * have written its launched copy back over them. Its bytes are kept as an edit of the version it launched with, the
	 * written bytes go back in place so this boot runs on the new version, and the record is cleared. A path the pending
	 * transaction still owes is left to its landing. A transaction whose state is not committed yet does not say what is
	 * merged into a file, so merged files wait for the settle after it.
	 */
	public static void settle(ClientStorage storage) throws IOException {
		Objects.requireNonNull(storage, "storage");
		if (!storage.sessionWrites().started()) return;
		storage.apply(() -> {
			SessionWrites current = storage.sessionWrites();
			if (!current.started()) return null;
			Set<String> owed = new HashSet<>();
			Set<String> merged = new TreeSet<>();
			current.merges().values().forEach(pack -> merged.addAll(MergeReceipt.mergedPaths(pack)));
			storage.mergeReceipts().values().forEach(pack -> merged.addAll(MergeReceipt.mergedPaths(pack)));
			UpdateJournal.Cursor pending = new UpdateJournal(storage).read();
			for (SessionWrites.Entry entry : current.entries().values()) {
				if (entry.merged()) merged.add(entry.path());
			}
			for (FileEdit row : OwedFiles.of(storage, pending).rows()) {
				if (row.root() == Root.GAME_DIR) owed.add(PathFold.key(LogicalPath.normalize(row.relativePath())));
			}
			if (pending != null && !pending.committed()) {
				merged.addAll(receiptPaths(pending.transaction().mergeReceiptPuts));
				for (String path : merged) owed.add(PathFold.key(path));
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
				Set<String> kept = new HashSet<>();
				Set<String> remerged = recognizeMerged(storage, current, diverged.keySet(), merged, kept);
				StateHistory.snapshotIfDirty(
						storage, keys, ClientStateJournal.Kind.LIVE, modpackId, "before-session-settle");
				int restored = mergeAgain(storage, cache, remerged);
				for (SessionWrites.Entry written : diverged.keySet()) {
					if (remerged.contains(written.path()) || kept.contains(written.path())) continue;
					if (restoreWritten(storage, cache, written.path(), written.written())) {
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

	private static Set<String> receiptPaths(Map<String, Map<String, MergeReceipt>> receipts) {
		Set<String> paths = new TreeSet<>();
		if (receipts != null) receipts.values().forEach(pack -> paths.addAll(pack.keySet()));
		return paths;
	}

	/**
	 * The files among {@code diverged} that the active pack merges into, or no pack does anymore, so what belongs in them
	 * can be worked out from what the game wrote. A game that wrote its launched copy back also brought back what was
	 * merged into that copy, and that is recorded again here. A file the player went back to can hold settings of a pack
	 * that is not here anymore: what they changed in it since then is {@code kept} as it is.
	 */
	private static Set<String> recognizeMerged(
			ClientStorage storage,
			SessionWrites session,
			Set<SessionWrites.Entry> diverged,
			Set<String> merged,
			Set<String> kept) throws IOException {
		ModpackJsons.ModpackContentFields target;
		try {
			target = activeTarget(storage);
		} catch (MissingGenerationContentException e) {
			return Set.of();
		}
		Set<String> whole = new HashSet<>();
		if (target != null && target.list != null) {
			for (var item : target.list) {
				if (item != null && item.file != null && !item.merge) whole.add(LogicalPath.normalize(item.file));
			}
		}
		Set<String> wanted = ClientMergeResolver.mergedItems(target).keySet();
		Map<String, Map<String, MergeReceipt>> known = storage.mergeReceipts();
		Set<String> recognized = new TreeSet<>();
		Set<String> launched = new TreeSet<>();
		for (SessionWrites.Entry written : diverged) {
			String path = written.path();
			MergeReceipt now = merged(known, path);
			if (!merged.contains(path) || whole.contains(path)) continue;
			Path live = storage.gamePath(path);
			byte[] content = Files.isRegularFile(live) ? Files.readAllBytes(live) : null;
			boolean fromWritten = ConfigMerger.startedFromWritten(path, content, merged(session.merges(), path), now);
			if (now != null && !wanted.contains(path)) {
				if (fromWritten) kept.add(path);
				continue;
			}
			recognized.add(path);
			if (!fromWritten) launched.add(path);
		}
		if (!launched.isEmpty()) {
			storage.stateFiles().mutate(state -> {
				for (String path : launched) state.takeMerges(session.merges(), path);
				return null;
			});
		}
		return recognized;
	}

	/** The receipt of the one pack that has settings in the file at {@code path}, or null when none has. */
	private static MergeReceipt merged(Map<String, Map<String, MergeReceipt>> receipts, String path) {
		for (var pack : receipts.values()) {
			MergeReceipt receipt = pack.get(path);
			if (receipt != null && receipt.isMerged()) return receipt;
		}
		return null;
	}

	/** Brings the packs' settings in {@code paths} up to date and returns how many files that changed. */
	private static int mergeAgain(ClientStorage storage, FileCache cache, Set<String> paths) throws IOException {
		if (paths.isEmpty()) return 0;
		ClientMergeResolver.Resolution resolution = ClientMergeResolver
				.resolve(storage, activeTarget(storage), paths::contains);
		// The receipts go first: what a crash leaves is still the launched copy, which the next boot recognizes again.
		storage.stateFiles().mutate(state -> {
			state.applyMerges(resolution.receiptPuts(), resolution.receiptRemovals());
			return null;
		});
		int changed = 0;
		for (var entry : resolution.edits().entrySet()) {
			ClientMergeResolver.ResolvedEdit edit = entry.getValue();
			if (edit.action() == ClientMergeResolver.Action.NOOP) continue;
			FileState wanted = ClientOverlaySnapshot.REMOVED;
			if (edit.action() == ClientMergeResolver.Action.INSTALL) {
				if (edit.content() == null) {
					LOGGER.warn(
							"The pack's settings for {} are unavailable locally; keeping what the game wrote",
							entry.getKey());
					continue;
				}
				ClientObjectStore.storeObject(storage, edit.sha1(), edit.content());
				wanted = new FileState(edit.sha1(), edit.size(), true);
			}
			if (restoreWritten(storage, cache, entry.getKey(), wanted)) changed++;
		}
		return changed;
	}

	/**
	 * A commit wrote the final bytes of {@code landed} while the game is stopped, so no session write over them is owed
	 * anymore and a later boot must not put one back. What the commit already wrote in game is still to be settled.
	 */
	static void supersede(ClientStorage storage, List<FileEdit> landed) throws IOException {
		SessionWrites session = storage.sessionWrites();
		if (!session.started()) return;
		Set<String> written = new HashSet<>();
		for (FileEdit file : landed) {
			if (file.root() == Root.GAME_DIR) {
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
	 * Keeps what the running game wrote over an editable file that is still owed, as an edit of the version it launched
	 * with, before anything is planned or written over it. A file that still holds what the owed change found there holds
	 * no new edit.
	 */
	static void captureOwed(ClientStorage storage, OwedFiles owed) throws IOException {
		if (owed.isEmpty()) return;
		SessionWrites session = storage.sessionWrites();
		if (!session.started() || session.pack().isEmpty()) return;
		OverlayCapture captures = new OverlayCapture(storage);
		for (FileEdit row : owed.rows()) {
			if (row.root() != Root.GAME_DIR) continue;
			SessionWrites.Base base = session.launchedBase(row.relativePath());
			if (base == null || !owed.drifted(row)) continue;
			FileState live = observeLive(storage.gamePath(row.relativePath()), storage.identity().files);
			captures.record(
					session.pack(), LogicalPath.normalize(row.relativePath()), base.sha1(), base.size(),
					live == null ? ClientOverlaySnapshot.REMOVED : live, false);
		}
		captures.persist();
	}

	static FileState observeLive(Path live, FileCache cache) throws IOException {
		FileCache.StatSnapshot snapshot;
		try {
			snapshot = FileCache.statSnapshot(live);
		} catch (NoSuchFileException missing) {
			return null;
		}
		if (!snapshot.isTrackedRegularFile()) return null;
		return new FileState(cache.getOrComputeHashEditable(live, snapshot), snapshot.size(), true);
	}

	private static boolean restoreWritten(ClientStorage storage, FileCache cache, String path, FileState written)
			throws IOException {
		Path live = storage.gamePath(path);
		if (!written.regularFile()) {
			if (Files.deleteIfExists(live)) {
				LOGGER.info("Removed {} again: the running game wrote it back", path);
			}
			return true;
		}
		Path object = storage.objectFile(written.sha1());
		if (!FileIntegrity.matchesNamed(object, written.size(), written.sha1(), cache)) {
			LOGGER.warn("The updated version of {} is unavailable locally; keeping what the game wrote", path);
			return false;
		}
		ClientObjectStore.leaseForPlan(storage, Set.of(written.sha1()));
		VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request
						.of(
								object, live, written.size(), written.sha1(), VerifiedFileTransfer.How.COPY,
								VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE)
						.cache(cache));
		LOGGER.info("Put the updated {} back: the running game wrote its launched copy over it", path);
		return true;
	}

	private static String activeModpackId(ClientStorage storage) throws IOException {
		ActivePointerView active = storage.activePointer();
		return active == null ? null : active.modpackId();
	}
}
