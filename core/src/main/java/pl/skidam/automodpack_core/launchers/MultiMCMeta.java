package pl.skidam.automodpack_core.launchers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper.Axis;

// MultiMC and forks like Prism and forks of forks like Fjord etc.
final class MultiMCMeta implements LauncherAdapter {
	private static final Logger LOGGER = LogManager.getLogger(MultiMCMeta.class);

	private static final long DELAY = 5000;

	private final Path mmcPackPath;

	MultiMCMeta(Path mmcPackPath) {
		this.mmcPackPath = mmcPackPath;
	}

	@Override
	public boolean detected() {
		return Files.isRegularFile(mmcPackPath);
	}

	@Override
	public LauncherVersionSwapper.Versions currentVersions() throws IOException {
		JsonObject json = LauncherVersionSwapper.readJsonStrict(mmcPackPath);
		if (!isSupported(json)) return null;
		String mcVersion = componentVersion(json, LauncherVersionSwapper.MC_UID);
		String uid = loaderUid(json);
		String loader = LauncherVersionSwapper.LOADER_UIDS.entrySet()
				.stream()
				.filter(entry -> entry.getValue().equals(uid))
				.map(Map.Entry::getKey)
				.findFirst()
				.orElse(null);
		String loaderVersion = uid == null ? null : componentVersion(json, uid);
		return LauncherVersionSwapper.Versions.of(loader, loaderVersion, mcVersion);
	}

	@Override
	public EnumSet<Axis> requiredAxes(String targetLoader, String targetLoaderVersion, String targetMcVersion)
			throws IOException {
		JsonObject json = LauncherVersionSwapper.readJsonStrict(mmcPackPath);
		String targetUid = requireTarget(json, targetLoader);
		EnumSet<Axis> axes = EnumSet.noneOf(Axis.class);
		String mcVersion = componentVersion(json, LauncherVersionSwapper.MC_UID);
		if (mcVersion != null && !mcVersion.equals(targetMcVersion)) axes.add(Axis.GAME_VERSION);
		String currentUid = loaderUid(json);
		if (currentUid == null || !currentUid.equals(targetUid)) {
			axes.add(Axis.LOADER_TYPE);
		} else if (needsVersionUpdate(json, targetUid, targetLoaderVersion)) {
			axes.add(Axis.LOADER_VERSION);
		}
		return axes;
	}

	@Override
	public boolean apply(EnumSet<Axis> axes, String targetLoader, String targetLoaderVersion, String targetMcVersion)
			throws IOException {
		JsonObject json = LauncherVersionSwapper.readJsonStrict(mmcPackPath);
		String targetUid = requireTarget(json, targetLoader);
		boolean changed = false;
		if (axes.contains(Axis.GAME_VERSION)) {
			changed |= setComponentVersion(json, LauncherVersionSwapper.MC_UID, targetMcVersion);
		}
		if (axes.contains(Axis.LOADER_TYPE)) changed |= replaceLoaderComponent(json, targetUid, targetLoaderVersion);
		if (axes.contains(Axis.LOADER_VERSION)) changed |= setComponentVersion(json, targetUid, targetLoaderVersion);
		if (axes.contains(Axis.GAME_VERSION) || axes.contains(Axis.LOADER_TYPE)) {
			changed |= removeDependencyOnlyComponents(json);
		}
		if (changed) {
			waitForLauncherWriteWindow(mmcPackPath);
			Durable.rebuildable(mmcPackPath, JsonObject.class, "MultiMC/Prism launcher metadata").writeUnlocked(json);
			LOGGER.info(
					"MultiMC/Prism: switched launcher metadata to {} {} {}", targetLoader, targetLoaderVersion,
					targetMcVersion);
		}
		JsonObject persisted = LauncherVersionSwapper.readJsonStrict(mmcPackPath);
		for (Axis axis : axes) {
			if (!satisfied(persisted, axis, targetUid, targetLoaderVersion, targetMcVersion)) {
				throw new IOException("MultiMC/Prism launcher metadata did not converge for " + axis);
			}
		}
		return changed;
	}

	private boolean satisfied(
			JsonObject json,
			Axis axis,
			String targetUid,
			String targetLoaderVersion,
			String targetMcVersion) {
		if (!isSupported(json)) return false;
		return switch (axis) {
			case GAME_VERSION -> targetMcVersion.equals(componentVersion(json, LauncherVersionSwapper.MC_UID));
			case LOADER_TYPE -> targetUid.equals(loaderUid(json));
			case LOADER_VERSION ->
				targetUid.equals(loaderUid(json)) && !needsVersionUpdate(json, targetUid, targetLoaderVersion);
		};
	}

	/** The component uid of a loader this metadata can be switched to. */
	private String requireTarget(JsonObject json, String loader) throws IOException {
		if (!isSupported(json)) throw new IOException("Unsupported MultiMC/Prism launcher metadata at: " + mmcPackPath);
		String uid = loader == null ? null : LauncherVersionSwapper.LOADER_UIDS.get(loader.toLowerCase(Locale.ROOT));
		if (uid == null) throw new IOException("Unsupported modloader for MultiMC/Prism metadata: " + loader);
		return uid;
	}

	/** The uid of the loader component this instance currently runs, or null when the instance has none of the known loaders. */
	private static String loaderUid(JsonObject json) {
		for (JsonElement element : json.getAsJsonArray("components")) {
			JsonObject component = element.getAsJsonObject();
			if (!component.has("uid")) continue;
			String uid = component.get("uid").getAsString();
			if (LauncherVersionSwapper.LOADER_UIDS.containsValue(uid)) return uid;
		}
		return null;
	}

