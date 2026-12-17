package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The explicit local retention and rollback authority for pack generations. Durable records live under
 * {@code automodpack/client/generations/<modpackId>/} with the exact policy manifest, cumulative ownership ledger,
 * and content references, so reading or rolling back a generation never depends on the shared CAS policy object or a
 * lossy ledger replay. Pre-C8 mirrors seed their present generations once; later collects keep only what the active
 * {@link RetentionPolicy} selects. {@link PackMirror} remains the byte-exact server artifact replica.
 */
public final class ClientGenerationCatalog {
	private static final Logger LOGGER = LogManager.getLogger(ClientGenerationCatalog.class);
	private static final int SCHEMA_VERSION = 1;
	private static final String INITIALIZED_MARKER = ".initialized";
	private static final SeedProbe NO_SEED_PROBE = generation -> {};

	/** Test seam: runs after each seeded record is ensured, so a test can stop between records like a killed process. */
	@FunctionalInterface
	interface SeedProbe {
		void afterRecord(RetainedGeneration generation) throws IOException;
	}

	public enum LookupStatus {
		FOUND, NOT_RETAINED, UNREADABLE
	}

	public record GenerationLookup(LookupStatus status, RetainedGeneration generation, IOException failure) {
		public GenerationLookup {
			Objects.requireNonNull(status, "status");
			if (status == LookupStatus.FOUND && generation == null) {
				throw new IllegalArgumentException("A found lookup carries its retained generation");
			}
			if (status == LookupStatus.UNREADABLE && failure == null) {
				throw new IllegalArgumentException("An unreadable lookup carries its failure");
			}
		}

		public boolean found() {
			return status == LookupStatus.FOUND;
		}
	}

	/** One locally retained generation: everything needed to rebuild its document without the CAS policy object. */
	public record RetainedGeneration(
			String modpackId,
			String contentToken,
			String policySha1,
			Instant createdAt,
			GroupManifest manifest,
			OwnershipLedger ownershipLedger,
			List<ContentRef> contentRefs) {
		public RetainedGeneration {
			modpackId = ModpackId.requireValid(modpackId);
			if (!HashUtils.isCanonicalSha1(contentToken)) {
				throw new IllegalArgumentException("Retained generation content token is invalid");
			}
			if (!HashUtils.isCanonicalSha1(policySha1)) {
				throw new IllegalArgumentException("Retained generation policy hash is invalid");
			}
			Objects.requireNonNull(createdAt, "createdAt");
			Objects.requireNonNull(manifest, "manifest");
			Objects.requireNonNull(ownershipLedger, "ownershipLedger");
			contentRefs = List.copyOf(contentRefs == null ? List.of() : contentRefs);
		}

		public RetentionPolicy.GenerationKey key() {
			return new RetentionPolicy.GenerationKey(modpackId, contentToken, policySha1);
		}

		public PackDocument document(String waitingMusicSha1) {
			return new PackDocument(manifest, contentToken, policySha1, createdAt, ownershipLedger, waitingMusicSha1);
		}
	}

	public record PolicyResult(int retainedGenerations, int droppedGenerations) {
		public PolicyResult {
			if (retainedGenerations < 0 || droppedGenerations < 0) {
				throw new IllegalArgumentException("Retention policy result counts cannot be negative");
			}
		}
	}

	/** The lease and durable record produced for a fetched head; close after the mirror swap to hand pins to the receipt. */
	public static final class FetchedHeadPin implements AutoCloseable {
		private final ClientStorage storage;
		private final SharedObjectOwnership.Lease lease;
		private final PackDocument document;
		private boolean closed;

		private FetchedHeadPin(ClientStorage storage, SharedObjectOwnership.Lease lease, PackDocument document) {
			this.storage = storage;
			this.lease = lease;
			this.document = document;
		}

		public PackDocument document() {
			return document;
		}

		public String modpackId() {
			return document.manifest().modpackId();
		}

		@Override
		public void close() throws IOException {
			if (closed) return;
			try {
				ClientObjectStore.publishOwnership(storage);
			} catch (IOException publishFailure) {
				// Keep the lease open so the fetched policy stays pinned until a later publish succeeds.
				throw publishFailure;
			}
			closed = true;
			lease.close();
		}
	}

