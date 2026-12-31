package pl.skidam.automodpack_core.modpack.generation;

import static pl.skidam.automodpack_core.storage.StoragePaths.SERVER_GENERATION_LOCK_FILE;
import static pl.skidam.automodpack_core.storage.StoragePaths.SERVER_JOURNAL_FILE;
import static pl.skidam.automodpack_core.storage.StoragePaths.SERVER_PROJECTION_FILE;
import static pl.skidam.automodpack_core.storage.StoragePaths.WAITING_MUSIC_MAX_BYTES;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileLocks;
import pl.skidam.automodpack_core.fs.Sha512Cache;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.candidate.ServerObjectStore;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.LegacyPolicyMigration;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance;
import pl.skidam.automodpack_core.storage.RetentionPolicy;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The server-side modpack state: a content-addressed object store plus an append-only journal of
 * content changes. The journal is the only truth; the projection document is a rebuilt view.
 */
public final class GenerationStore {
	private static final Logger LOGGER = LogManager.getLogger(GenerationStore.class);

	private static final String OWNERSHIP_COMPONENT = "server";
	private static final String PROJECTION_DESCRIPTION = "Server generation projection";
	private static final ConcurrentHashMap<Path, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();

	private final Path root;
	private final Path journalFile;
	private final Path projectionFile;
	private final Path lockFile;
	private final Durable.Rebuildable<GenerationJsons.HeadDocumentFields> rebuildableProjection;
	private final ServerObjectStore objectStore;
	private final Path objectsDirectory;
	private final Path waitingMusicSource;
	private final DataRootResolver.Location dataLocation;
	private final Path clockAnchor;
	/** How much history stays restorable; a null policy keeps every version. */
	private final Supplier<RetentionPolicy> retention;

	private Journal journal;
	private Current current;
	private boolean projectionMigrated;
	/** The stamps the loaded view was built from, so an append or projection rewrite by another writer invalidates the cached head. */
	private Stamp journalStamp = Stamp.NONE;
	private Stamp projectionStamp = Stamp.NONE;
	private final PolicyCache policyCache = new PolicyCache();

	public GenerationStore(Path root, Path objectsDirectory) {
		this(root, objectsDirectory,
				new DataRootResolver.Location(
						objectsDirectory.getParent(), legacyOwnerId(objectsDirectory), objectsDirectory.getParent()),
				null);
	}

	/** A store that keeps every version until an explicit collect. */
	public GenerationStore(Path root, Path objectsDirectory, DataRootResolver.Location dataLocation,
			Path waitingMusicSource) {
		this(root, objectsDirectory, dataLocation, waitingMusicSource, () -> null);
	}

	/** The production shape: {@code dataLocation} names this instance as the owner of the objects its generations pin. */
	public GenerationStore(Path root, Path objectsDirectory, DataRootResolver.Location dataLocation,
			Path waitingMusicSource, Supplier<RetentionPolicy> retention) {
		this.retention = Objects.requireNonNull(retention, "retention");
		this.root = root.toAbsolutePath().normalize();
		this.journalFile = this.root.resolve(SERVER_JOURNAL_FILE.getFileName().toString());
		this.projectionFile = this.root.resolve(SERVER_PROJECTION_FILE.getFileName().toString());
		this.lockFile = this.root.resolve(SERVER_GENERATION_LOCK_FILE.getFileName().toString());
		// The store lock already serializes every projection write and the locked repair path, so the documents only
		// declare its path and every caller uses the unlocked operations symmetric with that lock.
		Durable.Options projectionOptions = Durable.Options.compact().withLockPath(lockFile);
		this.rebuildableProjection = Durable.rebuildable(
				projectionFile, GenerationJsons.HeadDocumentFields.class, PROJECTION_DESCRIPTION,
				GenerationStore::complete, projectionOptions);
		this.objectsDirectory = objectsDirectory.toAbsolutePath().normalize();
		this.waitingMusicSource = waitingMusicSource == null ? null : waitingMusicSource.toAbsolutePath().normalize();
		this.dataLocation = Objects.requireNonNull(dataLocation, "data location");
		this.objectStore = new ServerObjectStore(
				this.objectsDirectory, this.root.resolve("staging"), this::openSha512CacheOrNull);
		this.clockAnchor = this.dataLocation.layout().fileCacheFile();
	}

	public Path objectRoot() {
		return objectsDirectory;
	}

	public Optional<Current> loadCurrent() throws IOException {
		return reading(this::peek);
	}

	/** {@link #loadCurrent} that also pins the objects of every retained version, for a host that serves a generation it did not publish this run. */
	public Optional<Current> loadPinned() throws IOException {
		return locked(() -> {
			Optional<Current> head = head();
			if (head.isPresent()) publishReceipt(reachable(head.get(), retention.get()));
			return head;
		});
	}

