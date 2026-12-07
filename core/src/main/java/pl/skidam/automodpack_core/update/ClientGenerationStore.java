package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.fs.cache.FileCache;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ModpackContentTools;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.candidate.PackOwnedFiles;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationJsons;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.ClientSelectionStore;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.LegacyPolicyMigration;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Reconstructs pack generations offline: the journal mirror names generations, the client CAS holds witnessed
 * policies, and the exact ledger comes from the active-state pointer, the pending transaction, or the head mirror.
 */
public final class ClientGenerationStore {
	private static final Logger LOGGER = LogManager.getLogger(ClientGenerationStore.class);
	/*
	 * A journal mirror is replaced whole by an atomic rename, so parsed entries stay valid while the file's
	 * (fileKey, mtime, size) is unchanged. The file key is part of the key because a replacement can keep the byte
	 * length and a preserved modification time, and a coarse filesystem clock can hide a rewrite behind the same
	 * timestamp. Joins and sweeps parse the same mirror several times per pass; the memo turns every repeat into a
	 * stat. An asided copy is never memoized - the aside changes the file underneath.
	 */
	private static final Map<Path, VerifiedMirror> VERIFIED_MIRRORS = new ConcurrentHashMap<>();

	private record VerifiedMirror(FileTime modified, long size, Object fileKey, List<JournalEntry> entries) {}

	private final ClientStorage storage;

	public ClientGenerationStore(ClientStorage storage) {
		this.storage = Objects.requireNonNull(storage);
	}

	/** The parsed per-pack head replica, or null when none exists yet. Unusable content is set aside as evidence and reads as absent. */
	public GenerationJsons.HeadDocumentFields headDocument(String modpackId) throws IOException {
		Path file = storage.historyHeadFile(modpackId);
		if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
		if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Client head mirror is not a regular file: " + file);
		try {
			return ModpackContentTools.readHeadDocument(file);
		} catch (ConfigTools.ConfigParseException e) {
			DurableFiles.setAside(file, "Client head mirror", e);
			return null;
		}
	}

	public String installedHeadSha1(String modpackId) throws IOException {
		GenerationJsons.HeadDocumentFields head = headDocument(modpackId);
		if (head == null || head.contentToken == null || head.contentToken.isBlank()) return null;
		return HashUtils.getHash(storage.historyHeadFile(modpackId));
	}

	public void replaceHeadFrom(Path fetchedFile) throws IOException {
		GenerationJsons.HeadDocumentFields head = ModpackContentTools.readHeadDocument(fetchedFile);
		if (head == null) throw new IOException("Fetched head document is empty: " + fetchedFile);
		String modpackId = ModpackId.requireValid(head.policy.modpackId);
		ClientStorageMutation.run(storage, () -> {
			// Re-read under the lock so the swap publishes exactly the bytes that were verified.
			GenerationJsons.HeadDocumentFields verified = ModpackContentTools.readHeadDocument(fetchedFile);
			if (verified == null || !modpackId.equals(verified.policy.modpackId)) throw new IOException("Fetched head document changed while it was swapped into the mirror");
			Path mirror = storage.historyHeadFile(modpackId);
			Files.createDirectories(mirror.getParent());
			DurableFiles.replace(fetchedFile, mirror);
			return null;
		});
	}

	/** The root of every generation-owned object: the active pointer's generation and each pack's advertised waiting track. */
	static GcRoot root(ClientStorage storage) {
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		return retained -> {
			ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
			if (active != null && active.manifest != null) {
				if (HashUtils.isSha1(active.manifestSha1)) retained.optional(HashUtils.normalizeSha1(active.manifestSha1), -1, "active generation policy");
				retainGeneration(ContentTree.fromManifest(GroupManifestValidator.validate(active.manifest)), retained, "active generation content");
			}
			if (active != null && HashUtils.isSha1(active.bundleSha1)) retained.optional(HashUtils.normalizeSha1(active.bundleSha1), active.bundleSize, "active generated bundle");
			// Each pack's current head may advertise a waiting track; the hash is the only record, so the object stays pinned.
			for (String modpackId : generations.mirroredPackIds()) {
				GenerationJsons.HeadDocumentFields head = generations.headDocumentForCollection(modpackId);
				if (head == null || !HashUtils.isSha1(head.waitingMusicSha1)) continue;
				retained.optional(head.waitingMusicSha1, -1, "waiting music");
			}
		};
	}

	/** GC's head reader: a head this CAS cannot read throws, so collection refuses instead of dropping the waiting track. */
	private GenerationJsons.HeadDocumentFields headDocumentForCollection(String modpackId) throws IOException {
		Path file = storage.historyHeadFile(modpackId);
		if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
		if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Client head mirror is not a regular file: " + file);
		try {
			return ModpackContentTools.readHeadDocument(file);
		} catch (RuntimeException e) {
			throw new IOException("Client head mirror is unreadable: " + file, e);
		}
	}

	static void retainGeneration(ContentTree tree, ExpectedSizes retained, String source) throws IOException {
		for (var pathEntry : tree.files().entrySet())
			for (ContentRef file : pathEntry.getValue()) retained.optional(file.sha1(), file.size(), source);
	}

