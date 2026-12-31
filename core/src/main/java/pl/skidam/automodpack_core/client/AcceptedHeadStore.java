package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;

import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.protocol.HeadMovedBackwardsException;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.update.ClientStorage;

/**
 * Tracks the last accepted {@code journalHead} and {@code sha512} presence per signer (or origin when unsigned) and
 * modpack, in its own file under its own lock so older builds sharing the data root never drop it.
 */
public final class AcceptedHeadStore {
	private AcceptedHeadStore() {}

	public static class Fields {
		public Map<String, Entry> entries = new HashMap<>();

		public Fields() {}
	}

	public static class Entry {
		public long journalHead;
		public boolean hadSha512;

		public Entry() {}

		public Entry(long journalHead, boolean hadSha512) {
			this.journalHead = journalHead;
			this.hadSha512 = hadSha512;
		}
	}

	/** Keyed by signer fingerprint when signed, else by origin address, plus modpackId. */
	public static String keyOf(String signerFingerprint, InetSocketAddress origin, String modpackId) {
		String id = modpackId == null ? "" : modpackId;
		if (signerFingerprint != null && !signerFingerprint.isBlank()) {
			return "signer:" + NetUtils.normalizeFingerprint(signerFingerprint) + "|" + id;
		}
		String host = origin == null ? "" : AddressHelpers.formatAddress(origin);
		return "origin:" + host + "|" + id;
	}

	/** Throws {@link HeadMovedBackwardsException} when {@code head} moves backwards or drops {@code sha512}. */
	public static void check(ClientStorage storage, String key, GenerationJsons.HeadDocumentFields head)
			throws IOException {
		if (head == null) return;
		Fields fields = store(storage).read().orElseGet(Fields::new);
		Entry entry = fields.entries.get(key);
		if (entry == null) return;
		boolean hasSha512 = head.sha512 != null;
		boolean lowerHead = head.journalHead < entry.journalHead;
		boolean droppedSha512 = entry.hadSha512 && !hasSha512;
		if (!lowerHead && !droppedSha512) return;
		String modpackId = head.policy == null ? "" : head.policy.modpackId;
		String modpackName = head.policy == null ? "" : head.policy.modpackName;
		throw new HeadMovedBackwardsException(
				modpackId, modpackName, key, entry.journalHead, head.journalHead, entry.hadSha512, hasSha512);
	}

	/** Advances the high-water mark when a newer (or newly SHA-512-protected) head is accepted. */
	public static void recordNormal(ClientStorage storage, String key, GenerationJsons.HeadDocumentFields head)
			throws IOException {
		if (head == null) return;
		boolean hasSha512 = head.sha512 != null;
		store(storage).updateIf(Fields::new, fields -> {
			Entry entry = fields.entries.get(key);
			if (entry == null) {
				fields.entries.put(key, new Entry(head.journalHead, hasSha512));
				return true;
			}
			boolean advancedHead = head.journalHead > entry.journalHead;
			boolean gainedSha512 = head.journalHead == entry.journalHead && hasSha512 && !entry.hadSha512;
			if (!advancedHead && !gainedSha512) return false;
			if (advancedHead) entry.journalHead = head.journalHead;
			if (hasSha512) entry.hadSha512 = true;
			return true;
		});
	}

	/** Stores the player-accepted head as the new high-water mark, so later publishes on that line stay quiet and future regressions re-arm. */
	public static void recordAcceptedBackwards(
			ClientStorage storage,
			String key,
			long acceptedJournalHead,
			boolean hasSha512) throws IOException {
		store(storage).updateIf(Fields::new, fields -> {
			Entry entry = fields.entries.get(key);
			if (entry == null) {
				fields.entries.put(key, new Entry(acceptedJournalHead, hasSha512));
				return true;
			}
			if (entry.journalHead == acceptedJournalHead && entry.hadSha512 == hasSha512) return false;
			entry.journalHead = acceptedJournalHead;
			entry.hadSha512 = hasSha512;
			return true;
		});
	}

	/** Clears every accepted-head record for the given modpack ID (called when removing a pack). */
	public static void clearForModpack(ClientStorage storage, String modpackId) throws IOException {
		if (modpackId == null || modpackId.isBlank()) return;
		String suffix = "|" + modpackId;
		store(storage).updateIf(
				Fields::new, fields -> fields.entries.keySet().removeIf(entryKey -> entryKey.endsWith(suffix)));
	}

	/** Clears every accepted-head record for the given origin or signer fingerprint (called when removing a server pin). */
	public static void clearForOrigin(ClientStorage storage, InetSocketAddress origin, String signerFingerprint)
			throws IOException {
		String originPrefix = origin == null ? null : "origin:" + AddressHelpers.formatAddress(origin) + "|";
		String signerPrefix = signerFingerprint == null || signerFingerprint.isBlank() ? null
				: "signer:" + NetUtils.normalizeFingerprint(signerFingerprint) + "|";
		if (originPrefix == null && signerPrefix == null) return;
		store(storage).updateIf(Fields::new, fields -> fields.entries.keySet().removeIf(entryKey -> {
			boolean matchOrigin = originPrefix != null && entryKey.startsWith(originPrefix);
			boolean matchSigner = signerPrefix != null && entryKey.startsWith(signerPrefix);
			return matchOrigin || matchSigner;
		}));
	}

	private static Durable.Unique<Fields> store(ClientStorage storage) {
		return Durable.unique(
				storage.acceptedHeadsFile(), Fields.class, "Accepted-heads file", AcceptedHeadStore::normalized,
				Durable.Options.defaults().withLockPath(storage.acceptedHeadsLockFile()));
	}

	private static Fields normalized(Fields fields) {
		if (fields.entries == null) fields.entries = new HashMap<>();
		return fields;
	}
}
