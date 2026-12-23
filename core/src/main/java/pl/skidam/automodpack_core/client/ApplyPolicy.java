package pl.skidam.automodpack_core.client;

import java.util.Set;

import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.RestartPolicy;
import pl.skidam.automodpack_core.update.UpdatePlan;

/**
 * The client apply decision table: the review gate, the switch preview gate, the launch gate, the restart demand and
 * type, and the join verdict's silent correction. Every method here is pure; the flows gather state and IO and pass
 * the facts in. The launch and in-game restart type orderings are deliberately opposite, and both are load-bearing.
 */
final class ApplyPolicy {
	enum LaunchAction {
		APPLY,
		REUSE_ACTIVE,
		WAIT_FOR_REVIEW,
		SKIP_NO_TARGET,
		SKIP_MANUAL_VERSION,
		SKIP_UNVERIFIED_JARS,
		SKIP_MANUAL_DOWNLOAD
	}

	/** What the restart-loop guard decided; a guard that cannot record its state refuses the restart instead of looping. */
	enum RestartGuard {
		ALLOW, SUPPRESSED, FAILED
	}

	/** The restart the flow should execute; {@code guard} is the loop guard's verdict for a preload relaunch. */
	record RestartPlan(RestartDemand demand, UpdateType type, RestartGuard guard) {}

	private ApplyPolicy() {}

	/** Whether the plan needs a player review: a missing projection, a changed generation identity, any plan impact, or local mods to ask about. */
	static boolean needsReview(ModpackApply.Prepared plan) {
		if (plan.installKind() == InstallKind.FIRST_INSTALL) return true;
		boolean impact = plan.plan().hasWork() || !plan.plan().conflicts().isEmpty()
				|| !plan.plan().restartReasons().isEmpty()
				|| plan.update() != null && !plan.update().unownedLocalMods().isEmpty();
		ModpackJsons.ModpackContentFields installed = plan.installed();
		if (installed != null && !impact) return false;
		return installed == null || !PackTarget.fromFlat(installed).equals(plan.plan().packTarget()) || impact;
	}

	/** Whether the plan carries a version switch this client cannot apply without showing the player a preview. */
	static boolean hasFatalVersionSwitch(Set<UpdatePlan.RestartReason> reasons) {
		return reasons.contains(UpdatePlan.RestartReason.CHANGED_GAME_VERSION)
				|| reasons.contains(UpdatePlan.RestartReason.CHANGED_LOADER_TYPE)
				|| reasons.contains(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH);
	}

	/**
	 * The one decision for whether a commit may write a jar the platform lookup did not verify: only an explicit
	 * acknowledgement or the pack's stored launch consent allows it. The preview gate asks it with no acknowledgement,
	 * so a preview and its commit cannot disagree about the same plan and stored consent.
	 */
	static boolean allowsUnverifiedJarWrite(
			boolean writesUnverifiedJar,
			boolean acknowledged,
			boolean storedLaunchConsent) {
		return !writesUnverifiedJar || acknowledged || storedLaunchConsent;
	}

	/** A switch previews for a fatal version switch, a jar it would write without the stored launch consent, or a local mod it would leave behind. */
	static boolean switchNeedsPreview(
			boolean updatePresent,
			boolean fatalVersionSwitch,
			boolean writesUnverifiedJar,
			boolean storedLaunchConsent,
			boolean unownedLocalMods) {
		return updatePresent && (unownedLocalMods || fatalVersionSwitch
				|| !allowsUnverifiedJarWrite(writesUnverifiedJar, false, storedLaunchConsent));
	}

