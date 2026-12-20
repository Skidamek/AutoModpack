package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import pl.skidam.automodpack_core.config.merge.ConfigMerger;
import pl.skidam.automodpack_core.config.merge.MergeFormat;
import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Resolves {@code merge = [...]} partial-config updates and reverts against the player's live game directory,
 * CAS patch objects, and durable per-pack {@link MergeReceipt}s in {@code state.json}.
 */
public final class ClientMergeResolver {
	private ClientMergeResolver() {}

	public enum Action {
		NOOP, INSTALL, DELETE
	}

	/** Resolved {@code GAME_DIR} action for one merged or reverted logical path. */
	public record ResolvedEdit(Action action, String sha1, long size, byte[] content) {
		public static final ResolvedEdit NOOP = new ResolvedEdit(Action.NOOP, null, -1, null);

		public static ResolvedEdit install(String sha1, long size) {
			return new ResolvedEdit(Action.INSTALL, Objects.requireNonNull(sha1, "sha1"), size, null);
		}

		public static ResolvedEdit install(String sha1, byte[] content) {
			Objects.requireNonNull(content, "content");
			return new ResolvedEdit(Action.INSTALL, Objects.requireNonNull(sha1, "sha1"), content.length, content);
		}

		public static ResolvedEdit delete() {
			return new ResolvedEdit(Action.DELETE, null, -1, null);
		}
	}

	/** Complete resolution of merged/reverted paths plus the receipt updates to commit with the transaction. */
	public record Resolution(
			Map<String, ResolvedEdit> edits,
			Map<String, Map<String, MergeReceipt>> receiptPuts,
			Map<String, Set<String>> receiptRemovals) {
		public static final Resolution EMPTY = new Resolution(Map.of(), Map.of(), Map.of());

		public boolean hasFileChanges() {
			for (ResolvedEdit edit : edits.values()) {
				if (edit.action() != Action.NOOP) return true;
			}
			return false;
		}

		/** Whether {@code sha1} is a derived merged/reverted payload held in memory awaiting commit materialization. */
		public boolean hasDerivedObject(String sha1) {
			if (sha1 == null) return false;
			for (ResolvedEdit edit : edits.values()) {
				if (edit.action() == Action.INSTALL && edit.content() != null && sha1.equalsIgnoreCase(edit.sha1())) {
					return true;
				}
			}
			return false;
		}
	}

	/**
	 * Resolves all {@code merge} items in {@code targetManifest} and reverts any previously merged paths from
	 * {@code installedManifest} that are no longer merged. Pure with respect to CAS: call
	 * {@link #materializeToCas(ClientStorage, Resolution)} only when committing a confirmed transaction.
	 */
	public static Resolution resolveUpdate(
			ClientStorage storage,
			ModpackJsons.ModpackContentFields targetManifest,
			ModpackJsons.ModpackContentFields installedManifest) throws IOException {
		if (targetManifest == null) return Resolution.EMPTY;
		String targetPackId = targetManifest.modpackId;
		String installedPackId = installedManifest == null ? null : installedManifest.modpackId;

		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetMergeItems = new TreeMap<>();
		if (targetManifest.list != null) {
			for (var item : targetManifest.list) {
				if (item != null && item.merge && item.file != null) {
					targetMergeItems.put(LogicalPath.normalize(item.file), item);
				}
			}
		}

		Map<String, MergeReceipt> installedReceipts = installedPackId == null ? Map.of()
				: storage.readMergeReceipts(installedPackId);
		Map<String, MergeReceipt> targetReceipts = storage.readMergeReceipts(targetPackId);
		if (targetMergeItems.isEmpty() && installedReceipts.isEmpty()) return Resolution.EMPTY;

		Map<String, ResolvedEdit> edits = new TreeMap<>();
		Map<String, Map<String, MergeReceipt>> puts = new LinkedHashMap<>();
		Map<String, Set<String>> removals = new LinkedHashMap<>();
		boolean switchingPack = installedPackId != null && !installedPackId.equals(targetPackId);

		// 1. Revert paths from the installed pack that are leaving (pack switch, group disabled, or server retired merge).
		Map<String, byte[]> revertedLive = new LinkedHashMap<>();
		if (installedPackId != null && !installedReceipts.isEmpty()) {
			for (var entry : installedReceipts.entrySet()) {
				String path = entry.getKey();
				if (!switchingPack && targetMergeItems.containsKey(path)) continue;
				MergeFormat format = MergeFormat.forPath(path);
				if (format == null) continue;
				byte[] live = readLiveBytes(storage, path);
				ConfigMerger.RevertResult reverted = ConfigMerger.revert(format, live, entry.getValue());
				removals.computeIfAbsent(installedPackId, k -> new LinkedHashSet<>()).add(path);
				if (targetMergeItems.containsKey(path)) {
					// Switching packs and the new pack ALSO merges this same path: chain the revert into the new pack's apply!
					revertedLive.put(path, reverted.deleteFile() ? null : reverted.revertedBytes());
				} else if (reverted.deleteFile()) {
					edits.put(path, ResolvedEdit.delete());
				} else if (reverted.changed()) {
					edits.put(path, resolvedInstall(reverted.revertedBytes()));
				} else {
					edits.put(path, ResolvedEdit.NOOP);
				}
			}
		}

		// 2. Apply target merge items.
		for (var entry : targetMergeItems.entrySet()) {
			String path = entry.getKey();
			ModpackJsons.ModpackContentFields.ModpackContentItem item = entry.getValue();
			MergeFormat format = MergeFormat.forPath(path);
			if (format == null) continue;

			List<ConfigMerger.Layer> layers = readPatchLayers(storage, item);
			if (layers == null) {
				// One or more patch objects are not in CAS yet (pre-acquisition preview or verdict check).
				edits.put(path, ResolvedEdit.install(item.sha1, item.size));
				continue;
			}
			byte[] live = revertedLive.containsKey(path) ? revertedLive.get(path) : readLiveBytes(storage, path);
			MergeReceipt prior = switchingPack ? null : targetReceipts.get(path);
			ConfigMerger.ApplyResult applied = ConfigMerger.apply(format, live, layers, prior);

			if (applied.nextReceipt() != null && !applied.nextReceipt().isEmpty()) {
				puts.computeIfAbsent(targetPackId, k -> new LinkedHashMap<>()).put(path, applied.nextReceipt());
			} else if (prior != null) {
				removals.computeIfAbsent(targetPackId, k -> new LinkedHashSet<>()).add(path);
			}

			boolean differsFromDisk = applied.changed() || revertedLive.containsKey(path);
			if (differsFromDisk) {
				byte[] diskBytes = readLiveBytes(storage, path);
				if (diskBytes != null && Arrays.equals(diskBytes, applied.mergedBytes())) {
					edits.put(path, ResolvedEdit.NOOP);
				} else {
					edits.put(path, resolvedInstall(applied.mergedBytes()));
				}
			} else {
				edits.put(path, ResolvedEdit.NOOP);
			}
		}

		return new Resolution(edits, puts, removals);
	}

