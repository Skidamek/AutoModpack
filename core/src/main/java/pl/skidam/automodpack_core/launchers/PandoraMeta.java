package pl.skidam.automodpack_core.launchers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Locale;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper.Axis;

// Pandora launcher: the instance's info_v1.json is the full version record (crates/schema/src/instance.rs in Pandora's sources).
final class PandoraMeta implements LauncherAdapter {
	private static final Logger LOGGER = LogManager.getLogger(PandoraMeta.class);

	private final Path infoJsonPath;

	PandoraMeta(Path infoJsonPath) {
		this.infoJsonPath = infoJsonPath;
	}

	@Override
	public boolean detected() {
		return Files.isRegularFile(infoJsonPath);
	}

	@Override
	public LauncherVersionSwapper.Versions currentVersions() throws IOException {
		JsonObject json = LauncherVersionSwapper.readJsonStrict(infoJsonPath);
		if (json == null) return null;
		String mcVersion = stringOrNull(json, "minecraft_version");
		String loader = currentLoader(json);
		String loaderVersion = stringOrNull(json, "preferred_loader_version");
		if ("forge".equals(loader) && mcVersion != null && loaderVersion != null
				&& loaderVersion.startsWith(mcVersion + "-")) {
			loaderVersion = loaderVersion.substring(mcVersion.length() + 1);
		}
		return LauncherVersionSwapper.Versions.of(loader, loaderVersion, mcVersion);
	}

	@Override
	public EnumSet<Axis> requiredAxes(String targetLoader, String targetLoaderVersion, String targetMcVersion)
			throws IOException {
		JsonObject json = LauncherVersionSwapper.readJsonStrict(infoJsonPath);
		if (json == null) throw new IOException("Unreadable Pandora launcher metadata at: " + infoJsonPath);
		EnumSet<Axis> axes = EnumSet.noneOf(Axis.class);
		String mcVersion = stringOrNull(json, "minecraft_version");
		if (mcVersion != null && !mcVersion.equals(targetMcVersion)) axes.add(Axis.GAME_VERSION);
		String currentLoader = currentLoader(json);
		if (currentLoader == null || !currentLoader.equals(targetLoader)) {
			axes.add(Axis.LOADER_TYPE);
		} else
			if (!pandoraLoaderVersion(targetLoader, targetLoaderVersion, targetMcVersion)
					.equals(stringOrNull(json, "preferred_loader_version"))) {
						axes.add(Axis.LOADER_VERSION);
					}
		return axes;
	}

	@Override
	public boolean apply(EnumSet<Axis> axes, String targetLoader, String targetLoaderVersion, String targetMcVersion)
			throws IOException {
		JsonObject json = LauncherVersionSwapper.readJsonStrict(infoJsonPath);
		if (json == null) throw new IOException("Unreadable Pandora launcher metadata at: " + infoJsonPath);
		boolean changed = false;
		if (axes.contains(Axis.GAME_VERSION) && !targetMcVersion.equals(stringOrNull(json, "minecraft_version"))) {
			json.addProperty("minecraft_version", targetMcVersion);
			changed = true;
		}
		if (axes.contains(Axis.LOADER_TYPE) || axes.contains(Axis.LOADER_VERSION)) {
			if (!LauncherVersionSwapper.SWITCHABLE_LOADERS.contains(targetLoader)) {
				throw new IOException("Unsupported modloader for Pandora metadata: " + targetLoader);
			}
			if (!targetLoader.equals(stringOrNull(json, "loader"))) {
				json.addProperty("loader", targetLoader);
				changed = true;
			}
			String preferred = pandoraLoaderVersion(targetLoader, targetLoaderVersion, targetMcVersion);
			if (!preferred.equals(stringOrNull(json, "preferred_loader_version"))) {
				json.addProperty("preferred_loader_version", preferred);
				changed = true;
			}
		}
		if (changed) {
			Durable.rebuildable(infoJsonPath, JsonObject.class, "Pandora launcher metadata").writeUnlocked(json);
			LOGGER.info(
					"Pandora: switched launcher metadata to {} {} {}", targetLoader, targetLoaderVersion,
					targetMcVersion);
		}
		JsonObject persisted = LauncherVersionSwapper.readJsonStrict(infoJsonPath);
		for (Axis axis : axes) {
			if (!satisfied(persisted, axis, targetLoader, targetLoaderVersion, targetMcVersion)) {
				throw new IOException("Pandora launcher metadata did not converge for " + axis);
			}
		}
		return changed;
	}

	private boolean satisfied(
			JsonObject json,
			Axis axis,
			String targetLoader,
			String targetLoaderVersion,
			String targetMcVersion) {
		if (json == null) return false;
		return switch (axis) {
			case GAME_VERSION -> targetMcVersion.equals(stringOrNull(json, "minecraft_version"));
			case LOADER_TYPE -> targetLoader.equals(currentLoader(json));
			case LOADER_VERSION -> targetLoader.equals(currentLoader(json))
					&& pandoraLoaderVersion(targetLoader, targetLoaderVersion, targetMcVersion)
							.equals(stringOrNull(json, "preferred_loader_version"));
		};
	}

	private static String currentLoader(JsonObject json) {
		String name = stringOrNull(json, "loader");
		if (name == null) return null;
		String loader = name.toLowerCase(Locale.ROOT);
		return LauncherVersionSwapper.SWITCHABLE_LOADERS.contains(loader) ? loader : null;
	}

	/** Pandora keys Forge loader versions by their Minecraft-prefixed maven name; AutoModpack's own loader version is the bare one. */
	private static String pandoraLoaderVersion(String loader, String version, String mcVersion) {
		if (!"forge".equals(loader)) return version;
		if (version.startsWith(mcVersion + "-")) return version;
		return mcVersion + "-" + version;
	}

	private static String stringOrNull(JsonObject json, String member) {
		JsonElement element = json.get(member);
		return element == null || element.isJsonNull() ? null : element.getAsString();
	}
}
