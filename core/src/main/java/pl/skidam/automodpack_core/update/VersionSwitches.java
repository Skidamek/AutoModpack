package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.util.EnumSet;
import java.util.function.BiPredicate;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.launchers.LauncherAdapter;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper.Axis;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper.Switch;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper.SwitchPlan;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper.SwitchTarget;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper.Versions;
import pl.skidam.automodpack_core.loader.ImplStore;
import pl.skidam.automodpack_core.update.UpdatePlan.RestartReason;

/**
 * The launcher versions a change of this instance needs, whether it goes to a pack or back on the timeline. What the next
 * boot can start binds every one of them; sync-versions binds only the switches a pack asks for.
 */
public final class VersionSwitches {
	private VersionSwitches() {}

	/**
	 * Refuses versions this client cannot run, plans the launcher-metadata switch (with its restart demand) when it can,
	 * and marks the switches only the player can make. A switch an earlier change still owes counts as made: this one is
	 * planned on top of the versions it leads to, and whatever this one does not switch stays with it. {@code wanted} is
	 * null for a change that names no versions.
	 */
	public static UpdatePlan plan(
			ClientStorage storage,
			UpdatePlan plan,
			Versions wanted,
			Switch owed,
			boolean syncVersions,
			String loaderType,
			BiPredicate<String, String> versionKnown) throws IOException {
		if (wanted == null) return plan.withLauncherSwitch(owed);
		LauncherAdapter adapter = LauncherVersionSwapper.detect(storage.gameDirectory());
		Versions current = adapter == null ? null : adapter.currentVersions();
		Versions switched = current == null || owed == null ? current : owed.over(current);
		Versions target = Versions.merge(wanted, switched);
		SwitchTarget instance = switched == current ? adapter
				: (loader, loaderVersion, mcVersion) -> switched.axesTo(new Versions(loader, loaderVersion, mcVersion));
		SwitchPlan switchPlan = LauncherVersionSwapper.planSwitch(
				target.loader(), target.loaderVersion(), target.mcVersion(), syncVersions, loaderType,
				Environment.current().mcVersion(), instance, versionKnown, ImplStore::runningJarCovers);
		if (switchPlan.refused()) throw new IOException(switchPlan.refusedReason());
		if (!switchPlan.required()) return plan.withLauncherSwitch(owed);
		if (switchPlan.manual()) {
			return plan.withLauncherSwitch(owed).withRestartReason(RestartReason.MANUAL_VERSION_SWITCH);
		}
		EnumSet<Axis> axes = switchPlan.axes();
		Versions last = new Switch(axes, target).over(switched);
		if (last.equals(current)) return plan;
		if (owed != null) axes.addAll(owed.axes());
		return plan.withLauncherSwitch(new Switch(axes, Versions.merge(last, target)));
	}

	/**
	 * The switch back to the versions a timeline snapshot ran, null when it does not say. The instance ran them before, so
	 * they are not looked up: going back works offline, and an instance already on them needs no loader AutoModpack can
	 * switch to. The player picked that point and its versions, so sync-versions, which is about following a server's
	 * pack, has no say.
	 */
	static UpdatePlan planReturn(ClientStorage storage, UpdatePlan plan, Versions ran, Switch owed) throws IOException {
		if (ran == null) return plan.withLauncherSwitch(owed);
		if (ran.equals(LauncherVersionSwapper.currentVersions(storage.gameDirectory()))) return plan;
		return plan(storage, plan, ran, owed, true, Environment.current().loader(), (component, version) -> true);
	}
}
