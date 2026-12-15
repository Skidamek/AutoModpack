package pl.skidam.automodpack_core.update;

import java.util.Objects;

import pl.skidam.automodpack_core.modpack.SelectionIntent;

/** Immutable scalar view of the active pointer, carrying no manifest or ownership ledger. */
public record ActivePointerView(
		String modpackId,
		String contentToken,
		String status,
		String manifestSha1,
		String createdAt,
		SelectionIntent selection,
		String bundleSha1,
		long bundleSize,
		boolean detached) {
	public ActivePointerView {
		Objects.requireNonNull(modpackId, "modpack id");
		Objects.requireNonNull(contentToken, "content token");
		Objects.requireNonNull(status, "status");
		manifestSha1 = manifestSha1 == null ? "" : manifestSha1;
		createdAt = createdAt == null ? "" : createdAt;
		bundleSha1 = bundleSha1 == null ? "" : bundleSha1;
	}

	public boolean belongsTo(String packId) {
		return modpackId.equals(packId);
	}
}
