package pl.skidam.automodpack_core.update;

import java.util.Objects;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;

public record PlannedAgainst(
		ClientConfigJsons.ClientConfigFieldsV3 clientConfig,
		GenerationJsons.OwnershipLedgerFields installedLedger,
		String supersedes) {
	public PlannedAgainst {
		clientConfig = new ClientConfigJsons.ClientConfigFieldsV3(
				Objects.requireNonNull(clientConfig, "expectedClientConfig"));
		installedLedger = installedLedger == null ? null : OwnershipLedger.fromFields(installedLedger).toFields();
	}

	public PlannedAgainst(ClientConfigJsons.ClientConfigFieldsV3 clientConfig,
			GenerationJsons.OwnershipLedgerFields installedLedger) {
		this(clientConfig, installedLedger, null);
	}
}
