package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * The boot's first step after a session that applied updates in game: whatever the still-running game wrote over the
 * files those commits wrote is an edit of the version it launched with ({@link SessionWrites}).
 */
public final class SessionSettle {
	private static final Logger LOGGER = LogManager.getLogger(SessionSettle.class);

	private SessionSettle() {}

	/**
	 * The boot's first step after a session whose in-game commits wrote editable files: the game that kept running may
	 * have written its launched copy back over them. Its bytes are kept as an edit of the version it launched with, the
	 * written bytes go back in place so this boot runs on the new version, and the record is cleared. A path the pending
	 * transaction still owes is left to its replay.
	 */
	public static void settle(ClientStorage storage) throws IOException {
		Objects.requireNonNull(storage, "storage");
		if (!storage.sessionWrites().started()) return;
		ClientStorageMutation.run(storage, () -> {
			SessionWrites session = storage.sessionWrites();
			if (!session.started()) return null;
			Set<String> owed = new HashSet<>();
			UpdateJournal.Cursor pending = new UpdateJournal(storage).read();
			if (pending != null) {
				for (FileEdit operation : pending.transaction().plan().operations()) {
					if (operation.root() == Root.GAME_DIR) {
						owed.add(PathFold.key(LogicalPath.normalize(operation.relativePath())));
					}
				}
			}
			FileCache cache = storage.identity().files;
			OverlayCapture captures = new OverlayCapture(storage);
			Map<SessionWrites.Entry, FileState> diverged = new LinkedHashMap<>();
			for (SessionWrites.Entry written : session.entries().values()) {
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
			if (!diverged.isEmpty()) {
				Set<InstanceTree.Key> keys = new TreeSet<>(InstanceTree.Key.ORDER);
				for (SessionWrites.Entry written : diverged.keySet()) {
					keys.add(new InstanceTree.Key(Root.GAME_DIR, "", written.path()));
				}
				String modpackId = activeModpackId(storage);
				StateHistory.snapshotIfDirty(
						storage, keys, ClientStateJournal.Kind.LIVE, modpackId, "before-session-settle");
				for (SessionWrites.Entry written : diverged.keySet()) restoreWritten(storage, cache, written);
				StateHistory.snapshotIfDirty(
						storage, keys, ClientStateJournal.Kind.SYNC_BACK, modpackId,
						"session-settle-" + diverged.size());
			}
			storage.writeSessionWrites(SessionWrites.NONE);
			return null;
		});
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

	private static void restoreWritten(ClientStorage storage, FileCache cache, SessionWrites.Entry written)
			throws IOException {
		Path live = storage.gamePath(written.path());
		if (!written.written().regularFile()) {
			if (Files.deleteIfExists(live)) {
				LOGGER.info("Removed {} again: the running game wrote it back", written.path());
			}
			return;
		}
		Path object = storage.objectFile(written.written().sha1());
		if (!FileIntegrity.matchesNamed(object, written.written().size(), written.written().sha1(), cache)) {
			LOGGER.warn(
					"The updated version of {} is unavailable locally; keeping what the game wrote", written.path());
			return;
		}
		ClientObjectStore.leaseForPlan(storage, Set.of(written.written().sha1()));
		VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request.of(
						object, live, written.written().size(), written.written().sha1(), VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE).cache(cache));
		LOGGER.info("Put the updated {} back: the running game wrote its launched copy over it", written.path());
	}

	private static String activeModpackId(ClientStorage storage) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		return active == null ? null : active.modpackId;
	}
}
