package pl.skidam.automodpack_core.update;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionJsons;

public class ClientStorageJsons {
	/** Unified durable client instance state ({@code automodpack/client/state.json}). */
	public static class ClientStateFields {
		public int schemaVersion = 1;
		public ClientGenerationStateFields active = null;
		public Map<String, SelectionJsons.SelectionFields> selections = new LinkedHashMap<>();
		public Set<String> relayedPacks = new TreeSet<>();
		public String pendingInstall = "";
		/** Per-pack editable overlay: what the player keeps instead of one exact pack version of a path. */
		public Map<String, List<OverlayRowFields>> overlays = new LinkedHashMap<>();
		/** Per-pack partial-config merge receipts, keyed by modpackId -> logicalPath; null when empty for rc.9 compatibility. */
		public Map<String, Map<String, MergeReceipt>> merges = null;
		/** The visit of the active pack; null when it is no visit. */
		public VisitFields visit = null;
	}

	/** {@link PackVisit} as stored. */
	public static class VisitFields {
		public String modpackId = "";
		public String previousModpackId = "";
		public String previousContentToken = "";
		public boolean previousDetached = false;
	}

	/**
	 * The player's answer for one editable path while the pack ships one exact version ({@code baseSha1}/{@code baseSize})
	 * there: their own bytes, stored once in CAS, or a removal. An empty base is an rc.7 row whose version was never
	 * recorded; it answers for whatever the pack ships until the next capture records the real one.
	 */
	public static class OverlayRowFields {
		public String path = "";
		public String baseSha1 = "";
		public long baseSize = -1;
		public boolean deleted = false;
		public String sha1 = "";
		public long size = -1;
	}

	/** One content-addressed file reference: the CAS hash and the size a reader verifies it with. */
	public static class ClientFileRefFields {
		public String sha1 = "";
		public long size = -1;
	}

	/**
	 * One locally retained pack generation under {@code automodpack/client/generations/<modpackId>/}: the exact policy
	 * manifest, cumulative ownership ledger, and content references this client keeps for rollback and offline reads.
	 */
	public static class RetainedGenerationFields {
		public int schemaVersion = 1;
		public String modpackId = "";
		public String contentToken = "";
		public String policySha1 = "";
		public String createdAt = "";
		public ModpackJsons.CompleteModpackContentFields manifest = new ModpackJsons.CompleteModpackContentFields();
		public GenerationJsons.OwnershipLedgerFields ownershipLedger = new GenerationJsons.OwnershipLedgerFields();
		public List<GenerationJsons.OwnershipLedgerFields.ContentFields> contentRefs = List.of();
	}

	/** The collection-claim view of a {@link RetainedGenerationFields} record; Gson skips the manifest and ledger. */
	public static class RetainedGenerationClaimFields {
		public int schemaVersion = 1;
		public String modpackId = "";
		public String policySha1 = "";
		public List<GenerationJsons.OwnershipLedgerFields.ContentFields> contentRefs = List.of();
	}

	/** Unified transient/rebuildable client runtime state ({@code automodpack/client/runtime.json}). */
	public static class ClientRuntimeFields {
		public int schemaVersion = 1;
		public LoopGuardFields restartLoop = null;
		public LoopGuardFields stuckTransactionLoop = null;
		public String standardModsFingerprint = "";
		/** What the game launched with and the files in-game commits wrote while it kept running; the next boot settles them. */
		public SessionFields session = null;
	}

	public static class SessionFields {
		/** Written up to rc.10, when every launched file was one pack's; rows without a pack of their own mean this one. */
		public String launchedModpackId = "";
		public List<LaunchedFileFields> launched = List.of();
		public List<SessionWriteFields> writes = List.of();
		/** What packs had merged into config files at launch, per pack and path; null when nothing. */
		public Map<String, Map<String, MergeReceipt>> merges = null;
	}

	public static class LaunchedFileFields {
		public String modpackId = "";
		public String path = "";
		public String sha1 = "";
		public long size = -1;
	}

	public static class SessionWriteFields {
		public String path = "";
		public boolean deleted = false;
		public String sha1 = "";
		public long size = -1;
		/** Whether a pack had settings in the file since launch. */
		public boolean merged = false;
	}

	public static class LoopGuardFields {
		public int schemaVersion = 1;
		public String fingerprint = "";
		public int allowedRestarts = 0;
		public long lastAllowedRestartMillis = 0;
	}

