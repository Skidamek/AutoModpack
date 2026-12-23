package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.ClientGenerationDiff.Result;
import pl.skidam.automodpack_core.update.UpdatePlan.Content;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * What an observation ({@link ClientGenerationDiff}) says others did to the installed generation's files: the player's
 * edits become overlay rows, and pack-owned files that drifted are put back.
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
	 * launched version.
	 */
	public static Result reconcile(ClientStorage storage, Result observed) throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(observed, "observed");
		ModpackJsons.ModpackContentFields installed = observed.installed();
		InGameSession.captureOwed(storage, observed.owed());
		if (installed == null || installed.list == null) {
			if (observed.target() == null) return observed;
			ClientOverlaySnapshot overlay = storage.overlaySnapshot(observed.target().modpackId);
			return observed.toBuilder().overlays(overlay, overlay).build();
		}

		Map<FileKey, FileState> files = observed.files();
		boolean samePackTarget = observed.target() != null && observed.target().modpackId.equals(installed.modpackId);
		OverlayCapture.settleLegacyBases(storage);
		SessionWrites session = storage.sessionWrites();
		OverlayCapture captures = new OverlayCapture(storage);
		Set<String> captured = new HashSet<>();

		for (var item : installed.list) {
			if (item == null || item.file == null || item.sha1 == null || item.merge || !item.editable) continue;
			String relative = LogicalPath.normalize(item.file);
			FileState live = files.get(new FileKey(Root.GAME_DIR, relative));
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
			FileState live = InGameSession.observeLive(storage.gamePath(written.path()), storage.identity().files);
			FileState state = live == null ? ClientOverlaySnapshot.REMOVED : live;
			if (!written.holds(state)) {
				captures.record(written.pack(), written.path(), written.baseSha1(), written.baseSize(), state, false);
			}
		}
		captures.persist();

		ClientOverlaySnapshot installedOverlay = storage.overlaySnapshot(installed.modpackId);
		ClientOverlaySnapshot targetOverlay = observed.target() == null || samePackTarget ? installedOverlay
				: storage.overlaySnapshot(observed.target().modpackId);
		UpdatePlanner.SelectionContext selection = observed.selection();
		if (selection != null) selection = selection.withInstalledOverlay(installedOverlay);
		return observed.toBuilder()
				.sameFiles(sameFiles(storage, observed))
				.overlays(targetOverlay, installedOverlay)
				.selection(selection)
				.build();
	}

	/**
	 * Puts the files the installed generation shares with the target back when something else wrote over them, as one
	 * change of its own; the timeline keeps what they held. An editable file is the player's, a pack mod runs from the
	 * projection, and a file an owed change names is not in its place yet. Null when nothing drifted; otherwise the
	 * caller observes the instance again.
	 */
	public static UpdateCommit.Outcome putBackDrift(ClientStorage storage, Result observed) throws IOException {
		return putBackDrift(storage, new UpdateCommit(storage), observed);
	}

	static UpdateCommit.Outcome putBackDrift(ClientStorage storage, UpdateCommit commit, Result observed)
			throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(observed, "observed");
		ModpackJsons.ModpackContentFields installed = observed.installed();
		if (installed == null || observed.target() == null
				|| !observed.target().modpackId.equals(installed.modpackId)) {
			return null;
		}
		List<FileEdit> rows = new ArrayList<>();
		for (var entry : observed.installedItems().entrySet()) {
			String path = entry.getKey();
			var item = entry.getValue();
			var targetItem = observed.targetItems().get(path);
			FileState live = observed.files().get(new FileKey(Root.GAME_DIR, path));
			if (item.editable || item.merge || targetItem == null || !targetItem.sha1.equalsIgnoreCase(item.sha1)
					|| ModpackPathPolicy.isActiveCanonicalMod(path) || live == null || !live.regularFile()
					|| live.size() == item.size && item.sha1.equalsIgnoreCase(live.sha1())
					|| observed.owed().row(Root.GAME_DIR, path) != null) {
				continue;
			}
			if (!FileIntegrity
					.matchesNamed(storage.objectFile(item.sha1), item.size, item.sha1, storage.identity().files)) {
				LOGGER.warn("Pack version is unavailable locally; keeping the drifted file in place: {}", path);
				continue;
			}
			rows.add(
					new FileEdit(
							Root.GAME_DIR, path, new Content(live.sha1(), live.size()),
							new Content(item.sha1, item.size)));
		}
		if (rows.isEmpty()) return null;
		SelectedModpackTarget active = new ClientGenerationStore(storage).readActiveTarget().orElseThrow();
		UpdateTransaction transaction = OfflineRepair.changing(storage, observed.owed(), active, rows);
		transaction.stateKind = ClientStateJournal.Kind.SYNC_BACK.name();
		return commit.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(transaction), null));
	}

	/** The projection is observed as the disk spells it, so the names the target gives its files there are asked about too. */
	private static Map<FileKey, FileKey> sameFiles(ClientStorage storage, Result observed) throws IOException {
		Set<FileKey> keys = new TreeSet<>(FileKey.ORDER);
		keys.addAll(observed.files().keySet());
		for (String path : observed.targetItems().keySet()) keys.add(new FileKey(Root.PROJECTION, path));
		Map<FileKey, List<FileKey>> candidates = new HashMap<>();
		for (FileKey key : keys) {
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
