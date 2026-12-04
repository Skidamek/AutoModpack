package pl.skidam.automodpack_core.config;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

public class ClientStorageJsons {
	/** Unified durable client instance state ({@code automodpack/client/state.json}). */
	public static class ClientStateFields {
		public int schemaVersion = 1;
		public ClientGenerationStateFields active = null;
		public Map<String, SelectionJsons.SelectionFields> selections = new LinkedHashMap<>();
		public Set<String> relayedPacks = new TreeSet<>();
		public String pendingInstall = "";
		public Map<String, List<String>> overlayTombstones = new LinkedHashMap<>();
		public Map<String, ClientCompactionReceiptFields> compactionReceipts = new LinkedHashMap<>();
	}

	/** Unified transient/rebuildable client runtime state ({@code automodpack/client/runtime.json}). */
	public static class ClientRuntimeFields {
		public int schemaVersion = 1;
		public ProjectionMarkerFields projection = null;
		public List<String> relaunchedTrees = List.of();
		public LoopGuardFields restartLoop = null;
		public LoopGuardFields stuckTransactionLoop = null;
		public List<ClientGeneratedCopiesFields> generatedCopies = List.of();
		public String standardModsFingerprint = "";
	}

	public static class LoopGuardFields {
		public int schemaVersion = 1;
		public String fingerprint = "";
		public int allowedRestarts = 0;
		public long lastAllowedRestartMillis = 0;
	}

	/** The projection marker ({@code runtime.projection}): one dirty bit, its fallback proof, and the tree digest. */
	public static class ProjectionMarkerFields {
		public boolean dirty = false;
		public String transactionId = null;
		public String markedGeneration = null;
		public String fallbackSource = null;
		public List<ProjectionRowFields> fallback = null;
		public String treeDigest = null;

		public static class ProjectionRowFields {
			public String path = "";
			public String sha1 = "";
			public long size = -1;
		}
	}

	public static class ClientGeneratedCopiesIndexFields {
		public int schemaVersion = 1;
		public List<ClientGeneratedCopiesFields> states = List.of();
	}

	public static class ClientGeneratedCopiesFields {
		public int schemaVersion = 1;
		public String modpackId = "";
		public String contentToken = "";
		public String selectionDigest = "";
		public List<EntryFields> entries = List.of();

		public static class EntryFields {
			public String logicalPath = "";
			public String sha1 = "";
			public long size = -1;
		}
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

	/** The informational boundary marker of one pack's last manual history compaction; never a correctness input. */
	public static class ClientCompactionReceiptFields {
		public String modpackId = "";
		/** The mirror's newest generation seq at compaction time; generations it doesn't keep are no longer locally restorable. */
		public long boundarySeq = -1;
		public String compactedAt = "";
		/** The compaction pass's reclaimed objects; the object store is shared, so this is the pass total, not a per-pack attribution. */
		public long reclaimedObjectCount = 0;
		public long reclaimedObjectBytes = 0;
	}

	public static class OfflineRepairJournalFields {
		public int schemaVersion = 1;
		public String modpackId = "";
		public String contentToken = "";
		public String selectionDigest = "";
		public List<EditableResetFields> editableResets = List.of();
		public List<UnownedModFields> unownedMods = List.of();

		public static class EditableResetFields {
			public String logicalPath = "";
			public String defaultHash = "";
			public long defaultSize = -1;
			public String currentHash;
			public long currentSize = -1;
			public boolean absent;
		}

		public static class UnownedModFields {
			public String logicalPath = "";
			public String objectHash = "";
			public long size = -1;
		}
	}
}
