package pl.skidam.automodpack_core.update;

import java.util.Collection;
import java.util.Set;

import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.UpdatePlan.RestartReason;

/**
 * Restart consequences of one plan. Preload never offers: configs land for the next read and projection mods hot-load,
 * so it only returns {@link #REQUIRED} or {@link #NONE}; in-game also offers when files changed
 * that a running game might not re-read.
 */
public enum RestartDemand {
	REQUIRED, OFFERED, NONE;

	/** Preload with the option to absorb standard mods mutations when the loader runs preload before scanning mods and no early-service jar in mods was touched. */
	public static RestartDemand atPreload(Set<RestartReason> reasons, boolean absorbStandardModsMutations) {
		if (reasons == null) return NONE;
		for (RestartReason reason : reasons) {
			if (!reason.blocksHotLoad()) continue;
			if (absorbStandardModsMutations && reason.isStandardModsMutation()) continue;
			return REQUIRED;
		}
		return NONE;
	}

	public static RestartDemand inGame(Set<RestartReason> reasons, Collection<String> changedOrRemovedPaths) {
		if (atPreload(reasons, false) == REQUIRED) return REQUIRED;
		boolean offered = false;
		if (changedOrRemovedPaths != null) {
			for (String path : changedOrRemovedPaths) {
				if (path == null || path.isBlank()) continue;
				if (ModpackPathPolicy.isModPath(path)) return REQUIRED;
				offered = true;
			}
		}
		return offered ? OFFERED : NONE;
	}
}
