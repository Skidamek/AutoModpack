package pl.skidam.automodpack_core.client;

import java.util.Objects;
import java.util.Set;

import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.RestartPolicy;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdateReviewPolicy;

/**
 * The client apply decision table: the review gate, the switch preview gate, the launch gate, the restart demand and
 * type, and the join verdict's silent correction. Every method here is pure; the flows gather state and IO and pass
 * the facts in. The launch and in-game restart type orderings are deliberately opposite, and both are load-bearing.
 */
final class ApplyPolicy {
	private ApplyPolicy() {}

	/** Whether the plan needs a player review: a missing projection or any plan impact. */
	static boolean needsReview(ModpackApply.Prepared plan) {
		if (plan.installKind() == InstallKind.FIRST_INSTALL) return true;
		boolean planImpact = plan.plan().hasWork() || !plan.plan().conflicts().isEmpty() || !plan.plan().restartReasons().isEmpty()
				|| !Objects.equals(plan.plan().plannedClientConfig(), plan.update() == null ? null : plan.update().logicalConfig());
		ModpackJsons.ModpackContentFields installed = plan.installed();
		if (installed != null && !planImpact) return false;
		var installedTarget = installed == null ? null : PackTarget.fromFlat(installed);
		return UpdateReviewPolicy.requiresPlayerReview(false, installedTarget, plan.plan().packTarget(), planImpact);
	}

	/** A switch previews only for a jar it would write without the launch consent, or for a local mod it would leave behind. */
	static boolean switchNeedsPreview(boolean updatePresent, int unverifiedJarCount, boolean launchWritesUnverified, boolean unownedLocalMods) {
		if (!updatePresent) return false;
		return unverifiedJarCount > 0 && !launchWritesUnverified || unownedLocalMods;
	}

	/** The pre-plan launch gate: a first install waits for the welcome review unless a trusted bootstrap may apply it. */
	static boolean waitsForFirstInstallReview(boolean firstInstall, boolean trustedBootstrap) {
		return firstInstall && !trustedBootstrap;
	}

	/** The pre-plan launch gate: an installed pack whose projection needs no work reuses it without planning. */
	static boolean reusesBeforePlanning(boolean firstInstall, boolean canReuse) {
		return !firstInstall && canReuse;
	}

	/**
	 * The planned launch gate: a manual version switch cannot be applied here, an unverified jar is written only with
	 * stored launch consent or a trusted bootstrap, an installed pack whose plan needs no review reuses the active
	 * projection, and everything else applies.
	 */
	static PackSession.LaunchAction launchDecision(InstallKind installKind, boolean manualVersionSwitch, boolean writesUnverifiedJar, boolean trustedBootstrap,
			boolean launchWritesUnverified, boolean needsReview) {
		if (manualVersionSwitch) return PackSession.LaunchAction.SKIP_MANUAL_VERSION;
		if (writesUnverifiedJar && !trustedBootstrap && !launchWritesUnverified) return PackSession.LaunchAction.SKIP_UNVERIFIED_JARS;
		if (installKind == InstallKind.INSTALLED && !needsReview) return PackSession.LaunchAction.REUSE_ACTIVE;
		return PackSession.LaunchAction.APPLY;
	}

	/** The preload restart demand; standard mods mutations are absorbed only when preload can hot-load them. */
	static RestartDemand launchRestartDemand(Set<UpdatePlan.RestartReason> reasons, boolean absorbStandardModsMutations) {
		return RestartPolicy.atPreload(reasons, absorbStandardModsMutations);
	}

	static PackSession.RestartPlan launchRestartPlan(InstallKind installKind, Set<UpdatePlan.RestartReason> reasons, RestartDemand demand,
			PackSession.RestartGuard guard) {
		return new PackSession.RestartPlan(demand, launchRestartType(installKind, reasons), demand == RestartDemand.REQUIRED ? guard : PackSession.RestartGuard.ALLOW);
	}

	/** The in-game restart demand and type; a silent correction may downgrade it afterwards. */
	static PackSession.RestartPlan inGameRestartPlan(InstallKind installKind, Set<UpdatePlan.RestartReason> reasons, Set<String> changedPaths) {
		return new PackSession.RestartPlan(RestartPolicy.inGame(reasons, changedPaths), inGameRestartType(installKind, reasons), PackSession.RestartGuard.ALLOW);
	}

	/** A silent correction keeps only a required restart; an offered or absent one disappears with the join write-back. */
	static PackSession.RestartPlan silentCorrectionRestart(PackSession.RestartPlan inGame) {
		return inGame.demand() == RestartDemand.REQUIRED ? inGame : new PackSession.RestartPlan(RestartDemand.NONE, inGame.type(), PackSession.RestartGuard.ALLOW);
	}

	/**
	 * Launch restart type: a first install reads as a full download even though the fresh pack also matches
	 * {@code SELECTED_MODPACK}; only a later changed selection counts as a select.
	 */
	static UpdateType launchRestartType(InstallKind installKind, Set<UpdatePlan.RestartReason> reasons) {
		return installKind == InstallKind.FIRST_INSTALL ? UpdateType.FULL : reasons.contains(UpdatePlan.RestartReason.SELECTED_MODPACK) ? UpdateType.SELECT : UpdateType.UPDATE;
	}

	/**
	 * In-game restart type: an explicit stable pack selection outranks a full download because the player chose it; that
	 * is the opposite priority of {@link #launchRestartType}, and both orderings are load-bearing.
	 */
	static UpdateType inGameRestartType(InstallKind installKind, Set<UpdatePlan.RestartReason> reasons) {
		return reasons.contains(UpdatePlan.RestartReason.SELECTED_MODPACK) ? UpdateType.SELECT : installKind == InstallKind.FIRST_INSTALL ? UpdateType.FULL : UpdateType.UPDATE;
	}

	/** Only a drifted projection of an unchanged generation corrects silently; any new content or config needs a screen. */
	static boolean silentCorrection(boolean needsWork, boolean projectionChanged, boolean contentChanged, boolean configChanged, boolean pending, boolean repairPending) {
		return needsWork && projectionChanged && !contentChanged && !configChanged && !pending && !repairPending;
	}
}
