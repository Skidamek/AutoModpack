package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.screen.VersionSwitchNotice;
import pl.skidam.automodpack_core.update.ActivePacks;

/** Shared copy and catalogue helpers for the pack confirm screen. */
final class PackConfirmCopy {
	private PackConfirmCopy() {}

	/** Why jars still read as unverified: a platform that never answered is not the same as a platform that answered with nothing. */
	static String unreachableNotice(Set<DownloadSource.Provider> unreachable) {
		if (unreachable == null || unreachable.isEmpty()) return "";
		boolean modrinth = unreachable.contains(DownloadSource.Provider.MODRINTH);
		boolean curseforge = unreachable.contains(DownloadSource.Provider.CURSEFORGE);
		if (modrinth && curseforge) {
			return VersionedText.str("automodpack.confirm.unreachablePlatforms", "Modrinth and CurseForge");
		}
		if (modrinth) return VersionedText.str("automodpack.confirm.unreachablePlatforms", "Modrinth");
		if (curseforge) return VersionedText.str("automodpack.confirm.unreachablePlatforms", "CurseForge");
		return "";
	}

	/**
	 * The one-line warning a review shows when confirming switches the game or loader: the instance switches itself and
	 * restarts, or the player must switch it in the launcher. Empty when nothing switches or the target names no versions.
	 */
	static String versionSwitch(VersionSwitchNotice notice, SelectedModpackTarget target) {
		if (notice == VersionSwitchNotice.NONE || target == null) return "";
		ModpackJsons.ModpackContentFields flat = target.flatTarget();
		String required = VersionSwitchNotice.describe(flat.mcVersion, flat.loader, flat.loaderVersion);
		if (required.isBlank()) return "";
		Environment environment = Environment.current();
		String current = VersionSwitchNotice
				.describe(environment.mcVersion(), environment.loader(), environment.loaderVersion());
		return VersionedText.str(
				notice == VersionSwitchNotice.MANUAL ? "automodpack.versionSwitch.manual"
						: "automodpack.versionSwitch.automatic",
				required, current);
	}

	static String displayOrigin(String originFull) {
		if (originFull == null || originFull.isBlank()) return "";
		return originFull.endsWith(":25565") ? originFull.substring(0, originFull.length() - 6) : originFull;
	}

	/** The download cost of the selected target: the sum of every selected file's size. */
	static long selectedBytes(SelectedModpackTarget target) {
		if (target.flatTarget().list == null) return 0;
		long bytes = 0;
		for (var item : target.flatTarget().list) bytes += item.size;
		return bytes;
	}

	/** The selected target's size for one file path, or 0 when the path is not part of the target. */
	static long selectedJarSize(SelectedModpackTarget target, String path) {
		if (target.flatTarget().list == null) return 0;
		for (var item : target.flatTarget().list) {
			if (path.equals(item.file)) return Math.max(0, item.size);
		}
		return 0;
	}

	/** "3 of 5" optional groups, or "" when the pack has none. */
	static String selectedGroups(SelectedModpackTarget target) {
		GroupManifest manifest = target.manifest();
		long choosable = manifest.groups().values().stream().filter(g -> g.selection().choosable()).count();
		if (choosable == 0) return "";
		long selectedOptional = target.selection()
				.selectedGroups()
				.stream()
				.filter(id -> manifest.groups().containsKey(id) && manifest.groups().get(id).selection().choosable())
				.count();
		return VersionedText.str("automodpack.confirm.groups.selected", selectedOptional, choosable);
	}

	static String requestedUnavailableGroups(SelectedModpackTarget target) {
		if (target.selection().requestedUnavailableGroups().isEmpty()) return "";
		return VersionedText.str(
				"automodpack.firstConnect.requestedUnavailable",
				groupNames(target.manifest(), target.selection().requestedUnavailableGroups()));
	}

	static String staleRequestedGroups(SelectedModpackTarget target) {
		if (target.selection().staleGroups().isEmpty()) return "";
		return VersionedText.str(
				"automodpack.firstConnect.unavailableOldChoices",
				groupNames(target.manifest(), target.selection().staleGroups()));
	}

	static String existingMods(boolean keep, int count) {
		if (keep) return UiFormat.plural(count, "automodpack.firstConnect.existingModsKeep").getString();
		return VersionedText.str("automodpack.firstConnect.existingModsArchive", count);
	}

	private static final int MAX_INLINE_GROUPS = 3;

	private static String groupNames(GroupManifest manifest, Iterable<String> ids) {
		List<String> names = new ArrayList<>();
		for (String id : ids) names.add(manifest.displayName(id));
		if (names.size() <= MAX_INLINE_GROUPS) return String.join(", ", names);
		int extra = names.size() - MAX_INLINE_GROUPS;
		return String.join(", ", names.subList(0, MAX_INLINE_GROUPS)) + " (+" + extra + ")";
	}

	static MutableComponent customizeLabel() {
		return VersionedText.text("automodpack.confirm.customize");
	}

	static String unlistedNotice(int unlisted) {
		return VersionedText.str(UiFormat.pluralKey(unlisted, "automodpack.confirm.unlisted"), unlisted);
	}

	static int selectedJarCount(SelectedModpackTarget target) {
		if (target.flatTarget().list == null) return 0;
		int count = 0;
		for (var item : target.flatTarget().list) {
			if (JarUtils.hasJarExtension(item.file)) count++;
		}
		return count;
	}

	/** How many packs {@code packName} finds; a pack kept as a folder of loose files counts once. */
	static int selectedPackCount(SelectedModpackTarget target, UnaryOperator<String> packName) {
		if (target.flatTarget().list == null) return 0;
		return (int) target.flatTarget().list.stream()
				.map(item -> packName.apply(item.file))
				.filter(Objects::nonNull)
				.distinct()
				.count();
	}

	/** The selected files that are neither mods, resource packs nor shaders. */
	static int selectedOtherCount(SelectedModpackTarget target) {
		if (target.flatTarget().list == null) return 0;
		return (int) target.flatTarget().list.stream()
				.filter(item -> !JarUtils.hasJarExtension(item.file))
				.filter(item -> !ActivePacks.isResourcePackPath(item.file) && !ActivePacks.isShaderPackPath(item.file))
				.count();
	}

	static boolean canCustomize(GroupManifest manifest) {
		if (manifest.hasChoosableGroups()) return true;
		// Without a detected platform the player picks the OS in the group screen.
		return ClientPlatform.current() == null && manifest.hasDeclaredPlatforms();
	}

	static Component leftoverLabel(int count) {
		return UiFormat.plural(count, "automodpack.confirm.moveExistingMods");
	}

	static MutableComponent launchWritesLabel() {
		return VersionedText.text("automodpack.confirm.launchWrites");
	}

	static MutableComponent launchWritesTooltip() {
		return VersionedText.text("automodpack.confirm.launchWritesTooltip");
	}
}
