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
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileCache.StatSnapshot;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.fs.Sha512Cache;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;

/** Measures and explicitly maintains the client shared object store. */
public final class ClientObjectStore {
	private static final Logger LOGGER = LogManager.getLogger(ClientObjectStore.class);
	/** Test seam: runs inside the mutation lock after the state scan. */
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
		return acquireVerified(storeObject, sha1, null, size, candidates, cache, null, null, corruptObjectPolicy);
	}

	/**
	 * Same verified acquisition with SHA-512. When {@code storeObject} matches {@code sha1} and {@code size} but holds
	 * another SHA-512, throws {@link Sha1CollisionException} without evicting or overwriting it; candidates with
	 * another SHA-512 are skipped.
	 */
	public static Acquisition acquireVerified(
			Path storeObject,
			String sha1,
			String expectedSha512,
			long size,
			List<Path> candidates,
			FileCache cache,
			Sha512Cache sha512Cache,
			String fileName,
			CorruptObjectPolicy corruptObjectPolicy) throws IOException {
		Sha512Cache resolvedSha512 = sha512Cache;
		if (resolvedSha512 == null && cache != null) resolvedSha512 = cache.sha512Cache();
		if (FileIntegrity.matchesNamed(storeObject, size, sha1, cache)) {
			if (expectedSha512 != null) {
				String actualSha512 = resolvedSha512 != null ? resolvedSha512.getOrComputeSha512Immutable(storeObject)
						: HashUtils.sha512File(storeObject);
				if (!expectedSha512.equalsIgnoreCase(actualSha512)) {
					String label = fileName != null ? fileName : String.valueOf(storeObject.getFileName());
					throw new Sha1CollisionException(
							"Stored object for " + label + " matches SHA-1 " + sha1 + " but has a different SHA-512",
							HashUtils.normalizeSha1(sha1), HashUtils.normalizeSha512(expectedSha512),
							HashUtils.normalizeSha512(actualSha512), label, storeObject);
				}
			}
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
			String candidateSha512 = null;
			if (expectedSha512 != null) {
				candidateSha512 = resolvedSha512 != null ? resolvedSha512.getOrComputeSha512Immutable(candidate)
						: HashUtils.sha512File(candidate);
				if (!expectedSha512.equalsIgnoreCase(candidateSha512)) continue;
			}
			VerifiedFileTransfer.publish(
					objectCopy(
							candidate, storeObject, size, sha1,
							expectedSha512 != null ? expectedSha512 : candidateSha512, cache, resolvedSha512,
							fileName));
			return new Acquisition(Acquisition.Outcome.COPIED, null);
		}
		return new Acquisition(Acquisition.Outcome.MISSING_SOURCE, null);
	}

	private static VerifiedFileTransfer.Request objectCopy(
			Path source,
			Path object,
			long size,
			String sha1,
			String expectedSha512,
			FileCache cache,
			Sha512Cache sha512Cache,
			String fileName) {
		return VerifiedFileTransfer.Request
				.of(
						source, object, size, sha1, VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
				.cache(cache)
				.expectedSha512(expectedSha512)
				.sha512Cache(sha512Cache)
				.fileName(fileName);
	}

	/** Keeps a copy of {@code source}, whose bytes are {@code sha1}, in the store. An object that is already there stays. */
	static void storeCopy(ClientStorage storage, Path source, String sha1, long size) throws IOException {
		Path object = storage.objectFile(sha1);
		FileCache cache = storage.identity().files;
		Sha512Cache sha512 = storage.identity().sha512;
		String incomingSha512 = sha512.getOrComputeSha512Immutable(source);
		if (FileIntegrity.matchesNamed(object, size, sha1, cache)) {
			String existingSha512 = sha512.getOrComputeSha512Immutable(object);
			if (!existingSha512.equalsIgnoreCase(incomingSha512)) {
				throw new Sha1CollisionException(
						"Refusing to pair stored object " + sha1 + " with a different file sharing the same SHA-1",
						HashUtils.normalizeSha1(sha1), incomingSha512, existingSha512,
						String.valueOf(source.getFileName()), object);
			}
			return;
		}
		VerifiedFileTransfer.publish(objectCopy(source, object, size, sha1, incomingSha512, cache, sha512, null));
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
		String expectedSha512 = HashUtils.sha512(bytes);
		Path object = storage.objectFile(hash);
		FileCache cache = storage.identity().files;
		Sha512Cache sha512 = storage.identity().sha512;
		// The bytes were hash-proven above, so the named tripwire proves the object on disk is those same bytes; a size-only
		// check would keep a same-size bit flip and serve corrupt bytes as this content address.
		if (FileIntegrity.matchesNamed(object, bytes.length, hash, cache)) {
			String existingSha512 = sha512.getOrComputeSha512Immutable(object);
			if (!existingSha512.equalsIgnoreCase(expectedSha512)) {
				throw new Sha1CollisionException(
						"Refusing to replace stored object " + hash + " with different bytes sharing the same SHA-1",
						hash, expectedSha512, existingSha512, hash, object);
			}
			return;
		}
		Path parent = object.getParent();
		if (parent == null) throw new IOException("Client object path has no parent: " + object);
		Files.createDirectories(parent);
		Path temporary = Files.createTempFile(parent, ".object-", DurableFiles.TEMPORARY_SUFFIX);
		try {
			Files.write(temporary, bytes);
			// The caller took the SHA-1 over exactly these bytes, so the publication copies without a second read.
			VerifiedFileTransfer.publish(
					objectCopy(temporary, object, bytes.length, hash, expectedSha512, cache, sha512, hash)
							.callerSha1(hash));
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	/** A deterministic receipt for client CAS health: totals for the storage bar, reference counts for collection checks. */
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
		ExpectedSizes references = CasCollector.roots(storage);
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
	 * publish at phase transitions, not per file. Timeline pins grow until {@link HistoryTrim} forgets snapshots.
	 */
	public static void publishOwnership(ClientStorage storage) throws IOException {
		publishOwnership(storage, Set.of());
	}

	/**
	 * Publishes the owner's durable receipt plus {@code settlingHashes} that a durable state write is about to
	 * reference, so ownership is durable before that state starts depending on the blobs and before the planning lease
	 * covering them is released.
	 */
	static void publishOwnership(ClientStorage storage, Set<String> settlingHashes) throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(settlingHashes, "settling hashes");
		ObservedReferences[] observed = {observeConsistentReferences(storage, true)};
		Runnable hook = beforePublish;
		if (hook != null) hook.run();
		SharedObjectOwnership.withVerifiedReferences(storage.dataLocation(), "client", () -> {
			if (!observationRevision(storage).equals(observed[0].revision())) {
				observed[0] = observeConsistentReferences(storage, true);
			}
			Set<String> references = observed[0].references().hashes();
			if (settlingHashes.isEmpty()) return references;
			Set<String> union = new HashSet<>(references);
			union.addAll(settlingHashes);
			return union;
		}, globallyReferenced -> null);
		// The receipt now names everything durable and settling; a planning lease only covered the gap until this point.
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

	/** Stores bytes a plan made up itself, pinned first, so no other instance's cleanup can take them before the commit. */
	static void storeForPlan(ClientStorage storage, String sha1, byte[] bytes) throws IOException {
		leaseForPlan(storage, Set.of(sha1));
		storeObject(storage, sha1, bytes);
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
	 * Collects objects unreachable from the active state, the retained generation catalog, the timeline, overlays,
	 * pending transaction, relay surface, and every other instance's receipt or live lease. It never decides what
	 * history stays; {@link HistoryTrim} does.
	 */
	public static PruneResult pruneUnreachableObjects(ClientStorage storage) throws IOException {
		return CasCollector.collect(Objects.requireNonNull(storage, "storage"), Set.of());
	}

	record ObservedReferences(String revision, ExpectedSizes references) {}

	static ObservedReferences observeConsistentReferences(ClientStorage storage, boolean tolerantJournal)
			throws IOException {
		for (int attempt = 0; attempt < 4; attempt++) {
			String before = observationRevision(storage);
			ExpectedSizes references = tolerantJournal ? CasCollector.receiptRoots(storage)
					: CasCollector.roots(storage);
			if (observationRevision(storage).equals(before)) return new ObservedReferences(before, references);
		}
		throw new IOException("Client state kept changing while reading its ownership references");
	}

	/** The state file plus the timeline, pending journal, and generation catalog detects any durable state advance during a sweep. */
	private static String observationRevision(ClientStorage storage) throws IOException {
		return fileFingerprint(storage.stateFile()) + "|" + fileFingerprint(storage.stateHistoryJournalFile()) + "|"
				+ fileFingerprint(storage.transactionFile()) + "|" + CasCollector.catalogFingerprint(storage);
	}

	private static String fileFingerprint(Path file) throws IOException {
		try {
			StatSnapshot snapshot = FileCache.statSnapshot(file);
			if (!snapshot.isTrackedRegularFile()) return "other";
			return snapshot.fingerprint().toString();
		} catch (NoSuchFileException missing) {
			return "absent";
		}
	}

	public record PruneResult(
			long deletedObjectCount,
			long deletedObjectBytes,
			long deletedStagingCount,
			long deletedStagingBytes) {
		public long deletedBytes() {
			return deletedObjectBytes + deletedStagingBytes;
		}
	}

	static PruneResult sweep(ClientStorage storage, Set<String> globallyReferenced, Set<String> forgottenOwners)
			throws IOException {
		ObjectStoreMaintenance.DeletionReceipt deletion = ObjectStoreMaintenance
				.deleteUnreachable(storage.objectsDirectory(), globallyReferenced);
		ObjectStoreMaintenance.DeletionReceipt staging = PartialResume
				.wipeSliceDirectories(storage.stagingDirectory(), globallyReferenced);
		long stagingCount = staging.deletedCount();
		long stagingBytes = staging.deletedBytes();
		for (String owner : forgottenOwners) {
			Path abandoned = ownerStaging(storage, owner);
			ObjectStoreMaintenance.FileTotals totals = ObjectStoreMaintenance.fileTotals(filesUnder(abandoned));
			FileTrees.delete(abandoned);
			stagingCount += totals.count();
			stagingBytes += totals.bytes();
		}
		return new PruneResult(deletion.deletedCount(), deletion.deletedBytes(), stagingCount, stagingBytes);
	}

	/** What {@link #sweep} would delete. */
	static long sweepableBytes(ClientStorage storage, Set<String> globallyReferenced, Set<String> forgottenOwners)
			throws IOException {
		long bytes = ObjectStoreMaintenance
				.fileTotals(ObjectStoreMaintenance.unreachable(storage.objectsDirectory(), globallyReferenced))
				.bytes();
		bytes += PartialResume.staleSliceBytes(storage.stagingDirectory(), globallyReferenced);
		for (String owner : forgottenOwners) {
			bytes += ObjectStoreMaintenance.fileTotals(filesUnder(ownerStaging(storage, owner))).bytes();
		}
		return bytes;
	}

	private static List<Path> filesUnder(Path directory) throws IOException {
		if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return List.of();
		try (Stream<Path> files = Files.walk(directory)) {
			return files.filter(file -> Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)).toList();
		}
	}

	private static Path ownerStaging(ClientStorage storage, String ownerId) {
		return storage.dataLocation().layout().stagingDirectory().resolve(ownerId);
	}

	static boolean holdsObject(ClientStorage storage, String hash) {
		return Files.isRegularFile(storage.objectFile(hash), LinkOption.NOFOLLOW_LINKS);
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

	static void warnReferencedValidity(ClientStorage storage, ExpectedSizes references) throws IOException {
		ReferenceValidity validity = referencedValidity(storage, references);
		if (validity.missingCount() > 0 || validity.invalidCount() > 0) {
			LOGGER.warn(
					"Client storage collection completed with {} missing and {} corrupt referenced objects; those hashes remain pinned",
					validity.missingCount(), validity.invalidCount());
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
				missingCount++;
				continue;
			}
			long size = expectedSize >= 0 ? expectedSize : Files.size(object);
			if (!FileIntegrity.matchesNamed(object, size, hash, cache)) invalidCount++;
		}
		return new ReferenceValidity(missingCount, invalidCount);
	}

	public static String normalizeHash(String sha1) {
		if (!HashUtils.isSha1(sha1)) throw new IllegalArgumentException("Invalid client object SHA-1");
		return HashUtils.normalizeSha1(sha1);
	}

	private record ReferenceValidity(long missingCount, long invalidCount) {}

}
