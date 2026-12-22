package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;
import pl.skidam.automodpack_core.storage.RetentionPolicy;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Computes the explicit object roots of one client instance and executes shared collection against them. Local state
 * (active pointer, timeline, overlays, pending transaction, relay head) is strict: internal contradictions refuse the
 * sweep. Server-authored generation records are folded forgivingly: contradictory advertised sizes only demote the
 * hash to an unknown size and never abort local collection.
 */
public final class CasCollector {
	private static final Logger LOGGER = LogManager.getLogger(CasCollector.class);

	private CasCollector() {}

	/** Computes all strict-local and forgiving-server roots for the current client state. */
	public static ExpectedSizes roots(ClientStorage storage) throws IOException {
		return roots(storage, false);
	}

	/** Receipt roots tolerate an unusable pending transaction and use the parse-light timeline view. */
	public static ExpectedSizes receiptRoots(ClientStorage storage) throws IOException {
		return roots(storage, true);
	}

	private static ExpectedSizes roots(ClientStorage storage, boolean receiptOnly) throws IOException {
		ExpectedSizes retained = new ExpectedSizes();
		ActiveState active = storage.activeState();
		if (active != null && active.manifest() != null) {
			if (HashUtils.isSha1(active.manifestSha1())) {
				retained.optional(HashUtils.normalizeSha1(active.manifestSha1()), -1, "active generation policy");
			}
			ClientGenerationStore.retainGeneration(
					ContentTree.fromManifest(active.manifest()), retained, "active generation content");
		}
		if (active != null && HashUtils.isSha1(active.bundleSha1())) {
			retained.optional(
					HashUtils.normalizeSha1(active.bundleSha1()), active.bundleSize(), "active generated bundle");
		}

		collectRetainedGenerationClaims(storage, active, retained);

		ClientOverlaySnapshot.root(storage).pin(retained);
		ClientStateJournal.root(storage).pin(retained, receiptOnly);
		ClientStateJournal.evidenceRoot(storage).pin(retained);
		try {
			UpdateJournal.root(storage).pin(retained, receiptOnly);
		} catch (UpdateJournal.UnusablePendingTransactionException unusable) {
			if (!receiptOnly) throw unusable;
			LOGGER.warn(
					"Leaving every object unpinned by the unusable pending update transaction until recovery sets it aside");
		}
		collectRelayClaims(storage, active, retained);
		return retained;
	}

	private static void collectRetainedGenerationClaims(
			ClientStorage storage,
			ActiveState active,
			ExpectedSizes retained) throws IOException {
		ClientGenerationCatalog catalog = new ClientGenerationCatalog(storage);
		Set<String> packs = new TreeSet<>(catalog.allPackIds());
		packs.addAll(new PackMirror(storage).mirroredPackIds());
		if (active != null && ModpackId.isValid(active.modpackId())) {
			packs.add(active.modpackId());
		}
		ServerClaims claims = new ServerClaims(storage);
		for (String modpackId : packs) {
			ClientGenerationCatalog.PackClaims pack = catalog.retainedClaims(modpackId);
			for (String policySha1 : pack.policySha1s()) claims.add(policySha1, -1);
			for (ContentRef ref : pack.contentRefs()) claims.add(ref.sha1(), ref.size());
		}
		ClientObjectStore.mergeHistoryClaims(retained, claims.finish());
	}

	private static void collectRelayClaims(ClientStorage storage, ActiveState active, ExpectedSizes retained)
			throws IOException {
		PackMirror mirror = new PackMirror(storage);
		for (String modpackId : mirror.mirroredPackIds()) {
			GenerationJsons.HeadDocumentFields head = mirror.headDocumentForCollection(modpackId);
			if (head == null || !HashUtils.isSha1(head.waitingMusicSha1)) continue;
			retained.optional(head.waitingMusicSha1, -1, "waiting music");
		}
		if (active == null) return;
		Set<String> relayed = storage.stateSnapshot().relayedPacks();
		if (!relayed.contains(active.modpackId())) return;
		GenerationJsons.HeadDocumentFields head = mirror.headDocumentForCollection(active.modpackId());
		if (head == null) return;
		if (HashUtils.isSha1(head.policySha1) && ClientObjectStore.holdsObject(storage, head.policySha1)) {
			retained.optional(head.policySha1, -1, "active relay policy");
		}
	}

