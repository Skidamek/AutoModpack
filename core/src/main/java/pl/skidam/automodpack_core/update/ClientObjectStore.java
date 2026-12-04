package pl.skidam.automodpack_core.update;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.GenerationJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.VerifiedFileTransfer;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/** Measures and explicitly maintains the client shared object store. */
public final class ClientObjectStore {
	private static final Logger LOGGER = LogManager.getLogger(ClientObjectStore.class);
	private static final Pattern EVIDENCE_SHA1 = Pattern.compile("(?<![0-9A-Fa-f])[0-9A-Fa-f]{40}(?![0-9A-Fa-f])");
	/** Test seam: runs inside the mutation lock after the state scan, where the old publish used to race this write. */
	static volatile Runnable beforePublish;

	private ClientObjectStore() {}

	/** How a store object that fails its named tripwire is handled before acquisition populates it. */
	public enum CorruptObjectPolicy {
		/** Evicts the corrupt object quietly and lets a failed eviction propagate; the caller immediately reacquires the bytes itself. */
		EVICT_QUIETLY,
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

		/** Whether the store already held the verified object before this acquisition ran. */
		public boolean present() {
			return outcome == Outcome.PRESENT;
		}

		/** Whether the store does not hold the verified object after this acquisition ran. */
		public boolean missing() {
			return outcome != Outcome.PRESENT && outcome != Outcome.COPIED;
		}
	}

