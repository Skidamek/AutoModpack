package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.loader.NestedConflicts;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientGenerationDiff.Result;

/** The planner, removal, and object-report entry points over one committed-generation observation. */
public final class ClientGenerationInventory {
	private ClientGenerationInventory() {}

	public static Result plan(
			ClientStorage storage,
			SelectedModpackTarget target,
			ClientConfigJsons.ClientConfigFieldsV3 currentConfig) throws IOException {
		return ClientGenerationDiff.observe(
				storage, Objects.requireNonNull(target, "target"), currentConfig, ClientGenerationDiff.Mode.PLAN);
	}

	public static Result removal(ClientStorage storage, ClientConfigJsons.ClientConfigFieldsV3 currentConfig)
			throws IOException {
		return ClientGenerationDiff.observe(storage, null, currentConfig, ClientGenerationDiff.Mode.REMOVAL);
	}

	public static Result objects(
			ClientStorage storage,
			SelectedModpackTarget target,
			ClientConfigJsons.ClientConfigFieldsV3 currentConfig) throws IOException {
		return ClientGenerationDiff.observe(
				Objects.requireNonNull(storage, "storage"), Objects.requireNonNull(target, "target"), currentConfig,
				ClientGenerationDiff.Mode.OBJECTS);
	}

	public static List<NestedConflicts.StandardRoot> standardRoots(ClientStorage storage) throws IOException {
		return ClientGenerationDiff.standardRoots(storage);
	}

	static List<Path> candidatePaths(
			ClientStorage storage,
			ModpackJsons.ModpackContentFields.ModpackContentItem item,
			PendingUpdateView pending) {
		return ClientGenerationDiff.candidatePaths(storage, item, pending);
	}
}