	/** Every journal entry of the pack's mirror, or an empty list when no mirror exists yet. Unusable content is set aside as evidence and reads as empty. */
	public List<JournalEntry> journalEntries(String modpackId) throws IOException {
		Path file = storage.historyJournalFile(modpackId);
		if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return List.of();
		if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Client journal mirror is not a regular file: " + file);
		BasicFileAttributes attributes = Files.getFileAttributeView(file, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
		VerifiedMirror memo = VERIFIED_MIRRORS.get(file);
		if (memo != null && memo.modified().equals(attributes.lastModifiedTime()) && memo.size() == attributes.size() && Objects.equals(memo.fileKey(), attributes.fileKey()))
			return memo.entries();
		try {
			List<JournalEntry> entries = Journal.openComplete(file).entries();
			VERIFIED_MIRRORS.put(file, new VerifiedMirror(attributes.lastModifiedTime(), attributes.size(), attributes.fileKey(), entries));
			return entries;
		} catch (Journal.UnusableContentException e) {
			DurableFiles.setAside(file, "Client journal mirror", e);
			return List.of();
		}
	}

	public Optional<String> lastJournalToken(String modpackId) throws IOException {
		List<JournalEntry> entries = journalEntries(modpackId);
		return entries.isEmpty() ? Optional.empty() : Optional.of(entries.get(entries.size() - 1).contentToken());
	}

	public void replaceJournalFrom(String modpackId, Path fetchedFile) throws IOException {
		ModpackId.requireValid(modpackId);
		FileCache.StatSnapshot beforeParse = FileCache.statSnapshot(fetchedFile);
		if (!beforeParse.isTrackedRegularFile()) throw new IOException("Fetched journal is not a regular file: " + fetchedFile);
		List<JournalEntry> entries = Journal.openComplete(fetchedFile).entries();
		FileCache.StatSnapshot afterParse = FileCache.statSnapshot(fetchedFile);
		if (!sameContentStat(beforeParse, afterParse)) throw new IOException("Fetched journal changed while it was parsed");
		ClientStorageMutation.run(storage, () -> {
			if (!sameContentStat(afterParse, FileCache.statSnapshot(fetchedFile))) throw new IOException("Fetched journal changed while it was swapped into the mirror");
			Path mirror = storage.historyJournalFile(modpackId);
			Files.createDirectories(mirror.getParent());
			DurableFiles.replace(fetchedFile, mirror);
			BasicFileAttributes attributes = Files.getFileAttributeView(mirror, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
			VERIFIED_MIRRORS.put(mirror, new VerifiedMirror(attributes.lastModifiedTime(), attributes.size(), attributes.fileKey(), entries));
			return null;
		});
	}

	/** Identity, size or modification time moved; the change time is left out because scanners touch it without writing. */
	private static boolean sameContentStat(FileCache.StatSnapshot a, FileCache.StatSnapshot b) {
		FileCache.FileFingerprint x = a.fingerprint(), y = b.fingerprint();
		return x.size() == y.size() && x.lastModifiedNanos() == y.lastModifiedNanos() && Objects.equals(x.fileKey(), y.fileKey());
	}

	/** Every modpack id with a local journal mirror, consent or not: the mirror is cache a head fetch writes, never a record of an install. */
	public List<String> mirroredPackIds() throws IOException {
		Path root = storage.historyDirectory();
		if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return List.of();
		FileTrees.requireDirectory(root, "client journal mirrors");
		try (Stream<Path> paths = Files.list(root)) {
			List<String> ids = new ArrayList<>();
			for (Path path : paths.sorted().toList()) {
				FileTrees.requireNoSymbolicLink(path, "client journal mirrors");
				if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Client journal mirrors contain an unsupported entry: " + path);
				ids.add(ModpackId.requireValid(path.getFileName().toString()));
			}
			return List.copyOf(ids);
		}
	}

	/** Every installed pack: fetched from a server AND locally consented. A fetch alone is cache; only {@link #hasLocalState} is an install. */
	public List<String> installedPackIds() throws IOException {
		return installedPackIds(storage.readActiveState(), storage.selections());
	}

	/** One shared-state read per discovery pass: the active pointer and the selection file are parsed for every pack otherwise. */
	public List<String> installedPackIds(ClientStorageJsons.ClientGenerationStateFields activeState, ClientSelectionStore selections) throws IOException {
		List<String> installed = new ArrayList<>();
		for (String modpackId : mirroredPackIds()) if (hasLocalState(modpackId, activeState, selections)) installed.add(modpackId);
		return List.copyOf(installed);
	}

	/**
	 * Whether this pack ever committed locally: it holds the active pointer or a stored group selection. This is the one
	 * consent predicate: the mirror cannot answer it, because the mirror is already fetched when the first install's
	 * review starts. Deactivation keeps the selection, so a deactivated pack is still not a first install; removal forgets both.
	 */
	public boolean hasLocalState(String modpackId) throws IOException {
		return hasLocalState(modpackId, storage.readActiveState(), storage.selections());
	}

	public boolean hasLocalState(String modpackId, ClientStorageJsons.ClientGenerationStateFields activeState, ClientSelectionStore selections) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		if (activeState != null && normalizedModpackId.equals(activeState.modpackId)) return true;
		return selections.get(normalizedModpackId).isPresent();
	}

	/**
	 * What a generation on this instance must never publish as the player's own. Only an update not yet committed
	 * manages paths here whatever their bytes: every game-directory path its generation ships and its plan holds.
	 * Everything else is owned only at the exact bytes a pack held, from every snapshot's pack-held rows and every
	 * installed pack's ledger, so the files a deactivation or removal gave back to the player still ship. An instance
	 * running a pack has no answer: its files are that pack's.
	 */
	public PackOwnedFiles packOwnedFiles() throws IOException {
		ClientStorageJsons.ClientGenerationStateFields activeState = storage.readActiveState();
		if (activeState != null && activeState.modpackId != null && !activeState.modpackId.isBlank())
			throw new IOException("This instance runs installed modpack " + activeState.modpackId + ", so it cannot generate a pack of its own");
		PackOwnedFiles.Builder owned = PackOwnedFiles.builder();
		StateHistory.addPackHeldRows(storage, owned);
		for (String modpackId : installedPackIds(activeState, storage.selections())) {
			PackDocument newest = readableNewest(modpackId, activeState);
			if (newest == null) continue;
			for (OwnershipLedger.Entry entry : newest.ownershipLedger().entries().values())
				for (ContentRef content : entry.historicalHashes()) owned.historic(entry.logicalPath(), content.sha1());
		}
		addPendingPaths(owned, activeState);
		if (activeState != null && HashUtils.isSha1(activeState.bundleSha1))
			owned.historic(ModpackPathPolicy.generatedBundlePath(), HashUtils.normalizeSha1(activeState.bundleSha1));
		return owned.build();
	}

	private PackDocument readableNewest(String modpackId, ClientStorageJsons.ClientGenerationStateFields activeState) {
		try {
			return newestDocument(modpackId, activeState);
		} catch (IOException | RuntimeException unreadable) {
			LOGGER.warn("Modpack {} has no document this instance can read; only the bytes a pack held here stay out of generated packs", modpackId, unreadable);
			return null;
		}
	}

	/**
	 * Every game-directory path of its own generation an update not yet committed plans to hold: the active state still
	 * names the generation before it, and a deferred journal keeps only the operations still owed, so its whole final
	 * state is what says which files it may already have put here. The journal is read without setting anything aside,
	 * since recovery owns it; one that cannot be read leaves out, with a warning, every path any mirrored pack ships.
	 */
	private void addPendingPaths(PackOwnedFiles.Builder owned, ClientStorageJsons.ClientGenerationStateFields activeState) throws IOException {
		Set<String> planned = new TreeSet<>();
		try {
			UpdateJournal.Cursor cursor = new UpdateJournal(storage).readWithoutRepair();
			if (cursor == null) return;
			UpdateTransaction pending = cursor.transaction();
			Set<String> ships = pending.ownershipLedger == null ? Set.of() : shippedPaths(OwnershipLedger.fromFields(pending.ownershipLedger));
			for (UpdatePlan.FileEdit row : pending.plan().files()) {
				String path = LogicalPath.normalize(row.relativePath());
				if (row.root() == UpdatePlan.Root.GAME_DIR && row.after() != null && ships.contains(path)) planned.add(path);
			}
		} catch (IOException | RuntimeException unreadable) {
			LOGGER.warn("The pending update transaction cannot be read; every path a mirrored modpack ships stays out of generated packs", unreadable);
			for (String modpackId : mirroredPackIds()) {
				PackDocument newest = readableNewest(modpackId, activeState);
				if (newest != null) planned.addAll(shippedPaths(newest.ownershipLedger()));
			}
		}
		for (String path : planned) owned.managed(path);
	}

	private static Set<String> shippedPaths(OwnershipLedger ledger) {
		Set<String> paths = new TreeSet<>();
		for (OwnershipLedger.Entry entry : ledger.entries().values())
			if (entry.currentStatus() == OwnershipLedger.Status.PRESENT) paths.add(entry.logicalPath());
		return paths;
	}

	public Optional<PackDocument> activeDocument() throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = storage.readActiveState();
		return state == null ? Optional.empty() : Optional.of(activeDocument(state));
	}