	private final ClientStorage storage;
	private final PackMirror mirror;
	private final SeedProbe seedProbe;

	public ClientGenerationCatalog(ClientStorage storage) {
		this(storage, NO_SEED_PROBE);
	}

	ClientGenerationCatalog(ClientStorage storage, SeedProbe seedProbe) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.seedProbe = Objects.requireNonNull(seedProbe, "seed probe");
		this.mirror = new PackMirror(this.storage);
	}

	/** Distinguishes a retained generation from one never retained and from a corrupt local record. */
	public GenerationLookup lookup(String modpackId, String contentToken) throws IOException {
		String normalizedPack = ModpackId.requireValid(modpackId);
		if (!HashUtils.isSha1(contentToken)) return new GenerationLookup(LookupStatus.NOT_RETAINED, null, null);
		String normalizedToken = HashUtils.normalizeSha1(contentToken);
		try {
			List<RetainedGeneration> records = generations(normalizedPack);
			RetainedGeneration match = null;
			for (RetainedGeneration record : records) {
				if (record.contentToken().equals(normalizedToken)) match = record;
			}
			return match == null ? new GenerationLookup(LookupStatus.NOT_RETAINED, null, null)
					: new GenerationLookup(LookupStatus.FOUND, match, null);
		} catch (IOException | RuntimeException unreadable) {
			IOException failure = unreadable instanceof IOException io ? io
					: new IOException("Client generation record is unreadable for " + normalizedPack, unreadable);
			return new GenerationLookup(LookupStatus.UNREADABLE, null, failure);
		}
	}

	/** Exact lookup used by journal entries, where a policy-only republish keeps the content token and changes the policy. */
	public GenerationLookup lookupPolicy(String modpackId, String contentToken, String policySha1) throws IOException {
		String normalizedPack = ModpackId.requireValid(modpackId);
		if (!HashUtils.isSha1(contentToken) || !HashUtils.isSha1(policySha1)) {
			return new GenerationLookup(LookupStatus.NOT_RETAINED, null, null);
		}
		String normalizedToken = HashUtils.normalizeSha1(contentToken);
		String normalizedPolicy = HashUtils.normalizeSha1(policySha1);
		try {
			// Records are named by policy hash, so one read answers; history asks once per journal entry.
			seedIfNeeded(normalizedPack);
			Path directory = storage.generationPackDirectory(normalizedPack);
			if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
				return new GenerationLookup(LookupStatus.NOT_RETAINED, null, null);
			}
			FileTrees.requireDirectory(directory, "client generation catalog");
			Path file = storage.generationRecordFile(normalizedPack, normalizedPolicy);
			if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
				return new GenerationLookup(LookupStatus.NOT_RETAINED, null, null);
			}
			RetainedGeneration record;
			try {
				record = readRecord(normalizedPack, file);
			} catch (NoSuchFileException retired) {
				return new GenerationLookup(LookupStatus.NOT_RETAINED, null, null);
			}
			return record.contentToken().equals(normalizedToken)
					? new GenerationLookup(LookupStatus.FOUND, record, null)
					: new GenerationLookup(LookupStatus.NOT_RETAINED, null, null);
		} catch (IOException | RuntimeException unreadable) {
			IOException failure = unreadable instanceof IOException io ? io
					: new IOException("Client generation record is unreadable for " + normalizedPack, unreadable);
			return new GenerationLookup(LookupStatus.UNREADABLE, null, failure);
		}
	}

	/** Every retained generation of one pack, oldest first; seeds a pre-C8 mirror on first access under the mutation lock. */
	public List<RetainedGeneration> generations(String modpackId) throws IOException {
		String normalizedPack = ModpackId.requireValid(modpackId);
		seedIfNeeded(normalizedPack);
		return retainedGenerations(normalizedPack);
	}

	private void seedIfNeeded(String modpackId) throws IOException {
		if (isInitialized(modpackId)) return;
		ClientStorageMutation.run(storage, () -> {
			ensureInitialized(modpackId);
			return null;
		});
	}

	/** Read-only generation listing for lock-free reference scans; never seeds or mutates the catalog. */
	List<RetainedGeneration> retainedGenerations(String modpackId) throws IOException {
		String normalizedPack = ModpackId.requireValid(modpackId);
		Path directory = storage.generationPackDirectory(normalizedPack);
		if (!hasMarker(directory) && !hasRecordFiles(directory)) return List.of();
		return sortedOldestToNewest(normalizedPack, loadRecords(normalizedPack));
	}

	/** Everything one pack's retained records claim for collection: their policy objects and their content references. */
	record PackClaims(List<String> recordNames, Set<String> policySha1s, Set<ContentRef> contentRefs) {}

	/**
	 * What one pack's retained records claim, read without building or validating their manifests and ledgers; every
	 * reader that uses a record as a document still validates it. Every client start and every commit publishes these
	 * claims, and re-reading every record there cost about 150 ms per update at 20 retained generations of an 1800-file
	 * pack (perf harness, 2026-12-16). A record is named by its policy hash and holds exactly that policy's claims, so the
	 * union is memoized on the storage by the set of record names.
	 */
	PackClaims retainedClaims(String modpackId) throws IOException {
		String normalizedPack = ModpackId.requireValid(modpackId);
		Path directory = storage.generationPackDirectory(normalizedPack);
		if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
			storage.retainedClaims.remove(normalizedPack);
			return new PackClaims(List.of(), Set.of(), Set.of());
		}
		FileTrees.requireDirectory(directory, "client generation catalog");
		List<String> names;
		try (Stream<Path> paths = Files.list(directory)) {
			names = paths.map(path -> path.getFileName().toString())
					.filter(name -> name.endsWith(".json"))
					.sorted()
					.toList();
		}
		PackClaims memo = storage.retainedClaims.get(normalizedPack);
		if (memo != null && memo.recordNames().equals(names)) return memo;
		Set<String> policies = new TreeSet<>();
		Set<ContentRef> refs = new HashSet<>();
		List<String> read = new ArrayList<>(names.size());
		for (String name : names) {
			try {
				RecordClaims record = readClaims(normalizedPack, directory.resolve(name));
				policies.add(record.policySha1());
				refs.addAll(record.contentRefs());
				read.add(name);
			} catch (NoSuchFileException gone) {
				// A concurrent retention pass removed this record before it was read.
			}
		}
		PackClaims claims = new PackClaims(List.copyOf(read), Set.copyOf(policies), Set.copyOf(refs));
		storage.retainedClaims.put(normalizedPack, claims);
		return claims;
	}

	private record RecordClaims(String policySha1, List<ContentRef> contentRefs) {}

	private static RecordClaims readClaims(String modpackId, Path file) throws IOException {
		if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Client generation record is not a regular file: " + file);
		}
		ClientStorageJsons.RetainedGenerationClaimFields fields;
		try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
			fields = ConfigTools.COMPACT.fromJson(reader, ClientStorageJsons.RetainedGenerationClaimFields.class);
		} catch (RuntimeException invalid) {
			throw new IOException("Client generation record is unreadable: " + file, invalid);
		}
		if (fields == null || fields.schemaVersion != SCHEMA_VERSION) {
			throw new IOException("Client generation record has an unsupported schema: " + file);
		}
		if (!modpackId.equals(fields.modpackId)) {
			throw new IOException("Client generation record names another pack: " + file);
		}
		if (!HashUtils.isCanonicalSha1(fields.policySha1)
				|| !file.getFileName().toString().equals(fields.policySha1 + ".json")) {
			throw new IOException("Client generation record identity is invalid: " + file);
		}
		return new RecordClaims(fields.policySha1, contentRefs(fields.contentRefs, file));
	}

	private boolean isInitialized(String modpackId) {
		return hasMarker(storage.generationPackDirectory(modpackId));
	}

	/** Records one exact generation locally when it is fetched, installed, or committed. */
	public void record(PackDocument document) throws IOException {
		Objects.requireNonNull(document, "document");
		RetainedGeneration generation = fromDocument(document);
		ClientStorageMutation.run(storage, () -> {
			ensureInitialized(generation.modpackId());
			writeRecord(generation);
			return null;
		});
	}

	/** Records the exact head document a fetch just serviced. */
	public void record(GenerationJsons.HeadDocumentFields head) throws IOException {
		Objects.requireNonNull(head, "head");
		try {
			record(PackDocument.fromFields(head));
		} catch (RuntimeException invalid) {
			throw new IOException("Fetched head document cannot be retained", invalid);
		}
	}

	/**
	 * Pins a newly fetched head before its policy bytes enter the CAS and before the mirror swaps. The lease covers the
	 * policy object and any already stored waiting track; close the returned pin after the journal mirror swap so the
	 * published ownership receipt takes over from the lease without a collection window in between.
	 */
	public FetchedHeadPin pinFetchedHead(GenerationJsons.HeadDocumentFields head) throws IOException {
		Objects.requireNonNull(head, "head");
		PackDocument document;
		try {
			document = PackDocument.fromFields(head);
		} catch (RuntimeException invalid) {
			throw new IOException("Fetched head document cannot be pinned", invalid);
		}
		String policySha1 = document.policySha1();
		Set<String> pins = new TreeSet<>();
		pins.add(policySha1);
		if (HashUtils.isSha1(head.waitingMusicSha1)) {
			String waiting = HashUtils.normalizeSha1(head.waitingMusicSha1);
			if (Files.isRegularFile(storage.objectFile(waiting), LinkOption.NOFOLLOW_LINKS)) pins.add(waiting);
		}
		SharedObjectOwnership.Lease lease = SharedObjectOwnership.acquireLease(storage.dataLocation(), pins);
		try {
			return ClientStorageMutation.run(storage, () -> {
				byte[] policyBytes = ConfigTools.GSON.toJson(head.policy).getBytes(StandardCharsets.UTF_8);
				ClientObjectStore.storeObject(storage, policySha1, policyBytes);
				RetainedGeneration generation = fromDocument(document);
				ensureInitialized(generation.modpackId());
				writeRecord(generation);
				return new FetchedHeadPin(storage, lease, document);
			});
		} catch (IOException | RuntimeException failure) {
			try {
				lease.close();
			} catch (IOException closeFailure) {
				failure.addSuppressed(closeFailure);
			}
			if (failure instanceof IOException io) throw io;
			throw new IOException("Cannot pin fetched head generation", failure);
		}
	}

	/** Applies one retention policy to the durable catalog, dropping records outside the selected window. */
	public PolicyResult applyPolicy(RetentionPolicy policy) throws IOException {
		Objects.requireNonNull(policy, "policy");
		return ClientStorageMutation.run(storage, () -> applyPolicyLocked(policy));
	}

	private PolicyResult applyPolicyLocked(RetentionPolicy policy) throws IOException {
		requireMutationLock();
		ActiveState active = storage.activeState();
		Set<String> packs = new TreeSet<>(allPackIds());
		packs.addAll(mirror.mirroredPackIds());
		if (active != null && ModpackId.isValid(active.modpackId())) packs.add(active.modpackId());
		Map<String, Set<String>> timelineTokens = StateHistory.referencedGenerationTokens(storage);
		int retainedCount = 0;
		int droppedCount = 0;
		for (String modpackId : packs) {
			ensureInitialized(modpackId);
			ensureActiveRecord(active, modpackId);
			List<RetainedGeneration> records = sortedOldestToNewest(modpackId, loadRecords(modpackId));
			if (records.isEmpty()) continue;
			String activePack = active != null && modpackId.equals(active.modpackId()) ? modpackId : null;
			String activeToken = activePack == null ? null : active.contentToken();
			String activePolicy = null;
			if (activePack != null && HashUtils.isSha1(active.manifestSha1())) {
				activePolicy = HashUtils.normalizeSha1(active.manifestSha1());
			}
			List<RetainedGeneration> kept = policy.select(
					activePack, activeToken, activePolicy, timelineTokens.getOrDefault(modpackId, Set.of()), records,
					RetainedGeneration::key);
			Set<String> keptPolicies = new HashSet<>();
			for (RetainedGeneration generation : kept) keptPolicies.add(generation.policySha1());
			boolean changed = false;
			for (RetainedGeneration generation : records) {
				if (keptPolicies.contains(generation.policySha1())) continue;
				Path file = storage.generationRecordFile(modpackId, generation.policySha1());
				if (Files.deleteIfExists(file)) {
					droppedCount++;
					changed = true;
				}
			}
			retainedCount += kept.size();
			if (changed) forceDirectoryIfPresent(storage.generationPackDirectory(modpackId));
		}
		return new PolicyResult(retainedCount, droppedCount);
	}

	/** Forgets every local generation record of one pack with its mirror. */
	public void forgetPack(String modpackId) throws IOException {
		String normalizedPack = ModpackId.requireValid(modpackId);
		ClientStorageMutation.run(storage, () -> {
			Path directory = storage.generationPackDirectory(normalizedPack);
			if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) FileTrees.delete(directory);
			return null;
		});
	}

	/** Whether any mirror, catalog directory, or active pointer names a pack the retention policy must consider. */
	boolean hasAnyPacks() throws IOException {
		if (!allPackIds().isEmpty()) return true;
		if (!mirror.mirroredPackIds().isEmpty()) return true;
		ActivePointerView active = storage.activePointer();
		return active != null && ModpackId.isValid(active.modpackId());
	}

	/** Seeds every pre-C8 mirror once under the caller's mutation lock, so later reads never mutate the catalog. */
	public void initializeExisting() throws IOException {
		ClientStorageMutation.run(storage, () -> {
			Set<String> packs = new TreeSet<>(mirror.mirroredPackIds());
			packs.addAll(allPackIds());
			ActivePointerView active = storage.activePointer();
			if (active != null && ModpackId.isValid(active.modpackId())) packs.add(active.modpackId());
			for (String modpackId : packs) ensureInitialized(modpackId);
			return null;
		});
	}

	private void ensureInitialized(String modpackId) throws IOException {
		requireMutationLock();
		Path directory = storage.generationPackDirectory(modpackId);
		if (hasMarker(directory)) return;
		seedExisting(modpackId);
	}

	private void requireMutationLock() {
		if (!ClientStorageMutation.holdsMutationLock(storage)) {
			throw new IllegalStateException("Client generation catalog mutation requires the mutation lock");
		}
	}

	/** Every pack with a generation catalog directory. */
	public List<String> allPackIds() throws IOException {
		Path root = storage.generationsDirectory();
		if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return List.of();
		FileTrees.requireDirectory(root, "client generation catalog");
		try (Stream<Path> paths = Files.list(root)) {
			List<String> ids = new ArrayList<>();
			for (Path path : paths.sorted().toList()) {
				FileTrees.requireNoSymbolicLink(path, "client generation catalog");
				if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
					throw new IOException("Client generation catalog contains an unsupported entry: " + path);
				}
				ids.add(ModpackId.requireValid(path.getFileName().toString()));
			}
			return List.copyOf(ids);
		}
	}

	private void ensureActiveRecord(ActiveState active, String modpackId) throws IOException {
		if (active == null || !modpackId.equals(active.modpackId()) || active.manifest() == null
				|| !HashUtils.isSha1(active.manifestSha1()) || !HashUtils.isSha1(active.contentToken())) {
			return;
		}
		String policySha1 = HashUtils.normalizeSha1(active.manifestSha1());
		Path file = storage.generationRecordFile(modpackId, policySha1);
		if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
		Instant createdAt = activeCreatedAt(active, policySha1);
		PackDocument document = new PackDocument(
				active.manifest(), HashUtils.normalizeSha1(active.contentToken()), policySha1, createdAt,
				active.ownershipLedger(), mirror.advertisedTrack(modpackId, active.contentToken(), policySha1));
		writeRecord(fromDocument(document));
	}

	private Instant activeCreatedAt(ActiveState active, String policySha1) throws IOException {
		if (!active.createdAt().isBlank()) {
			try {
				return Instant.parse(active.createdAt());
			} catch (DateTimeParseException ignored) {
				throw new IOException("Client active state has an invalid creation timestamp");
			}
		}
		for (JournalEntry entry : mirror.journalEntries(active.modpackId())) {
			if (entry.policySha1().equals(policySha1)) return entry.createdAt();
		}
		GenerationJsons.HeadDocumentFields head = mirror.headDocument(active.modpackId());
		if (head != null && head.createdAt != null && !head.createdAt.isBlank()) {
			try {
				return Instant.parse(head.createdAt);
			} catch (DateTimeParseException ignored) {
				// Fall back to the epoch below.
			}
		}
		return Instant.EPOCH;
	}

	private void seedExisting(String modpackId) throws IOException {
		requireMutationLock();
		Path directory = storage.generationPackDirectory(modpackId);
		boolean directoryExists = Files.exists(directory, LinkOption.NOFOLLOW_LINKS);
		if (directoryExists) FileTrees.requireDirectory(directory, "client generation catalog");
		ActiveState active = storage.activeState();
		List<JournalEntry> entries = mirror.journalEntries(modpackId);
		GenerationJsons.HeadDocumentFields head = mirror.headDocumentForCollection(modpackId);
		boolean hadSource = !entries.isEmpty() || head != null
				|| (active != null && modpackId.equals(active.modpackId()));
		Map<String, RetainedGeneration> seeded = new TreeMap<>();
		if (active != null && modpackId.equals(active.modpackId()) && active.manifest() != null
				&& HashUtils.isSha1(active.manifestSha1()) && HashUtils.isSha1(active.contentToken())) {
			String policySha1 = HashUtils.normalizeSha1(active.manifestSha1());
			try {
				seeded.put(
						policySha1,
						fromDocument(
								new PackDocument(
										active.manifest(), HashUtils.normalizeSha1(active.contentToken()), policySha1,
										activeCreatedAt(active, policySha1), active.ownershipLedger(), "")));
			} catch (RuntimeException | IOException invalid) {
				// An unusable active generation is left to its own readers; seeding other witnessed generations still helps.
			}
		}
		if (head != null) {
			try {
				PackDocument document = PackDocument.fromFields(head);
				if (modpackId.equals(document.manifest().modpackId())) {
					seeded.putIfAbsent(document.policySha1(), fromDocument(document));
				}
			} catch (RuntimeException ignored) {
				// An incomplete head is not a generation record.
			}
		}
		OwnershipLedger ledger = OwnershipLedger.empty(modpackId);
		for (JournalEntry entry : entries) {
			RetainedGeneration existing = seeded.get(entry.policySha1());
			if (existing != null) {
				ledger = existing.ownershipLedger();
				continue;
			}
			GroupManifest manifest;
			try {
				manifest = PolicyCatalog.read(storage, entry.policySha1());
			} catch (IOException | RuntimeException unavailable) {
				continue;
			}
			if (!modpackId.equals(manifest.modpackId())) continue;
			if (!ContentTree.fromManifest(manifest).token().equals(entry.contentToken())) continue;
			ledger = OwnershipLedger.materialize(ledger, manifest);
			seeded.put(
					entry.policySha1(),
					new RetainedGeneration(
							modpackId, entry.contentToken(), entry.policySha1(), entry.createdAt(), manifest, ledger,
							contentRefs(manifest)));
		}
		if (seeded.isEmpty()) {
			if (hadSource || directoryExists) markInitialized(directory);
			return;
		}
		for (RetainedGeneration generation : seeded.values()) {
			writeRecordIfAbsent(generation);
			seedProbe.afterRecord(generation);
		}
		markInitialized(directory);
	}

	private List<RetainedGeneration> loadRecords(String modpackId) throws IOException {
		Path directory = storage.generationPackDirectory(modpackId);
		if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return List.of();
		FileTrees.requireDirectory(directory, "client generation catalog");
		List<RetainedGeneration> records = new ArrayList<>();
		try (Stream<Path> paths = Files.list(directory)) {
			for (Path file : paths.sorted().toList()) {
				String name = file.getFileName().toString();
				if (!name.endsWith(".json")) continue;
				try {
					records.add(readRecord(modpackId, file));
				} catch (NoSuchFileException gone) {
					// A concurrent retention pass removed this record before it was read.
				}
			}
		}
		return records;
	}

	private RetainedGeneration readRecord(String modpackId, Path file) throws IOException {
		if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Client generation record is not a regular file: " + file);
		}
		ClientStorageJsons.RetainedGenerationFields fields;
		try {
			String json = Files.readString(file, StandardCharsets.UTF_8);
			fields = ConfigTools.COMPACT.fromJson(json, ClientStorageJsons.RetainedGenerationFields.class);
		} catch (RuntimeException invalid) {
			throw new IOException("Client generation record is unreadable: " + file, invalid);
		}
		if (fields == null || fields.schemaVersion != SCHEMA_VERSION) {
			throw new IOException("Client generation record has an unsupported schema: " + file);
		}
		try {
			String recordedPack = ModpackId.requireValid(fields.modpackId);
			if (!recordedPack.equals(modpackId)) {
				throw new IOException("Client generation record names another pack: " + file);
			}
			if (!HashUtils.isCanonicalSha1(fields.contentToken) || !HashUtils.isCanonicalSha1(fields.policySha1)) {
				throw new IOException("Client generation record identity is invalid: " + file);
			}
			String expectedName = fields.policySha1 + ".json";
			if (!file.getFileName().toString().equals(expectedName)) {
				throw new IOException("Client generation record filename does not match its policy hash: " + file);
			}
			Instant createdAt;
			try {
				createdAt = Instant.parse(fields.createdAt);
			} catch (DateTimeParseException | NullPointerException invalid) {
				throw new IOException("Client generation record timestamp is invalid: " + file, invalid);
			}
			if (fields.manifest == null || fields.ownershipLedger == null) {
				throw new IOException("Client generation record is incomplete: " + file);
			}
			GroupManifest manifest = GroupManifestValidator.validate(fields.manifest);
			OwnershipLedger ledger = OwnershipLedger.fromFields(fields.ownershipLedger);
			ContentTree tree = ContentTree.fromManifest(manifest);
			if (!recordedPack.equals(manifest.modpackId()) || !recordedPack.equals(ledger.modpackId())) {
				throw new IOException("Client generation record embeds another pack: " + file);
			}
			if (!tree.token().equals(fields.contentToken)) {
				throw new IOException("Client generation record content token does not match its manifest: " + file);
			}
			List<ContentRef> refs = contentRefs(fields.contentRefs, file);
			if (!new TreeSet<>(refs).equals(new TreeSet<>(allRefs(tree)))) {
				throw new IOException("Client generation record content references do not match its manifest: " + file);
			}
			return new RetainedGeneration(
					recordedPack, fields.contentToken, fields.policySha1, createdAt, manifest, ledger, refs);
		} catch (IOException invalid) {
			throw invalid;
		} catch (RuntimeException invalid) {
			throw new IOException("Client generation record is invalid: " + file, invalid);
		}
	}

	private void writeRecordIfAbsent(RetainedGeneration generation) throws IOException {
		Path file = storage.generationRecordFile(generation.modpackId(), generation.policySha1());
		if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return;
		writeRecord(generation);
	}

	private void writeRecord(RetainedGeneration generation) throws IOException {
		requireMutationLock();
		Path file = storage.generationRecordFile(generation.modpackId(), generation.policySha1());
		ClientStorageJsons.RetainedGenerationFields fields = toFields(generation);
		byte[] bytes = ConfigTools.COMPACT.toJson(fields).getBytes(StandardCharsets.UTF_8);
		if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) == bytes.length
				&& Arrays.equals(Files.readAllBytes(file), bytes)) {
			return;
		}
		FileTrees.createManagedDirectory(file.getParent(), "client generation catalog");
		DurableFiles.writeAtomic(file, bytes);
	}

	private static ClientStorageJsons.RetainedGenerationFields toFields(RetainedGeneration generation) {
		ClientStorageJsons.RetainedGenerationFields fields = new ClientStorageJsons.RetainedGenerationFields();
		fields.schemaVersion = SCHEMA_VERSION;
		fields.modpackId = generation.modpackId();
		fields.contentToken = generation.contentToken();
		fields.policySha1 = generation.policySha1();
		fields.createdAt = generation.createdAt().toString();
		fields.manifest = generation.manifest().toFields();
		fields.ownershipLedger = generation.ownershipLedger().toFields();
		List<GenerationJsons.OwnershipLedgerFields.ContentFields> refs = new ArrayList<>();
		TreeSet<ContentRef> unique = new TreeSet<>(generation.contentRefs());
		for (ContentRef ref : unique) {
			refs.add(new GenerationJsons.OwnershipLedgerFields.ContentFields(ref.sha1(), ref.size()));
		}
		fields.contentRefs = refs;
		return fields;
	}

	private static RetainedGeneration fromDocument(PackDocument document) {
		return new RetainedGeneration(
				document.manifest().modpackId(), document.contentToken(), document.policySha1(), document.createdAt(),
				document.manifest(), document.ownershipLedger(), contentRefs(document.manifest()));
	}

	private static List<ContentRef> contentRefs(GroupManifest manifest) {
		TreeSet<ContentRef> refs = new TreeSet<>();
		ContentTree tree = ContentTree.fromManifest(manifest);
		for (NavigableSet<ContentRef> variants : tree.files().values()) refs.addAll(variants);
		return List.copyOf(refs);
	}

	private static List<ContentRef> allRefs(ContentTree tree) {
		TreeSet<ContentRef> refs = new TreeSet<>();
		for (NavigableSet<ContentRef> variants : tree.files().values()) refs.addAll(variants);
		return List.copyOf(refs);
	}

	private static List<ContentRef> contentRefs(
			List<GenerationJsons.OwnershipLedgerFields.ContentFields> fields,
			Path file) throws IOException {
		if (fields == null) throw new IOException("Client generation record content references are missing: " + file);
		List<ContentRef> refs = new ArrayList<>(fields.size());
		for (GenerationJsons.OwnershipLedgerFields.ContentFields field : fields) {
			if (field == null || !HashUtils.isCanonicalSha1(field.sha1) || field.size < 0) {
				throw new IOException("Client generation record content reference is invalid: " + file);
			}
			refs.add(new ContentRef(field.sha1, field.size));
		}
		return List.copyOf(refs);
	}

	private List<RetainedGeneration> sortedOldestToNewest(String modpackId, List<RetainedGeneration> records)
			throws IOException {
		if (records.size() < 2) return List.copyOf(records);
		Map<String, Integer> journalOrder = new HashMap<>();
		int index = 0;
		for (JournalEntry entry : mirror.journalEntries(modpackId)) journalOrder.put(entry.policySha1(), index++);
		List<RetainedGeneration> sorted = new ArrayList<>(records);
		boolean allInJournal = records.stream().allMatch(record -> journalOrder.containsKey(record.policySha1()));
		if (allInJournal) {
			sorted.sort(Comparator.comparingInt(record -> journalOrder.get(record.policySha1())));
		} else {
			sorted.sort(Comparator.comparing(RetainedGeneration::createdAt).thenComparingInt(record -> {
				Integer order = journalOrder.get(record.policySha1());
				return order == null ? Integer.MAX_VALUE : order;
			}).thenComparing(RetainedGeneration::policySha1));
		}
		return List.copyOf(sorted);
	}

	private static boolean hasMarker(Path directory) {
		Path marker = directory.resolve(INITIALIZED_MARKER);
		return Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS);
	}

	private static void markInitialized(Path directory) throws IOException {
		Path marker = directory.resolve(INITIALIZED_MARKER);
		if (Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return;
		FileTrees.createManagedDirectory(directory, "client generation catalog");
		DurableFiles.writeAtomic(marker, new byte[0]);
	}

	private static boolean hasRecordFiles(Path directory) throws IOException {
		if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return false;
		FileTrees.requireDirectory(directory, "client generation catalog");
		try (Stream<Path> paths = Files.list(directory)) {
			return paths.anyMatch(path -> path.getFileName().toString().endsWith(".json"));
		}
	}

	private static void forceDirectoryIfPresent(Path directory) {
		try {
			if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) FileTrees.forceDirectory(directory);
		} catch (RuntimeException logged) {
			LOGGER.warn("Could not force client generation catalog directory {}", directory, logged);
		}
	}
}
