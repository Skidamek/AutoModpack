package pl.skidam.automodpack_core.update;

import java.util.Objects;

import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;

/** Immutable full active state: its scalar pointer plus the validated manifest and ownership ledger. */
public record ActiveState(ActivePointerView pointer, GroupManifest manifest, OwnershipLedger ownershipLedger) {
	public ActiveState {
		Objects.requireNonNull(pointer, "active pointer");
		Objects.requireNonNull(ownershipLedger, "ownership ledger");
	}

	public String modpackId() {
		return pointer.modpackId();
	}

	public String contentToken() {
		return pointer.contentToken();
	}

	public String status() {
		return pointer.status();
	}

	public String manifestSha1() {
		return pointer.manifestSha1();
	}

	public String createdAt() {
		return pointer.createdAt();
	}

	public SelectionIntent selection() {
		return pointer.selection();
	}

	public String bundleSha1() {
		return pointer.bundleSha1();
	}

	public long bundleSize() {
		return pointer.bundleSize();
	}

	public boolean detached() {
		return pointer.detached();
	}
}