	/**
	 * A read's cold load, which writes nothing: a torn journal tail is ignored and a stale projection is rebuilt in
	 * memory only. State that needs repair (unusable content, an unreadable projection) is loaded again under the
	 * store's lock, where the repair cannot cut another process's append.
	 */
	private Optional<Current> peek() throws IOException {
		FileCache.FileFingerprint observedJournal = regularFingerprintOrNull(journalFile);
		FileCache.FileFingerprint observedProjection = regularFingerprintOrNull(projectionFile);
		if (current != null && journalStamp.matches(observedJournal) && projectionStamp.matches(observedProjection)) {
			return Optional.of(current);
		}
		if (current != null) {
			// Another process appended to the journal or rewrote the projection under this view; read it again.
			current = null;
			journal = null;
		}
		try {
			journal = Journal.openWithoutRepair(journalFile);
			if (journal.isEmpty()) {
				// The stamps are the ones taken before the read: a write that lands during it must invalidate this view again.
				recordStamps(observedJournal, observedProjection);
				return Optional.empty();
			}
			Current projected = loadFromProjection(false);
			current = projected != null ? projected : rebuild(storedWaitingMusicObject());
			recordStamps(observedJournal, observedProjection);
			return Optional.of(current);
		} catch (IOException needsRepair) {
			return locked(this::head);
		}
	}

	/** The cold load of a locked write path, repairing a torn tail, keeping the intact prefix of a corrupt journal, and rewriting a stale projection. */
	private Optional<Current> head() throws IOException {
		if (current != null) return Optional.of(current);
		FileCache.FileFingerprint observedProjection = regularFingerprintOrNull(projectionFile);
		journal = Journal.open(journalFile);
		recordStamps(regularFingerprintOrNull(journalFile), observedProjection);
		if (journal.isEmpty()) return Optional.empty();
		current = loadCurrentSetAsideOnFailure();
		return Optional.ofNullable(current);
	}

	/**
	 * The current generation from the projection view, or rebuilt from the journal. Projection write trouble
	 * propagates: the journal stays the truth. Unusable journal content (replay that cannot be folded, a missing
	 * policy object after a torn publish) is archived aside so the next publish recreates the store from the server
	 * files. Unchanged content keeps its content token, so clients never re-download for that heal.
	 */
	private Current loadCurrentSetAsideOnFailure() throws IOException {
		Current projected = loadFromProjection(true);
		if (projected != null) return projected;
		try {
			Current rebuilt = rebuild(publishWaitingMusicObject(null));
			writeProjection(rebuilt);
			return rebuilt;
		} catch (Journal.UnusableContentException e) {
			archiveUnusableState(e);
			return null;
		}
	}

	private Current rebuild(String waitingMusicSha1) throws IOException {
		JournalEntry head = journal.head();
		return new Current(
				head.seq(), head.contentToken(), head.policySha1(), head.createdAt(), verifiedPolicy(head),
				replayLedger(head.seq()), journal.treeAt(head.seq()), waitingMusicSha1);
	}

	/** Archives generation state that cannot be loaded, preserving the evidence next to where it lived. */
	private void archiveUnusableState(Exception cause) throws IOException {
		LOGGER.error(
				"The modpack generation state in {} is unusable ({}); it was archived aside and the next publish recreates it from the server files as a fresh generation."
						+ " Clients keep their content, only the generation history restarts.",
				root, cause, cause);
		DurableFiles.setAside(journalFile, "Server generation journal", cause);
		DurableFiles.setAside(projectionFile, PROJECTION_DESCRIPTION, cause);
		policyCache.clear();
		current = null;
		journal = Journal.open(journalFile);
		recordStamps(regularFingerprintOrNull(journalFile), regularFingerprintOrNull(projectionFile));
	}