	/** The active pack's document, refused when the active pack is not {@code modpackId}, as {@link #hosting(String)} refuses. */
	public PackDocument activeDocument(String modpackId) throws IOException {
		return activeDocument(requireActive(modpackId));
	}

	/** One build per caller: the pointer's own parse and validation are what the cache answers, and the derived document is cheap enough to rebuild. */
	private PackDocument activeDocument(ClientStorageJsons.ClientGenerationStateFields state) throws IOException {
		if (state.manifest != null && HashUtils.isSha1(state.manifestSha1)) {
			try {
				GroupManifest manifest = GroupManifestValidator.validate(state.manifest);
				String policySha1 = HashUtils.normalizeSha1(state.manifestSha1);
				Instant createdAt;
				if (state.createdAt != null && !state.createdAt.isBlank()) {
					createdAt = Instant.parse(state.createdAt);
				} else {
					Optional<JournalEntry> entry = findMirrorEntry(state.modpackId, state.contentToken);
					if (entry.isPresent()) {
						createdAt = entry.get().createdAt();
					} else {
						LOGGER.warn("Active pack {} ({}) has no recorded creation timestamp and no matching journal mirror entry; using unknown creation time", state.modpackId, state.contentToken);
						createdAt = Instant.EPOCH;
					}
				}
				String waitingMusicSha1 = advertisedTrack(state.modpackId, state.contentToken, policySha1);
				return new PackDocument(manifest, state.contentToken, policySha1, createdAt, OwnershipLedger.fromFields(state.ownershipLedger), waitingMusicSha1);
			} catch (IOException e) {
				throw e;
			} catch (RuntimeException e) {
				throw new IOException("Client active state could not be reconstructed: " + state.contentToken, e);
			}
		}
		return document(state.modpackId, mirrorEntry(state.modpackId, state.contentToken), OwnershipLedger.fromFields(state.ownershipLedger));
	}

