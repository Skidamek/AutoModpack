package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.ModpackContentTools;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.LegacyPolicyMigration;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The per-pack head and journal replicas a server fetch writes, and the policy documents their entries name in the client CAS. */
public final class PackMirror {
	/*
	 * A journal mirror is replaced whole by an atomic rename, so parsed entries stay valid while the file's
	 * (fileKey, mtime, size) is unchanged. The file key is part of the key because a replacement can keep the byte
	 * length and a preserved modification time, and a coarse filesystem clock can hide a rewrite behind the same
	 * timestamp. Joins and sweeps parse the same mirror several times per pass; the memo turns every repeat into a
	 * stat. An asided copy is never memoized - the aside changes the file underneath - and the map is capped so a
	 * long-lived process cannot keep every game instance's mirror entries in heap forever.
	 */
	private static final int MAX_VERIFIED_MIRRORS = 64;
	private static final Map<Path, VerifiedMirror> VERIFIED_MIRRORS = new LinkedHashMap<>(16, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<Path, VerifiedMirror> eldest) {
			return size() > MAX_VERIFIED_MIRRORS;
		}
	};

	private record VerifiedMirror(long modifiedNanos, long size, String fileKey, List<JournalEntry> entries) {}

	private final ClientStorage storage;

	public PackMirror(ClientStorage storage) {
		this.storage = Objects.requireNonNull(storage);
	}

	/** The parsed per-pack head replica, or null when none exists yet. Unusable content is set aside as evidence and reads as absent. */
	public GenerationJsons.HeadDocumentFields headDocument(String modpackId) throws IOException {
		Path file = storage.historyHeadFile(modpackId);
		if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
		if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Client head mirror is not a regular file: " + file);
		}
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
			if (verified == null || !modpackId.equals(verified.policy.modpackId)) {
				throw new IOException("Fetched head document changed while it was swapped into the mirror");
			}
			Path mirror = storage.historyHeadFile(modpackId);
			Files.createDirectories(mirror.getParent());
			DurableFiles.replace(fetchedFile, mirror);
			return null;
		});
	}

	/** GC's head reader: a head this CAS cannot read throws, so collection refuses instead of dropping the waiting track. */
	GenerationJsons.HeadDocumentFields headDocumentForCollection(String modpackId) throws IOException {
		Path file = storage.historyHeadFile(modpackId);
		if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
		if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Client head mirror is not a regular file: " + file);
		}
		try {
			return ModpackContentTools.readHeadDocument(file);
		} catch (RuntimeException e) {
			throw new IOException("Client head mirror is unreadable: " + file, e);
		}
	}

	/** Every journal entry of the pack's mirror, or an empty list when no mirror exists yet. Unusable content is set aside as evidence and reads as empty. */
	public List<JournalEntry> journalEntries(String modpackId) throws IOException {
		Path file = storage.historyJournalFile(modpackId);
		if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return List.of();
		if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Client journal mirror is not a regular file: " + file);
		}
		// One native stat on Windows instead of a Java attribute call, and the same fields the memo compares.
		FileCache.StatSnapshot snapshot = FileCache.statSnapshot(file);
		FileCache.FileFingerprint fingerprint = snapshot.fingerprint();
		VerifiedMirror memo;
		synchronized (VERIFIED_MIRRORS) {
			memo = VERIFIED_MIRRORS.get(file);
		}
		if (memo != null && memo.modifiedNanos() == fingerprint.lastModifiedNanos() && memo.size() == fingerprint.size()
				&& Objects.equals(memo.fileKey(), fingerprint.fileKey())) {
			return memo.entries();
		}
		try {
			List<JournalEntry> entries = Journal.openComplete(file).entries();
			synchronized (VERIFIED_MIRRORS) {
				VERIFIED_MIRRORS.put(
						file, new VerifiedMirror(
								fingerprint.lastModifiedNanos(), fingerprint.size(), fingerprint.fileKey(), entries));
			}
			return entries;
		} catch (Journal.UnusableContentException e) {
			synchronized (VERIFIED_MIRRORS) {
				VERIFIED_MIRRORS.remove(file);
			}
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
		if (!beforeParse.isTrackedRegularFile()) {
			throw new IOException("Fetched journal is not a regular file: " + fetchedFile);
		}
		List<JournalEntry> entries = Journal.openComplete(fetchedFile).entries();
		FileCache.StatSnapshot afterParse = FileCache.statSnapshot(fetchedFile);
		if (!sameContentStat(beforeParse, afterParse)) {
			throw new IOException("Fetched journal changed while it was parsed");
		}
		ClientStorageMutation.run(storage, () -> {
			if (!sameContentStat(afterParse, FileCache.statSnapshot(fetchedFile))) {
				throw new IOException("Fetched journal changed while it was swapped into the mirror");
			}
			Path mirror = storage.historyJournalFile(modpackId);
			Files.createDirectories(mirror.getParent());
			DurableFiles.replace(fetchedFile, mirror);
			FileCache.FileFingerprint fingerprint = FileCache.statSnapshot(mirror).fingerprint();
			synchronized (VERIFIED_MIRRORS) {
				VERIFIED_MIRRORS.put(
						mirror, new VerifiedMirror(
								fingerprint.lastModifiedNanos(), fingerprint.size(), fingerprint.fileKey(), entries));
			}
			return null;
		});
	}

	/** Identity, size or modification time moved; the change time is left out because scanners touch it without writing. */
	private static boolean sameContentStat(FileCache.StatSnapshot a, FileCache.StatSnapshot b) {
		FileCache.FileFingerprint x = a.fingerprint(), y = b.fingerprint();
		return x.size() == y.size() && x.lastModifiedNanos() == y.lastModifiedNanos()
				&& Objects.equals(x.fileKey(), y.fileKey());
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
				if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
					throw new IOException("Client journal mirrors contain an unsupported entry: " + path);
				}
				ids.add(ModpackId.requireValid(path.getFileName().toString()));
			}
			return List.copyOf(ids);
		}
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
				if (FileIntegrity.matchesNamed(storage.objectFile(file.sha1()), file.size(), file.sha1(), cache)) {
					continue;
				}
				if (FileIntegrity.matchesObject(
						storage.gamePath(pathEntry.getKey()), storage.objectFile(file.sha1()), file.size(), file.sha1(),
						cache)) {
					continue;
				}
				return false;
			}
		}
		return true;
	}

	private void requirePolicyObject(String hash) throws IOException {
		Path object = storage.objectFile(hash);
		if (!Files.exists(object, LinkOption.NOFOLLOW_LINKS)) {
			throw new MissingGenerationContentException("Client policy document is missing: " + hash);
		}
		if (Files.isSymbolicLink(object) || !Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Client policy document is not a regular file: " + object);
		}
	}

	/** One policy document from the client CAS; policy objects are never collected, so witnessed generations stay foldable. */
	public GroupManifest policyDocument(String policySha1) throws IOException {
		String hash = ClientObjectStore.normalizeHash(policySha1);
		requirePolicyObject(hash);
		Path object = storage.objectFile(hash);
		try {
			ModpackJsons.CompleteModpackContentFields fields = ConfigTools.read(
					object, ModpackJsons.CompleteModpackContentFields.class, LegacyPolicyMigration::policyDocument)
					.orElseThrow(() -> new IOException("Client policy document is empty: " + object));
			return GroupManifestValidator.validate(fields);
		} catch (RuntimeException e) {
			if (e instanceof ConfigTools.ConfigException && e.getCause() instanceof IOException unreadable) {
				throw unreadable;
			}
			throw new IOException("Client policy document is invalid: " + object, e);
		}
	}

	/** One mirror generation's document: its policy from the CAS, the carried ledger, and the track the head mirror names. */
	PackDocument document(String modpackId, JournalEntry entry, OwnershipLedger ledger) throws IOException {
		try {
			return new PackDocument(
					policyDocument(entry.policySha1()), entry.contentToken(), entry.policySha1(), entry.createdAt(),
					ledger, advertisedTrack(modpackId, entry.contentToken(), entry.policySha1()));
		} catch (IOException e) {
			throw e;
		} catch (RuntimeException e) {
			throw new IOException(
					"Client generation could not be reconstructed from the journal mirror: " + entry.contentToken(), e);
		}
	}

	/** The advertised track's hash when the head mirror names this exact generation; the mirror is the only offline record of the track. */
	String advertisedTrack(String modpackId, String contentToken, String policySha1) throws IOException {
		GenerationJsons.HeadDocumentFields head = headDocument(modpackId);
		return head != null && contentToken.equals(head.contentToken) && policySha1.equals(head.policySha1)
				? head.waitingMusicSha1
				: "";
	}

	/**
	 * One mirror can carry several generations per content token: a policy-only publish changes the policy document
	 * while the file tree - and with it the token - stays put. Resolution is newest-first and prefers the newest entry
	 * whose policy document the client witnessed, because the CAS only ever stores policies of fetched heads and older
	 * same-token policies may never have existed locally. An entry whose policy object is absent can never silently
	 * stand in for one that is present; when nothing reconstructs, the newest token match is returned for its
	 * missing-object error, naming the policy sha1 the server currently serves.
	 */
	Optional<JournalEntry> findMirrorEntry(String modpackId, String contentToken) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		String normalizedToken = HashUtils.normalizeSha1(contentToken);
		JournalEntry newest = null;
		JournalEntry newestWitnessed = null;
		for (JournalEntry entry : journalEntries(normalizedModpackId)) {
			if (!entry.contentToken().equals(normalizedToken)) continue;
			newest = entry;
			if (Files.exists(
					storage.objectFile(ClientObjectStore.normalizeHash(entry.policySha1())),
					LinkOption.NOFOLLOW_LINKS)) {
				newestWitnessed = entry;
			}
		}
		if (newestWitnessed != null) return Optional.of(newestWitnessed);
		return Optional.ofNullable(newest);
	}

	JournalEntry mirrorEntry(String modpackId, String contentToken) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		String normalizedToken = HashUtils.normalizeSha1(contentToken);
		return findMirrorEntry(normalizedModpackId, normalizedToken).orElseThrow(
				() -> new IOException(
						"The journal mirror has no entry for generation " + normalizedToken + ": "
								+ normalizedModpackId));
	}

	/**
	 * The mirror-replay ledger for one entry: policy documents this client has in CAS are folded forward. Entries whose
	 * policy was never fetched (prefix or hole) are skipped; the server hosts only the current head, so those objects
	 * cannot appear later. The target itself must be witnessed.
	 */
	OwnershipLedger replayedLedger(String modpackId, JournalEntry target) throws IOException {
		OwnershipLedger ledger = null;
		int unwitnessed = 0;
		for (JournalEntry entry : journalEntries(modpackId)) {
			GroupManifest manifest;
			try {
				manifest = policyDocument(entry.policySha1());
			} catch (MissingGenerationContentException unavailable) {
				if (entry.seq() == target.seq()) {
					if (ledger == null) {
						throw new MissingGenerationContentException(
								"No stored policy document reconstructs generation " + target.contentToken() + " of "
										+ modpackId + "; its " + (unwitnessed + 1)
										+ " journal entries are history this client never fetched, and one sync stores the newest");
					}
					throw unavailable;
				}
				unwitnessed++;
				continue;
			}
			if (!modpackId.equals(manifest.modpackId())) {
				throw new IOException("Cached policy document belongs to another modpack: " + entry.policySha1());
			}
			ledger = OwnershipLedger
					.materialize(ledger == null ? OwnershipLedger.empty(manifest.modpackId()) : ledger, manifest);
			if (entry.seq() == target.seq()) return ledger;
		}
		// Nothing folded at all means no entry's policy document is on this machine, which is an unsynced pack rather
		// than a damaged mirror. Saying "the mirror never reaches the entry" points the reader at the wrong file.
		if (ledger == null) {
			throw new MissingGenerationContentException(
					"No stored policy document reconstructs generation " + target.contentToken() + " of " + modpackId
							+ "; its " + unwitnessed
							+ " journal entries are history this client never fetched, and one sync stores the newest");
		}
		throw new IOException("The journal mirror holds no entry " + target.seq() + " for " + modpackId);
	}
}
