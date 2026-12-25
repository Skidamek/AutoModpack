package pl.skidam.automodpack_core.update;

import java.time.Instant;
import java.util.Objects;

import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.SelectionJsons;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The validated active pointer: which generation runs here, the selection it was committed under, its generated bundle,
 * its policy manifest (null in a pointer from before the pointer carried it) and its ownership ledger.
 */
public record ActivePointerView(
		String modpackId,
		String contentToken,
		String manifestSha1,
		String createdAt,
		SelectionIntent selection,
		String bundleSha1,
		long bundleSize,
		boolean detached,
		GroupManifest manifest,
		OwnershipLedger ownershipLedger) {
	private static final String STATUS = "ACTIVE";

	public ActivePointerView {
		if (!ModpackId.isValid(modpackId) || !HashUtils.isSha1(contentToken)) {
			throw new IllegalArgumentException("Client active state identity is invalid");
		}
		contentToken = HashUtils.normalizeSha1(contentToken);
		manifestSha1 = Objects.requireNonNullElse(manifestSha1, "");
		createdAt = Objects.requireNonNullElse(createdAt, "");
		if (!createdAt.isBlank()) Instant.parse(createdAt);
		bundleSha1 = Objects.requireNonNullElse(bundleSha1, "");
		if (bundleSha1.isEmpty()) {
			if (bundleSize != -1) {
				throw new IllegalArgumentException("A generation without a generated bundle has no bundle size");
			}
		} else {
			if (!HashUtils.isSha1(bundleSha1) || bundleSize < 0) {
				throw new IllegalArgumentException("Client active state bundle is invalid");
			}
			bundleSha1 = HashUtils.normalizeSha1(bundleSha1);
		}
		if (!modpackId.equals(Objects.requireNonNull(ownershipLedger, "ownership ledger").modpackId())) {
			throw new IllegalArgumentException("Client active state and its ledger belong to different modpacks");
		}
		if (manifest != null && !ContentTree.fromManifest(manifest).token().equals(contentToken)) {
			throw new IllegalArgumentException("Client active state carries a manifest that is not its own generation");
		}
	}

	static ActivePointerView of(ClientStorageJsons.ClientGenerationStateFields fields) {
		if (!STATUS.equals(fields.status)) {
			throw new IllegalArgumentException("Client active state identity is invalid");
		}
		return new ActivePointerView(
				fields.modpackId, fields.contentToken, fields.manifestSha1, fields.createdAt,
				fields.selection == null ? null : fields.selection.toIntent(), fields.bundleSha1, fields.bundleSize,
				fields.detached, fields.manifest == null ? null : GroupManifestValidator.validate(fields.manifest),
				OwnershipLedger.fromFields(fields.ownershipLedger));
	}

	ClientStorageJsons.ClientGenerationStateFields toFields() {
		ClientStorageJsons.ClientGenerationStateFields fields = new ClientStorageJsons.ClientGenerationStateFields();
		fields.modpackId = modpackId;
		fields.contentToken = contentToken;
		fields.status = STATUS;
		fields.ownershipLedger = ownershipLedger.toFields();
		fields.manifest = manifest == null ? null : manifest.toFields();
		fields.manifestSha1 = manifestSha1;
		fields.createdAt = createdAt;
		fields.selection = SelectionJsons.SelectionFields.from(selection);
		fields.bundleSha1 = bundleSha1;
		fields.bundleSize = bundleSize;
		fields.detached = detached;
		return fields;
	}

	ActivePointerView withDetached(boolean detached) {
		return new ActivePointerView(
				modpackId, contentToken, manifestSha1, createdAt, selection, bundleSha1, bundleSize, detached, manifest,
				ownershipLedger);
	}

	ActivePointerView withBundle(String sha1, long size) {
		return new ActivePointerView(
				modpackId, contentToken, manifestSha1, createdAt, selection, sha1, size, detached, manifest,
				ownershipLedger);
	}

	public boolean belongsTo(String packId) {
		return modpackId.equals(packId);
	}
}