	/**
	 * Applies the policy to the durable catalog when one is given, then collects every object outside the resulting
	 * explicit roots. A null policy keeps every catalog record and sweeps only unreachable objects.
	 */
	public static ClientObjectStore.PruneResult collect(ClientStorage storage, RetentionPolicy policy)
			throws IOException {
		if (policy != null) {
			ClientGenerationCatalog catalog = new ClientGenerationCatalog(storage);
			if (catalog.hasAnyPacks()) catalog.applyPolicy(policy);
		}
		return collectPrepared(storage);
	}

	/** Collects against verified roots computed under the shared ownership lock. */
	public static ClientObjectStore.PruneResult collectPrepared(ClientStorage storage) throws IOException {
		ClientObjectStore.ObservedReferences[] observed = new ClientObjectStore.ObservedReferences[1];
		return SharedObjectOwnership.withVerifiedReferences(storage.dataLocation(), "client", () -> {
			observed[0] = ClientObjectStore.observeConsistentReferences(storage, false);
			return observed[0].references().hashes();
		}, globallyReferenced -> {
			ClientObjectStore.warnReferencedValidity(storage, observed[0].references());
			return ClientObjectStore.sweep(storage, globallyReferenced);
		});
	}

	/** Whether a pack generation record belongs to the current catalog fingerprint, so collection retries on change. */
	static String catalogFingerprint(ClientStorage storage) throws IOException {
		Path root = storage.generationsDirectory();
		if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return "none";
		StringBuilder fingerprint = new StringBuilder();
		try (Stream<Path> packs = Files.list(root)) {
			List<Path> sortedPacks = packs.sorted().toList();
			for (Path pack : sortedPacks) {
				fingerprint.append(pack.getFileName()).append('{');
				if (!Files.isDirectory(pack, LinkOption.NOFOLLOW_LINKS)) {
					fingerprint.append("other}");
					continue;
				}
				try (Stream<Path> records = Files.list(pack)) {
					for (Path record : records.sorted().toList()) {
						BasicFileAttributes attrs;
						try {
							attrs = Files.readAttributes(record, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
						} catch (NoSuchFileException gone) {
							continue;
						}
						fingerprint.append(record.getFileName())
								.append(':')
								.append(attrs.size())
								.append(':')
								.append(attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS))
								.append(',');
					}
				} catch (NoSuchFileException gone) {
					fingerprint.append("gone");
				}
				fingerprint.append('}');
			}
		}
		return fingerprint.toString();
	}

	/** Server-authored claims: only held objects are claimed, first claim wins, and contradictions demote a hash to unknown. */
	private static final class ServerClaims {
		private final ClientStorage storage;
		private final TreeMap<String, Long> claims = new TreeMap<>();
		private final Set<String> distrusted = new HashSet<>();
		private final Set<String> missing = new HashSet<>();
		private Set<String> listed;
		private int probes;

		private ServerClaims(ClientStorage storage) {
			this.storage = storage;
		}

		private void add(String hash, long size) throws IOException {
			if (hash == null || !HashUtils.isSha1(hash)) return;
			String normalized = HashUtils.normalizeSha1(hash);
			if (distrusted.contains(normalized) || !holds(normalized)) return;
			Long known = claims.get(normalized);
			if (known == null) {
				claims.put(normalized, size);
			} else if (known >= 0 && size >= 0 && known.longValue() != size) {
				claims.put(normalized, -1L);
				distrusted.add(normalized);
			} else if (known < 0 && size >= 0) {
				claims.put(normalized, size);
			}
		}

		private boolean holds(String hash) throws IOException {
			if (listed != null) return listed.contains(hash);
			if (missing.contains(hash)) return false;
			if (++probes <= 128) {
				boolean held = ClientObjectStore.holdsObject(storage, hash);
				if (!held) missing.add(hash);
				return held;
			}
			listed = listObjects(storage.objectsDirectory());
			return listed.contains(hash);
		}

		private Map<String, Long> finish() {
			if (!distrusted.isEmpty()) {
				LOGGER.warn(
						"Retained generation records name {} objects with contradictory sizes; their sizes stay unvouched and are measured from the bytes",
						distrusted.size());
			}
			return claims;
		}

		private static Set<String> listObjects(Path objectsDirectory) throws IOException {
			Set<String> held = new HashSet<>();
			for (Path file : ObjectStoreMaintenance.objectFiles(objectsDirectory)) {
				held.add(DataRootResolver.objectHash(objectsDirectory, file));
			}
			return held;
		}
	}
}
