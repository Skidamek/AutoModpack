package pl.skidam.automodpack_core.update;

import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * A pack that a join loaded only for its stay on the server, and the exact pack version that was active before it. The
 * previous pack is empty when the instance ran none. The note lives as long as the visited pack stays active: whatever
 * moves the active pointer to another pack, or to none, ends the visit in the same write.
 */
public record PackVisit(
		String modpackId,
		String previousModpackId,
		String previousContentToken,
		boolean previousDetached) {
	public PackVisit {
		modpackId = ModpackId.requireValid(modpackId);
		previousModpackId = previousModpackId == null ? "" : previousModpackId;
		previousContentToken = previousContentToken == null ? "" : previousContentToken;
		if (previousModpackId.isEmpty()) {
			if (!previousContentToken.isEmpty() || previousDetached) {
				throw new IllegalArgumentException("A visit from no pack names no previous version");
			}
		} else {
			previousModpackId = ModpackId.requireValid(previousModpackId);
			previousContentToken = HashUtils.normalizeSha1(previousContentToken);
			if (previousModpackId.equals(modpackId)) {
				throw new IllegalArgumentException("A visit never returns to the pack it visits");
			}
		}
	}

	/** A visit to {@code modpackId} from what is active now. */
	static PackVisit from(ActivePointerView active, String modpackId) {
		return active == null ? new PackVisit(modpackId, "", "", false)
				: new PackVisit(modpackId, active.modpackId(), active.contentToken(), active.detached());
	}

	static PackVisit of(ClientStorageJsons.VisitFields fields) {
		return fields == null ? null
				: new PackVisit(
						fields.modpackId, fields.previousModpackId, fields.previousContentToken,
						fields.previousDetached);
	}

	ClientStorageJsons.VisitFields toFields() {
		ClientStorageJsons.VisitFields fields = new ClientStorageJsons.VisitFields();
		fields.modpackId = modpackId;
		fields.previousModpackId = previousModpackId;
		fields.previousContentToken = previousContentToken;
		fields.previousDetached = previousDetached;
		return fields;
	}

	public boolean hasPrevious() {
		return !previousModpackId.isEmpty();
	}
}
