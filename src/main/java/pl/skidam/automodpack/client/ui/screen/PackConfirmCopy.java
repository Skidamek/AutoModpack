package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import net.minecraft.network.chat.Component;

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
		String platforms = Stream.of(DownloadSource.Provider.MODRINTH, DownloadSource.Provider.CURSEFORGE)
				.filter(unreachable::contains)
				.map(provider -> provider == DownloadSource.Provider.MODRINTH ? "Modrinth" : "CurseForge")
				.collect(Collectors.joining(" and "));
		return platforms.isEmpty() ? "" : VersionedText.str("automodpack.confirm.unreachablePlatforms", platforms);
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

	/** The download cost of the selected target: the sum of every selected file's size. */
	static long selectedBytes(SelectedModpackTarget target) {
		return files(target).mapToLong(item -> item.size).sum();
	}

	private static Stream<ModpackJsons.ModpackContentFields.ModpackContentItem> files(SelectedModpackTarget target) {
		return target.flatTarget().list == null ? Stream.of() : target.flatTarget().list.stream();
	}

	/** The selected target's size for one file path, or 0 when the path is not part of the target. */
	static long selectedJarSize(SelectedModpackTarget target, String path) {
		return files(target).filter(item -> path.equals(item.file))
				.findFirst()
				.map(item -> Math.max(0, item.size))
				.orElse(0L);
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

	static String unlistedNotice(int unlisted) {
		return VersionedText.str(UiFormat.pluralKey(unlisted, "automodpack.confirm.unlisted"), unlisted);
	}

	static int selectedJarCount(SelectedModpackTarget target) {
		return (int) files(target).filter(item -> JarUtils.hasJarExtension(item.file)).count();
	}

	/** How many packs {@code packName} finds; a pack kept as a folder of loose files counts once. */
	static int selectedPackCount(SelectedModpackTarget target, UnaryOperator<String> packName) {
		return (int) files(target).map(item -> packName.apply(item.file)).filter(Objects::nonNull).distinct().count();
	}

	/** The selected files that are neither mods, resource packs nor shaders. */
	static int selectedOtherCount(SelectedModpackTarget target) {
		return (int) files(target).filter(item -> !JarUtils.hasJarExtension(item.file))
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
}
