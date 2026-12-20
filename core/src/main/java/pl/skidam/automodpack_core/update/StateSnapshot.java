package pl.skidam.automodpack_core.update;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.modpack.SelectionIntent;

/** Immutable snapshot of client state, cached by state.json fingerprint. */
public record StateSnapshot(/** Schema-1 state documents carry no revision counter; the view keeps 0 here. */
long revision,
		ActiveState active,
		Map<String, SelectionIntent> selections,
		Set<String> relayedPacks,
		String pendingInstall,
		Map<String, List<ClientOverlaySnapshot.Row>> overlays,
		Map<String, Map<String, MergeReceipt>> merges,
		Map<String, StateCompactionReceipt> compactionReceipts) {
	public StateSnapshot(long revision, ActiveState active, Map<String, SelectionIntent> selections,
			Set<String> relayedPacks, String pendingInstall, Map<String, List<ClientOverlaySnapshot.Row>> overlays,
			Map<String, StateCompactionReceipt> compactionReceipts) {
		this(revision, active, selections, relayedPacks, pendingInstall, overlays, Map.of(), compactionReceipts);
	}

	public StateSnapshot {
		selections = Collections.unmodifiableMap(new LinkedHashMap<>(selections == null ? Map.of() : selections));
		relayedPacks = Collections.unmodifiableSet(new TreeSet<>(relayedPacks == null ? Set.of() : relayedPacks));
		pendingInstall = pendingInstall == null ? "" : pendingInstall;
		Map<String, List<ClientOverlaySnapshot.Row>> normalizedOverlays = new TreeMap<>();
		if (overlays != null) {
			for (var entry : overlays.entrySet()) {
				normalizedOverlays.put(entry.getKey(), List.copyOf(entry.getValue()));
			}
		}
		overlays = Collections.unmodifiableMap(normalizedOverlays);
		Map<String, Map<String, MergeReceipt>> normalizedMerges = new TreeMap<>();
		if (merges != null) {
			for (var pack : merges.entrySet()) {
				Map<String, MergeReceipt> paths = new TreeMap<>();
				for (var pathEntry : pack.getValue().entrySet()) {
					if (pathEntry.getValue() != null) paths.put(pathEntry.getKey(), pathEntry.getValue().copy());
				}
				if (!paths.isEmpty()) normalizedMerges.put(pack.getKey(), Collections.unmodifiableMap(paths));
			}
		}
		merges = Collections.unmodifiableMap(normalizedMerges);
		compactionReceipts = Collections
				.unmodifiableMap(new TreeMap<>(compactionReceipts == null ? Map.of() : compactionReceipts));
	}

	public ActivePointerView activePointer() {
		return active == null ? null : active.pointer();
	}

	public boolean activeMatches(String modpackId) {
		return active != null && Objects.equals(active.modpackId(), modpackId);
	}
}
