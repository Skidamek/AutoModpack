package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.update.ClientStorage;

/**
 * Persists each host's own ETag per reserved document, so foreign hosts whose ETags are not our sha1 (buckets, static
 * CDNs) can answer 304 for unchanged documents instead of re-serving them. The cache holds only validators, never
 * truth: a replayed etag can at worst produce a 304 whose content is the mirror the vouch already stood behind, and
 * every 200 is judged by the body hash regardless. Entries are keyed per endpoint because different hosts mint
 * different validators for the same document; the cap bounds the file (two documents per endpoint) and eviction is
 * insertion-ordered, so a rotation of many endpoints keeps the recent ones.
 */
public final class HostValidatorCache {
	private static final Logger LOGGER = LogManager.getLogger(HostValidatorCache.class);

	// Two documents per endpoint; 32 entries ≈ a dozen hosts' worth of validators, a few hundred bytes of JSON.
	private static final int MAX_ENTRIES = 32;

	private final Path file;
	private final Map<String, String> entries;
	private final Durable.Rebuildable<Map<String, String>> document;

	private HostValidatorCache(Path file, Durable.Rebuildable<Map<String, String>> document,
			Map<String, String> entries) {
		this.file = file;
		this.document = document;
		this.entries = entries;
	}

	// One cache instance per process and storage directory: two concurrent fetches share it instead of doing
	// whole-file read-modify-write that drops each other's entries. Keyed by file, so tests on their own
	// temp storages never see each other's entries.
	private static final Map<Path, HostValidatorCache> instances = new ConcurrentHashMap<>();

	/** The process-lifetime cache for this storage; a missing or corrupt file costs only the optimization. */
	public static HostValidatorCache load(ClientStorage storage) {
		Path file = storage.dataLocation().layout().hostValidatorsFile();
		return instances.computeIfAbsent(file, HostValidatorCache::loadFromDisk);
	}

	private static HostValidatorCache loadFromDisk(Path file) {
		Map<String, String> entries = new LinkedHashMap<>();
		Durable.Rebuildable<Map<String, String>> document = document(file);
		try {
			document.read().ifPresent(entries::putAll);
		} catch (IOException e) {
			LOGGER.warn(
					"Cannot read the host validator cache {}; conditionals fall back to sha1-only", file.getFileName(),
					e);
		}
		return new HostValidatorCache(file, document, entries);
	}

	@SuppressWarnings("unchecked")
	private static Durable.Rebuildable<Map<String, String>> document(Path file) {
		return Durable.rebuildable(
				file, (Class<Map<String, String>>) (Class<?>) Map.class, "Host validator cache",
				HostValidatorCache::normalized);
	}

	private static Map<String, String> normalized(Map<String, String> entries) {
		if (entries == null) return new LinkedHashMap<>();
		Map<String, String> normalized = new LinkedHashMap<>();
		for (Map.Entry<?, ?> entry : entries.entrySet()) {
			Object key = entry.getKey();
			Object value = entry.getValue();
			// Raw Map parsing turns JSON numbers and objects into Double and LinkedTreeMap: reject before any String cast so
			// the corrupt document is set aside instead of failing a reader with a ClassCastException.
			if (!(key instanceof String) || !(value instanceof String)) {
				throw new IllegalArgumentException("Host validator cache entry is not a string pair");
			}
			normalized.put((String) key, (String) value);
		}
		return normalized;
	}

	/** The cached raw ETag for one document under {@code documentPrefix} and mirror {@code sha1Hex}, null when none; the value includes its quotes and replays verbatim. */
	public synchronized String get(
			InetSocketAddress endpoint,
			String documentPrefix,
			String documentKey,
			String sha1Hex) {
		if (sha1Hex == null || sha1Hex.isBlank()) return null;
		return entries.get(key(endpoint, documentPrefix, documentKey, sha1Hex));
	}

	/** Caches the raw ETag a 200 answer served for one document with body hash {@code sha1Hex}; null removes any stale entry for that document. */
	public synchronized void put(
			InetSocketAddress endpoint,
			String documentPrefix,
			String documentKey,
			String sha1Hex,
			String etag) {
		if (sha1Hex == null || sha1Hex.isBlank()) return;
		String slotPrefix = slotPrefix(endpoint, documentPrefix, documentKey);
		String key = slotPrefix + sha1Hex;
		if (etag == null) {
			if (!entries.keySet().removeIf(existing -> existing.startsWith(slotPrefix))) return;
		} else {
			if (etag.equals(entries.get(key)) && countWithPrefix(slotPrefix) == 1) return;
			// Keep at most one validator per (endpoint, prefix, document) so frequent publishes on one host never evict others.
			entries.keySet().removeIf(existing -> existing.startsWith(slotPrefix));
			entries.put(key, etag);
			while (entries.size() > MAX_ENTRIES) {
				String eldest = entries.keySet().iterator().next();
				entries.remove(eldest);
			}
		}
		try {
			document.write(new LinkedHashMap<>(entries));
		} catch (IOException e) {
			// A cache that cannot persist costs only the optimization: the next sync fetches unconditionally.
			LOGGER.warn("Cannot persist the host validator cache {}", file.getFileName(), e);
		}
	}

	private int countWithPrefix(String slotPrefix) {
		int count = 0;
		for (String existing : entries.keySet()) {
			if (existing.startsWith(slotPrefix)) count++;
		}
		return count;
	}

	private static String slotPrefix(InetSocketAddress endpoint, String documentPrefix, String documentKey) {
		String prefix = documentPrefix == null ? "" : documentPrefix;
		return AddressHelpers.formatAddress(endpoint) + prefix + " " + documentKey + " ";
	}

	private static String key(InetSocketAddress endpoint, String documentPrefix, String documentKey, String sha1Hex) {
		return slotPrefix(endpoint, documentPrefix, documentKey) + sha1Hex;
	}
}
