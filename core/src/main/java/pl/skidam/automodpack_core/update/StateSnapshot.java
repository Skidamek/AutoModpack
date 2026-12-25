package pl.skidam.automodpack_core.update;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.SelectionJsons;

/** The whole validated client state, immutable: every construction normalizes it, so what is read and written is always well formed. */
public record StateSnapshot(
		ActivePointerView active,
		Map<String, SelectionIntent> selections,
		Set<String> relayedPacks,
		String pendingInstall,
		Map<String, List<ClientOverlaySnapshot.Row>> overlays,
		Map<String, Map<String, MergeReceipt>> merges,
		PackVisit visit) {
	static final StateSnapshot EMPTY = new StateSnapshot(null, Map.of(), Set.of(), "", Map.of(), Map.of(), null);

	public StateSnapshot {
		Map<String, SelectionIntent> sortedSelections = new TreeMap<>();
		selections.forEach(
				(id, selection) -> sortedSelections
						.put(ModpackId.requireValid(id), Objects.requireNonNull(selection, "selection")));
		selections = Collections.unmodifiableMap(sortedSelections);
		relayedPacks.forEach(ModpackId::requireValid);
		relayedPacks = Collections.unmodifiableSet(new TreeSet<>(relayedPacks));
		pendingInstall = Objects.requireNonNullElse(pendingInstall, "");
		Map<String, List<ClientOverlaySnapshot.Row>> sortedOverlays = new TreeMap<>();
		overlays.forEach((id, rows) -> {
			Map<ClientOverlaySnapshot.Key, ClientOverlaySnapshot.Row> byKey = new TreeMap<>(
					ClientOverlaySnapshot.Key.ORDER);
			for (ClientOverlaySnapshot.Row row : rows) byKey.put(row.key(), row);
			ModpackId.requireValid(id);
			if (!byKey.isEmpty()) sortedOverlays.put(id, List.copyOf(byKey.values()));
		});
		overlays = Collections.unmodifiableMap(sortedOverlays);
		Map<String, Map<String, MergeReceipt>> sortedMerges = new TreeMap<>();
		MergeReceipt.requireComplete(merges).forEach((id, receipts) -> {
			Map<String, MergeReceipt> kept = new TreeMap<>(receipts);
			kept.values().removeIf(MergeReceipt::isEmpty);
			ModpackId.requireValid(id);
			if (!kept.isEmpty()) sortedMerges.put(id, Collections.unmodifiableMap(kept));
		});
		merges = Collections.unmodifiableMap(sortedMerges);
	}

	static StateSnapshot of(ClientStorageJsons.ClientStateFields fields) {
		if (fields.schemaVersion != 1) {
			throw new IllegalArgumentException("Client state schema version is not supported");
		}
		Map<String, SelectionIntent> selections = new TreeMap<>();
		if (fields.selections != null) {
			fields.selections.forEach((id, selection) -> {
				if (selection == null || selection.enabled == null || selection.disabled == null) {
					throw new IllegalArgumentException("Selection entry for " + id + " is incomplete");
				}
				selections.put(id, selection.toIntent());
			});
		}
		Map<String, List<ClientOverlaySnapshot.Row>> overlays = new TreeMap<>();
		if (fields.overlays != null) {
			fields.overlays.forEach((id, rows) -> {
				if (rows == null) throw new IllegalArgumentException("Overlay of " + id + " is null");
				overlays.put(id, rows.stream().map(ClientOverlaySnapshot.Row::of).toList());
			});
		}
		return new StateSnapshot(
				fields.active == null ? null : ActivePointerView.of(fields.active), selections,
				fields.relayedPacks == null ? Set.of() : fields.relayedPacks, fields.pendingInstall, overlays,
				fields.merges == null ? Map.of() : fields.merges, PackVisit.of(fields.visit));
	}

	ClientStorageJsons.ClientStateFields toFields() {
		ClientStorageJsons.ClientStateFields fields = new ClientStorageJsons.ClientStateFields();
		fields.active = active == null ? null : active.toFields();
		selections
				.forEach((id, selection) -> fields.selections.put(id, SelectionJsons.SelectionFields.from(selection)));
		fields.relayedPacks = new TreeSet<>(relayedPacks);
		fields.pendingInstall = pendingInstall;
		overlays.forEach(
				(id, rows) -> fields.overlays.put(id, rows.stream().map(ClientOverlaySnapshot.Row::toFields).toList()));
		fields.merges = merges.isEmpty() ? null : merges;
		fields.visit = visit == null ? null : visit.toFields();
		return fields;
	}

	boolean isEmpty() {
		return active == null && selections.isEmpty() && relayedPacks.isEmpty() && pendingInstall.isBlank()
				&& overlays.isEmpty() && merges.isEmpty() && visit == null;
	}

	/** The note of the active pack's visit, or null when the active pack is no visit or none is active. */
	PackVisit openVisit() {
		return visit != null && active != null && active.belongsTo(visit.modpackId()) ? visit : null;
	}
}
