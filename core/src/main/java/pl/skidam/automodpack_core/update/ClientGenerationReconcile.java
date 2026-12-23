package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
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
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.ClientGenerationDiff.Result;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The one editable-state mutation over an observation ({@link ClientGenerationDiff}): the player's edits of the installed
 * generation become overlay rows, and pack-owned files that drifted are put back.
 */
public final class ClientGenerationReconcile {
	private static final Logger LOGGER = LogManager.getLogger(ClientGenerationReconcile.class);

	private ClientGenerationReconcile() {}

	/**
	 * The one editable-state mutation: records what the player did to every editable path of the installed generation, as
	 * an overlay row against the exact version installed there. Live bytes equal to that version forget its row, a missing
	 * file records a removal, and anything else records the player's bytes. It never looks at the target, so it answers
	 * the same before and after the player's consent. A path an in-game commit wrote this session is the exception: a
	 * change over the written bytes came from the game still running on what it launched with, so it is an edit of that
	 * launched version. Pack-owned files that drifted are put back (the sync-back).
	 */
	public static Result reconcile(ClientStorage storage, Result observed) throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(observed, "observed");
		FileCache cache = storage.identity().files;
		ModpackJsons.ModpackContentFields installed = observed.installed();
		// The quick sync verdict observes no overlay and captures nothing; every plan captures before it reads rows.
		boolean capture = observed.installedOverlay() != null;
		if (capture) InGameSession.captureOwed(storage, observed.owed());
		if (installed == null || installed.list == null) {
			if (observed.target() == null || !capture) return observed;
			ClientOverlaySnapshot overlay = storage.overlaySnapshot(observed.target().modpackId);
			return observed.toBuilder().overlays(overlay, overlay).build();
		}

		Map<FileKey, FileState> files = new LinkedHashMap<>(observed.files());
		boolean samePackTarget = observed.target() != null && observed.target().modpackId.equals(installed.modpackId);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems = samePackTarget
				? observed.targetItems()
				: Map.of();
		boolean[] snapshotted = {false};
		int repairs = 0;
		if (capture) OverlayCapture.settleLegacyBases(storage);
		SessionWrites session = capture ? storage.sessionWrites() : SessionWrites.NONE;
		OverlayCapture captures = new OverlayCapture(storage);
		Set<String> captured = new HashSet<>();

		for (var item : installed.list) {
			if (item == null || item.file == null || item.sha1 == null || item.merge) continue;
			String relative = LogicalPath.normalize(item.file);
			FileKey liveKey = new FileKey(Root.GAME_DIR, relative);
			FileState live = files.get(liveKey);
			if (!item.editable) {
				if (resetDriftedServerFile(
						storage, cache, observed.owed(), installed, targetItems, item, live, snapshotted)) {
					files.put(liveKey, new FileState(item.sha1, item.size, true));
					repairs++;
				}
				continue;
			}
			if (!capture) continue;
			captured.add(PathFold.key(relative));
			FileState state = live == null || !live.regularFile() ? ClientOverlaySnapshot.REMOVED
					: new FileState(live.sha1(), live.size(), true);
			// Whatever the game wrote over an owed file is captured already; its final state is what the owed change made it.
			SessionWrites.Entry written = observed.owed().row(Root.GAME_DIR, relative) == null ? session.get(relative)
					: null;
			if (written != null && !written.holds(state)) {
				if (written.hasBase()) {
					captures.record(written.pack(), relative, written.baseSha1(), written.baseSize(), state, false);
				}
				continue;
			}
			captures.record(installed.modpackId, relative, item.sha1, item.size, state, true);
		}
		// A session write the installed generation no longer ships as editable still came from the launched game.
		for (SessionWrites.Entry written : session.entries().values()) {
			if (!written.hasBase() || captured.contains(PathFold.key(written.path()))
					|| observed.owed().row(Root.GAME_DIR, written.path()) != null) {
				continue;
			}
			// Nobody ships it anymore, so the observation may not have looked at it.
			FileState live = InGameSession.observeLive(storage.gamePath(written.path()), cache);
			FileState state = live == null ? ClientOverlaySnapshot.REMOVED : live;
			if (!written.holds(state)) {
				captures.record(written.pack(), written.path(), written.baseSha1(), written.baseSize(), state, false);
			}
		}
		captures.persist();

