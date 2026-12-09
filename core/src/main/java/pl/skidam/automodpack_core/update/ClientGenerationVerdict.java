package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.util.Objects;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientGenerationDiff.Result;

/** The quick sync verdict over the committed client generation: it builds no object census and inspects no mod jar. */
public final class ClientGenerationVerdict {
	private ClientGenerationVerdict() {}

	public static Result read(
			ClientStorage storage,
			SelectedModpackTarget target,
			ClientConfigJsons.ClientConfigFieldsV3 currentConfig) throws IOException {
		return ClientGenerationDiff.observe(
				Objects.requireNonNull(storage, "storage"), Objects.requireNonNull(target, "target"), currentConfig,
				ClientGenerationDiff.Mode.VERDICT);
	}
}