	/**
	 * Rebuilds the current state from the projection view when it still matches the journal head:
	 * the view carries the folded ledger, so the common boot never replays the journal. A stale
	 * view is the normal cache miss and reads as absent; unreadable content is set aside with a
	 * loud log before the rebuild below recreates the projection.
	 */
	private Current loadFromProjection(boolean repairing) throws IOException {
		if (!projectionMigrated) {
			projectionMigrated = true;
			// The projection is the served head document, so this convergence also updates what clients fetch.
			LegacyPolicyMigration.migrateProjection(projectionFile);
		}
		FileCache.FileFingerprint projectionFingerprint = fingerprintOrNull(projectionFile);
		// A cold read refuses unusable bytes without moving them and escalates to the locked repair below; the repair
		// path sets the same projection aside as evidence and rebuilds it from the journal.
		GenerationJsons.HeadDocumentFields fields = (repairing ? rebuildableProjection.readUnlocked()
				: rebuildableProjection.readUnlockedStrict()).orElse(null);
		if (fields == null) return null;
		JournalEntry head = journal.head();
		if (fields.journalHead != head.seq() || !fields.contentToken.equals(head.contentToken())
				|| !fields.policySha1.equals(head.policySha1())) {
			return null;
		}
		GroupManifest manifest;
		try {
			manifest = policyCache.get(projectionFile, fields.policySha1, projectionFingerprint);
			if (manifest == null) {
				manifest = GroupManifestValidator.validate(fields.policy);
				long validatedAt = FileCache.clockStamp(clockAnchor);
				policyCache.put(projectionFile, fields.policySha1, projectionFingerprint, validatedAt, manifest);
			}
		} catch (RuntimeException e) {
			LOGGER.warn("The projection's policy document is invalid; rebuilding the projection from the journal", e);
			return null;
		}
		ContentTree tree = ContentTree.fromManifest(manifest);
		if (!tree.token().equals(head.contentToken())) return null;
		String waitingMusicSha1 = fields.waitingMusicSha1 == null ? "" : fields.waitingMusicSha1;
		Current loaded = new Current(
				head.seq(), head.contentToken(), head.policySha1(), head.createdAt(), manifest,
				OwnershipLedger.fromFields(fields.ownershipLedger), tree, waitingMusicSha1);
		if (!HeadSha512.hasCompleteMap(fields)) {
			if (!repairing) throw new IOException("Projection is missing its sha512 map");
			// Upgrade an older projection in place with the same sequence number; no new generation is published.
			writeProjection(loaded);
		}
		return loaded;
	}

	/**
	 * Publishes one candidate: promotes its objects, stores its policy document, and appends a journal entry. A
	 * metadata-only policy change lands as an empty-changes entry - the journal is the only truth, so the new policy
	 * must be reachable from it or the next boot rebuilds the old one. True no-change leaves the head untouched.
	 */
	public Publication publish(ModpackCandidate candidate, String notes, FileCache fileCache) throws IOException {
		return locked(() -> publishLocked(candidate, notes, fileCache));
	}

	private static byte[] policyBytes(GroupManifest manifest) {
		return ConfigTools.GSON.toJson(manifest.toFields()).getBytes(StandardCharsets.UTF_8);
	}

	/** The hash of everything a generation publishes (files, groups, categories, editable flags); equal hashes publish the same pack. */
	public static String policySha1(GroupManifest manifest) {
		return HashUtils.sha1(policyBytes(manifest));
	}

	private Publication publishLocked(ModpackCandidate candidate, String notes, FileCache fileCache)
			throws IOException {
		Current current = head().orElse(null);
		GroupManifest manifest = candidate.manifest();
		ContentTree tree = ContentTree.fromManifest(manifest);
		String token = tree.token();

		byte[] policyBytes = policyBytes(manifest);
		String policySha1 = HashUtils.sha1(policyBytes);

		OwnershipLedger ledger = OwnershipLedger.materialize(
				current == null ? OwnershipLedger.empty(manifest.modpackId()) : current.ledger(), manifest);
		List<JournalEntry.Change> changes = (current == null ? ContentTree.empty() : current.tree()).diff(tree);

		// Promotion runs before the no-change check: a corrupted object the fresh snapshot repaired
		// must be replaced even when the candidate ends up matching the current generation.
		TreeSet<String> pinned = reachable(current, retention.get());
		pinned.add(policySha1);
		pinned.addAll(tree.objectHashes());
		if (waitingMusicSource != null && Files.isRegularFile(waitingMusicSource)) {
			pinned.add(
					HashUtils.normalizeSha1(
							fileCache == null ? HashUtils.getHash(waitingMusicSource)
									: fileCache.getOrComputeHash(waitingMusicSource)));
		}
		// The receipt must name the policy object before its bytes land: a collection racing this publish only deletes
		// against published pins, so a pinned-then-written object is never a victim of its own publish.
		publishReceipt(pinned);
		writePolicyObject(policySha1, policyBytes);
		objectStore.promoteAll(candidate.objects(), fileCache);

		if (current != null && current.contentToken().equals(token) && current.policySha1().equals(policySha1)) {
			// The track's only head record is the projection, so a track-only republish still rewrites it; the journal
			// stays untouched, exactly as a no-change publish demands.
			// It also heals a head whose SHA-512 list was left out while an object was missing.
			if (waitingMusicSource != null) current = current.withWaitingMusic(publishWaitingMusicObject(fileCache));
			writeProjection(current);
			this.current = current;
			return new Publication(journal.head(), manifest, ledger, hosting(current));
		}

		JournalEntry entry = new JournalEntry(
				current == null ? 1 : current.seq() + 1, token, policySha1, Instant.now(), notes,
				JournalEntry.NO_RESTORE, changes);
		return commit(entry, manifest, ledger, tree, fileCache);
	}