	/**
	 * The one verified acquisition into the client CAS: keeps a store object that already passes its named tripwire,
	 * otherwise handles a corrupt object per {@code corruptObjectPolicy} and copies the first candidate answering to
	 * the same named identity into the store. A failed eviction surfaces as {@link Acquisition.Outcome#EVICTION_FAILED}
	 * with its cause, or as {@code IOException} under {@link CorruptObjectPolicy#EVICT_QUIETLY} for callers that
	 * reacquire the bytes themselves.
	 */
	public static Acquisition acquireVerified(Path storeObject, String sha1, long size, List<Path> candidates, FileCache cache, CorruptObjectPolicy corruptObjectPolicy) throws IOException {
		if (FileIntegrity.matchesNamed(storeObject, size, sha1, cache)) return new Acquisition(Acquisition.Outcome.PRESENT, null);
		IOException evictionFailure = null;
		if (corruptObjectPolicy != CorruptObjectPolicy.KEEP && Files.exists(storeObject)) {
			if (corruptObjectPolicy == CorruptObjectPolicy.EVICT_AND_REPORT) LOGGER.warn("Evicting corrupt store object {}", sha1);
			try {
				ImmutableFiles.deleteIfExists(storeObject);
			} catch (IOException e) {
				if (corruptObjectPolicy == CorruptObjectPolicy.EVICT_QUIETLY) throw e;
				evictionFailure = e;
			}
		}
		if (evictionFailure != null) return new Acquisition(Acquisition.Outcome.EVICTION_FAILED, evictionFailure);
		for (Path candidate : candidates) {
			if (!FileIntegrity.matchesObject(candidate, storeObject, size, sha1, cache)) continue;
			VerifiedFileTransfer.copyAtomicImmutable(candidate, storeObject, size, sha1, cache);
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
		if (!HashUtils.sha1(bytes).equals(hash)) throw new IOException("Object bytes do not match their content hash: " + hash);
		Path object = storage.objectFile(hash);
		// The bytes were hash-proven above and the write is atomic, so both checks here are the CAS named tripwire, not content reads.
		if (FileIntegrity.matchesNamed(object, bytes.length, hash, null)) return;
		DurableFiles.writeAtomic(object, bytes);
		if (!FileIntegrity.matchesNamed(object, bytes.length, hash, null)) throw new IOException("Stored client object failed verification: " + hash);
	}

	/** A deterministic receipt for client CAS and adjacent durable state. */
	public record StorageReport(
			long objectCount,
			long objectBytes,
			long referencedObjectCount,
			long referencedObjectBytes,
			long validReferencedObjectCount,
			long validReferencedObjectBytes,
			long missingReferencedObjectCount,
			long invalidReferencedObjectCount,
			long activeFileCount,
			long activeBytes,
			long metadataFileCount,
			long metadataBytes,
			long overlayFileCount,
			long overlayBytes) {
		public StorageReport {
			if (List.of(objectCount, objectBytes, referencedObjectCount, referencedObjectBytes, validReferencedObjectCount, validReferencedObjectBytes, missingReferencedObjectCount, invalidReferencedObjectCount,
					metadataFileCount, metadataBytes, overlayFileCount, overlayBytes).stream().anyMatch(value -> value < 0))
				throw new IllegalArgumentException("Client storage report values cannot be negative");
			if (validReferencedObjectCount > referencedObjectCount || missingReferencedObjectCount > referencedObjectCount || invalidReferencedObjectCount > referencedObjectCount - missingReferencedObjectCount)
				throw new IllegalArgumentException("Client storage reference counts are inconsistent");
		}

		public OptionalDouble referencedObjectCoverageRatio() {
			return referencedObjectCount == 0 ? OptionalDouble.empty() : OptionalDouble.of((double) validReferencedObjectCount / referencedObjectCount);
		}
	}

	/** The receipt returned by one explicitly requested collection pass. */
	public record CollectionResult(StorageReport before, StorageReport after, long deletedObjectCount,
			long deletedObjectBytes, long deletedStagingCount, long deletedStagingBytes) {
		public CollectionResult {
			before = Objects.requireNonNull(before, "before receipt");
			after = Objects.requireNonNull(after, "after receipt");
			if (deletedObjectCount < 0 || deletedObjectBytes < 0 || deletedStagingCount < 0 || deletedStagingBytes < 0)
				throw new IllegalArgumentException("Deleted object values cannot be negative");
			if (after.objectCount() > before.objectCount() || after.objectBytes() > before.objectBytes()) throw new IllegalArgumentException("Collection increased the measured object store");
		}
	}

	/** Measures all client state, touching no valid state; only unusable durable state is set aside by the read policy. */
	public static StorageReport measure(ClientStorage storage) throws IOException {
		Objects.requireNonNull(storage, "storage");
		return measure(storage, collectReferences(storage), false);
	}

	/**
	 * Publishes a conservative durable receipt before or after client state changes. One call sweeps every
	 * journal-mirror entry, overlay, generated copy, instance timeline tree, pending transaction, and repair state.
	 * Measured ~100ms warm for a 200-generation mirror plus a 200-snapshot timeline of a 50-file pack
	 * (649 hashes; {@code ClientObjectStoreTest.referenceSweepStaysCheapOnATwoHundredEntryJournal}). Callers
	 * publish at phase transitions, not per file. Timeline pins grow until the player uses Forget older than
	 * this; there is no automatic prune.
	 */
	public static void publishOwnership(ClientStorage storage) throws IOException {
		publishOwnership(storage, Set.of());
	}

	/** Publishes durable state plus temporary objects that an in-flight operation is acquiring. */
	public static void publishOwnership(ClientStorage storage, Set<String> temporaryObjectHashes) throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(temporaryObjectHashes, "temporary object hashes");
		ClientStorageMutation.run(storage, () -> {
			ExpectedSizes references = collectReferences(storage);
			for (String hash : ObjectStoreMaintenance.canonicalPins(temporaryObjectHashes, "temporary object")) references.optional(hash, -1, "in-flight acquisition");
			Runnable hook = beforePublish;
			if (hook != null) hook.run();
			SharedObjectOwnership.publish(storage.dataLocation(), "client", references.hashes());
			return null;
		});
	}

	/** Returns every CAS hash referenced by validated client state, excluding historical ownership metadata. */
	public static Set<String> referencedHashes(ClientStorage storage) throws IOException {
		Objects.requireNonNull(storage, "storage");
		return collectReferences(storage).hashes();
	}

