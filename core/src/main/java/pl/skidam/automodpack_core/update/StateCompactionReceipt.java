package pl.skidam.automodpack_core.update;

import pl.skidam.automodpack_core.modpack.ModpackId;

/** Immutable boundary marker of one pack's last manual history compaction. */
public record StateCompactionReceipt(
		String modpackId,
		long boundarySeq,
		String compactedAt,
		long reclaimedObjectCount,
		long reclaimedObjectBytes) {
	public StateCompactionReceipt {
		modpackId = ModpackId.requireValid(modpackId);
		compactedAt = compactedAt == null ? "" : compactedAt;
	}
}