		if (repairs > 0) {
			StateHistory.snapshotIfDirty(
					storage, reconcileExtraKeys(installed), ClientStateJournal.Kind.SYNC_BACK, installed.modpackId,
					"put-back-" + repairs);
		}
		if (!capture) return observed.toBuilder().files(files).build();
		ClientOverlaySnapshot installedOverlay = storage.overlaySnapshot(installed.modpackId);
		ClientOverlaySnapshot targetOverlay = observed.target() == null || samePackTarget ? installedOverlay
				: storage.overlaySnapshot(observed.target().modpackId);
		UpdatePlanner.SelectionContext selection = observed.selection();
		if (selection != null) selection = selection.withInstalledOverlay(installedOverlay);
		Map<FileKey, FileKey> sameFiles = sameFiles(
				storage, files, observed.target() == null ? installed.modpackId : observed.target().modpackId);
		return observed.toBuilder()
				.files(files)
				.sameFiles(sameFiles)
				.overlays(targetOverlay, installedOverlay)
				.selection(selection)
				.build();
	}

	private static boolean resetDriftedServerFile(
			ClientStorage storage,
			FileCache cache,
			OwedFiles owed,
			ModpackJsons.ModpackContentFields activeTarget,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			ModpackJsons.ModpackContentFields.ModpackContentItem item,
			FileState live,
			boolean[] snapshotted) throws IOException {
		if (targetItems.isEmpty()) return false;
		String relative = LogicalPath.normalize(item.file);
		var targetItem = targetItems.get(relative);
		if (targetItem == null || !targetItem.sha1.equalsIgnoreCase(item.sha1)
				|| ModpackPathPolicy.isActiveCanonicalMod(relative)) {
			return false;
		}
		if (live == null || !live.regularFile() || !HashUtils.isSha1(live.sha1())) return false;
		long size = live.size();
		if (size == item.size && item.sha1.equalsIgnoreCase(live.sha1())) return false;
		if (owed.row(Root.GAME_DIR, relative) != null) return false;
		Path object = storage.objectFile(item.sha1);
		if (!FileIntegrity.matchesNamed(object, item.size, item.sha1, cache)) {
			LOGGER.warn("Pack version is unavailable locally; keeping the drifted file in place: {}", item.file);
			return false;
		}
		snapshotBeforeReconcile(storage, activeTarget, snapshotted);
		Path livePath = storage.gamePath(relative);
		Path driftObject = storage.objectFile(live.sha1());
		// Each planned object is leased across its write; a shared-root collection cannot remove bytes the plan has not
		// journaled yet.
		ClientObjectStore.leaseForPlan(storage, Set.of(live.sha1()));
		if (!FileIntegrity.matchesNamed(driftObject, size, live.sha1(), cache)) {
			VerifiedFileTransfer.publish(
					VerifiedFileTransfer.Request
							.of(
									livePath, driftObject, size, live.sha1(), VerifiedFileTransfer.How.COPY,
									VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
							.cache(cache));
		}
		ClientObjectStore.leaseForPlan(storage, Set.of(item.sha1));
		VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request
						.of(
								object, livePath, item.size, item.sha1, VerifiedFileTransfer.How.COPY,
								VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE)
						.cache(cache));
		return true;
	}

	private static Set<InstanceTree.Key> reconcileExtraKeys(ModpackJsons.ModpackContentFields activeTarget) {
		Set<InstanceTree.Key> extra = new TreeSet<>(InstanceTree.Key.ORDER);
		if (activeTarget.list == null) return extra;
		for (var item : activeTarget.list) {
			if (item == null || item.file == null) continue;
			String rel = LogicalPath.normalize(item.file);
			if (item.editable || !ModpackPathPolicy.isActiveCanonicalMod(rel)) {
				extra.add(new InstanceTree.Key(Root.GAME_DIR, "", rel));
			}
		}
		return extra;
	}

	private static void snapshotBeforeReconcile(
			ClientStorage storage,
			ModpackJsons.ModpackContentFields activeTarget,
			boolean[] snapshotted) throws IOException {
		if (snapshotted[0]) return;
		snapshotted[0] = true;
		StateHistory.snapshotIfDirty(
				storage, reconcileExtraKeys(activeTarget), ClientStateJournal.Kind.LIVE, activeTarget.modpackId,
				"before-reconcile");
	}

	private static Map<FileKey, FileKey> sameFiles(
			ClientStorage storage,
			Map<FileKey, FileState> files,
			String modpackId) throws IOException {
		Map<FileKey, List<FileKey>> candidates = new HashMap<>();
		for (FileKey key : files.keySet().stream().sorted(FileKey.ORDER).toList()) {
			candidates
					.computeIfAbsent(
							new FileKey(key.root(), PathFold.key(key.relativePath())), ignored -> new ArrayList<>())
					.add(key);
		}
		Map<FileKey, FileKey> sameFiles = new HashMap<>();
		for (List<FileKey> spellings : candidates.values()) {
			for (int index = 1; index < spellings.size(); index++) {
				FileKey spelling = spellings.get(index);
				for (FileKey first : spellings.subList(0, index)) {
					if (sameFiles.containsKey(first)) continue;
					if (PathFold.sameFile(storage.root(first.root()), first.relativePath(), spelling.relativePath())) {
						sameFiles.put(spelling, first);
						break;
					}
				}
			}
		}
		return sameFiles;
	}
}