	/**
	 * The active pack's full hosting surface: the mirrored head and journal plus every object the policy references, so
	 * joining players get byte-exactly what this client runs. Every mapped file must exist; a missing object means the
	 * host cannot keep its promise and fails loudly instead of starving a download halfway. The caller names the pack
	 * it decided to serve, so an active pack that changed since is refused instead of served in its place.
	 */
	public GenerationHosting hosting(String modpackId) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = requireActive(modpackId);
		Path head = storage.historyHeadFile(state.modpackId);
		Path journal = storage.historyJournalFile(state.modpackId);
		if (!Files.isRegularFile(head, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS))
			throw new IOException("The active modpack's mirror is incomplete: " + state.modpackId);
		GenerationJsons.HeadDocumentFields headFields = ModpackContentTools.readHeadDocument(head);
		if (headFields == null) throw new IOException("The active modpack's head document is empty: " + head);
		if (!sameGeneration(state, headFields))
			throw new IOException("The active modpack's mirror head names a different generation than the active state: " + state.modpackId);
		GroupManifest manifest = policyDocument(headFields.policySha1);
		if (!state.modpackId.equals(manifest.modpackId()))
			throw new IOException("The active modpack's head names a different pack: " + manifest.modpackId());
		GenerationHosting hosting = GenerationHosting.of(head, journal, headFields.policySha1, ContentTree.fromManifest(manifest), headFields.waitingMusicSha1, storage::objectFile,
				new GenerationHosting.HostedCatalogue(manifest, headFields.contentToken));
		for (Path path : hosting.asMap().values()) {
			if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("The active modpack is missing a hosted object: " + path);
		}
		return hosting;
	}

	/**
	 * Whether the mirrored head names exactly the generation the active pointer runs. A mirror can be replaced by
	 * another lineage for the same pack, and then its head describes something this client does not run; serving it
	 * would hand guests a pack the host never installed.
	 */
	private static boolean sameGeneration(ClientStorageJsons.ClientGenerationStateFields state, GenerationJsons.HeadDocumentFields head) {
		if (!HashUtils.isSha1(head.contentToken) || !HashUtils.normalizeSha1(head.contentToken).equals(HashUtils.normalizeSha1(state.contentToken))) return false;
		if (!HashUtils.isSha1(state.manifestSha1)) return true;
		return HashUtils.isSha1(head.policySha1) && HashUtils.normalizeSha1(head.policySha1).equals(HashUtils.normalizeSha1(state.manifestSha1));
	}

	private ClientStorageJsons.ClientGenerationStateFields requireActive(String modpackId) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = storage.readActiveState();
		if (state == null || state.modpackId == null || state.modpackId.isBlank()) throw new IOException("No active modpack is selected");
		if (!state.modpackId.equals(ModpackId.requireValid(modpackId)))
			throw new IOException("The active modpack is " + state.modpackId + ", not the shared " + modpackId);
		return state;
	}

	/** Reconstructs the active target from the active document and the persisted selection intent, without server access. */
	public Optional<SelectedModpackTarget> readActiveTarget(ClientPlatform platform) throws IOException {
		Objects.requireNonNull(platform, "platform");
		ClientStorageJsons.ClientGenerationStateFields state = storage.readActiveState();
		return state == null ? Optional.empty() : Optional.of(resolveActive(state, platform));
	}

	/** The active target resolved under the applied selection's own platform: the exact platform the selection last committed under. */
	public Optional<SelectedModpackTarget> readActiveTarget() throws IOException {
		return readActiveTarget(storage.readActiveState());
	}

	public Optional<SelectedModpackTarget> readActiveTarget(ClientStorageJsons.ClientGenerationStateFields state) throws IOException {
		if (state == null) return Optional.empty();
		ClientPlatform platform = ClientPlatform.effective(appliedSelection(state, state.modpackId).orElse(null));
		return Optional.of(resolveActive(state, platform));
	}

	/**
	 * The selection the active pointer was committed under: the applied answer to "what is installed", which the
	 * store's desire may already sit ahead of. Pointers written before the selection was recorded fall back to the
	 * store, which was the applied record before the two meanings split.
	 */
	public Optional<SelectionIntent> appliedSelection(String modpackId) throws IOException {
		return appliedSelection(storage.readActiveState(), modpackId);
	}

	private Optional<SelectionIntent> appliedSelection(ClientStorageJsons.ClientGenerationStateFields state, String modpackId) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		if (state == null || !normalizedModpackId.equals(state.modpackId)) return Optional.empty();
		if (state.selection == null) return storage.selections().get(normalizedModpackId);
		return Optional.of(state.selection.toIntent());
	}

	private SelectedModpackTarget resolveActive(ClientStorageJsons.ClientGenerationStateFields state, ClientPlatform platform) throws IOException {
		Objects.requireNonNull(platform, "platform");
		PackDocument document = activeDocument(state);
		Optional<SelectionIntent> applied = appliedSelection(state, state.modpackId);
		return applied.isPresent()
				? SelectedModpackTarget.prepare(document, null, applied.get(), platform)
				: SelectedModpackTarget.prepareDefault(document, platform);
	}

	public PackDocument document(UpdateTransaction transaction) throws IOException {
		Objects.requireNonNull(transaction, "transaction");
		if (transaction.ownershipLedger == null) throw new IOException("Pending modpack transaction carries no ownership ledger: " + transaction.transactionId);
		return document(transaction.plan().modpackId(), mirrorEntry(transaction.plan().modpackId(), transaction.plan().packTarget().contentToken()),
				OwnershipLedger.fromFields(transaction.ownershipLedger));
	}

	/** The newest mirror generation of one pack; its ledger comes from the active pointer, else the head mirror, else a witnessed fold. */
	public PackDocument newestDocument(String modpackId) throws IOException {
		return newestDocument(modpackId, storage.readActiveState());
	}

	public PackDocument newestDocument(String modpackId, ClientStorageJsons.ClientGenerationStateFields activeState) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		List<JournalEntry> entries = journalEntries(normalizedModpackId);
		if (entries.isEmpty()) throw new IOException("Installed modpack journal mirror is missing: " + normalizedModpackId);
		JournalEntry newest = entries.get(entries.size() - 1);
		if (activeState != null && activeState.modpackId.equals(normalizedModpackId) && activeState.contentToken.equals(newest.contentToken()))
			return document(normalizedModpackId, newest, activeState);
		GenerationJsons.HeadDocumentFields head = headDocument(normalizedModpackId);
		if (head != null && head.contentToken != null && !head.contentToken.isBlank() && head.policySha1 != null && !head.policySha1.isBlank()) {
			try {
				if (newest.contentToken().equals(HashUtils.normalizeSha1(head.contentToken)) && newest.policySha1().equals(HashUtils.normalizeSha1(head.policySha1))) return PackDocument.fromFields(head);
			} catch (RuntimeException ignored) {
				// An incomplete or unusable head is not a document; the witnessed fold below is the reconstruction path.
			}
		}
		return document(normalizedModpackId, newest, activeState);
	}

	/** One mirror generation's document: the entry's policy from the CAS, and the exact active-state ledger when that generation is active, else the mirror replay. */
	public PackDocument document(String modpackId, JournalEntry entry) throws IOException {
		return document(modpackId, entry, storage.readActiveState());
	}

	public PackDocument document(String modpackId, JournalEntry entry, ClientStorageJsons.ClientGenerationStateFields activeState) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		if (activeState != null && activeState.modpackId.equals(normalizedModpackId) && activeState.contentToken.equals(entry.contentToken()))
			return document(normalizedModpackId, entry, OwnershipLedger.fromFields(activeState.ownershipLedger));
		return document(normalizedModpackId, entry, replayedLedger(normalizedModpackId, entry));
	}

	GroupManifest manifestForGeneration(String modpackId, String contentToken) throws IOException {
		return policyDocument(mirrorEntry(modpackId, contentToken).policySha1());
	}

	/**
	 * Whether one mirror generation can be restored without the server: its policy document sits in the client CAS and every
	 * object of its folded tree is in the CAS or still materialized at its live path. The server hosts only head objects, so
	 * for a non-head generation the client's own bytes are the only source; the plan-time acquisition stays the final judge.
	 */
	public boolean locallyRestorable(String modpackId, JournalEntry entry) throws IOException {
		ModpackId.requireValid(modpackId);
		GroupManifest manifest;
		try {
			manifest = policyDocument(entry.policySha1());
		} catch (IOException unavailable) {
			return false;
		}
		FileCache cache = storage.identity().files;
		for (var pathEntry : ContentTree.fromManifest(manifest).files().entrySet()) {
			for (ContentRef file : pathEntry.getValue()) {
				if (FileIntegrity.matchesNamed(storage.objectFile(file.sha1()), file.size(), file.sha1(), cache)) continue;
				if (FileIntegrity.matchesObject(storage.gamePath(pathEntry.getKey()), storage.objectFile(file.sha1()), file.size(), file.sha1(), cache)) continue;
				return false;
			}
		}
		return true;
	}

	private void requirePolicyObject(String hash) throws IOException {
		Path object = storage.objectFile(hash);
		if (!Files.exists(object, LinkOption.NOFOLLOW_LINKS)) throw new MissingGenerationContentException("Client policy document is missing: " + hash);
		if (Files.isSymbolicLink(object) || !Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Client policy document is not a regular file: " + object);
	}

	/** One policy document from the client CAS; policy objects are never collected, so witnessed generations stay foldable. */
	public GroupManifest policyDocument(String policySha1) throws IOException {
		String hash = ClientObjectStore.normalizeHash(policySha1);
		requirePolicyObject(hash);
		Path object = storage.objectFile(hash);
		try {
			ModpackJsons.CompleteModpackContentFields fields = ConfigTools.read(object, ModpackJsons.CompleteModpackContentFields.class, LegacyPolicyMigration::policyDocument)
					.orElseThrow(() -> new IOException("Client policy document is empty: " + object));
			return GroupManifestValidator.validate(fields);
		} catch (RuntimeException e) {
			if (e instanceof ConfigTools.ConfigException && e.getCause() instanceof IOException unreadable) throw unreadable;
			throw new IOException("Client policy document is invalid: " + object, e);
		}
	}

	/** Deletes every retained local artifact for one inactive modpack and collects objects no longer referenced by another pack. */
	public void forgetModpack(String modpackId) throws IOException {
		ClientStorageMutation.run(storage, () -> {
			forgetModpackLocked(modpackId);
			return null;
		});
	}

	private void forgetModpackLocked(String modpackId) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		if (Files.exists(storage.transactionFile(), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Cannot forget a modpack while an update transaction is active");
		ClientStorageJsons.ClientGenerationStateFields activeState = storage.readActiveState();
		if (activeState != null && normalizedModpackId.equals(activeState.modpackId)) throw new IOException("Cannot forget the active modpack");
		RelayConsent.setRelayed(storage, normalizedModpackId, false);
		if (storage.stateFiles().read().compactionReceipts.containsKey(normalizedModpackId)) {
			storage.stateFiles().update(state -> state.compactionReceipts.remove(normalizedModpackId));
		}
		storage.clearOverlay(normalizedModpackId);
		if (!StateHistory.referencedModpackIdsLocked(storage).contains(normalizedModpackId)) FileTrees.delete(storage.historyPackDirectory(normalizedModpackId));
		FileTrees.delete(storage.connectionFile(normalizedModpackId).getParent());
		storage.selections().remove(normalizedModpackId);
		ClientObjectStore.pruneUnreachableObjects(storage);
	}

	Set<String> pruneUnreferencedMirrorsLocked(Set<String> candidates) throws IOException {
		Set<String> timelinePacks = StateHistory.referencedModpackIdsLocked(storage);
		Set<String> archived = new TreeSet<>();
		for (String modpackId : candidates) {
			if (!Files.exists(storage.historyPackDirectory(modpackId), LinkOption.NOFOLLOW_LINKS)) continue;
			if (hasLocalState(modpackId)) continue;
			if (timelinePacks.contains(modpackId)) archived.add(modpackId);
			else FileTrees.delete(storage.historyPackDirectory(modpackId));
		}
		return Set.copyOf(archived);
	}

	/** The boundary marker of one pack's last manual compaction; purely informational state for the storage UI. */
	public record CompactionReceipt(String modpackId, long boundarySeq, Instant compactedAt, long reclaimedObjectCount, long reclaimedObjectBytes) {
		public CompactionReceipt {
			modpackId = ModpackId.requireValid(modpackId);
			compactedAt = Objects.requireNonNull(compactedAt, "compactedAt");
			if (boundarySeq < 1 || reclaimedObjectCount < 0 || reclaimedObjectBytes < 0) throw new IllegalArgumentException("Client compaction receipt values are invalid");
		}
	}

	/** The receipt of one explicitly requested compaction pass: the shared object collection plus every pack's new boundary marker. */
	public record CompactionResult(ClientObjectStore.PruneResult collection, List<CompactionReceipt> receipts) {
		public CompactionResult {
			collection = Objects.requireNonNull(collection, "collection");
			receipts = List.copyOf(receipts);
		}
	}

	/**
	 * Manually compacts the local history per decision 11: per pack it keeps the active and the newest generation's
	 * content objects plus every mirror entry's policy document, and deletes the content objects only older generations
	 * still name, together with the trimmed generations' generated-copy state. The mirror, the active state, overlays,
	 * and every instance state-history pin are never touched, so a checkpoint the timeline still names cannot lose its
	 * bytes. Refuses while an update transaction is active, and writes each pack's boundary marker after the objects
	 * are reclaimed.
	 */
	public CompactionResult compact() throws IOException {
		return ClientStorageMutation.run(storage, this::compactLocked);
	}

	private CompactionResult compactLocked() throws IOException {
		if (Files.exists(storage.transactionFile(), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Cannot compact client history while an update transaction is active: " + storage.transactionFile());
		// Fetch caches can go, but a removed pack's mirror is the identity record its retained instance snapshots restore.
		Set<String> archivedMirrors = pruneUnreferencedMirrorsLocked(Set.copyOf(mirroredPackIds()));
		ExpectedSizes kept = new ExpectedSizes();
		List<KeptPack> keptPacks = new ArrayList<>();
		ClientStorageJsons.ClientGenerationStateFields activeState = storage.readActiveState();
		for (String modpackId : installedPackIds()) {
			List<JournalEntry> entries = journalEntries(modpackId);
			for (JournalEntry entry : entries) if (ClientObjectStore.holdsObject(storage, entry.policySha1())) kept.optional(entry.policySha1(), -1, "kept policy document");
			if (!entries.isEmpty()) {
				JournalEntry newest = entries.get(entries.size() - 1);
				retainGenerationContent(policyDocument(newest.policySha1()), kept);
				keptPacks.add(new KeptPack(modpackId, newest.seq()));
			}
			if (activeState != null && activeState.modpackId.equals(modpackId) && activeState.manifest == null) {
				// The sweep pins the active generation from the pointer; only a pointer written before it carried its
				// manifest still needs the mirror to say which objects those are.
				retainGenerationContent(policyDocument(mirrorEntry(modpackId, activeState.contentToken).policySha1()), kept);
			}
		}
		for (var claim : ClientObjectStore.collectMirrorClaims(storage, archivedMirrors).entrySet())
			kept.optional(claim.getKey(), claim.getValue(), "timeline-restorable pack history");
		ClientObjectStore.collectNonHistoryReferences(storage, kept);
		ClientObjectStore.PruneResult collection = ClientObjectStore.collectUnreachableObjects(storage, kept);
		List<CompactionReceipt> receipts = new ArrayList<>();
		for (KeptPack pack : keptPacks) receipts.add(writeCompactionReceipt(pack.modpackId(), pack.boundarySeq(), collection));
		return new CompactionResult(collection, receipts);
	}

	/** The content objects of one kept generation: every file of its folded policy tree. */
	private void retainGenerationContent(GroupManifest manifest, ExpectedSizes kept) throws IOException {
		retainGeneration(ContentTree.fromManifest(manifest), kept, "kept generation content");
	}

	private CompactionReceipt writeCompactionReceipt(String modpackId, long boundarySeq, ClientObjectStore.PruneResult collection) throws IOException {
		CompactionReceipt receipt = new CompactionReceipt(modpackId, boundarySeq, Instant.now(), collection.deletedObjectCount(), collection.deletedObjectBytes());
		ClientStorageJsons.ClientCompactionReceiptFields fields = new ClientStorageJsons.ClientCompactionReceiptFields();
		fields.modpackId = receipt.modpackId();
		fields.boundarySeq = receipt.boundarySeq();
		fields.compactedAt = receipt.compactedAt().toString();
		fields.reclaimedObjectCount = receipt.reclaimedObjectCount();
		fields.reclaimedObjectBytes = receipt.reclaimedObjectBytes();
		storage.stateFiles().update(state -> state.compactionReceipts.put(modpackId, fields));
		return receipt;
	}

	public Optional<CompactionReceipt> compactionReceipt(String modpackId) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		ClientStorageJsons.ClientCompactionReceiptFields fields = storage.stateFiles().read().compactionReceipts.get(normalizedModpackId);
		if (fields == null) return Optional.empty();
		if (!normalizedModpackId.equals(fields.modpackId)) throw new IOException("Client compaction receipt identity is invalid for " + normalizedModpackId);
		try {
			return Optional.of(new CompactionReceipt(normalizedModpackId, fields.boundarySeq, Instant.parse(fields.compactedAt), fields.reclaimedObjectCount, fields.reclaimedObjectBytes));
		} catch (RuntimeException e) {
			throw new IOException("Client compaction receipt is invalid for " + normalizedModpackId, e);
		}
	}

	private record KeptPack(String modpackId, long boundarySeq) {}

	/** Whether the active pack runs detached: local sovereignty, no forced rewrites, syncing only on an explicit attach. */
	public boolean isDetached(String modpackId) throws IOException {
		return storage.isDetached(modpackId);
	}

	/**
	 * Declining a reviewed advance detaches the active pack: the player refused the server's generation, so nothing
	 * syncs until they attach. A decline without an active state, or of the already-active generation, cannot detach.
	 */
	public void detachOnDeclinedAdvance(String modpackId, String offeredToken) throws IOException {
		String activeToken = activeToken(modpackId);
		if (activeToken == null || activeToken.equals(HashUtils.normalizeSha1(offeredToken))) return;
		declareDetached(modpackId);
	}

	/**
	 * Points the active pointer at the pack the restored tree ran, and nowhere when it ran none. Claims never move: a
	 * restore is a file operation, so the selection store is left exactly as the player last consented it. A pack the
	 * snapshot names but this client no longer claims is not resurrected; a generation whose policy the mirror cannot
	 * rebuild clears the pointer instead of letting it describe a tree it does not carry. The restored pack is detached
	 * because the restored tree is not the head the next join would sync to.
	 */
	boolean reconcileActiveClaim(InstanceTree target) throws IOException {
		InstanceTree.LiveIdentity identity = target.identity();
		ClientStorageJsons.ClientGenerationStateFields current = storage.readActiveState();
		String modpackId = identity.activeModpackId();
		if (modpackId.isEmpty()) return clearActivePointer(current);
		if (!hasLocalState(modpackId)) {
			LOGGER.info("Timeline restore names {} but this client no longer claims it; clearing the active pointer", modpackId);
			return clearActivePointer(current);
		}
		PackDocument document = snapshotDocument(modpackId, identity.contentToken());
		if (document == null) {
			LOGGER.warn("Timeline restore cannot rebuild the {} generation {}; clearing the active pointer so it cannot describe another tree", modpackId, identity.contentToken());
			return clearActivePointer(current);
		}
		SelectionIntent applied = appliedSelection(identity, modpackId);
		if (current != null && modpackId.equals(current.modpackId) && document.contentToken().equals(current.contentToken) && current.detached
				&& current.selection != null && current.selection.toIntent().equals(applied))
			return false;
		unprotectProjection();
		InstanceTree.TrackedFile bundle = target.file(UpdatePlan.Root.GAME_DIR, "", ModpackPathPolicy.generatedBundlePath());
		storage.writeActiveState(document, applied, true,
				bundle == null ? null : new UpdatePlan.NestedCopy(ModpackPathPolicy.generatedBundlePath(), bundle.sha1(), bundle.size()));
		return true;
	}

	private boolean clearActivePointer(ClientStorageJsons.ClientGenerationStateFields current) throws IOException {
		if (current == null) return false;
		storage.clearActiveState();
		return true;
	}

	/** The generation the snapshot ran: its own mirror entry when still retained, the newest generation as the fallback. */
	private PackDocument snapshotDocument(String modpackId, String contentToken) throws FileSystemException {
		try {
			if (!contentToken.isEmpty()) {
				for (JournalEntry entry : journalEntries(modpackId))
					if (entry.contentToken().equals(contentToken)) return document(modpackId, entry);
				LOGGER.info("Timeline snapshot generation {} of {} is no longer in the mirror; pointing at the newest generation", contentToken, modpackId);
			}
			return newestDocument(modpackId);
		} catch (FileSystemException e) {
			throw e;
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Cannot rebuild the {} generation {} from the mirror and CAS", modpackId, contentToken, e);
			return null;
		}
	}

	/** The restored tree's own group choice, with the platform the player's stored desire carries; claims are never rewritten here. */
	private SelectionIntent appliedSelection(InstanceTree.LiveIdentity identity, String modpackId) {
		SelectionIntent stored = storage.selections().get(modpackId).orElse(null);
		SelectionIntent applied = identity.selection() == null ? stored : identity.selection();
		if (applied == null) return SelectionIntent.DEFAULTS;
		return stored == null ? applied : applied.withPlatform(stored.platform());
	}

	/**
	 * Declares local sovereignty over the active pack: no sync until an explicit attach, and the active projection
	 * loses its immutability so the owner can edit, delete, and rearrange every file of the kept state. The files are
	 * made private first: a crash between the two leaves an attached pack whose rows are already copies, which the
	 * next projection commit re-links, where the other order would leave a detached pack that silently stays sealed.
	 */
	public void declareDetached(String modpackId) throws IOException {
		boolean wasDetached = storage.isDetached(modpackId);
		unprotectProjection();
		storage.setDetached(modpackId, true);
		if (!wasDetached) LOGGER.info("Modpack {} is detached: every file stays as it is and server updates stop until you resume syncing", modpackId);
	}

	/**
	 * One pass that puts projection ownership back where the durable flag says it belongs, and does nothing when it
	 * already is. Attaching re-seals what a detach left private; detaching frees what an attach left sealed. Every
	 * attach exit and every projection commit calls it, so a crash in either direction is repaired by the next run instead
	 * of leaving a half-owned projection behind.
	 */
	public void reconcileProjectionOwnership() throws IOException {
		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		if (active == null) return;
		Path activeDirectory = storage.activeDirectory();
		if (!Files.isDirectory(activeDirectory, LinkOption.NOFOLLOW_LINKS)) return;
		if (FileTrees.isRedirectingLink(activeDirectory)) {
			LOGGER.warn("Leaving the active projection as it is: the managed root is a symbolic link: {}", activeDirectory);
			return;
		}
		if (active.detached) unprotectProjection();
		else resealProjection();
	}

	/**
	 * Detach: every projection file that still shares an inode with a CAS object becomes a private copy, and every
	 * file loses the read-only policy. A file that cannot be taken fails loudly - a half-detached pack would keep
	 * sealing files the player was promised, and the object behind a shared inode would stay editable.
	 */
	private void unprotectProjection() throws IOException {
		Path active = storage.activeDirectory();
		if (!Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS)) return;
		if (FileTrees.isRedirectingLink(active)) {
			LOGGER.warn("Leaving the active projection protected: the managed root is a symbolic link: {}", active);
			return;
		}
		Files.walkFileTree(active, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
				// A junction is a directory to Java but opens its target; skipping it keeps every external file out
				// of the detach, which only ever speaks for files this projection actually owns.
				if (!directory.equals(active) && FileTrees.isRedirectingLink(directory)) return FileVisitResult.SKIP_SUBTREE;
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
				if (!attributes.isRegularFile()) return FileVisitResult.CONTINUE;
				breakSharedObjectLink(file, storage.identity().files);
				ImmutableFiles.unprotect(file);
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
				throw failure;
			}
		});
	}

	/**
	 * Attach: every projection file whose bytes are a CAS object again becomes that object's hard link, so the store
	 * and the projection share one inode and one sealed policy again. A row the store holds no copy of is the player's
	 * own file or a generation this client never fetched; it is left alone and the next projection commit decides it.
	 */
	private void resealProjection() throws IOException {
		Path active = storage.activeDirectory();
		int relinked = 0;
		int keptCopies = 0;
		IOException firstLinkFailure = null;
		FileCache cache = storage.identity().files;
		for (Path file : projectionFiles(active)) {
			try {
				// A sealed file cannot be rewritten in place, so the immutable tripwire answers it from one stat; an
				// unsealed copy is the player's until this pass re-links it, so it needs the one that also proves a
				// same-tick rewrite before its bytes are allowed to become an object's.
				String hash = ImmutableFiles.isProtected(file) ? cache.getOrComputeHashImmutable(file) : cache.getOrComputeHashEditable(file);
				Path object = HashUtils.isSha1(hash) ? storage.objectFile(HashUtils.normalizeSha1(hash)) : null;
				if (object == null || !Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) continue;
				if (FileIntegrity.sameInode(file, object)) {
					ImmutableFiles.protect(file);
					continue;
				}
				IOException failure = relink(file, object);
				if (failure == null) {
					relinked++;
					continue;
				}
				keptCopies++;
				if (firstLinkFailure == null) firstLinkFailure = failure;
				ImmutableFiles.protect(file);
			} catch (IOException e) {
				LOGGER.warn("Cannot re-seal {}: it stays the file it is until the next sync", file, e);
			}
		}
		if (relinked > 0) LOGGER.info("Re-linked {} projection files to the shared store after the pack was attached again", relinked);
		if (keptCopies > 0)
			LOGGER.warn("{} projection files stay verified copies: the store and the projection cannot share a hard link ({})", keptCopies, firstLinkFailure);
	}

	/** The regular files of the active projection, with every unreadable entry named rather than skipped silently. */
	private List<Path> projectionFiles(Path active) throws IOException {
		List<Path> files = new ArrayList<>();
		Files.walkFileTree(active, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
				if (!directory.equals(active) && FileTrees.isRedirectingLink(directory)) return FileVisitResult.SKIP_SUBTREE;
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
				if (attributes.isRegularFile()) files.add(file);
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFileFailed(Path file, IOException failure) {
				LOGGER.warn("Cannot read {} while re-sealing the projection: it stays as it is", file, failure);
				return FileVisitResult.CONTINUE;
			}
		});
		return files;
	}

	/** Publishes {@code object} as a hard link over {@code file}, or returns why this store pair cannot link. */
	private static IOException relink(Path file, Path object) {
		Path temporary = file.resolveSibling("." + file.getFileName() + DurableFiles.TEMPORARY_SUFFIX);
		try {
			Files.deleteIfExists(temporary);
			Files.createLink(temporary, object);
		} catch (IOException | UnsupportedOperationException unsupported) {
			return unsupported instanceof IOException failure ? failure : new IOException("This filesystem cannot create hard links", unsupported);
		}
		try {
			DurableFiles.replace(temporary, file);
			return null;
		} catch (IOException failed) {
			try {
				Files.deleteIfExists(temporary);
			} catch (IOException deleteFailure) {
				// The temporary of a failed replace stays as evidence; the file itself is untouched.
				LOGGER.warn("Could not delete the failed replace temporary {}", temporary, deleteFailure);
			}
			return failed;
		}
	}

	private void breakSharedObjectLink(Path file, FileCache cache) throws IOException {
		String hash = cache.getHashOrNull(file);
		if (hash == null) hash = HashUtils.hashFile(file);
		if (!HashUtils.isSha1(hash)) return;
		hash = HashUtils.normalizeSha1(hash);
		Path object = storage.objectFile(hash);
		if (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS) || !FileIntegrity.sameInode(file, object)) return;
		VerifiedFileTransfer.publish(VerifiedFileTransfer.Request.of(object, file, Files.size(file), hash, VerifiedFileTransfer.How.COPY,
				VerifiedFileTransfer.Collision.ALWAYS_REPLACE, VerifiedFileTransfer.Protection.MUTABLE).cache(cache));
	}

	/**
	 * Whether the server head is the generation the active state already points at. Token equality says nothing about
	 * content: a detached pack may have edited any file of its generation, so this only informs the join prompt and
	 * never moves the flag. Detachment ends only by an explicit attach.
	 */
	public boolean headMatchesActive(String modpackId, String headToken) throws IOException {
		String activeToken = activeToken(modpackId);
		return activeToken != null && activeToken.equals(HashUtils.normalizeSha1(headToken));
	}

	private String activeToken(String modpackId) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = storage.readActiveState();
		return state != null && state.modpackId.equals(ModpackId.requireValid(modpackId)) ? state.contentToken : null;
	}

	/** One mirror generation's document: its policy from the CAS, the carried ledger, and the track the head mirror names. */
	private PackDocument document(String modpackId, JournalEntry entry, OwnershipLedger ledger) throws IOException {
		try {
			return new PackDocument(policyDocument(entry.policySha1()), entry.contentToken(), entry.policySha1(), entry.createdAt(), ledger,
					advertisedTrack(modpackId, entry.contentToken(), entry.policySha1()));
		} catch (IOException e) {
			throw e;
		} catch (RuntimeException e) {
			throw new IOException("Client generation could not be reconstructed from the journal mirror: " + entry.contentToken(), e);
		}
	}

	/** The advertised track's hash when the head mirror names this exact generation; the mirror is the only offline record of the track. */
	private String advertisedTrack(String modpackId, String contentToken, String policySha1) throws IOException {
		GenerationJsons.HeadDocumentFields head = headDocument(modpackId);
		return head != null && contentToken.equals(head.contentToken) && policySha1.equals(head.policySha1) ? head.waitingMusicSha1 : "";
	}

	/**
	 * One mirror can carry several generations per content token: a policy-only publish changes the policy document
	 * while the file tree - and with it the token - stays put. Resolution is newest-first and prefers the newest entry
	 * whose policy document the client witnessed, because the CAS only ever stores policies of fetched heads and older
	 * same-token policies may never have existed locally. An entry whose policy object is absent can never silently
	 * stand in for one that is present; when nothing reconstructs, the newest token match is returned for its
	 * missing-object error, naming the policy sha1 the server currently serves.
	 */
	private Optional<JournalEntry> findMirrorEntry(String modpackId, String contentToken) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		String normalizedToken = HashUtils.normalizeSha1(contentToken);
		JournalEntry newest = null;
		JournalEntry newestWitnessed = null;
		for (JournalEntry entry : journalEntries(normalizedModpackId)) {
			if (!entry.contentToken().equals(normalizedToken)) continue;
			newest = entry;
			if (Files.exists(storage.objectFile(ClientObjectStore.normalizeHash(entry.policySha1())), LinkOption.NOFOLLOW_LINKS)) newestWitnessed = entry;
		}
		if (newestWitnessed != null) return Optional.of(newestWitnessed);
		return Optional.ofNullable(newest);
	}

	private JournalEntry mirrorEntry(String modpackId, String contentToken) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		String normalizedToken = HashUtils.normalizeSha1(contentToken);
		return findMirrorEntry(normalizedModpackId, normalizedToken)
				.orElseThrow(() -> new IOException("The journal mirror has no entry for generation " + normalizedToken + ": " + normalizedModpackId));
	}

	/**
	 * The mirror-replay ledger for one entry: policy documents this client has in CAS are folded forward. Entries whose
	 * policy was never fetched (prefix or hole) are skipped; the server hosts only the current head, so those objects
	 * cannot appear later. The target itself must be witnessed.
	 */
	private OwnershipLedger replayedLedger(String modpackId, JournalEntry target) throws IOException {
		OwnershipLedger ledger = null;
		int unwitnessed = 0;
		for (JournalEntry entry : journalEntries(modpackId)) {
			GroupManifest manifest;
			try {
				manifest = policyDocument(entry.policySha1());
			} catch (MissingGenerationContentException unavailable) {
				if (entry.seq() == target.seq()) {
					if (ledger == null)
						throw new MissingGenerationContentException("No stored policy document reconstructs generation " + target.contentToken() + " of " + modpackId + "; its " + (unwitnessed + 1)
								+ " journal entries are history this client never fetched, and one sync stores the newest");
					throw unavailable;
				}
				unwitnessed++;
				continue;
			}
			if (!modpackId.equals(manifest.modpackId())) throw new IOException("Cached policy document belongs to another modpack: " + entry.policySha1());
			ledger = OwnershipLedger.materialize(ledger == null ? OwnershipLedger.empty(manifest.modpackId()) : ledger, manifest);
			if (entry.seq() == target.seq()) return ledger;
		}
		// Nothing folded at all means no entry's policy document is on this machine, which is an unsynced pack rather
		// than a damaged mirror. Saying "the mirror never reaches the entry" points the reader at the wrong file.
		if (ledger == null)
			throw new MissingGenerationContentException("No stored policy document reconstructs generation " + target.contentToken()
					+ " of " + modpackId + "; its " + unwitnessed + " journal entries are history this client never fetched, and one sync stores the newest");
		throw new IOException("The journal mirror holds no entry " + target.seq() + " for " + modpackId);
	}
}
