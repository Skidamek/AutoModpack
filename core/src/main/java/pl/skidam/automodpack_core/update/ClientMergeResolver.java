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
import java.util.TreeSet;
import java.util.function.Predicate;

import pl.skidam.automodpack_core.config.merge.ConfigMerger;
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

		/** The merge files are not all here yet, so only that the file changes is known. This can be shown, never applied. */
		static ResolvedEdit unresolved(String sha1, long size) {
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
	 * Resolves every merged file for {@code target}, or for no pack at all when it is null: what another pack put there, or
	 * this one no longer merges, comes out first, and then this pack's settings go in. The receipts say what is in a file,
	 * whichever pack is active. Pure with respect to CAS: call {@link #materializeToCas(ClientStorage, Resolution)} only
	 * when committing a confirmed transaction.
	 */
	public static Resolution resolve(ClientStorage storage, ModpackJsons.ModpackContentFields target)
			throws IOException {
		return resolve(storage, target, path -> true);
	}

	static Resolution resolve(
			ClientStorage storage,
			ModpackJsons.ModpackContentFields target,
			Predicate<String> considered) throws IOException {
		return resolve(storage, target, considered, path -> false);
	}

	/** Resolves the files in {@code considered}. In those in {@code reset}, what the player changed or removed comes back. */
	static Resolution resolve(
			ClientStorage storage,
			ModpackJsons.ModpackContentFields target,
			Predicate<String> considered,
			Predicate<String> reset) throws IOException {
		OwedFiles owed = OwedFiles.observe(storage);
		Map<String, Map<String, MergeReceipt>> receipts = storage.mergeReceipts();
		String targetPack = target == null ? null : target.modpackId;
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> merged = mergedItems(target);
		Set<String> paths = new TreeSet<>(merged.keySet());
		for (var pack : receipts.values()) paths.addAll(MergeReceipt.mergedPaths(pack));
		paths.removeIf(considered.negate());

		Map<String, ResolvedEdit> edits = new TreeMap<>();
		Map<String, Map<String, MergeReceipt>> puts = new LinkedHashMap<>();
		Map<String, Set<String>> removals = new LinkedHashMap<>();
		for (String path : paths) {
			var item = merged.get(path);
			List<ConfigMerger.Layer> layers = item == null ? null : readPatchLayers(storage, item);
			if (item != null && layers == null) {
				edits.put(path, ResolvedEdit.unresolved(item.sha1, item.size));
				continue;
			}
			byte[] live = readLiveBytes(owed, path);
			byte[] wanted = live;
			for (var pack : receipts.entrySet()) {
				MergeReceipt receipt = pack.getValue().get(path);
				if (receipt == null || !receipt.isMerged()) continue;
				if (item != null && pack.getKey().equals(targetPack)) continue;
				ConfigMerger.Merged left = ConfigMerger.revert(path, wanted, receipt);
				wanted = left.bytes();
				record(pack.getKey(), path, receipt, left.receipt(), puts, removals);
			}
			if (item != null) {
				MergeReceipt prior = receipts.getOrDefault(targetPack, Map.of()).get(path);
				ConfigMerger.Merged result = reset.test(path) ? ConfigMerger.reset(path, wanted, layers, prior)
						: ConfigMerger.apply(path, wanted, layers, prior);
				wanted = result.bytes();
				record(targetPack, path, prior, result.receipt(), puts, removals);
			}
			edits.put(path, edit(live, wanted));
		}
		return new Resolution(edits, puts, removals);
	}

	private static void record(
			String packId,
			String path,
			MergeReceipt before,
			MergeReceipt after,
			Map<String, Map<String, MergeReceipt>> puts,
			Map<String, Set<String>> removals) {
		if (Objects.equals(before, after)) return;
		if (after != null && !after.isEmpty()) {
			puts.computeIfAbsent(packId, ignored -> new LinkedHashMap<>()).put(path, after);
		} else if (before != null) {
			removals.computeIfAbsent(packId, ignored -> new LinkedHashSet<>()).add(path);
		}
	}

	static Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> mergedItems(
			ModpackJsons.ModpackContentFields target) {
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> merged = new TreeMap<>();
		if (target == null || target.list == null) return merged;
		for (var item : target.list) {
			if (item != null && item.merge && item.file != null) merged.put(LogicalPath.normalize(item.file), item);
		}
		return merged;
	}

	/** Stores every derived merged/reverted payload in {@code resolution} into CAS right before {@link UpdateCommit}. */
	public static void materializeToCas(ClientStorage storage, Resolution resolution) throws IOException {
		for (var edit : resolution.edits().entrySet()) {
			if (edit.getValue().action() != Action.INSTALL) continue;
			if (edit.getValue().content() == null) {
				throw new IOException("The pack's settings for " + edit.getKey() + " are not downloaded yet");
			}
			ClientObjectStore.leaseForPlan(storage, Set.of(edit.getValue().sha1()));
			ClientObjectStore.storeObject(storage, edit.getValue().sha1(), edit.getValue().content());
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
			byte[] patch = Files.readAllBytes(object);
			if (!HashUtils.sha1(patch).equalsIgnoreCase(source.sha1)) return null;
			layers.add(new ConfigMerger.Layer(patch, source.editable));
		}
		return layers;
	}

	private static byte[] readLiveBytes(OwedFiles owed, String logicalPath) throws IOException {
		Path live = owed.file(UpdatePlan.Root.GAME_DIR, logicalPath);
		if (live == null || !Files.isRegularFile(live, LinkOption.NOFOLLOW_LINKS)) return null;
		return Files.readAllBytes(live);
	}

	/** Returns what turns {@code live} into {@code wanted}, where null stands for no file. */
	private static ResolvedEdit edit(byte[] live, byte[] wanted) {
		if (Arrays.equals(live, wanted)) return ResolvedEdit.NOOP;
		return wanted == null ? ResolvedEdit.delete() : ResolvedEdit.install(HashUtils.sha1(wanted), wanted);
	}
}