	/** Makes {@code entry} the current generation: the journal entry first, then the projection rebuilt from it. */
	private Publication commit(
			JournalEntry entry,
			GroupManifest manifest,
			OwnershipLedger ledger,
			ContentTree tree,
			FileCache fileCache) throws IOException {
		journal.append(entry);
		Current updated = new Current(
				entry.seq(), entry.contentToken(), entry.policySha1(), entry.createdAt(), manifest, ledger, tree,
				publishWaitingMusicObject(fileCache));
		writeProjection(updated);
		journalStamp = stampOf(journalFile);
		this.current = updated;
		return new Publication(entry, manifest, ledger, hosting(updated));
	}

	/** Replaces notes on the live head journal entry. Content, policy, and seq stay; callers rebind hosting so the served journal size matches. */
	public JournalEntry replaceHeadNotes(String notes) throws IOException {
		return locked(() -> {
			if (head().isEmpty()) throw new IOException("No modpack generation is published");
			JournalEntry replaced = journal.replaceHeadNotes(notes);
			journalStamp = stampOf(journalFile);
			return replaced;
		});
	}

	public Publication publishRestore(long targetSeq, String notes) throws IOException {
		return locked(() -> publishRestoreLocked(targetSeq, notes));
	}

	/**
	 * The revert preview: the journal entry a revert would restore, the tree it served, and exactly the content diff
	 * publishing it would record. This is the one diff reducer of a revert - the operator confirms the same list the
	 * publication commits - and it holds the store lock, so the current head cannot move under it. A version whose files
	 * were deleted is refused here, before the operator is asked to confirm anything.
	 */
	public RevertPreview revertPreview(long targetSeq) throws IOException {
		return locked(() -> {
			Current current = head().orElseThrow(() -> new IllegalArgumentException("No journal entry " + targetSeq));
			if (current.seq() == targetSeq) {
				throw new IllegalArgumentException("Generation " + targetSeq + " is already the current generation");
			}
			RevertPreview preview = preview(current, targetSeq);
			requireStoredObjects(preview.tree());
			return preview;
		});
	}

	private RevertPreview preview(Current current, long targetSeq) throws IOException {
		JournalEntry target = journal.entryAt(targetSeq);
		ContentTree targetTree = journal.treeAt(targetSeq);
		return new RevertPreview(target, targetTree, current.tree().diff(targetTree));
	}

	private Publication publishRestoreLocked(long targetSeq, String notes) throws IOException {
		Current current = head()
				.orElseThrow(() -> new IOException("Nothing to restore before the root generation is published"));
		if (targetSeq == current.seq()) {
			throw new IllegalArgumentException("Generation " + targetSeq + " is already the current generation");
		}
		RevertPreview preview = preview(current, targetSeq);
		JournalEntry target = preview.target();
		requireStoredObjects(preview.tree());
		GroupManifest manifest = verifiedPolicy(target);
		OwnershipLedger ledger = OwnershipLedger.materialize(current.ledger(), manifest);

		JournalEntry entry = new JournalEntry(
				current.seq() + 1, target.contentToken(), target.policySha1(), Instant.now(), notes, targetSeq,
				preview.changes());
		TreeSet<String> pinned = reachable(current, retention.get());
		pinned.addAll(preview.tree().objectHashes());
		publishReceipt(pinned);
		return commit(entry, manifest, ledger, preview.tree(), null);
	}

	public List<JournalEntry> history(int limit) throws IOException {
		return reading(() -> {
			peek();
			List<JournalEntry> entries = journal.entries();
			int from = Math.max(0, entries.size() - Math.max(1, limit));
			return List.copyOf(entries.subList(from, entries.size()));
		});
	}

	/** The versions whose files are all still stored; only these can be reverted to. */
	public Set<Long> restorableVersions() throws IOException {
		return reading(() -> {
			peek();
			return journal.versionsStored(this::isStored);
		});
	}

	/**
	 * The hosting map: the head document under the reserved head key, the journal file under the reserved journal
	 * key, exactly the objects the head generation serves, and the waiting track when the head advertises one that
	 * is still stored. Everything else stays on disk until retention or an explicit collect deletes it.
	 */
	public GenerationHosting hosting() throws IOException {
		return reading(() -> hosting(peek().orElseThrow(() -> new IOException("No modpack generation is published"))));
	}

	private GenerationHosting hosting(Current current) {
		return GenerationHosting.of(
				projectionFile, journalFile, current.policySha1(), current.tree(), current.waitingMusicSha1(),
				sha1 -> DataRootResolver.objectFile(objectsDirectory, sha1),
				new GenerationHosting.HostedCatalogue(current.manifest(), current.contentToken()));
	}

