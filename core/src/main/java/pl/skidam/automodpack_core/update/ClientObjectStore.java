package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Measures and explicitly maintains the client shared object store. */
public final class ClientObjectStore {
	private static final Logger LOGGER = LogManager.getLogger(ClientObjectStore.class);
	/** Test seam: runs inside the mutation lock after the state scan, where the old publish used to race this write. */
	static volatile Runnable beforePublish;
	/**
	 * Additive planning pins that outlive one CAS write but not the receipt that names the planned objects. Keyed by
	 * owner: the lease file is what another process's collector reads while this one is still planning.
	 */
	private static final Map<String, PlanLease> PLAN_LEASES = new ConcurrentHashMap<>();

	private static final class PlanLease {
		private SharedObjectOwnership.Lease lease;
	}

	private ClientObjectStore() {}

	/** How a store object that fails its named tripwire is handled before acquisition populates it. */
	public enum CorruptObjectPolicy {
		/** Evicts the corrupt object with the standard warning and reports a failed eviction in the acquisition result. */
		EVICT_AND_REPORT,
		/** Keeps a corrupt object in place; the verified copy replaces it atomically. */
		KEEP
	}

	/** The outcome of one verified acquisition, carrying the failed eviction when the caller reports it. */
	public record Acquisition(Outcome outcome, IOException evictionFailure) {
		public enum Outcome {
			PRESENT, COPIED, MISSING_SOURCE, EVICTION_FAILED
		}

		public boolean present() {
			return outcome == Outcome.PRESENT;
		}

		public boolean missing() {
			return outcome != Outcome.PRESENT && outcome != Outcome.COPIED;
		}
	}