	/** The components with this uid that name a version. */
	private static List<JsonObject> versioned(JsonObject json, String uid) {
		List<JsonObject> found = new ArrayList<>();
		for (JsonElement element : json.getAsJsonArray("components")) {
			JsonObject component = element.getAsJsonObject();
			if (component.has("uid") && uid.equals(component.get("uid").getAsString()) && component.has("version")) {
				found.add(component);
			}
		}
		return found;
	}

	private static String componentVersion(JsonObject json, String uid) {
		List<JsonObject> components = versioned(json, uid);
		return components.isEmpty() ? null : components.get(0).get("version").getAsString();
	}

	private static boolean outdated(JsonObject component, String field, String version) {
		return component.has(field) && !version.equals(component.get(field).getAsString());
	}

	private static boolean setComponentVersion(JsonObject json, String uid, String version) {
		boolean changed = false;
		for (JsonObject component : versioned(json, uid)) {
			for (String field : List.of("version", "cachedVersion")) {
				if (!outdated(component, field, version)) continue;
				component.addProperty(field, version);
				changed = true;
			}
		}
		return changed;
	}

	/** Swaps whatever loader component the instance runs for the target one; a vanilla instance simply gains the loader component. */
	private static boolean replaceLoaderComponent(JsonObject json, String targetUid, String targetLoaderVersion) {
		if (targetUid.equals(loaderUid(json)) && !needsVersionUpdate(json, targetUid, targetLoaderVersion)) {
			return false;
		}
		JsonArray components = json.getAsJsonArray("components");
		boolean haveTarget = false;
		for (int i = components.size() - 1; i >= 0; i--) {
			JsonObject component = components.get(i).getAsJsonObject();
			if (!component.has("uid")) continue;
			String uid = component.get("uid").getAsString();
			if (!LauncherVersionSwapper.LOADER_UIDS.containsValue(uid)) continue;
			if (uid.equals(targetUid)) {
				haveTarget = true;
				component.addProperty("version", targetLoaderVersion);
				if (component.has("cachedVersion")) component.addProperty("cachedVersion", targetLoaderVersion);
				continue;
			}
			components.remove(i);
		}
		if (!haveTarget) {
			JsonObject loader = new JsonObject();
			loader.addProperty("uid", targetUid);
			loader.addProperty("version", targetLoaderVersion);
			components.add(loader);
		}
		return true;
	}

	/** Drops auto-installed dependencies (such as LWJGL and Fabric Intermediary) so the launcher re-resolves versions matching the new target. */
	private static boolean removeDependencyOnlyComponents(JsonObject json) {
		JsonArray components = json.getAsJsonArray("components");
		boolean changed = false;
		for (int i = components.size() - 1; i >= 0; i--) {
			JsonObject component = components.get(i).getAsJsonObject();
			JsonElement dependencyOnly = component.get("dependencyOnly");
			if (dependencyOnly != null && dependencyOnly.isJsonPrimitive()
					&& dependencyOnly.getAsJsonPrimitive().isBoolean() && dependencyOnly.getAsBoolean()) {
				components.remove(i);
				changed = true;
			}
		}
		return changed;
	}

	private static boolean needsVersionUpdate(JsonObject json, String targetUid, String newVersion) {
		return versioned(json, targetUid).stream()
				.anyMatch(
						component -> outdated(component, "version", newVersion)
								|| outdated(component, "cachedVersion", newVersion));
	}

	private static boolean isSupported(JsonObject json) {
		if (json == null || !json.has("formatVersion") || !json.has("components")
				|| !json.get("components").isJsonArray()) {
			return false;
		}
		try {
			return json.get("formatVersion").getAsInt() == 1;
		} catch (RuntimeException e) {
			return false;
		}
	}

	/**
	 * Prism arms a single-shot 5 s save debounce on every launch (PackProfile::scheduleSave, fired by component data
	 * changes during the pre-spawn meta load), and its flush serializes stale in-memory state over our edit. The timer
	 * is armed before the game process spawns, so its flush lands before preload+5 s; past that deadline nothing
	 * re-dirties the profile during gameplay. Waits out the flush when it is still pending and writes immediately
	 * otherwise: the common fast path waits ~1-4 s instead of a fixed 5, and the helper (game long exited) does not
	 * wait at all. Prism re-reads mmc-pack.json at every launch (PackProfile::reload), so the edit is picked up next
	 * launch without restarting the launcher.
	 */
	private static void waitForLauncherWriteWindow(Path mmcPackPath) throws IOException {
		Environment environment = Environment.installed();
		if (environment == null) return;
		long deadline = environment.preloadTime() + DELAY + 500;
		long snapshot = lastModifiedOrZero(mmcPackPath);
		long stable = -1;
		while (System.currentTimeMillis() < deadline) {
			long current = lastModifiedOrZero(mmcPackPath);
			// Insurance for forks that dirty twice during the online resolve: the flush is done once the mtime holds still.
			if (current != snapshot) {
				if (current == stable) return;
				stable = current;
			}
			try {
				Thread.sleep(current == snapshot ? 250 : 1000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IOException("Interrupted before MultiMC/Prism metadata could be persisted", e);
			}
		}
	}

	private static long lastModifiedOrZero(Path path) {
		try {
			return Files.getLastModifiedTime(path).toMillis();
		} catch (IOException e) {
			return 0;
		}
	}
}