	/** Deletes the files only versions outside the configured retention serve; does nothing when every version is kept. */
	public CollectionSummary prune() throws IOException {
		RetentionPolicy policy = retention.get();
		return policy == null ? CollectionSummary.NOTHING : collect(policy);
	}

	/**
	 * Deletes content objects no version this policy keeps still serves; a version that loses a file stays in the
	 * history but cannot be restored. Policy documents are never collected: they are the journal's metadata shadow, and
	 * the ledger replay plus any generation's manifest folding stay possible for the whole history. The pass publishes
	 * this store's ownership receipt and deletes only against every owner's pins on the shared data root, so instances
	 * reusing the same object store never collect each other's pinned bytes.
	 */
	public CollectionSummary collect(RetentionPolicy policy) throws IOException {
		return locked(() -> {
			Set<String> reachable = reachable(head().orElse(null), policy);
			return SharedObjectOwnership
					.withGlobalReferences(dataLocation, OWNERSHIP_COMPONENT, reachable, referenced -> {
						CollectionSummary expected = summarize(referenced);
						ObjectStoreMaintenance.DeletionReceipt deletion = ObjectStoreMaintenance
								.deleteUnreachable(objectsDirectory, referenced);
						return new CollectionSummary(
								expected.lostVersions(), expected.objectsBefore(), expected.bytesBefore(),
								deletion.deletedCount(), deletion.deletedBytes());
					});
		});
	}

	/** What {@link #collect} would delete with this policy, without deleting or publishing anything. */
	public CollectionSummary previewCollect(RetentionPolicy policy) throws IOException {
		return locked(
				() -> SharedObjectOwnership.previewGlobalReferences(
						dataLocation, OWNERSHIP_COMPONENT, reachable(head().orElse(null), policy), Set.of(),
						this::summarize));
	}

	private CollectionSummary summarize(Set<String> referenced) throws IOException {
		List<Path> objects = ObjectStoreMaintenance.objectFiles(objectsDirectory);
		Set<String> stored = new HashSet<>();
		List<Path> unreferenced = new ArrayList<>();
		for (Path object : objects) {
			String sha1 = DataRootResolver.objectHash(objectsDirectory, object);
			stored.add(sha1);
			if (!referenced.contains(sha1)) unreferenced.add(object);
		}
		Set<Long> lost = new HashSet<>();
		if (journal != null) {
			lost.addAll(journal.versionsStored(stored::contains));
			lost.removeAll(journal.versionsStored(sha1 -> stored.contains(sha1) && referenced.contains(sha1)));
		}
		ObjectStoreMaintenance.FileTotals before = ObjectStoreMaintenance.fileTotals(objects);
		ObjectStoreMaintenance.FileTotals deleted = ObjectStoreMaintenance.fileTotals(unreferenced);
		return new CollectionSummary(lost.size(), before.count(), before.bytes(), deleted.count(), deleted.bytes());
	}

	/**
	 * Runs one change of this store's journal under the store's lock, so two generators on one instance (a world and the
	 * menu, or two processes) never append over each other. Warm state stays valid while both the journal and the
	 * projection still carry the stamps it was built from; a change from another writer drops it before the operation.
	 */
	private <T> T locked(FileLocks.LockedOperation<T> operation) throws IOException {
		Files.createDirectories(root);
		return reading(() -> FileLocks.withLock(lockFile, LinkOption.NOFOLLOW_LINKS, () -> {
			if (!stampsMatch()) {
				current = null;
				journal = null;
			}
			return operation.run();
		}));
	}

	private boolean stampsMatch() {
		return current != null && journal != null && journalStamp.matches(regularFingerprintOrNull(journalFile))
				&& projectionStamp.matches(regularFingerprintOrNull(projectionFile));
	}

	private void recordStamps(FileCache.FileFingerprint observedJournal, FileCache.FileFingerprint observedProjection) {
		long validatedAt = FileCache.clockStamp(clockAnchor);
		journalStamp = new Stamp(observedJournal, validatedAt);
		projectionStamp = new Stamp(observedProjection, validatedAt);
	}

	private Stamp stampOf(Path file) {
		return new Stamp(regularFingerprintOrNull(file), FileCache.clockStamp(clockAnchor));
	}

	/** What a file looked like when its content was read; a null fingerprint is an absent file. */
	private record Stamp(FileCache.FileFingerprint fingerprint, long validatedAtNanos) {
		private static final Stamp NONE = new Stamp(null, 0L);

		boolean matches(FileCache.FileFingerprint observed) {
			if (fingerprint == null || observed == null) return fingerprint == observed;
			return fingerprint.equals(observed) && !FileCache.isRacyWorktree(observed, validatedAtNanos);
		}
	}

