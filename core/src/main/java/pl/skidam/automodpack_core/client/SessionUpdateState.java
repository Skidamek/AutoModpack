package pl.skidam.automodpack_core.client;

import java.util.Collection;

/** Remembers, for the lifetime of this process, that an update wrote content the running game has not loaded. */
public final class SessionUpdateState {
	private static volatile boolean appliedContentNotLoaded;

	private SessionUpdateState() {}

	/** This process entered a world, so a later disconnect is not a failed join of unloaded content. */
	public static void worldEntered() {
		appliedContentNotLoaded = false;
	}

	public static boolean hasAppliedContentNotLoaded() {
		return appliedContentNotLoaded;
	}

	/** Marks that a mid-session apply wrote these paths and the running game did not load them. */
	static void markNotLoaded(Collection<String> changedPaths) {
		if (changedPaths != null && !changedPaths.isEmpty()) appliedContentNotLoaded = true;
	}

	/** Test seam: one unit test stands in for several boots of the same process. */
	static void reset() {
		appliedContentNotLoaded = false;
	}
}
