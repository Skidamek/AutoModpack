package pl.skidam.automodpack_core.update;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Mutable transaction view handed to {@link ClientStateFiles#mutate}. */
public final class MutableClientState {
	public Map<String, SelectionIntent> selections = new TreeMap<>();
	public Set<String> relayedPacks = new TreeSet<>();
	public String pendingInstall = "";
	public Map<String, List<ClientOverlaySnapshot.Row>> overlays = new TreeMap<>();
	public Map<String, Map<String, MergeReceipt>> merges = new TreeMap<>();
	public Active active = null;
	public PackVisit visit = null;

	/** Active pointer and its manifest and ownership ledger. */
	public static final class Active {
		public String modpackId;
		public String contentToken;
		public String status = "ACTIVE";
		public String manifestSha1 = "";
		public String createdAt = "";
		public SelectionIntent selection = null;
		public String bundleSha1 = "";
		public long bundleSize = -1;
		public boolean detached = false;
		GroupManifest manifest = null;
		OwnershipLedger ownershipLedger = null;

		Active() {}
	}

	/** Records what a resolution left merged in every file it touched; either side may be null. */
	void applyMerges(Map<String, Map<String, MergeReceipt>> puts, Map<String, Set<String>> removals) {
		if (removals != null) {
			for (var pack : removals.entrySet()) {
				var known = merges.get(pack.getKey());
				if (known != null) known.keySet().removeAll(pack.getValue());
			}
		}
		if (puts != null) {
			for (var pack : puts.entrySet()) {
				merges.computeIfAbsent(pack.getKey(), ignored -> new TreeMap<>()).putAll(pack.getValue());
			}
		}
	}

	/** Makes {@code recorded} all that is known about the file at {@code path}, whose content comes from that same moment. */
	void takeMerges(Map<String, Map<String, MergeReceipt>> recorded, String path) {
		for (var pack : merges.values()) pack.remove(path);
		for (var pack : recorded.entrySet()) {
			MergeReceipt receipt = pack.getValue().get(path);
			if (receipt == null) continue;
			merges.computeIfAbsent(pack.getKey(), ignored -> new TreeMap<>()).put(path, receipt);
		}
	}

	public ActivePointerView activePointer() {
		if (active == null) return null;
		return new ActivePointerView(
				active.modpackId, active.contentToken, active.status, active.manifestSha1, active.createdAt,
				active.selection, active.bundleSha1, active.bundleSize, active.detached);
	}

	/** Publishes a committed generation with its manifest and ownership ledger. */
	public void writeActive(ActivePointer pointer) {
		Objects.requireNonNull(pointer, "active pointer");
		PackDocument document = pointer.document();
		String modpackId = document.manifest().modpackId();
		boolean wasDetached = active != null && modpackId.equals(active.modpackId) && active.detached;
		Active next = new Active();
		next.modpackId = modpackId;
		next.contentToken = document.contentToken();
		next.status = "ACTIVE";
		next.manifestSha1 = document.policySha1();
		next.createdAt = document.createdAt().toString();
		next.selection = pointer.applied();
		if (pointer.bundle() != null) {
			next.bundleSha1 = pointer.bundle().sha1();
			next.bundleSize = pointer.bundle().size();
		}
		next.detached = switch (pointer.detachment()) {
			case KEEP -> wasDetached;
			case DETACHED -> true;
			case ATTACHED -> false;
		};
		next.manifest = document.manifest();
		next.ownershipLedger = document.ownershipLedger();
		active = next;
		if (visit != null && !visit.modpackId().equals(modpackId)) visit = null;
	}

	/** Sets one active pointer whose manifest and ledger already came from a legacy document. */
	void writeLegacyActive(
			String modpackId,
			String contentToken,
			String status,
			String manifestSha1,
			String createdAt,
			SelectionIntent selection,
			String bundleSha1,
			long bundleSize,
			boolean detached,
			GroupManifest manifest,
			OwnershipLedger ownershipLedger) {
		Active next = new Active();
		next.modpackId = modpackId;
		next.contentToken = contentToken;
		next.status = status;
		next.manifestSha1 = manifestSha1;
		next.createdAt = createdAt;
		next.selection = selection;
		next.bundleSha1 = bundleSha1;
		next.bundleSize = bundleSize;
		next.detached = detached;
		next.manifest = manifest;
		next.ownershipLedger = ownershipLedger;
		active = next;
	}

	public void clearActive() {
		active = null;
		visit = null;
	}

	public void attachBundle(String modpackId, String contentToken, String bundleSha1, long bundleSize) {
		if (active == null || !Objects.equals(active.modpackId, modpackId)
				|| !Objects.equals(active.contentToken, contentToken)) {
			return;
		}
		String hash = HashUtils.normalizeSha1(bundleSha1);
		if (bundleSize < 0) throw new IllegalArgumentException("Generated bundle size is invalid");
		if (!active.bundleSha1.isEmpty() && !active.bundleSha1.equalsIgnoreCase(hash)) return;
		active.bundleSha1 = hash;
		active.bundleSize = bundleSize;
	}

	public void setDetached(String modpackId, boolean detached) {
		if (active == null || !Objects.equals(active.modpackId, modpackId) || active.detached == detached) return;
		active.detached = detached;
	}
}