	/** Runs a read under this JVM's lock for the store, so it never sees a write's dropped cache or pins a head mid-publish. */
	private <T> T reading(FileLocks.LockedOperation<T> operation) throws IOException {
		ReentrantLock jvmLock = JVM_LOCKS.computeIfAbsent(lockKey(root), ignored -> new ReentrantLock());
		jvmLock.lock();
		try {
			return operation.run();
		} finally {
			jvmLock.unlock();
		}
	}

	/** The real path a root has or will have: its nearest existing ancestor resolved through links, plus the segments not yet created. */
	static Path lockKey(Path root) {
		Path existing = root;
		while (existing != null && !Files.exists(existing)) existing = existing.getParent();
		if (existing == null) return root;
		try {
			return existing.toRealPath().resolve(existing.relativize(root)).normalize();
		} catch (IOException vanished) {
			return root;
		}
	}

	/**
	 * Every policy document in the journal plus the objects of every version the policy keeps: what collection keeps and
	 * what the receipt pins, so another owner on a shared data root never deletes a version this one can still restore.
	 */
	private TreeSet<String> reachable(Current head, RetentionPolicy policy) {
		TreeSet<String> reachable = new TreeSet<>();
		if (journal != null && !journal.isEmpty()) {
			List<JournalEntry> entries = journal.entries();
			for (JournalEntry entry : entries) reachable.add(entry.policySha1());
			reachable.addAll(
					journal.objectsFrom(
							policy == null ? 0
									: policy.firstKept(entries, JournalEntry::contentToken, JournalEntry::createdAt)));
		}
		if (head != null) {
			reachable.addAll(head.tree().objectHashes());
			if (HashUtils.isSha1(head.waitingMusicSha1())) {
				reachable.add(HashUtils.normalizeSha1(head.waitingMusicSha1()));
			}
		}
		return reachable;
	}

	/**
	 * Pins this instance's objects on the data root before any state depends on them, so another owner's collect
	 * keeps them. The receipt older builds wrote under a store-derived owner is retired only where the data root is
	 * this instance's own; on a shared root it may be another instance's, so it stays and merely over-retains.
	 */
	private void publishReceipt(Set<String> pinned) throws IOException {
		SharedObjectOwnership.publish(dataLocation, OWNERSHIP_COMPONENT, pinned);
		String legacyOwner = legacyOwnerId(objectsDirectory);
		if (!legacyOwner.equals(dataLocation.ownerId()) && dataLocation.root().startsWith(dataLocation.ownerPath())) {
			SharedObjectOwnership.retire(dataLocation, legacyOwner, OWNERSHIP_COMPONENT);
		}
	}

	private static String legacyOwnerId(Path objectsDirectory) {
		return HashUtils.sha1("generation-store:" + objectsDirectory.toAbsolutePath().normalize());
	}

	/** One collection: {@code lostVersions} could be restored before it and cannot be after. */
	public record CollectionSummary(
			int lostVersions,
			long objectsBefore,
			long bytesBefore,
			long deletedObjects,
			long deletedBytes) {
		static final CollectionSummary NOTHING = new CollectionSummary(0, 0, 0, 0, 0);
	}

	private static FileCache.FileFingerprint regularFingerprintOrNull(Path file) {
		try {
			FileCache.StatSnapshot snapshot = FileCache.statSnapshot(file);
			return snapshot.isTrackedRegularFile() ? snapshot.fingerprint() : null;
		} catch (IOException absent) {
			return null;
		}
	}

	private static FileCache.FileFingerprint fingerprintOrNull(Path file) {
		try {
			return FileCache.fingerprint(file);
		} catch (IOException absent) {
			return null;
		}
	}

	/** Positive-only memo of the last validated policy, keyed by its source file, name and full fingerprint. */
	private static final class PolicyCache {
		private record Memo(Path file, String policySha1, Stamp stamp, GroupManifest manifest) {}

		private Memo memo;

		synchronized GroupManifest get(Path file, String policySha1, FileCache.FileFingerprint fingerprint) {
			return fingerprint != null && memo != null && memo.file().equals(file)
					&& memo.policySha1().equals(policySha1) && memo.stamp().matches(fingerprint) ? memo.manifest()
							: null;
		}

		synchronized void put(
				Path file,
				String policySha1,
				FileCache.FileFingerprint fingerprint,
				long validatedAtNanos,
				GroupManifest manifest) {
			if (fingerprint == null) return;
			memo = new Memo(file, policySha1, new Stamp(fingerprint, validatedAtNanos), manifest);
		}

		synchronized void clear() {
			memo = null;
		}
	}

	public StorageReport measureStorage() throws IOException {
		return reading(this::measureStorageLocked);
	}