	public static class ClientGenerationStateFields {
		public String modpackId = "";
		public String contentToken = "";
		public String status = "ACTIVE";
		public GenerationJsons.OwnershipLedgerFields ownershipLedger = new GenerationJsons.OwnershipLedgerFields();
		/**
		 * The installed generation's own policy document. What is installed has to be readable from the pointer alone:
		 * the content-addressed copy is only a cache, and a client whose pointer outlives the object it once fetched
		 * must still know what it runs. Null in a pointer written before the pointer carried it; those resolve through
		 * the object store exactly as before, and the next commit rewrites them with it.
		 */
		public ModpackJsons.CompleteModpackContentFields manifest = null;
		/** The hash that manifest was served under; without it a document rebuilt from the mirror would pair this manifest with another generation's hash. */
		public String manifestSha1 = "";
		/**
		 * The generation's creation instant, part of the document the pointer describes on its own. Absent in a pointer
		 * written before the pointer carried it, which resolves through the journal mirror. Unreadable content is
		 * corruption of unique state and fails the boot in place instead of passing for absent.
		 */
		public String createdAt = "";
		/** The selection this pointer was committed under; null on pointers written before it was recorded, where readers use the selection store. */
		public SelectionJsons.SelectionFields selection = null;
		/** The generated dependency bundle this generation runs; empty when it produced none. Additive, so an older pointer reads as bundleless. */
		public String bundleSha1 = "";
		public long bundleSize = -1;
		/**
		 * Local sovereignty of the active pack. Exactly two transition kinds exist, both explicit: declared true by
		 * declining a reviewed update, rolling back to an older generation, or the details screen's stop-syncing
		 * action; cleared false only by an attaching sync (the updater's commit, or its nothing-to-apply exit).
		 * Head equality alone never moves the flag.
		 */
		public boolean detached = false;
	}

	/**
	 * One line of the instance timeline journal. The first line carries its whole tree; every later line carries only the
	 * rows that differ from the line before it ({@code delta}), and {@code treeSha1} names the whole tree it folds to.
	 * rc.1-rc.7 lines carry no schema version and name an external {@code state-history/trees/<sha1>} document instead.
	 */
	public static class SnapshotFields {
		public int schemaVersion = 0;
		public long seq = -1;
		public long parentSeq = 0;
		public String treeSha1 = "";
		public String kind = "";
		public String modpackId = "";
		public String transactionId = "";
		public String createdAt = "";
		public boolean delta = false;
		/** The live identity and, on a delta line, only the added or changed rows. */
		public InstanceTreeFields tree = null;
		/** On a delta line, the rows the previous tree had and this one does not. */
		public List<FileKeyFields> removed = List.of();
		/** Whether the tree holds every mod of the mods folder; false in lines from before 5.0.0-rc.11. */
		public boolean modsFolder = false;
		/** On a line whose predecessors are forgotten, the player's files its pack layer replaced in them. */
		public List<InstanceTreeFields.FileFields> replaced = null;
		/** On such a line, the game files they recorded first, and whether the player had each before any change made it. */
		public Map<String, Boolean> recordedBefore = null;
		/** What the packs had merged into config files, per pack and path; null when it is the same as on the line before. */
		public Map<String, Map<String, MergeReceipt>> merges = null;
	}

	public static class FileKeyFields {
		public String root = "";
		public String overlayPackId = "";
		public String path = "";
	}

	/** One whole instance tree; its compact serialization is what {@code treeSha1} hashes, so it holds content fields only. */
	public static class InstanceTreeFields {
		public String activeModpackId = "";
		public String contentToken = "";
		public boolean detached;
		public SelectionJsons.SelectionFields selection = null;
		public String launcherVersions;
		public List<TombstoneFields> tombstones = List.of();
		public List<FileFields> files = List.of();

		public static class TombstoneFields {
			public String modpackId = "";
			public List<String> deletedPaths = List.of();
		}

		public static class FileFields {
			public String root = "";
			public String overlayPackId = "";
			public String path = "";
			public String sha1 = "";
			public long size = -1;
		}
	}

	public static class RelayConsentFields {
		public int schemaVersion = 1;
		public Set<String> modpackIds = new TreeSet<>();
	}

	public static class ClientOverlayFields {
		public String modpackId = "";
		public List<String> deletedPaths = List.of();
	}
}