	/** Resolves revert edits for all merged configs owned by {@code installedManifest} during removal/deactivation. */
	public static Resolution resolveRemoval(ClientStorage storage, ModpackJsons.ModpackContentFields installedManifest)
			throws IOException {
		if (installedManifest == null || installedManifest.modpackId == null || installedManifest.modpackId.isBlank()) {
			return Resolution.EMPTY;
		}
		String packId = installedManifest.modpackId;
		Map<String, MergeReceipt> receipts = storage.readMergeReceipts(packId);
		if (receipts.isEmpty()) return Resolution.EMPTY;

		Map<String, ResolvedEdit> edits = new TreeMap<>();
		Map<String, Set<String>> removals = new LinkedHashMap<>();
		for (var entry : receipts.entrySet()) {
			String path = entry.getKey();
			MergeFormat format = MergeFormat.forPath(path);
			removals.computeIfAbsent(packId, k -> new LinkedHashSet<>()).add(path);
			if (format == null) continue;
			byte[] live = readLiveBytes(storage, path);
			ConfigMerger.RevertResult reverted = ConfigMerger.revert(format, live, entry.getValue());
			if (reverted.deleteFile()) {
				edits.put(path, ResolvedEdit.delete());
			} else if (reverted.changed()) {
				edits.put(path, resolvedInstall(reverted.revertedBytes()));
			} else {
				edits.put(path, ResolvedEdit.NOOP);
			}
		}
		return new Resolution(edits, Map.of(), removals);
	}

	/** Stores every derived merged/reverted payload in {@code resolution} into CAS right before {@link UpdateCommit}. */
	public static void materializeToCas(ClientStorage storage, Resolution resolution) throws IOException {
		if (resolution == null || resolution.edits().isEmpty()) return;
		for (ResolvedEdit edit : resolution.edits().values()) {
			if (edit.action() == Action.INSTALL && edit.content() != null) {
				ClientObjectStore.storeObject(storage, edit.sha1(), edit.content());
			}
		}
	}

	private static List<ConfigMerger.Layer> readPatchLayers(
			ClientStorage storage,
			ModpackJsons.ModpackContentFields.ModpackContentItem item) throws IOException {
		List<ModpackJsons.ModpackContentFields.MergeSource> sources = item.effectiveMergeSources();
		List<ConfigMerger.Layer> layers = new ArrayList<>(sources.size());
		for (var source : sources) {
			if (source.sha1 == null || !HashUtils.isSha1(source.sha1)) return null;
			Path object = storage.objectFile(HashUtils.normalizeSha1(source.sha1));
			if (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) return null;
			layers.add(new ConfigMerger.Layer(Files.readAllBytes(object), source.editable));
		}
		return layers;
	}

	private static byte[] readLiveBytes(ClientStorage storage, String logicalPath) throws IOException {
		Path live = storage.gamePath(logicalPath);
		if (!Files.isRegularFile(live, LinkOption.NOFOLLOW_LINKS)) return null;
		return Files.readAllBytes(live);
	}

	private static ResolvedEdit resolvedInstall(byte[] bytes) {
		return ResolvedEdit.install(HashUtils.sha1(bytes), bytes);
	}
}