	private StorageReport measureStorageLocked() throws IOException {
		peek();
		long journalBytes = Files.exists(journalFile) ? Files.size(journalFile) : 0;
		long objectCount = 0;
		long objectBytes = 0;
		// A store that never promoted an object has no objects directory yet; the storage screen reads zero instead of failing.
		if (Files.isDirectory(objectsDirectory)) {
			try (var stream = Files.walk(objectsDirectory)) {
				for (Path file : stream.filter(Files::isRegularFile).toList()) {
					objectCount++;
					objectBytes += Files.size(file);
				}
			}
		}
		return new StorageReport(journal.length(), journalBytes, objectCount, objectBytes);
	}

	public record StorageReport(long journalEntries, long journalBytes, long objectCount, long objectBytes) {}

	/** Fails loudly before a restore is offered or commits when the target's files were already deleted from disk. */
	private void requireStoredObjects(ContentTree tree) throws MissingVersionFilesException {
		for (String sha1 : tree.objectHashes()) {
			if (!isStored(sha1)) {
				throw new MissingVersionFilesException(
						"AutoModpack deleted the files of this version to save space, so it cannot be restored");
			}
		}
	}

	private boolean isStored(String sha1) {
		return Files.isRegularFile(DataRootResolver.objectFile(objectsDirectory, sha1));
	}

	public static final class MissingVersionFilesException extends IOException {
		private MissingVersionFilesException(String message) {
			super(message);
		}
	}

	/**
	 * The policy of a generation this store is about to make current: its object's address is proven against its bytes and its tree against the journal's content token, so no divergent document can become hosting truth.
	 */
	private GroupManifest verifiedPolicy(JournalEntry entry) throws IOException {
		GroupManifest manifest = loadPolicy(entry.policySha1());
		if (!ContentTree.fromManifest(manifest).token().equals(entry.contentToken())) {
			throw new Journal.UnusableContentException(
					"Policy document of generation " + entry.seq()
							+ " does not agree with the journal's content token: " + entry.policySha1());
		}
		return manifest;
	}

	private GroupManifest loadPolicy(String policySha1) throws IOException {
		Path object = DataRootResolver.objectFile(objectsDirectory, policySha1);
		if (!Files.isRegularFile(object)) {
			throw new Journal.UnusableContentException(
					"Policy document is missing from the object store: " + policySha1);
		}
		FileCache.FileFingerprint fingerprint = FileCache.fingerprint(object);
		GroupManifest cached = policyCache.get(object, policySha1, fingerprint);
		if (cached != null) return cached;
		try {
			// The content address is the only verification: unlike every tree object, a policy document is read back
			// nowhere else, so bytes that no longer hash to their name would otherwise replay into hosting truth.
			byte[] bytes = Files.readAllBytes(object);
			if (!HashUtils.sha1(bytes).equalsIgnoreCase(policySha1)) {
				throw new Journal.UnusableContentException(
						"Policy document content does not match its address: " + policySha1);
			}
			GroupManifest manifest = GroupManifestValidator.validate(
					ConfigTools.parse(
							new String(bytes, StandardCharsets.UTF_8), ModpackJsons.CompleteModpackContentFields.class,
							LegacyPolicyMigration::policyDocument));
			policyCache.put(object, policySha1, fingerprint, FileCache.clockStamp(clockAnchor), manifest);
			return manifest;
		} catch (RuntimeException e) {
			throw new Journal.UnusableContentException("Policy document is unusable: " + policySha1, e);
		}
	}

	private void writePolicyObject(String policySha1, byte[] bytes) throws IOException {
		Path object = DataRootResolver.objectFile(objectsDirectory, policySha1);
		if (Files.isRegularFile(object)) {
			// The address is the only verification these bytes ever get back, so a same-size corrupted document must be
			// replaced here rather than served as the generation's policy.
			byte[] existing = Files.readAllBytes(object);
			if (existing.length == bytes.length && HashUtils.sha1(existing).equalsIgnoreCase(policySha1)) return;
		}
		DurableFiles.writeAtomic(object, bytes);
	}

	/** Replays the journal from its root: every entry's policy document folds into the cumulative ownership ledger. */
	private OwnershipLedger replayLedger(long seq) throws IOException {
		OwnershipLedger ledger = null;
		for (JournalEntry entry : journal.entries()) {
			GroupManifest manifest = loadPolicy(entry.policySha1());
			ledger = OwnershipLedger
					.materialize(ledger == null ? OwnershipLedger.empty(manifest.modpackId()) : ledger, manifest);
			if (entry.seq() == seq) break;
		}
		return ledger;
	}

