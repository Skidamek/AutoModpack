package pl.skidam.automodpack_core.update;

import java.util.Objects;

import pl.skidam.automodpack_core.modpack.generation.PackTarget;

/** Defines when an in-game update must be presented for player approval. Launch apply does not use this policy. */
public final class UpdateReviewPolicy {
	private UpdateReviewPolicy() {}

	/** A generation identity change is reviewable even with an empty file plan so the player can inspect metadata and patch notes. */
	public static boolean requiresPlayerReview(boolean firstInstall, PackTarget installedTarget, PackTarget advertisedTarget, boolean planImpact) {
		Objects.requireNonNull(advertisedTarget, "advertised target");
		return firstInstall || installedTarget == null || !installedTarget.equals(advertisedTarget) || planImpact;
	}
}