	/**
	 * The one verified acquisition into the client CAS: keeps a store object that already passes its named tripwire,
	 * otherwise handles a corrupt object per {@code corruptObjectPolicy} and copies the first candidate answering to
	 * the same named identity into the store.
	 */
	public static Acquisition acquireVerified(
			Path storeObject,
			String sha1,
			long size,
			List<Path> candidates,
			FileCache cache,
			CorruptObjectPolicy corruptObjectPolicy) throws IOException {
		if (FileIntegrity.matchesNamed(storeObject, size, sha1, cache)) {
			return new Acquisition(Acquisition.Outcome.PRESENT, null);
		}
		IOException evictionFailure = null;
		if (corruptObjectPolicy != CorruptObjectPolicy.KEEP && Files.exists(storeObject)) {
			LOGGER.warn("Evicting corrupt store object {}", sha1);
			try {
				ImmutableFiles.deleteIfExists(storeObject);
			} catch (IOException e) {
				evictionFailure = e;
			}
		}
		if (evictionFailure != null) return new Acquisition(Acquisition.Outcome.EVICTION_FAILED, evictionFailure);
		for (Path candidate : candidates) {
			if (!FileIntegrity.matchesObject(candidate, storeObject, size, sha1, cache)) continue;
			VerifiedFileTransfer.publish(
					VerifiedFileTransfer.Request
							.of(
									candidate, storeObject, size, sha1, VerifiedFileTransfer.How.COPY,
									VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
							.cache(cache));
			return new Acquisition(Acquisition.Outcome.COPIED, null);
		}
		return new Acquisition(Acquisition.Outcome.MISSING_SOURCE, null);
	}

	/**
	 * Stores one immutable byte sequence in the client CAS under its content hash, keeping any already valid object.
	 * Used for the policy documents every fetched head carries: the mirror's entries name them, so offline generation
	 * reconstruction stays possible after records retired.
	 */
	public static void storeObject(ClientStorage storage, String sha1, byte[] bytes) throws IOException {
		String hash = HashUtils.normalizeSha1(sha1);
		if (!HashUtils.sha1(bytes).equals(hash)) {
			throw new IOException("Object bytes do not match their content hash: " + hash);
		}
		Path object = storage.objectFile(hash);
		FileCache cache = storage.identity().files;
		// The bytes were hash-proven above, so the named tripwire proves the object on disk is those same bytes; a size-only
		// check would keep a same-size bit flip and serve corrupt bytes as this content address.
		if (FileIntegrity.matchesNamed(object, bytes.length, hash, cache)) return;
		Path parent = object.getParent();
		if (parent == null) throw new IOException("Client object path has no parent: " + object);
		Files.createDirectories(parent);
		Path temporary = Files.createTempFile(parent, ".object-", DurableFiles.TEMPORARY_SUFFIX);
		try {
			Files.write(temporary, bytes);
			// The caller took the SHA-1 over exactly these bytes, so the publication copies without a second read.
			VerifiedFileTransfer.publish(
					VerifiedFileTransfer.Request
							.of(
									temporary, object, bytes.length, hash, VerifiedFileTransfer.How.COPY,
									VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
							.cache(cache)
							.callerSha1(hash));
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	/** A deterministic receipt for client CAS health; the counts are the storage screen's verify line. */
	public record StorageReport(
			long objectCount,
			long objectBytes,
			long referencedObjectCount,
			long missingReferencedObjectCount,
			long invalidReferencedObjectCount) {
		public StorageReport {
			if (List.of(
					objectCount, objectBytes, referencedObjectCount, missingReferencedObjectCount,
					invalidReferencedObjectCount).stream().anyMatch(value -> value < 0)) {
				throw new IllegalArgumentException("Client storage report values cannot be negative");
			}
			if (missingReferencedObjectCount > referencedObjectCount
					|| invalidReferencedObjectCount > referencedObjectCount - missingReferencedObjectCount) {
				throw new IllegalArgumentException("Client storage reference counts are inconsistent");
			}
		}

		public long validReferencedObjectCount() {
			return referencedObjectCount - missingReferencedObjectCount - invalidReferencedObjectCount;
		}
	}

	/** Measures all client state, touching no valid state; only unusable durable state is set aside by the read policy. */
	public static StorageReport measure(ClientStorage storage) throws IOException {
		Objects.requireNonNull(storage, "storage");
		ExpectedSizes references = collectReferences(storage);
		ObjectStoreMaintenance.FileTotals objects = ObjectStoreMaintenance
				.fileTotals(ObjectStoreMaintenance.objectFiles(storage.objectsDirectory()));
		ReferenceValidity validity = referencedValidity(storage, references);
		return new StorageReport(
				objects.count(), objects.bytes(), references.hashes().size(), validity.missingCount(),
				validity.invalidCount());
	}

	/**
	 * Publishes a conservative durable receipt before or after client state changes. One call sweeps every
	 * journal-mirror entry, overlay, generated copy, instance timeline tree, pending transaction.
	 * Measured ~100ms warm for a 200-generation mirror plus a 200-snapshot timeline of a 50-file pack
	 * (649 hashes; {@code ClientObjectStoreTest.referenceSweepStaysCheapOnATwoHundredEntryJournal}). Callers
	 * publish at phase transitions, not per file. Timeline pins grow until the player uses Forget older than
	 * this; there is no automatic prune.
	 */
	public static void publishOwnership(ClientStorage storage) throws IOException {
		Objects.requireNonNull(storage, "storage");
		ObservedReferences[] observed = {observeConsistentReferences(storage, true)};
		Runnable hook = beforePublish;
		if (hook != null) hook.run();
		SharedObjectOwnership.withVerifiedReferences(storage.dataLocation(), "client", () -> {
			if (!observationRevision(storage).equals(observed[0].revision())) {
				observed[0] = observeConsistentReferences(storage, true);
			}
			return observed[0].references().hashes();
		}, globallyReferenced -> null);
		// The receipt now names everything durable; a planning lease only covered the gap until this point.
		releasePlanLeases(storage);
	}

	/**
	 * Keeps a planning-written object pinned until the next ownership receipt names it. Unlike a scoped lease this one
	 * stays open across the gap between planning and commit, where the pending journal is the first durable state that
	 * references the bytes. The same mechanism covers timeline blobs between their copy and the journal append naming
	 * them.
	 */
	public static void leaseForPlan(ClientStorage storage, Set<String> objectHashes) throws IOException {
		Objects.requireNonNull(storage, "storage");
		Set<String> additions = ObjectStoreMaintenance.canonicalPins(objectHashes, "planned object");
		if (additions.isEmpty()) return;
		PlanLease held = PLAN_LEASES.computeIfAbsent(leaseKey(storage), ignored -> new PlanLease());
		synchronized (held) {
			if (held.lease == null) held.lease = SharedObjectOwnership.acquireLease(storage.dataLocation(), additions);
			else held.lease.add(additions);
		}
	}

	private static void releasePlanLeases(ClientStorage storage) {
		PlanLease held = PLAN_LEASES.get(leaseKey(storage));
		if (held == null) return;
		synchronized (held) {
			SharedObjectOwnership.Lease lease = held.lease;
			held.lease = null;
			closeLease(lease, "planning lease");
		}
	}

	/** One planning lease per game instance and data root: two stores for one game directory never share a lease file. */
	private static String leaseKey(ClientStorage storage) {
		return storage.dataLocation().ownerId() + "|" + storage.dataLocation().root();
	}

	private static void closeLease(SharedObjectOwnership.Lease lease, String description) {
		if (lease == null) return;
		try {
			lease.close();
		} catch (IOException e) {
			LOGGER.warn(
					"Could not release the {}; its objects stay pinned until the next receipt refresh", description, e);
		}
	}

	/**
	 * Pins objects an in-flight operation is still acquiring without rewriting this instance's durable receipt, so a
	 * concurrent publish or another subsystem's pins can only add. Close the lease once the operation stops needing it.
	 */
	public static SharedObjectOwnership.Lease acquireLease(ClientStorage storage, Set<String> objectHashes)
			throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(objectHashes, "object hashes");
		return SharedObjectOwnership.acquireLease(storage.dataLocation(), objectHashes);
	}

	/**
	 * Explicitly collects canonical, valid CAS objects that no journal mirror entry, per-pack durable state, or
	 * pending transaction references. Decision 10 of the detached-history spec: every byte the mirror can reach stays;
	 * trimming history bytes is the separate manual compaction, so only genuinely orphaned objects are deleted here.
	 * Shared collection is serialized with durable receipts from every known game instance.
	 */
	public static PruneResult pruneUnreachableObjects(ClientStorage storage) throws IOException {
		Objects.requireNonNull(storage, "storage");
		ObservedReferences[] observed = {observeConsistentReferences(storage, false)};
		return SharedObjectOwnership.withVerifiedReferences(storage.dataLocation(), "client", () -> {
			if (!observationRevision(storage).equals(observed[0].revision())) {
				observed[0] = observeConsistentReferences(storage, false);
			}
			return observed[0].references().hashes();
		}, globallyReferenced -> {
			// Collection is based on reachability. Missing or corrupt pinned objects are already reported by the receipt;
			// refusing to sweep unrelated objects cannot restore them, and their hashes remain protected from deletion.
			ReferenceValidity validity = referencedValidity(storage, observed[0].references());
			if (validity.missingCount() > 0 || validity.invalidCount() > 0) {
				LOGGER.warn(
						"Client storage collection completed with {} missing and {} corrupt referenced objects; those hashes remain pinned",
						validity.missingCount(), validity.invalidCount());
			}
			return sweep(storage, globallyReferenced);
		});
	}

	private record ObservedReferences(String revision, ExpectedSizes references) {}

	private static ObservedReferences observeConsistentReferences(ClientStorage storage, boolean tolerantJournal)
			throws IOException {
		for (int attempt = 0; attempt < 4; attempt++) {
			String before = observationRevision(storage);
			ExpectedSizes references = collectReferences(storage, tolerantJournal);
			if (observationRevision(storage).equals(before)) return new ObservedReferences(before, references);
		}
		throw new IOException("Client state kept changing while reading its ownership references");
	}

	/** Root revision plus the timeline and pending journals detects any durable state advance during a sweep. */
	private static String observationRevision(ClientStorage storage) throws IOException {
		return storage.stateRevision() + "|" + fileFingerprint(storage.stateFile()) + "|"
				+ fileFingerprint(storage.stateHistoryJournalFile()) + "|" + fileFingerprint(storage.transactionFile());
	}

	private static String fileFingerprint(Path file) throws IOException {
		try {
			FileCache.StatSnapshot snapshot = FileCache.statSnapshot(file);
			if (!snapshot.isTrackedRegularFile()) return "other";
			FileCache.FileFingerprint fp = snapshot.fingerprint();
			return fp.size() + ":" + fp.lastModifiedNanos() + ":" + fp.fileKey();
		} catch (NoSuchFileException missing) {
			return "absent";
		}
	}

	public record PruneResult(
			long deletedObjectCount,
			long deletedObjectBytes,
			long deletedStagingCount,
			long deletedStagingBytes) {}

	/** Runs one deletion pass against an explicit reference set; the manual compaction supplies its reduced keep set here. */
	static PruneResult collectUnreachableObjects(ClientStorage storage, ExpectedSizes references) throws IOException {
		return SharedObjectOwnership
				.withGlobalReferences(storage.dataLocation(), "client", references.hashes(), globallyReferenced -> {
					// Collection is based on reachability. Missing or corrupt pinned objects are already reported by the receipt;
					// refusing to sweep unrelated objects cannot restore them, and their hashes remain protected from deletion.
					ReferenceValidity validity = referencedValidity(storage, references);
					if (validity.missingCount() > 0 || validity.invalidCount() > 0) {
						LOGGER.warn(
								"Client storage collection completed with {} missing and {} corrupt referenced objects; those hashes remain pinned",
								validity.missingCount(), validity.invalidCount());
					}
					return sweep(storage, globallyReferenced);
				});
	}

	private static PruneResult sweep(ClientStorage storage, Set<String> globallyReferenced) throws IOException {
		ObjectStoreMaintenance.DeletionReceipt deletion = ObjectStoreMaintenance
				.deleteUnreachable(storage.objectsDirectory(), globallyReferenced);
		ObjectStoreMaintenance.DeletionReceipt staging = PartialResume.wipeSliceDirectories(storage.stagingDirectory());
		return new PruneResult(
				deletion.deletedCount(), deletion.deletedBytes(), staging.deletedCount(), staging.deletedBytes());
	}

	private static ExpectedSizes collectReferences(ClientStorage storage) throws IOException {
		return collectReferences(storage, false);
	}

	/** A receipt publish tolerates an unreadable pending transaction; collection must not, because it would drop its pins. */
	private static ExpectedSizes collectReferences(ClientStorage storage, boolean tolerantJournal) throws IOException {
		// Client-owned receipts first: the sweep's strict half, where a size conflict is local corruption and throws.
		ExpectedSizes retained = new ExpectedSizes();
		collectNonHistoryReferences(storage, retained, tolerantJournal);
		mergeHistoryClaims(retained, collectMirrorClaims(storage));
		return retained;
	}

	/**
	 * The journal mirror is the client's only history store, so every hash any entry names that this CAS already holds
	 * stays reachable: each entry's policy document, every change target, and every replaced source. The active
	 * generation's tree is the set of change targets up to its entry, so the mirror covers it as well. Names without
	 * bytes are generations this client never fetched; the server does not serve historical objects, so those names
	 * are not holes. The sweep is consent-free on purpose: every existing mirror keeps its bytes, and only the manual
	 * compaction drops a never-consented mirror whole, so a collection outside it can never leave a mirror dangling.
	 * The claims are server-authored history, so they are folded forgivingly: a buggy or hostile server must be able
	 * to fail a parse (the mirror asides unusable content) but never the sweep.
	 */
	static Map<String, Long> collectMirrorClaims(ClientStorage storage) throws IOException {
		return collectMirrorClaims(storage, Set.copyOf(new PackMirror(storage).mirroredPackIds()));
	}

	static Map<String, Long> collectMirrorClaims(ClientStorage storage, Set<String> modpackIds) throws IOException {
		TreeMap<String, Long> claims = new TreeMap<>();
		Set<String> distrusted = new HashSet<>();
		ObjectPresence presence = new ObjectPresence(storage);
		PackMirror mirror = new PackMirror(storage);
		for (String modpackId : modpackIds) {
			for (JournalEntry entry : mirror.journalEntries(modpackId)) {
				claim(presence, claims, distrusted, entry.policySha1(), -1);
				for (JournalEntry.Change change : entry.changes()) {
					claim(presence, claims, distrusted, change.toSha1(), change.toSize());
					// Mirrors fetched from older servers carry no source size; only a positive size is a receipt, anything else stays unknown.
					claim(
							presence, claims, distrusted, change.fromSha1(),
							change.fromSize() > 0 ? change.fromSize() : -1);
				}
			}
		}
		if (!distrusted.isEmpty()) {
			LOGGER.warn(
					"The journal mirror names {} objects with contradictory sizes; their sizes stay unvouched and are measured from the bytes",
					distrusted.size());
		}
		return claims;
	}

	/** Records one server-authored claim for an object this CAS holds: first claim wins, an unknown grows into a known size, a contradiction demotes the size to unknown for good. */
	private static void claim(
			ObjectPresence presence,
			TreeMap<String, Long> claims,
			Set<String> distrusted,
			String hash,
			long size) throws IOException {
		if (hash == null) return;
		String normalized = HashUtils.normalizeSha1(hash);
		if (distrusted.contains(normalized) || !presence.holds(normalized)) return;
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

	static boolean holdsObject(ClientStorage storage, String hash) {
		return Files.isRegularFile(storage.objectFile(hash), LinkOption.NOFOLLOW_LINKS);
	}

	/**
	 * Presence of many claimed objects: a short sweep stats each name, a long one lists the store once and answers
	 * from that. One stat per historical name is the random-read shape a spinning disk hates, and a long mirror
	 * history is exactly where it hurts; a small store keeps the direct check so it never pays for a whole walk.
	 */
	private static final class ObjectPresence {
		private static final int LISTING_THRESHOLD = 128;
		private final ClientStorage storage;
		private final Set<String> missing = new HashSet<>();
		private Set<String> listed;
		private int probes;

		private ObjectPresence(ClientStorage storage) {
			this.storage = storage;
		}

		private boolean holds(String hash) throws IOException {
			if (listed != null) return listed.contains(hash);
			if (missing.contains(hash)) return false;
			if (++probes <= LISTING_THRESHOLD) {
				boolean held = holdsObject(storage, hash);
				if (!held) missing.add(hash);
				return held;
			}
			listed = listObjects(storage.objectsDirectory());
			return listed.contains(hash);
		}
	}

	/** One walk of the Git-style object store, answering from the same listing the deleter uses. */
	private static Set<String> listObjects(Path objectsDirectory) throws IOException {
		Set<String> held = new HashSet<>();
		for (Path file : ObjectStoreMaintenance.objectFiles(objectsDirectory)) {
			held.add(DataRootResolver.objectHash(objectsDirectory, file));
		}
		return held;
	}

	/** Folds history claims under the owned receipts: claims fill hashes local state does not know and never override a local receipt, so merging cannot throw. */
	static void mergeHistoryClaims(ExpectedSizes owned, Map<String, Long> claims) throws IOException {
		Map<String, Long> local = owned.sizes();
		int disagreements = 0;
		for (Map.Entry<String, Long> claim : claims.entrySet()) {
			Long knownSize = local.get(claim.getKey());
			if (knownSize == null) {
				owned.optional(claim.getKey(), claim.getValue(), "journal history");
			} else
				if (knownSize >= 0 && claim.getValue() >= 0 && knownSize.longValue() != claim.getValue().longValue()) {
					disagreements++;
				}
		}
		if (disagreements > 0) {
			LOGGER.warn(
					"Local state and the journal mirror disagree about the size of {} objects; keeping the locally verified receipts",
					disagreements);
		}
	}

	/** Adds every durable client pin outside the mirror's history by walking the one fixed list of owners. */
	static void collectNonHistoryReferences(ClientStorage storage, ExpectedSizes retained) throws IOException {
		collectNonHistoryReferences(storage, retained, false);
	}

	static void collectNonHistoryReferences(ClientStorage storage, ExpectedSizes retained, boolean tolerantJournal)
			throws IOException {
		for (GcRoot root : GcRoot.of(storage)) {
			try {
				root.pin(retained, tolerantJournal);
			} catch (UpdateJournal.UnusablePendingTransactionException unusable) {
				if (!tolerantJournal) throw unusable;
				LOGGER.warn(
						"Leaving every object unpinned by the unusable pending update transaction until recovery sets it aside");
			}
		}
	}

	private static ReferenceValidity referencedValidity(ClientStorage storage, ExpectedSizes references)
			throws IOException {
		long missingCount = 0;
		long invalidCount = 0;
		FileCache cache = storage.identity().files;
		for (var entry : references.sizes().entrySet()) {
			String hash = entry.getKey();
			long expectedSize = entry.getValue();
			Path object = storage.objectFile(hash);
			if (Files.isSymbolicLink(object) || !Files.exists(object, LinkOption.NOFOLLOW_LINKS)) {
				missingCount = ObjectStoreMaintenance.addExact(missingCount, 1, "missing referenced object count");
				continue;
			}
			long size = expectedSize >= 0 ? expectedSize : Files.size(object);
			if (!FileIntegrity.matchesNamed(object, size, hash, cache)) {
				invalidCount = ObjectStoreMaintenance.addExact(invalidCount, 1, "invalid referenced object count");
			}
		}
		return new ReferenceValidity(missingCount, invalidCount);
	}

	public static String normalizeHash(String sha1) {
		if (!HashUtils.isSha1(sha1)) throw new IllegalArgumentException("Invalid client object SHA-1");
		return HashUtils.normalizeSha1(sha1);
	}

	private record ReferenceValidity(long missingCount, long invalidCount) {}

}
