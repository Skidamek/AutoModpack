package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The login verdict over the committed client generation: the active pointer, the selected target, and the advertised
 * live paths tell whether the pack changed or drifted. It builds no object census and inspects no mod jar.
 */
public final class ClientGenerationVerdict {
	private static final Logger LOGGER = LogManager.getLogger(ClientGenerationVerdict.class);

	private ClientGenerationVerdict() {}

	public static ClientGenerationDiff.Result read(ClientStorage storage, SelectedModpackTarget target, ClientConfigJsons.ClientConfigFieldsV3 currentConfig)
			throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(target, "target");
		FileCache cache = storage.identity().files;
		ClientConfigJsons.ClientConfigFieldsV3 config = currentConfig == null
				? new ClientConfigJsons.ClientConfigFieldsV3()
				: new ClientConfigJsons.ClientConfigFieldsV3(currentConfig);

		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		PendingUpdateView pending = PendingUpdateView.observe(storage);
		boolean repairPending = Files.exists(storage.repairJournalFile(), LinkOption.NOFOLLOW_LINKS);
		ModpackJsons.ModpackContentFields committed = null;
		if (active != null) {
			try {
				committed = new ClientGenerationStore(storage).readActiveTarget(active).map(SelectedModpackTarget::flatTarget).orElse(null);
			} catch (IOException | RuntimeException unavailable) {
				LOGGER.info("The installed generation cannot be reconstructed; treating the pack as an update", unavailable);
			}
		}
		ModpackJsons.ModpackContentFields targetFields = target.flatTarget();
		ModpackJsons.ModpackContentFields installed = pending.installed(committed);
		ClientConfigJsons.ClientConfigFieldsV3 expectedConfig = TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
				.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
		ClientConfigJsons.ClientConfigFieldsV3 logicalConfig = pending.logicalConfig(config, expectedConfig);
		ClientConfigJsons.ClientConfigFieldsV3 plannedConfig = new ClientConfigJsons.ClientConfigFieldsV3(logicalConfig);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems = ClientGenerationDiff.publishedItems(targetFields);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems = ClientGenerationDiff.publishedItems(installed);

		boolean projectionPresent = Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS);
		boolean projectionUsable = projectionPresent && active != null
				&& (targetFields.contentToken.isBlank() || targetFields.contentToken.equals(active.contentToken));
		Map<String, FileState> projection = projectionUsable ? ClientGenerationDiff.readProjection(storage, active, installed, pending) : Map.of();
		Map<FileKey, FileState> files = new LinkedHashMap<>();
		for (var entry : projection.entrySet()) files.put(new FileKey(Root.PROJECTION, entry.getKey()), entry.getValue());

		Map<String, FileState> advertised = ClientGenerationDiff.advertisedLiveFiles(targetItems, installedItems);
		for (String gamePath : ClientGenerationDiff.gamePaths(Map.of(), installedItems, installed, pending))
			ClientGenerationDiff.putFileState(storage, files, Root.GAME_DIR, storage.gameDirectory(), storage.gamePath(gamePath), cache, advertised);

		ClientGenerationDiff.Verdict verdict = projectionPresent ? evaluate(active, targetFields, files, projection) : ClientGenerationDiff.Verdict.UPDATE;
		boolean projectionChanged = verdict == ClientGenerationDiff.Verdict.UPDATE && ClientGenerationDiff.tokenMatches(installed, targetFields);
		return new ClientGenerationDiff.Result(verdict, targetFields, installed, active, expectedConfig, logicalConfig, plannedConfig, pending, files, Map.of(), targetItems,
				installedItems, ClientGenerationDiff.drift(installedItems, files), ClientGenerationDiff.ObjectCensus.EMPTY, ClientGenerationDiff.ModCensus.EMPTY, null, null, null,
				null, ClientGenerationDiff.Baseline.EMPTY, repairPending, projectionChanged);
	}

	/** Pure: the pointer the target token names holds, every advertised projection name is present and matching, and none is extra. */
	static ClientGenerationDiff.Verdict evaluate(ClientStorageJsons.ClientGenerationStateFields active, ModpackJsons.ModpackContentFields target,
			Map<FileKey, FileState> files, Map<String, FileState> projection) {
		if (active == null) return ClientGenerationDiff.Verdict.UPDATE;
		if (target == null || target.list == null) return ClientGenerationDiff.Verdict.UPDATE;
		if (!target.contentToken.isBlank() && !target.contentToken.equals(active.contentToken)) return ClientGenerationDiff.Verdict.UPDATE;
		for (var item : target.list) {
			if (item == null || item.file == null || item.sha1 == null) return ClientGenerationDiff.Verdict.UPDATE;
			FileState observed = files.get(new FileKey(Root.PROJECTION, LogicalPath.normalize(item.file)));
			if (observed == null || !observed.regularFile()) return ClientGenerationDiff.Verdict.UPDATE;
			if (item.editable) continue;
			if (observed.size() != item.size || !item.sha1.equalsIgnoreCase(observed.sha1())) return ClientGenerationDiff.Verdict.UPDATE;
		}
		Set<String> targetPaths = target.list.stream().map(item -> LogicalPath.normalize(item.file)).collect(Collectors.toSet());
		for (String relative : projection.keySet()) if (!targetPaths.contains(relative)) return ClientGenerationDiff.Verdict.UPDATE;
		return ClientGenerationDiff.Verdict.CURRENT;
	}
}
