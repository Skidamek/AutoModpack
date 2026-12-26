package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileCache.StatSnapshot;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.ModpackContentTools;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.LegacyPolicyMigration;
import pl.skidam.automodpack_core.protocol.LocalStorageException;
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

	private record VerifiedMirror(FileCache.FileFingerprint fingerprint, List<JournalEntry> entries) {}

	private static void memoize(Path file, FileCache.FileFingerprint fingerprint, List<JournalEntry> entries) {
		synchronized (VERIFIED_MIRRORS) {
			VERIFIED_MIRRORS.put(file, new VerifiedMirror(fingerprint, entries));
		}
	}

	private final ClientStorage storage;

	public PackMirror(ClientStorage storage) {
		this.storage = Objects.requireNonNull(storage);
	}

	/** The parsed per-pack head replica, or null when none exists yet. Unusable content is set aside as evidence and reads as absent. */
	public GenerationJsons.HeadDocumentFields headDocument(String modpackId) throws IOException {
		Path file = storage.historyHeadFile(modpackId);
		try {
			return readHead(file);
		} catch (ConfigTools.ConfigParseException e) {
			DurableFiles.setAside(file, "Client head mirror", e);
			return null;
		}
	}

	private static GenerationJsons.HeadDocumentFields readHead(Path file) throws IOException {
		if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
		requireMirrorFile(file, "Client head mirror");
		return ModpackContentTools.readHeadDocument(file);
	}

	private static void requireMirrorFile(Path file, String description) throws IOException {
		if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException(description + " is not a regular file: " + file);
		}
	}

	public void replaceHeadFrom(Path fetchedFile) throws IOException {
		GenerationJsons.HeadDocumentFields head = ModpackContentTools.readHeadDocument(fetchedFile);
		if (head == null) throw new IOException("Fetched head document is empty: " + fetchedFile);
		String modpackId = ModpackId.requireValid(head.policy.modpackId);
		swap(() -> {
			// Re-read under the lock so the swap publishes exactly the bytes that were verified.
			GenerationJsons.HeadDocumentFields verified = ModpackContentTools.readHeadDocument(fetchedFile);
			if (verified == null || !modpackId.equals(verified.policy.modpackId)) {
				throw new IOException("Fetched head document changed while it was swapped into the mirror");
			}
			Path mirror = storage.historyHeadFile(modpackId);
			Files.createDirectories(mirror.getParent());
			DurableFiles.replace(fetchedFile, mirror);
		});
	}

	/** GC's head reader: a head this CAS cannot read throws, so collection refuses instead of dropping the waiting track. */
	GenerationJsons.HeadDocumentFields headDocumentForCollection(String modpackId) throws IOException {
		Path file = storage.historyHeadFile(modpackId);
		try {
			return readHead(file);
		} catch (RuntimeException e) {
			throw new IOException("Client head mirror is unreadable: " + file, e);
		}
	}

	/** Every journal entry of the pack's mirror, or an empty list when no mirror exists yet. Unusable content is set aside as evidence and reads as empty. */
	public List<JournalEntry> journalEntries(String modpackId) throws IOException {
		Path file = storage.historyJournalFile(modpackId);
		if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return List.of();
		requireMirrorFile(file, "Client journal mirror");
		// One native stat on Windows instead of a Java attribute call, and the same fields the memo compares.
		FileCache.FileFingerprint fingerprint = FileCache.statSnapshot(file).fingerprint();
		VerifiedMirror memo;
		synchronized (VERIFIED_MIRRORS) {
			memo = VERIFIED_MIRRORS.get(file);
		}
		if (memo != null && sameContentStat(memo.fingerprint(), fingerprint)) return memo.entries();
		try {
			List<JournalEntry> entries = Journal.openComplete(file).entries();
			memoize(file, fingerprint, entries);
			return entries;
		} catch (Journal.UnusableContentException e) {
			synchronized (VERIFIED_MIRRORS) {
				VERIFIED_MIRRORS.remove(file);
			}
			DurableFiles.setAside(file, "Client journal mirror", e);
			return List.of();
		}
	}

	public void replaceJournalFrom(String modpackId, Path fetchedFile) throws IOException {
		ModpackId.requireValid(modpackId);
		StatSnapshot beforeParse = FileCache.statSnapshot(fetchedFile);
		if (!beforeParse.isTrackedRegularFile()) {
			throw new IOException("Fetched journal is not a regular file: " + fetchedFile);
		}
		List<JournalEntry> entries = Journal.openComplete(fetchedFile).entries();
		StatSnapshot afterParse = FileCache.statSnapshot(fetchedFile);
		if (!sameContentStat(beforeParse.fingerprint(), afterParse.fingerprint())) {
			throw new IOException("Fetched journal changed while it was parsed");
		}
		swap(() -> {
			if (!sameContentStat(afterParse.fingerprint(), FileCache.statSnapshot(fetchedFile).fingerprint())) {
				throw new IOException("Fetched journal changed while it was swapped into the mirror");
			}
			Path mirror = storage.historyJournalFile(modpackId);
			Files.createDirectories(mirror.getParent());
			DurableFiles.replace(fetchedFile, mirror);
			memoize(mirror, FileCache.statSnapshot(mirror).fingerprint(), entries);
		});
	}

	/** The document parsed, so a swap that fails is this computer's storage and not what the server sent. */
	private void swap(ClientStorageMutation.Action action) throws LocalStorageException {
		try {
			ClientStorageMutation.run(storage, action);
		} catch (IOException e) {
			throw new LocalStorageException("Cannot store the fetched modpack data", e);
		}
	}

	/** Identity, size or modification time moved; the change time is left out because scanners touch it without writing. */
	private static boolean sameContentStat(FileCache.FileFingerprint x, FileCache.FileFingerprint y) {
		return x.size() == y.size() && x.lastModifiedNanos() == y.lastModifiedNanos()
				&& Objects.equals(x.fileKey(), y.fileKey());
	}

	/** Every modpack id with a local journal mirror, consent or not: the mirror is cache a head fetch writes, never a record of an install. */
	public List<String> mirroredPackIds() throws IOException {
		return ClientGenerationCatalog.packIds(storage.historyDirectory(), "client journal mirrors");
	}

	GroupManifest manifestForGeneration(String modpackId, String contentToken) throws IOException {
		return policyDocument(mirrorEntry(modpackId, contentToken).policySha1());
	}

	/** One policy document from the client CAS; policy objects are never collected, so witnessed generations stay foldable. */
	public GroupManifest policyDocument(String policySha1) throws IOException {
		String hash = ClientObjectStore.normalizeHash(policySha1);
		Path object = storage.objectFile(hash);
		if (!Files.exists(object, LinkOption.NOFOLLOW_LINKS)) {
			throw new MissingGenerationContentException("Client policy document is missing: " + hash);
		}
		requireMirrorFile(object, "Client policy document");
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
		return Optional.ofNullable(newestWitnessed != null ? newestWitnessed : newest);
	}

	JournalEntry mirrorEntry(String modpackId, String contentToken) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		String normalizedToken = HashUtils.normalizeSha1(contentToken);
		return findMirrorEntry(normalizedModpackId, normalizedToken).orElseThrow(
				() -> new IOException(
						"The journal mirror has no entry for generation " + normalizedToken + ": "
								+ normalizedModpackId));
	}
}
