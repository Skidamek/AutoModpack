package pl.skidam.automodpack_core.update;

import java.util.Objects;

import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;

public record PlannedAgainst(
		PlanInputs planInputs,
		GenerationJsons.OwnershipLedgerFields installedLedger,
		String supersedes) {
	public PlannedAgainst {
		Objects.requireNonNull(planInputs, "planInputs");
		installedLedger = installedLedger == null ? null : OwnershipLedger.fromFields(installedLedger).toFields();
	}

	public PlannedAgainst(PlanInputs planInputs, GenerationJsons.OwnershipLedgerFields installedLedger) {
		this(planInputs, installedLedger, null);
	}
}