	/** Returns only referenced hashes whose verified object is physically present in this client CAS. */
	public static Set<String> existingReferencedHashes(ClientStorage storage) throws IOException {
		Objects.requireNonNull(storage, "storage");
		ExpectedSizes references = collectReferences(storage);
		TreeSet<String> existing = new TreeSet<>();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			for (var entry : references.sizes().entrySet()) {
				Path object = storage.objectFile(entry.getKey());
				if (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) continue;
				long size = entry.getValue() >= 0 ? entry.getValue() : Files.size(object);
				if (FileIntegrity.matchesNamed(object, size, entry.getKey(), cache)) existing.add(entry.getKey());
			}
		}
		return Set.copyOf(existing);
	}

	/** Validates all durable client state and all required CAS references, leaving valid state untouched. */
	public static StorageReport validate(ClientStorage storage) throws IOException {
		Objects.requireNonNull(storage, "storage");
		return measure(storage, collectReferences(storage), true);
	}

	/**
	 * Explicitly collects canonical, valid CAS objects that no journal mirror entry, per-pack durable state, or
	 * pending transaction references. Decision 10 of the detached-history spec: every byte the mirror can reach stays;
	 * trimming history bytes is the separate manual compaction, so only genuinely orphaned objects are deleted here.
	 * Shared collection is serialized with durable receipts from every known game instance.
	 */
	public static CollectionResult collectUnreachableObjects(ClientStorage storage, Set<String> pinnedObjectHashes) throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(pinnedObjectHashes, "pinnedObjectHashes");
		ExpectedSizes references = collectReferences(storage);
		for (String hash : ObjectStoreMaintenance.canonicalPins(pinnedObjectHashes, "pinned object")) references.optional(hash, -1, "explicit pin");
		return collectUnreachableObjects(storage, references);
	}

	public record PruneResult(long deletedObjectCount, long deletedObjectBytes, long deletedStagingCount, long deletedStagingBytes) {}

	/** Deletes unreachable CAS objects and stale staging without running the two full-storage {@link #measure} sweeps. */
	static PruneResult pruneUnreachableObjects(ClientStorage storage) throws IOException {
		Objects.requireNonNull(storage, "storage");
		ExpectedSizes references = collectReferences(storage);
		return SharedObjectOwnership.withGlobalReferences(storage.dataLocation(), "client", references.hashes(), globallyReferenced -> {
			ObjectStoreMaintenance.DeletionReceipt deletion = ObjectStoreMaintenance.deleteUnreachable(storage.objectsDirectory(), globallyReferenced);
			ObjectStoreMaintenance.DeletionReceipt staging = PartialResume.wipeSliceDirectories(storage.stagingDirectory());
			return new PruneResult(deletion.deletedCount(), deletion.deletedBytes(), staging.deletedCount(), staging.deletedBytes());
		});
	}

	/** Runs one deletion pass against an explicit reference set; the manual compaction supplies its reduced keep set here. */
	static CollectionResult collectUnreachableObjects(ClientStorage storage, ExpectedSizes references) throws IOException {
		return SharedObjectOwnership.withGlobalReferences(storage.dataLocation(), "client", references.hashes(), globallyReferenced -> {
			// Collection is based on reachability. Missing or corrupt pinned objects are already reported by the receipt;
			// refusing to sweep unrelated objects cannot restore them, and their hashes remain protected from deletion.
			StorageReport before = measure(storage, references, false);
			ObjectStoreMaintenance.DeletionReceipt deletion = ObjectStoreMaintenance.deleteUnreachable(storage.objectsDirectory(), globallyReferenced);
			ObjectStoreMaintenance.DeletionReceipt staging = PartialResume.wipeSliceDirectories(storage.stagingDirectory());
			StorageReport after = measure(storage, references, false);
			if (after.missingReferencedObjectCount() > 0 || after.invalidReferencedObjectCount() > 0)
				LOGGER.warn("Client storage collection completed with {} missing and {} corrupt referenced objects; those hashes remain pinned",
						after.missingReferencedObjectCount(), after.invalidReferencedObjectCount());
			return new CollectionResult(before, after, deletion.deletedCount(), deletion.deletedBytes(), staging.deletedCount(), staging.deletedBytes());
		});
	}

	private static StorageReport measure(ClientStorage storage, ExpectedSizes references, boolean requireRequiredReferences) throws IOException {
		ObjectStoreMaintenance.FileTotals objects = ObjectStoreMaintenance.fileTotals(ObjectStoreMaintenance.objectFiles(storage.objectsDirectory()));
		ReferenceTotals referenceTotals = measureReferences(storage, references, requireRequiredReferences);
		ObjectStoreMaintenance.FileTotals active = ObjectStoreMaintenance.fileTotals(regularFiles(storage.activeDirectory(), "client active projection"));
		ObjectStoreMaintenance.FileTotals metadata = metadataTotals(storage);
		ObjectStoreMaintenance.FileTotals overlays = ObjectStoreMaintenance.fileTotals(regularFiles(storage.overlaysDirectory(), "client overlays"));
		return new StorageReport(objects.count(), objects.bytes(), references.hashes().size(), referenceTotals.expectedBytes(), referenceTotals.validCount(), referenceTotals.validBytes(),
				referenceTotals.missingCount(), referenceTotals.invalidCount(), active.count(), active.bytes(), metadata.count(), metadata.bytes(), overlays.count(), overlays.bytes());
	}

	private static ExpectedSizes collectReferences(ClientStorage storage) throws IOException {
		// Client-owned receipts first: the sweep's strict half, where a size conflict is local corruption and throws.
		ExpectedSizes retained = new ExpectedSizes();
		collectNonHistoryReferences(storage, retained);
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
		return collectMirrorClaims(storage, Set.copyOf(new ClientGenerationStore(storage).mirroredPackIds()));
	}

	static Map<String, Long> collectMirrorClaims(ClientStorage storage, Set<String> modpackIds) throws IOException {
		TreeMap<String, Long> claims = new TreeMap<>();
		Set<String> distrusted = new HashSet<>();
		ObjectPresence presence = new ObjectPresence(storage);
		for (String modpackId : modpackIds) {
			for (JournalEntry entry : new JournalMirror(storage).entries(modpackId)) {
				claim(presence, claims, distrusted, entry.policySha1(), -1);
				for (JournalEntry.Change change : entry.changes()) {
					claim(presence, claims, distrusted, change.toSha1(), change.toSize());
					// Mirrors fetched from older servers carry no source size; only a positive size is a receipt, anything else stays unknown.
					claim(presence, claims, distrusted, change.fromSha1(), change.fromSize() > 0 ? change.fromSize() : -1);
				}
			}
		}
		if (!distrusted.isEmpty()) LOGGER.warn("The journal mirror names {} objects with contradictory sizes; their sizes stay unvouched and are measured from the bytes", distrusted.size());
		return claims;
	}

	/** Records one server-authored claim for an object this CAS holds: first claim wins, an unknown grows into a known size, a contradiction demotes the size to unknown for good. */
	private static void claim(ObjectPresence presence, TreeMap<String, Long> claims, Set<String> distrusted, String hash, long size) throws IOException {
		if (hash == null) return;
		String normalized = HashUtils.normalizeSha1(hash);
		if (distrusted.contains(normalized) || !presence.holds(normalized)) return;
		Long known = claims.get(normalized);
		if (known == null) claims.put(normalized, size);
		else if (known >= 0 && size >= 0 && known.longValue() != size) {
			claims.put(normalized, -1L);
			distrusted.add(normalized);
		} else if (known < 0 && size >= 0) claims.put(normalized, size);
	}

	/** Whether this CAS holds the named object as a regular file. */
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

	/** One walk of the Git-style object store; visits regular files only and ignores anything off the object layout. */
	private static Set<String> listObjects(Path objectsDirectory) throws IOException {
		Set<String> held = new HashSet<>();
		if (FileTrees.isRedirectingLink(objectsDirectory)) throw new IOException("Immutable object store is a symbolic link: " + objectsDirectory);
		if (!Files.isDirectory(objectsDirectory, LinkOption.NOFOLLOW_LINKS)) return held;
		boolean[] complete = {true};
		Files.walkFileTree(objectsDirectory, new SimpleFileVisitor<Path>() {
			@Override
			public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
				if (!directory.equals(objectsDirectory) && FileTrees.isRedirectingLink(directory)) return FileVisitResult.SKIP_SUBTREE;
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
				if (attributes.isRegularFile() && !attributes.isSymbolicLink() && !FileTrees.isRedirectingLink(file)) {
					String hash = DataRootResolver.objectHash(objectsDirectory, file);
					if (hash != null) held.add(hash);
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFileFailed(Path file, IOException failure) {
				complete[0] = false;
				return FileVisitResult.CONTINUE;
			}
		});
		if (!complete[0]) throw new IOException("Immutable object store listing is incomplete: " + objectsDirectory);
		return held;
	}

	/** Folds history claims under the owned receipts: claims fill hashes local state does not know and never override a local receipt, so merging cannot throw. */
	static void mergeHistoryClaims(ExpectedSizes owned, Map<String, Long> claims) throws IOException {
		Map<String, Long> local = owned.sizes();
		int disagreements = 0;
		for (Map.Entry<String, Long> claim : claims.entrySet()) {
			Long knownSize = local.get(claim.getKey());
			if (knownSize == null) owned.optional(claim.getKey(), claim.getValue(), "journal history");
			else if (knownSize >= 0 && claim.getValue() >= 0 && knownSize.longValue() != claim.getValue().longValue()) disagreements++;
		}
		if (disagreements > 0) LOGGER.warn("Local state and the journal mirror disagree about the size of {} objects; keeping the locally verified receipts", disagreements);
	}

	/** Adds every durable client pin outside the mirror's history: overlays, generated copies, the active generation, the state history, the pending transaction, and repair state. */
	static void collectNonHistoryReferences(ClientStorage storage, ExpectedSizes retained) throws IOException {
		collectOverlays(storage, retained);
		collectGeneratedCopies(storage, retained);
		collectActiveGeneration(storage, retained);
		collectStateJournal(storage, retained);
		collectStateHistoryEvidence(storage, retained);
		collectTransaction(storage, retained);
		collectProjectionFallback(storage, retained);
		collectRepair(storage, retained);
		collectWaitingMusic(storage, retained);
		validateActiveProjection(storage);
	}

	private static void collectActiveGeneration(ClientStorage storage, ExpectedSizes retained) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		if (active == null || active.manifest == null) return;
		if (HashUtils.isSha1(active.manifestSha1)) retained.optional(HashUtils.normalizeSha1(active.manifestSha1), -1, "active generation policy");
		retainGeneration(ContentTree.fromManifest(GroupManifestValidator.validate(active.manifest)), retained, "active generation content");
	}

	/** Every content object of one generation, at the sizes its tree records. */
	static void retainGeneration(ContentTree tree, ExpectedSizes retained, String source) throws IOException {
		for (var pathEntry : tree.files().entrySet())
			for (ContentTree.ContentFile file : pathEntry.getValue()) retained.optional(file.sha1(), file.size(), source);
	}

	/** Each pack's current head may advertise a waiting track; the hash is the only record, so the object stays pinned. */
	private static void collectWaitingMusic(ClientStorage storage, ExpectedSizes retained) throws IOException {
		HeadMirror heads = new HeadMirror(storage);
		for (String modpackId : new ClientGenerationStore(storage).mirroredPackIds()) {
			GenerationJsons.HeadDocumentFields head = heads.read(modpackId);
			if (head == null || !HashUtils.isSha1(head.waitingMusicSha1)) continue;
			retained.optional(head.waitingMusicSha1, -1, "waiting music");
		}
	}

	/** Every instance-tree file hash is a required pin, so cleanup cannot strand a snapshot. Forget-prefix is the only unpin. */
	private static void collectStateJournal(ClientStorage storage, ExpectedSizes retained) throws IOException {
		// Successive snapshots repeat most files, so pin each hash once; only a new size can still change the receipt.
		Map<String, Long> pinned = new HashMap<>();
		for (ClientStateJournal.Snapshot snapshot : ClientStateJournal.open(storage).entries()) {
			for (InstanceTree.TrackedFile file : snapshot.tree().files()) {
				Long known = pinned.get(file.sha1());
				if (known != null && (file.size() == -1 || known.longValue() == file.size())) continue;
				retained.require(file.sha1(), file.size(), "instance timeline");
				pinned.put(file.sha1(), file.size());
			}
		}
	}

	/** Evidence files and directories are unique state kept for a human, so every hash they name stays reachable until they are removed. */
	private static void collectStateHistoryEvidence(ClientStorage storage, ExpectedSizes retained) throws IOException {
		Path history = storage.stateHistoryJournalFile().getParent();
		if (history == null || !Files.isDirectory(history, LinkOption.NOFOLLOW_LINKS)) return;
		List<Path> evidence;
		try (Stream<Path> paths = Files.list(history)) {
			evidence = paths.filter(path -> path.getFileName().toString().contains(DurableFiles.CORRUPT_ASIDE_MARKER)).toList();
		}
		for (Path path : evidence) {
			if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
				collectEvidenceHashes(path, retained);
			} else if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
				Files.walkFileTree(path, new SimpleFileVisitor<>() {
					@Override
					public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
						if (attributes.isRegularFile() && !attributes.isSymbolicLink()) collectEvidenceHashes(file, retained);
						return FileVisitResult.CONTINUE;
					}
				});
			}
		}
	}

	/** Evidence may be unparseable, which is why it is evidence, so the pin comes from a raw scan of every SHA-1 token it still names. */
	private static void collectEvidenceHashes(Path file, ExpectedSizes retained) throws IOException {
		try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
			String line;
			while ((line = reader.readLine()) != null) {
				Matcher matcher = EVIDENCE_SHA1.matcher(line);
				while (matcher.find()) retained.optional(matcher.group(), -1, "state history evidence");
			}
		}
	}

	private static void collectOverlays(ClientStorage storage, ExpectedSizes retained) throws IOException {
		try (FileCache metadata = FileCache.open(storage.fileCacheFile())) {
			for (Path modpack : childDirectories(storage.overlaysDirectory(), "client overlays")) {
				String modpackId = modpack.getFileName().toString();
				requireModpackId(modpackId, "client overlay directory");
				List<Path> ordered = new ArrayList<>();
				Files.walkFileTree(modpack, new SimpleFileVisitor<>() {
					@Override
					public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
						if (!directory.equals(modpack) && FileTrees.isRedirectingLink(directory)) throw new IOException("client overlay contains a symbolic link: " + directory);
						return FileVisitResult.CONTINUE;
					}

					@Override
					public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
						FileTrees.requireNoSymbolicLink(file, "client overlay");
						if (attributes.isRegularFile()) ordered.add(file);
						return FileVisitResult.CONTINUE;
					}
				});
				ordered.sort(Comparator.naturalOrder());
				for (Path file : ordered) retained.optional(metadata.getOrComputeHash(file), Files.size(file), "client overlay");
			}
		}
	}

	private static void collectGeneratedCopies(ClientStorage storage, ExpectedSizes retained) throws IOException {
		for (GeneratedCopyState state : GeneratedCopyState.loadAll(storage))
			for (GeneratedCopyState.Entry entry : state.entries()) retained.optional(entry.sha1(), entry.size(), "generated-copy state");
	}

	private static void collectTransaction(ClientStorage storage, ExpectedSizes retained) throws IOException {
		UpdateJournal.Cursor pending = new UpdateJournal(storage).observe();
		if (pending == null) return;
		UpdateTransaction transaction = pending.transaction();
		for (UpdatePlan.Operation operation : transaction.plan().operations()) {
			retained.ifPresent(operation.expectedObjectHash(), operation.expectedSize(), "in-flight transaction operation");
			retained.ifPresent(operation.expectedExistingHash(), -1, "in-flight transaction source");
		}
		for (UpdatePlan.ProjectedFile projected : transaction.plan().projectedFinalState()) {
			if (projected.present()) retained.require(projected.expectedHash(), projected.expectedSize(), "in-flight transaction projection");
		}
		for (UpdatePlan.BaselineCapture capture : transaction.plan().baselineCaptures()) {
			if (!capture.absent()) retained.require(capture.expectedHash(), capture.expectedSize(), "in-flight transaction baseline");
		}
		for (UpdatePlan.Preservation preservation : transaction.plan().preservations()) {
			retained.require(preservation.expectedHash(), preservation.expectedSize(), "in-flight transaction preservation");
		}
		for (UpdatePlan.Conflict conflict : transaction.plan().conflicts()) {
			retained.optional(conflict.sourceHash(), conflict.sourceSize(), "in-flight transaction conflict source");
			retained.require(conflict.targetHash(), conflict.targetSize(), "in-flight transaction conflict target");
		}
	}

	/** A converging projection's fallback is the tree boot restores when the convergence cannot finish (P4), so its bytes stay. */
	private static void collectProjectionFallback(ClientStorage storage, ExpectedSizes retained) throws IOException {
		for (ProjectionMarker.Row row : ProjectionMarker.read(storage).fallback()) retained.require(row.sha1(), row.size(), "converging projection fallback");
	}

	private static void collectRepair(ClientStorage storage, ExpectedSizes retained) throws IOException {
		ClientStorageJsons.OfflineRepairJournalFields journal = ConfigTools
				.readState(storage.repairJournalFile(), ClientStorageJsons.OfflineRepairJournalFields.class, "Offline repair journal", OfflineRepair::validatedJournal)
				.orElse(null);
		if (journal == null) return;
		for (var reset : journal.editableResets) {
			retained.require(reset.defaultHash, reset.defaultSize, "offline repair editable default");
			retained.ifPresent(reset.currentHash, reset.currentSize, "offline repair editable source");
		}
		for (var mod : journal.unownedMods) {
			retained.ifPresent(mod.objectHash, mod.size, "offline repair unowned mod");
		}
	}

	private static void validateActiveProjection(ClientStorage storage) throws IOException {
		if (Files.exists(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS))
			throw new IOException("Client active projection is not a directory");
	}

	private static ReferenceTotals measureReferences(ClientStorage storage, ExpectedSizes references, boolean requireRequiredReferences) throws IOException {
		long expectedBytes = 0;
		long validCount = 0;
		long validBytes = 0;
		long missingCount = 0;
		long invalidCount = 0;
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			Set<String> required = requireRequiredReferences ? references.required() : Set.of();
			for (var entry : references.sizes().entrySet()) {
				String hash = entry.getKey();
				long expectedSize = entry.getValue();
				if (expectedSize >= 0) expectedBytes = ObjectStoreMaintenance.addExact(expectedBytes, expectedSize, "referenced object bytes");
				Path object = storage.objectFile(hash);
				if (Files.isSymbolicLink(object) || !Files.exists(object, LinkOption.NOFOLLOW_LINKS)) {
					if (required.contains(hash)) throw new IOException("Required client object is missing: " + hash);
					missingCount = ObjectStoreMaintenance.addExact(missingCount, 1, "missing referenced object count");
					continue;
				}
				long size = expectedSize >= 0 ? expectedSize : Files.size(object);
				boolean valid = FileIntegrity.matchesNamed(object, size, hash, cache);
				if (!valid) {
					if (required.contains(hash)) throw new IOException("Required client object is corrupt: " + hash);
					invalidCount = ObjectStoreMaintenance.addExact(invalidCount, 1, "invalid referenced object count");
					continue;
				}
				validCount = ObjectStoreMaintenance.addExact(validCount, 1, "valid referenced object count");
				validBytes = ObjectStoreMaintenance.addExact(validBytes, Files.size(object), "valid referenced object bytes");
			}
		}
		return new ReferenceTotals(expectedBytes, validCount, validBytes, missingCount, invalidCount);
	}

	private static ObjectStoreMaintenance.FileTotals metadataTotals(ClientStorage storage) throws IOException {
		ObjectStoreMaintenance.FileTotals total = ObjectStoreMaintenance.fileTotals(regularFiles(storage.packsDirectory(), "client pack metadata"));
		for (Path file : List.of(storage.fileCacheFile(), storage.modCacheFile(), storage.platformCacheFile(), storage.stateFile(), storage.runtimeFile(), storage.clientConfigFile(),
				storage.modpackContentTempFile()))
			if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) total = total.plus(ObjectStoreMaintenance.fileTotals(List.of(FileTrees.requireRegularFile(file, "client metadata"))));
		return total;
	}

	private static List<Path> childDirectories(Path root, String description) throws IOException {
		if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return List.of();
		FileTrees.requireDirectory(root, description);
		try (Stream<Path> paths = Files.list(root)) {
			List<Path> result = new ArrayList<>();
			for (Path path : paths.toList()) {
				FileTrees.requireNoSymbolicLink(path, description);
				if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) result.add(path);
				else if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException(description + " contains an unsupported entry: " + path);
			}
			return result;
		}
	}

	private static List<Path> regularFiles(Path directory, String description) throws IOException {
		if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return List.of();
		FileTrees.requireDirectory(directory, description);
		try (Stream<Path> paths = Files.walk(directory)) {
			List<Path> result = new ArrayList<>();
			for (Path path : paths.filter(candidate -> !candidate.equals(directory)).toList()) {
				FileTrees.requireNoSymbolicLink(path, description);
				if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) result.add(path);
			}
			return List.copyOf(result);
		}
	}

	private static String requireModpackId(String value, String description) throws IOException {
		try {
			return ModpackId.requireValid(value);
		} catch (RuntimeException e) {
			throw new IOException("Invalid " + description + ": " + value, e);
		}
	}

	public static String normalizeHash(String sha1) {
		if (!HashUtils.isSha1(sha1)) throw new IllegalArgumentException("Invalid client object SHA-1");
		return HashUtils.normalizeSha1(sha1);
	}

	private record ReferenceTotals(long expectedBytes, long validCount, long validBytes, long missingCount, long invalidCount) {}

}