	private void writeProjection(Current current) throws IOException {
		String waitingMusic = current.waitingMusicSha1() == null ? "" : current.waitingMusicSha1();
		if (HashUtils.isSha1(waitingMusic) && !Files.isRegularFile(
				DataRootResolver.objectFile(objectsDirectory, waitingMusic), LinkOption.NOFOLLOW_LINKS)) {
			waitingMusic = "";
		}
		GenerationJsons.HeadDocumentFields head = new GenerationJsons.HeadDocumentFields();
		head.contentToken = current.contentToken();
		head.policySha1 = current.policySha1();
		head.createdAt = current.createdAt().toString();
		head.journalHead = current.seq();
		head.waitingMusicSha1 = waitingMusic;
		head.ownershipLedger = current.ledger().toFields();
		head.policy = current.manifest().toFields();
		try (Sha512Cache sha512 = new Sha512Cache(dataLocation.layout().sha512CacheFile())) {
			head.sha512 = HeadSha512.fromStore(HeadSha512.requiredObjects(head), objectsDirectory, sha512);
		} catch (IOException unreadable) {
			// Failing here would also block the publish that restores the object, so the head goes out as rc.12 wrote it.
			LOGGER.error(
					"Serving the modpack without its SHA-512 list, because a stored file cannot be read. Run /automodpack generate to restore it",
					unreadable);
		}
		rebuildableProjection.writeUnlocked(head);
		projectionStamp = stampOf(projectionFile);
	}

	private Sha512Cache openSha512CacheOrNull() {
		try {
			return new Sha512Cache(dataLocation.layout().sha512CacheFile());
		} catch (IOException e) {
			LOGGER.warn("Could not open SHA-512 cache; hashing directly", e);
			return null;
		}
	}

	/** The projection is the served head, so its declared completeness is also its write contract. */
	private static GenerationJsons.HeadDocumentFields complete(GenerationJsons.HeadDocumentFields document) {
		if (document.policy == null || document.ownershipLedger == null) {
			throw new IllegalArgumentException("Projection document is missing its policy or ownership ledger");
		}
		return document;
	}

	/** The convention track's object when it is already stored, without promoting anything: what a read may advertise. */
	private String storedWaitingMusicObject() throws IOException {
		if (waitingMusicSource == null || !Files.isRegularFile(waitingMusicSource)
				|| Files.size(waitingMusicSource) > WAITING_MUSIC_MAX_BYTES) {
			return "";
		}
		String sha1 = HashUtils.normalizeSha1(HashUtils.getHash(waitingMusicSource));
		return FileIntegrity.matchesSize(
				DataRootResolver.objectFile(objectsDirectory, sha1), Files.size(waitingMusicSource)) ? sha1 : "";
	}

	/** Publishes the convention track through the object store's discipline when present; empty means this generation serves none, and a changed file lands at the next publish. */
	private String publishWaitingMusicObject(FileCache fileCache) throws IOException {
		if (waitingMusicSource == null || !Files.isRegularFile(waitingMusicSource)) return "";
		if (Files.size(waitingMusicSource) > WAITING_MUSIC_MAX_BYTES) {
			LOGGER.error(
					"The waiting track {} exceeds {} bytes; it was not published. Shrink the file and publish again.",
					waitingMusicSource, WAITING_MUSIC_MAX_BYTES);
			return "";
		}
		String sha1 = HashUtils.normalizeSha1(
				fileCache == null ? HashUtils.getHash(waitingMusicSource)
						: fileCache.getOrComputeHash(waitingMusicSource));
		long size = Files.size(waitingMusicSource);
		Path object = DataRootResolver.objectFile(objectsDirectory, sha1);
		if (fileCache == null ? !FileIntegrity.matchesSize(object, size)
				: !FileIntegrity.matchesNamed(object, size, sha1, fileCache)) {
			objectStore.promoteCopy(waitingMusicSource, sha1);
		}
		return sha1;
	}

	public record Current(
			long seq,
			String contentToken,
			String policySha1,
			Instant createdAt,
			GroupManifest manifest,
			OwnershipLedger ledger,
			ContentTree tree,
			String waitingMusicSha1) {

		/** The same generation hosting a freshly published (or withdrawn) waiting track; the journal never records the track, so this never moves the head. */
		Current withWaitingMusic(String sha1) {
			return waitingMusicSha1.equals(sha1) ? this
					: new Current(seq, contentToken, policySha1, createdAt, manifest, ledger, tree, sha1);
		}
	}

	public record Publication(
			JournalEntry entry,
			GroupManifest manifest,
			OwnershipLedger ledger,
			GenerationHosting hostingPaths) {}

	/** A revert's one answer: the entry to restore, the tree it served, and the exact changes publishing it records. */
	public record RevertPreview(JournalEntry target, ContentTree tree, List<JournalEntry.Change> changes) {
		public RevertPreview {
			Objects.requireNonNull(target, "target");
			Objects.requireNonNull(tree, "tree");
			changes = List.copyOf(changes);
		}

		public JournalEntry.Summary summary() {
			return JournalEntry.summaryOf(changes);
		}
	}
}
