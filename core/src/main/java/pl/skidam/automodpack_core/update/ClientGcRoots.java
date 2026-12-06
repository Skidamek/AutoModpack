package pl.skidam.automodpack_core.update;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * The one fixed list of durable client owners that keep object store bytes reachable. Each owner supplies its own
 * {@link GcRoot}, so collection never hard-codes an owner's read path and a new durable document joins by adding one
 * entry here.
 */
final class ClientGcRoots {
	private static final List<Function<ClientStorage, GcRoot>> OWNERS = List.of(
			ClientGenerationStore::root,
			ClientStateJournal::root,
			ClientStateJournal::evidenceRoot,
			ClientOverlaySnapshot::root,
			UpdateJournal::root,
			StagedProjection::root);

	private ClientGcRoots() {}

	/** Instantiates every root against one store; the owner list above is the only place collection learns owners. */
	static List<GcRoot> of(ClientStorage storage) {
		List<GcRoot> roots = new ArrayList<>(OWNERS.size());
		for (Function<ClientStorage, GcRoot> owner : OWNERS) roots.add(owner.apply(storage));
		return List.copyOf(roots);
	}
}
