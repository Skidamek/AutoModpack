package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;

/**
 * One durable client owner's root set: every content-addressed object the owner still needs kept.
 *
 * <p>
 * Collection walks the fixed list in {@link #OWNERS}; an owner that cannot read its own state throws, and the whole
 * sweep refuses to run. An unreadable owner never pins nothing, because an empty pin would let collection delete bytes
 * the owner still needs.
 * </p>
 */
interface GcRoot {
	/** The one fixed list of durable owners that keep object store bytes reachable; a new durable document joins by adding one entry here. */
	List<Function<ClientStorage, GcRoot>> OWNERS = List.of(
			ClientGenerationStore::root, ClientStateJournal::root, ClientStateJournal::evidenceRoot,
			ClientOverlaySnapshot::root, UpdateJournal::root);

	/** Instantiates every root against one store; the owner list above is the only place collection learns owners. */
	static List<GcRoot> of(ClientStorage storage) {
		List<GcRoot> roots = new ArrayList<>(OWNERS.size());
		for (Function<ClientStorage, GcRoot> owner : OWNERS) roots.add(owner.apply(storage));
		return List.copyOf(roots);
	}

	/** Pins everything this owner still needs; an unreadable owner throws instead of pinning an empty set. */
	void pin(ExpectedSizes retained) throws IOException;

	/** Pins for a routine ownership receipt, where an owner may answer from a parse-light view; collection keeps the strict proof. */
	default void pin(ExpectedSizes retained, boolean receiptOnly) throws IOException {
		pin(retained);
	}
}
