package pl.skidam.automodpack_core.update;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;

/** Mutable transaction view handed to {@link ClientStateFiles#mutate}. */
public final class MutableClientState {
	public final Map<String, SelectionIntent> selections;
	public final Set<String> relayedPacks;
	public String pendingInstall;
	public final Map<String, List<ClientOverlaySnapshot.Row>> overlays = new TreeMap<>();
	public final Map<String, Map<String, MergeReceipt>> merges = new TreeMap<>();
	public ActivePointerView active;
	public PackVisit visit;

	MutableClientState(StateSnapshot snapshot) {
		selections = new TreeMap<>(snapshot.selections());
		relayedPacks = new TreeSet<>(snapshot.relayedPacks());
		pendingInstall = snapshot.pendingInstall();
		snapshot.overlays().forEach((id, rows) -> overlays.put(id, new ArrayList<>(rows)));
		snapshot.merges().forEach((id, receipts) -> merges.put(id, new TreeMap<>(receipts)));
		active = snapshot.active();
		visit = snapshot.visit();
	}

	StateSnapshot freeze() {
		return new StateSnapshot(active, selections, relayedPacks, pendingInstall, overlays, merges, visit);
	}

	/** Records what a resolution left merged in every file it touched; either side may be null. */
	void applyMerges(Map<String, Map<String, MergeReceipt>> puts, Map<String, Set<String>> removals) {
		if (removals != null) {
			for (var pack : removals.entrySet()) {
				var known = merges.get(pack.getKey());
				if (known != null) known.keySet().removeAll(pack.getValue());
			}
		}
		if (puts != null) {
			for (var pack : puts.entrySet()) {
				merges.computeIfAbsent(pack.getKey(), ignored -> new TreeMap<>()).putAll(pack.getValue());
			}
		}
	}

	/** Makes {@code recorded} all that is known about the file at {@code path}, whose content comes from that same moment. */
	void takeMerges(Map<String, Map<String, MergeReceipt>> recorded, String path) {
		for (var pack : merges.values()) pack.remove(path);
		for (var pack : recorded.entrySet()) {
			MergeReceipt receipt = pack.getValue().get(path);
			if (receipt == null) continue;
			merges.computeIfAbsent(pack.getKey(), ignored -> new TreeMap<>()).put(path, receipt);
		}
	}

	/** Publishes a committed generation with its manifest and ownership ledger. */
	public void writeActive(ActivePointer pointer) {
		Objects.requireNonNull(pointer, "active pointer");
		PackDocument document = pointer.document();
		String modpackId = document.manifest().modpackId();
		boolean wasDetached = active != null && active.belongsTo(modpackId) && active.detached();
		active = new ActivePointerView(
				modpackId, document.contentToken(), document.policySha1(), document.createdAt().toString(),
				pointer.applied(), pointer.bundle() == null ? "" : pointer.bundle().sha1(),
				pointer.bundle() == null ? -1 : pointer.bundle().size(), switch (pointer.detachment()) {
					case KEEP -> wasDetached;
					case DETACHED -> true;
					case ATTACHED -> false;
				}, document.manifest(), document.ownershipLedger());
		if (visit != null && !visit.modpackId().equals(modpackId)) visit = null;
	}

	public void clearActive() {
		active = null;
		visit = null;
	}

	public void setDetached(String modpackId, boolean detached) {
		if (active == null || !active.belongsTo(modpackId) || active.detached() == detached) return;
		active = active.withDetached(detached);
	}
}