	/**
	 * The planned launch gate: a manual version switch cannot be applied here, local mods the pack never ran with wait for
	 * the join to ask about them, an unverified jar is written only with stored launch consent or a trusted bootstrap, an installed pack whose plan needs no review reuses the active
	 * projection, and everything else applies. A first install whose plan needs review waits for the welcome screen
	 * through the caller, never here.
	 */
	static LaunchAction launchDecision(
			InstallKind installKind,
			boolean manualVersionSwitch,
			boolean newLocalMods,
			boolean writesUnverifiedJar,
			boolean trustedBootstrap,
			boolean storedLaunchConsent,
			boolean needsReview) {
		if (manualVersionSwitch) return LaunchAction.SKIP_MANUAL_VERSION;
		if (newLocalMods && !trustedBootstrap) return LaunchAction.WAIT_FOR_REVIEW;
		if (!allowsUnverifiedJarWrite(writesUnverifiedJar, trustedBootstrap, storedLaunchConsent)) {
			return LaunchAction.SKIP_UNVERIFIED_JARS;
		}
		return installKind == InstallKind.INSTALLED && !needsReview ? LaunchAction.REUSE_ACTIVE : LaunchAction.APPLY;
	}

	/** The preload restart demand; standard mods mutations are absorbed only when preload can hot-load them. */
	static RestartPlan launchRestartPlan(
			InstallKind installKind,
			Set<UpdatePlan.RestartReason> reasons,
			boolean absorbStandardModsMutations) {
		return new RestartPlan(
				RestartPolicy.atPreload(reasons, absorbStandardModsMutations), launchRestartType(installKind, reasons),
				RestartGuard.ALLOW);
	}

	/** The in-game restart demand and type; a silent correction may downgrade it afterwards. */
	static RestartPlan inGameRestartPlan(
			InstallKind installKind,
			Set<UpdatePlan.RestartReason> reasons,
			Set<String> changedPaths) {
		return new RestartPlan(
				RestartPolicy.inGame(reasons, changedPaths), inGameRestartType(installKind, reasons),
				RestartGuard.ALLOW);
	}

	/** A silent correction keeps only a required restart; an offered or absent one disappears with the join write-back. */
	static RestartPlan silentCorrectionRestart(RestartPlan inGame) {
		return inGame.demand() == RestartDemand.REQUIRED ? inGame
				: new RestartPlan(RestartDemand.NONE, inGame.type(), RestartGuard.ALLOW);
	}

	/**
	 * Launch restart type: a first install reads as a full download even though the fresh pack also matches
	 * {@code SELECTED_MODPACK}; only a later changed selection counts as a select.
	 */
	static UpdateType launchRestartType(InstallKind installKind, Set<UpdatePlan.RestartReason> reasons) {
		if (installKind == InstallKind.FIRST_INSTALL) return UpdateType.FULL;
		if (reasons.contains(UpdatePlan.RestartReason.SELECTED_MODPACK)) return UpdateType.SELECT;
		return UpdateType.UPDATE;
	}

	/**
	 * In-game restart type: an explicit stable pack selection outranks a full download because the player chose it; that
	 * is the opposite priority of {@link #launchRestartType}, and both orderings are load-bearing.
	 */
	static UpdateType inGameRestartType(InstallKind installKind, Set<UpdatePlan.RestartReason> reasons) {
		if (reasons.contains(UpdatePlan.RestartReason.SELECTED_MODPACK)) return UpdateType.SELECT;
		if (installKind == InstallKind.FIRST_INSTALL) return UpdateType.FULL;
		return UpdateType.UPDATE;
	}

	/**
	 * Whether a join commits inside the login: the work keeps this client's selected files and config, as a drifted
	 * projection or a republish that changes nothing here does. Changed files need a screen, and
	 * {@link #reviewsNewGeneration} still sends a login plan to one when it finds anything to review.
	 */
	static boolean silentCorrection(boolean needsWork, boolean filesChanged, boolean pending) {
		return needsWork && !filesChanged && !pending;
	}

	/** A login plan that moves to another generation and has something to review; a write-back of the installed one never does. */
	static boolean reviewsNewGeneration(ModpackApply.Prepared plan) {
		ModpackJsons.ModpackContentFields installed = plan.installed();
		boolean sameGeneration = installed != null && PackTarget.fromFlat(installed).equals(plan.plan().packTarget());
		return !sameGeneration && needsReview(plan);
	}
}
