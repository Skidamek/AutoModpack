package pl.skidam.automodpack_core.client;

import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.loader.PinnedMods;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.ModInfo;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * Local mod files a pack change leaves untouched: direct children of the mods folder that the plan neither removes nor
 * rewrites, that the outgoing pack's ledger does not prove it owns, that are not client-wide pinned, and that are not
 * this running jar. The review asks about exactly these. An update of the pack the instance is on has none: the player
 * put them beside that pack.
 */
final class UnownedLocalMods {
	private UnownedLocalMods() {}

	static Map<String, FileState> of(
			ClientStorage storage,
			ModpackContentFields installed,
			Map<FileKey, FileState> files,
			UpdatePlan plan,
			List<ModInfo> standardMods,
			ClientConfigFieldsV3 config) {
		if (installed != null && plan.modpackId().equals(installed.modpackId)) return Map.of();
		OwnershipLedger ledger = installed == null || installed.ownershipLedger == null ? null
				: OwnershipLedger.fromFields(installed.ownershipLedger);
		Set<String> pinned = PinnedMods.index(config == null ? List.of() : config.pinnedModIds);
		Map<String, ModInfo> modsByPath = new HashMap<>();
		for (ModInfo mod : standardMods) modsByPath.put(mod.relativePath(), mod);
		Map<FileKey, FileEdit> finalState = new HashMap<>();
		for (FileEdit projected : plan.files()) {
			if (projected != null) {
				finalState.put(new FileKey(projected.root(), projected.relativePath()), projected);
			}
		}
		Environment environment = Environment.installed();
		Path thisModJar = environment == null ? null : environment.thisModJar();
		Path runningJar = thisModJar == null ? null : thisModJar.toAbsolutePath().normalize();
		Map<String, FileState> unowned = new TreeMap<>();
		for (var entry : files.entrySet()) {
			FileKey key = entry.getKey();
			if (key.root() != Root.GAME_DIR) continue;
			String relative = key.relativePath();
			if (!isDirectModChild(relative)) continue;
			if (runningJar != null && storage.gamePath(relative).toAbsolutePath().normalize().equals(runningJar)) {
				continue;
			}
			FileState observed = entry.getValue();
			FileEdit projected = finalState.get(key);
			if (projected == null || projected.after() == null || projected.expectedSize() != observed.size()
					|| !projected.expectedHash().equalsIgnoreCase(observed.sha1())) {
				continue;
			}
			ModInfo mod = modsByPath.get(relative);
			if (mod != null && PinnedMods.matches(pinned, mod.ids())) continue;
			if (ownedBy(ledger, relative, observed)) continue;
			unowned.put(relative, observed);
		}
		return Collections.unmodifiableMap(unowned);
	}

	/** A logical path that is one file directly under the mods root, compared by its separators, never through a Path. */
	private static boolean isDirectModChild(String logicalPath) {
		String prefix = ModpackPathPolicy.MODS_ROOT + "/";
		return logicalPath.startsWith(prefix) && logicalPath.length() > prefix.length()
				&& logicalPath.indexOf('/', prefix.length()) < 0;
	}

	private static boolean ownedBy(OwnershipLedger ledger, String relative, FileState observed) {
		if (ledger == null) return false;
		OwnershipLedger.Entry entry = ledger.entries().get(relative);
		return entry != null && entry.historicalHashes()
				.contains(new ContentRef(observed.sha1().toLowerCase(Locale.ROOT), observed.size()));
	}
}
