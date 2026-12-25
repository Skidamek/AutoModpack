package pl.skidam.automodpack_core.update;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileCache.StatSnapshot;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.json.AppendLog;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;
import pl.skidam.automodpack_core.update.InstanceTree.Key;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The instance timeline ({@code state-history/journal.jsonl}): one line per snapshot, self-contained in this one file.
 * The first line holds its whole tree and every later line only the rows that differ from the line before it, so an
 * update that touches ten files costs ten rows however large the pack is. Reading folds the lines in order, and each
 * line names the hash of the whole tree it folds to, which {@link InstanceTree#sha1()} proves on first use. File bytes
 * stay in shared CAS.
 */
public final class ClientStateJournal {
	private static final Logger LOGGER = LogManager.getLogger(ClientStateJournal.class);
	private static final int SCHEMA_VERSION = 3;
	private static final Pattern EVIDENCE_SHA1 = Pattern.compile("(?<![0-9A-Fa-f])[0-9A-Fa-f]{40}(?![0-9A-Fa-f])");

	public static final long NO_PARENT = 0;

	/** Parses the timeline receipt view; the receipt publish reuses this fingerprint-keyed entry. */
	static void warmReceipt(ClientStorage storage) throws IOException {
		TimelineStore.receiptPins(storage.stateHistoryJournalFile(), storage.fileCacheFile());
	}

	public enum Kind {
		LIVE, INSTALL, UPDATE, ROLLBACK, RESTORE, REMOVAL, DEACTIVATION, REPAIR, FILE_RESTORE, SYNC_BACK;

		/** Blank means the caller should derive the kind. An unknown persisted name fails loudly. */
		public static Kind parseDeclared(String name) {
			if (name == null || name.isBlank()) return null;
			try {
				return valueOf(name);
			} catch (IllegalArgumentException e) {
				throw new IllegalArgumentException("Unknown snapshot kind '" + name + "'", e);
			}
		}
	}

	/**
	 * One state of the instance. {@code modsFolder} says the tree holds every mod in the mods folder; older versions
	 * recorded only the ones a pack touched. {@code replaced} is what the player had at each path this snapshot's pack
	 * layer holds, from the snapshots before it that are forgotten now, and null when none are: removing the pack gives
	 * those files back, so forgetting history must not forget them. {@code recordedBefore} is the game files the forgotten
	 * snapshots right before this one recorded first, and whether the player had them before any change made them:
	 * {@link RecordedFiles} needs both to tell a file nobody had looked at from one that was not there. {@code merges} is what the packs had merged into the
	 * config files of this tree, per pack and path: going back to those files goes back to knowing what is in them.
	 */
	public record Snapshot(
			long seq,
			Kind kind,
			String modpackId,
			String transactionId,
			Instant createdAt,
			InstanceTree tree,
			boolean modsFolder,
			List<TrackedFile> replaced,
			Map<String, Boolean> recordedBefore,
			Map<String, Map<String, MergeReceipt>> merges) {
		public Snapshot(long seq, Kind kind, String modpackId, String transactionId, Instant createdAt,
				InstanceTree tree) {
			this(seq, kind, modpackId, transactionId, createdAt, tree, true, null, Map.of(), Map.of());
		}

		public Snapshot {
			if (seq < 1) throw new IllegalArgumentException("Snapshot sequence must be positive");
			Objects.requireNonNull(kind, "kind");
			modpackId = modpackId == null || modpackId.isBlank() ? "" : ModpackId.requireValid(modpackId);
			if (transactionId == null || transactionId.isBlank()) {
				throw new IllegalArgumentException("Snapshot is missing its transaction id");
			}
			createdAt = Objects.requireNonNull(createdAt, "createdAt");
			Objects.requireNonNull(tree, "tree");
			replaced = replaced == null ? null : List.copyOf(replaced);
			recordedBefore = Map.copyOf(recordedBefore);
			MergeReceipt.requireComplete(merges);
		}

		/** This snapshot once the ones right before it are forgotten, with what it has to remember of them. */
		Snapshot remembering(Collection<TrackedFile> files, Map<String, Boolean> recorded) {
			return new Snapshot(
					seq, kind, modpackId, transactionId, createdAt, tree, modsFolder, List.copyOf(files), recorded,
					merges);
		}

		/** The tree hash this snapshot records: the hash of the tree itself, proven when the line is folded. */
		public String treeSha1() {
			return tree.sha1();
		}
	}

	/** A journal line written by rc.1-rc.7, which only {@link #migrateRc7} reads; reaching one anywhere else is a missed migration. */
	static final class LegacyLineException extends IllegalStateException {
		LegacyLineException(String message) {
			super(message);
		}
	}

	private final Path file;
	private final Path clockAnchor;
	private final AppendLog log;
	private List<Snapshot> entries;
	/** A write that failed may have reached the disk anyway, so this instance no longer knows the file and is never shared again. */
	private boolean writeFailed;

	private ClientStateJournal(Path file, Path clockAnchor, AppendLog log, List<Snapshot> entries) {
		this.file = file;
		this.clockAnchor = clockAnchor;
		this.log = log;
		this.entries = entries;
	}

	/**
	 * Under the mutation lock, one operation reads the timeline once and shares that instance: its own writes keep it
	 * current, and the lock keeps every other writer out. Receipt (TimelineScaleBenchTest): one update opened it 7 times,
	 * and reading a 60-snapshot timeline of 4,000-row trees costs ~25 ms.
	 */
	public static ClientStateJournal open(ClientStorage storage) throws IOException {
		ClientStateJournal held = ClientStorageMutation.held(storage, ClientStateJournal.class);
		if (held != null && !held.writeFailed) return held;
		ClientStateJournal opened = open(storage.stateHistoryJournalFile(), storage.fileCacheFile());
		ClientStorageMutation.keep(storage, ClientStateJournal.class, opened);
		return opened;
	}

	private static ClientStateJournal open(Path file, Path clockAnchor) throws IOException {
		FileCache.FileFingerprint before = regularFingerprint(file);
		if (before != null) {
			List<Snapshot> cached = TimelineStore.lookupFull(file, before);
			if (cached != null) {
				return new ClientStateJournal(file, clockAnchor, log(file), cached);
			}
		}
		AppendLog log = log(file);
		// A corrupt line keeps the intact prefix and copies the whole file aside; a newer schema fails in place: the timeline is UNIQUE.
		List<Snapshot> entries = log.read(new Fold()::next);
		ClientStateJournal journal = new ClientStateJournal(file, clockAnchor, log, entries);
		if (before != null) {
			FileCache.FileFingerprint after = regularFingerprint(file);
			long validatedAt = FileCache.clockStamp(clockAnchor);
			if (after != null && sameFingerprint(before, after, validatedAt)) {
				TimelineStore.storeFull(file, after, validatedAt, entries);
			}
		}
		return journal;
	}

	private static FileCache.FileFingerprint regularFingerprint(Path file) {
		try {
			StatSnapshot snapshot = FileCache.statSnapshot(file);
			return snapshot.isTrackedRegularFile() ? snapshot.fingerprint() : null;
		} catch (IOException missing) {
			return null;
		}
	}

	private static boolean sameFingerprint(
			FileCache.FileFingerprint left,
			FileCache.FileFingerprint right,
			long validatedAtNanos) {
		return left != null && left.equals(right) && !FileCache.isRacyWorktree(right, validatedAtNanos);
	}

	private void rememberTimeline() {
		if (writeFailed) return;
		FileCache.FileFingerprint fingerprint = regularFingerprint(file);
		if (fingerprint != null) {
			TimelineStore.storeFull(file, fingerprint, FileCache.clockStamp(clockAnchor), entries);
		}
	}

	private static AppendLog log(Path file) {
		return new AppendLog(file, "Instance timeline", AppendLog.Fate.UNIQUE);
	}

	/** Folds the lines in file order: each line's tree is the previous tree with that line's rows applied, proven against its recorded hash. */
	private static final class Fold {
		// Receipt: proving a 1,000-snapshot timeline costs 470-520 ms against 3 ms to parse it, and every locked operation
		// reopens it. A line proven against the same parent tree is proven forever; the cap is a tripwire far past a
		// 30-day timeline, cleared rather than evicted because a fold scans oldest to newest.
		private static final int MAX_PROVEN = 65_536;
		private static final Set<String> PROVEN = ConcurrentHashMap.newKeySet();
		private Snapshot previous;

		Snapshot next(String line) {
			ClientStorageJsons.SnapshotFields fields = ConfigTools.COMPACT
					.fromJson(line, ClientStorageJsons.SnapshotFields.class);
			if (fields == null) throw new IllegalArgumentException("Snapshot is missing");
			if (fields.schemaVersion != SCHEMA_VERSION) {
				if (fields.schemaVersion == 0) {
					throw new LegacyLineException(
							"The instance timeline still holds rc.1-rc.7 lines; it migrates when client storage opens");
				}
				if (fields.schemaVersion > SCHEMA_VERSION) {
					throw new AppendLog.SchemaAheadException(
							"Instance timeline snapshot schema " + fields.schemaVersion + " is newer than "
									+ SCHEMA_VERSION);
				}
				throw new IllegalArgumentException("Unsupported snapshot schema " + fields.schemaVersion);
			}
			long expectedParent = previous == null ? NO_PARENT : previous.seq();
			if (fields.parentSeq != expectedParent) {
				throw new IllegalArgumentException(
						"Snapshot " + fields.seq + " does not follow snapshot " + expectedParent);
			}
			if (fields.tree == null) throw new IllegalArgumentException("Snapshot " + fields.seq + " carries no tree");
			if (fields.delta && previous == null) {
				throw new IllegalArgumentException("The first snapshot " + fields.seq + " carries only changes");
			}
			String proof = (previous == null ? "" : previous.tree().sha1()) + ':' + HashUtils.sha1(line);
			boolean proven = PROVEN.contains(proof);
			Snapshot snapshot = new Snapshot(
					fields.seq, kind(fields.kind), fields.modpackId, fields.transactionId, instant(fields.createdAt),
					InstanceTree.recorded(
							fields.tree, fields.delta ? previous.tree().files() : List.of(),
							fields.delta ? fields.removed : List.of(), fields.treeSha1, proven),
					fields.modsFolder,
					fields.replaced == null ? null : fields.replaced.stream().map(InstanceTree::tracked).toList(),
					fields.recordedBefore == null ? Map.of() : fields.recordedBefore,
					fields.merges != null ? fields.merges : mergesBefore());
			if (!proven) {
				if (PROVEN.size() >= MAX_PROVEN) PROVEN.clear();
				PROVEN.add(proof);
			}
			previous = snapshot;
			return snapshot;
		}

		private Map<String, Map<String, MergeReceipt>> mergesBefore() {
			return previous == null ? Map.of() : previous.merges();
		}

		private static Kind kind(String name) {
			Kind kind = Kind.parseDeclared(name);
			if (kind == null) throw new IllegalArgumentException("Snapshot is missing its kind");
			return kind;
		}

		private static Instant instant(String value) {
			try {
				return Instant.parse(value);
			} catch (DateTimeParseException | NullPointerException e) {
				throw new IllegalArgumentException("Invalid snapshot timestamp", e);
			}
		}
	}

	/** The line for {@code entry}: its whole tree when it has no parent, otherwise only what differs from {@code parent}. */
	private static ClientStorageJsons.SnapshotFields encode(Snapshot entry, Snapshot parent) {
		ClientStorageJsons.SnapshotFields fields = new ClientStorageJsons.SnapshotFields();
		fields.schemaVersion = SCHEMA_VERSION;
		fields.seq = entry.seq();
		fields.parentSeq = parent == null ? NO_PARENT : parent.seq();
		fields.treeSha1 = entry.tree().sha1();
		fields.kind = entry.kind().name();
		fields.modpackId = entry.modpackId();
		fields.transactionId = entry.transactionId();
		fields.createdAt = entry.createdAt().toString();
		fields.modsFolder = entry.modsFolder();
		if (entry.replaced() != null) fields.replaced = entry.replaced().stream().map(InstanceTree::fields).toList();
		if (!entry.recordedBefore().isEmpty()) fields.recordedBefore = new TreeMap<>(entry.recordedBefore());
		if (!entry.merges().equals(parent == null ? Map.of() : parent.merges())) fields.merges = entry.merges();
		if (parent == null) {
			fields.tree = entry.tree().toFields();
			return fields;
		}
		Map<Key, TrackedFile> before = new HashMap<>();
		for (TrackedFile file : parent.tree().files()) before.put(file.key(), file);
		List<TrackedFile> changed = new ArrayList<>();
		for (TrackedFile file : entry.tree().files()) {
			if (!file.equals(before.remove(file.key()))) changed.add(file);
		}
		List<ClientStorageJsons.FileKeyFields> removed = new ArrayList<>();
		for (TrackedFile gone : parent.tree().files()) {
			if (!before.containsKey(gone.key())) continue;
			ClientStorageJsons.FileKeyFields key = new ClientStorageJsons.FileKeyFields();
			key.root = gone.root().name();
			key.overlayPackId = gone.overlayPackId();
			key.path = gone.path();
			removed.add(key);
		}
		fields.delta = true;
		fields.tree = InstanceTree.of(entry.tree().identity(), changed).toFields();
		fields.removed = removed;
		return fields;
	}

	/**
	 * One-shot migration of rc.1-rc.7 lines, which name external {@code state-history/trees/<sha1>} documents, into this
	 * file. The rewrite streams one snapshot and one delta line at a time, so a long timeline costs one tree plus its
	 * predecessor instead of the whole history. Physical read failures propagate, so a locked or unreadable tree is
	 * retried by the next boot instead of dropped. A tree whose content cannot be used (missing, malformed, or not
	 * matching its name) cannot be migrated: the original journal and tree directory then stay together as evidence,
	 * loudly, and the readable snapshots carry on. Every step is ordered so a crash leaves either the untouched rc.7
	 * timeline or the migrated one, never neither.
	 */
	static void migrateRc7(ClientStorage storage) throws IOException {
		ClientStorageMutation.keep(storage, ClientStateJournal.class, null);
		Path journalFile = storage.stateHistoryJournalFile();
		Path treesDirectory = storage.stateHistoryTreesDirectory();
		if (!Files.exists(treesDirectory, LinkOption.NOFOLLOW_LINKS)) {
			if (!Files.exists(journalFile, LinkOption.NOFOLLOW_LINKS)) return;
			try {
				// A clean schema-3 timeline needs no rc.7 migration, and this parse doubles as the receipt snapshot shared
				// with publishOwnership later in the same open phase.
				TimelineStore.receiptPins(journalFile, storage.fileCacheFile());
				return;
			} catch (IOException | RuntimeException notCurrentSchema) {
				// Legacy, mixed, corrupt or schema-ahead content falls through to the one-shot scan below.
			}
		}
		TimelineStore.invalidate(journalFile);
		Rc7Migration migration = new Rc7Migration(storage, journalFile);
		try {
			try {
				log(journalFile).observeEach(line -> {
					ClientStorageJsons.SnapshotFields fields = ConfigTools.COMPACT
							.fromJson(line, ClientStorageJsons.SnapshotFields.class);
					if (fields == null) throw new IllegalArgumentException("Snapshot is missing");
					return fields;
				}, migration::add);
			} catch (AppendLog.UnusableContentException e) {
				// A current timeline is UNIQUE: its own open keeps the intact prefix. Only an rc.7 file is evidence as a whole.
				if (!migration.sawRc7) return;
				setAsideWithTrees(journalFile, treesDirectory, e);
				return;
			}
			if (migration.sawRc7 && migration.sawCurrent) {
				setAsideWithTrees(
						journalFile, treesDirectory,
						new IOException("The instance timeline mixes rc.7 lines with current ones"));
				return;
			}
			if (!migration.sawRc7) {
				// Trees outliving rc.7 lines are what a crash between the rewrite and the cleanup below leaves; nothing reads them.
				if (Files.exists(treesDirectory, LinkOption.NOFOLLOW_LINKS)) {
					Path aside = moveAside(
							treesDirectory,
							treesDirectory.resolveSibling(
									treesDirectory.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER
											+ UUID.randomUUID()));
					LOGGER.warn("rc.7 instance trees no timeline line names were kept as {}", aside);
				}
				return;
			}
			Path evidence = null;
			if (!migration.unusable.isEmpty()) {
				evidence = journalFile
						.resolveSibling("rc7-timeline" + DurableFiles.CORRUPT_ASIDE_MARKER + UUID.randomUUID());
				Files.createDirectories(evidence);
				DurableFiles.copy(journalFile, evidence.resolve(journalFile.getFileName()));
				FileTrees.forceDirectory(evidence.getParent());
			}
			if (migration.migrated == 0) {
				migration.discard();
				Files.deleteIfExists(journalFile);
			} else {
				migration.publish();
			}
			if (evidence != null) {
				if (Files.exists(treesDirectory, LinkOption.NOFOLLOW_LINKS)) {
					moveAside(treesDirectory, evidence.resolve(treesDirectory.getFileName()));
				}
				LOGGER.error(
						"rc.7 timeline snapshots {} could not be migrated and are no longer listed; the original timeline is kept in {}",
						migration.unusable, evidence);
			} else if (Files.exists(treesDirectory, LinkOption.NOFOLLOW_LINKS)) {
				FileTrees.delete(treesDirectory);
			}
			LOGGER.info("Migrated {} rc.7 timeline snapshot(s) into {}", migration.migrated, journalFile);
		} finally {
			migration.close();
		}
	}

	/** Streams the migrated lines into a forced temporary, keeping only the previous tree for the next delta line. */
	private static final class Rc7Migration implements AutoCloseable {
		private final ClientStorage storage;
		private final Path journalFile;
		private final List<String> unusable = new ArrayList<>();
		private Writer writer;
		private Path temporary;
		private Snapshot previous;
		private int migrated;
		private boolean sawRc7;
		private boolean sawCurrent;

		Rc7Migration(ClientStorage storage, Path journalFile) {
			this.storage = storage;
			this.journalFile = journalFile;
		}

		void add(ClientStorageJsons.SnapshotFields fields) throws IOException {
			if (fields.schemaVersion != 0) {
				sawCurrent = true;
				return;
			}
			sawRc7 = true;
			Snapshot snapshot;
			try {
				InstanceTree tree = InstanceTree.readRc7(storage, fields.treeSha1);
				snapshot = new Snapshot(
						fields.seq, Fold.kind(fields.kind), fields.modpackId, fields.transactionId,
						Fold.instant(fields.createdAt), tree, false, null, Map.of(), Map.of());
			} catch (InstanceTree.UnusableTreeException | IllegalArgumentException e) {
				unusable.add(fields.seq + " (" + e.getMessage() + ")");
				return;
			}
			if (writer == null) open();
			writer.write(ConfigTools.COMPACT.toJson(encode(snapshot, previous)));
			writer.write('\n');
			previous = snapshot;
			migrated++;
		}

		private void open() throws IOException {
			Path parent = journalFile.toAbsolutePath().normalize().getParent();
			if (parent == null) throw new IOException("Path has no parent: " + journalFile);
			Files.createDirectories(parent);
			temporary = parent
					.resolve("." + journalFile.getFileName() + "." + UUID.randomUUID() + DurableFiles.TEMPORARY_SUFFIX);
			writer = new BufferedWriter(
					Files.newBufferedWriter(
							temporary, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
					1 << 16);
		}

		void publish() throws IOException {
			closeWriter();
			FileTrees.forceFile(temporary);
			DurableFiles.replace(temporary, journalFile);
			FileTrees.forceDirectory(temporary.toAbsolutePath().normalize().getParent());
			temporary = null;
		}

		void discard() throws IOException {
			closeWriter();
			if (temporary != null) Files.deleteIfExists(temporary);
			temporary = null;
		}

		private void closeWriter() throws IOException {
			if (writer == null) return;
			try {
				writer.close();
			} finally {
				writer = null;
			}
		}

		@Override
		public void close() {
			try {
				closeWriter();
			} catch (IOException closeFailure) {
				// The caller's failure is the one worth reporting; an unclosed temporary is deleted below.
				LOGGER.warn("Could not close the rc.7 timeline rewrite temporary", closeFailure);
			}
			if (temporary == null) return;
			try {
				Files.deleteIfExists(temporary);
			} catch (IOException deleteFailure) {
				// A leftover temporary carries the swept suffix; it must not hide the rewrite failure.
				LOGGER.warn("Could not delete the rc.7 timeline rewrite temporary {}", temporary, deleteFailure);
			}
			temporary = null;
		}
	}

	private static void setAsideWithTrees(Path journalFile, Path treesDirectory, IOException cause) throws IOException {
		DurableFiles.setAside(journalFile, "Instance timeline", cause);
		if (Files.exists(treesDirectory, LinkOption.NOFOLLOW_LINKS)) {
			moveAside(
					treesDirectory, treesDirectory.resolveSibling(
							treesDirectory.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER + UUID.randomUUID()));
		}
	}

	private static Path moveAside(Path source, Path target) throws IOException {
		Files.move(source, target);
		return target;
	}

	public List<Snapshot> entries() {
		return entries;
	}

	/**
	 * The root of the timeline's own bytes: every file hash every snapshot still names. Under the lock, the proven copy is
	 * kept for the rest of the hold: an apply publishes its receipt before its first write and again after its snapshot,
	 * and its snapshot reads the timeline too. Receipt (TimelineScaleBenchTest, 60 snapshots of 4,000 files): with the
	 * fold merging each line, an apply went from 695 to 145 ms.
	 */
	static GcRoot root(ClientStorage storage) {
		return new GcRoot() {
			@Override
			public void pin(ExpectedSizes retained) throws IOException {
				ClientStateJournal held = ClientStorageMutation.held(storage, ClientStateJournal.class);
				if (held == null || held.writeFailed) {
					Path file = storage.stateHistoryJournalFile();
					held = new ClientStateJournal(file, storage.fileCacheFile(), log(file), readForCollection(file));
					ClientStorageMutation.keep(storage, ClientStateJournal.class, held);
				}
				ClientStateJournal.pin(held.entries(), retained);
			}

			@Override
			public void pin(ExpectedSizes retained, boolean receiptOnly) throws IOException {
				if (receiptOnly) {
					TimelineStore.pinReceipt(storage.stateHistoryJournalFile(), retained, storage.fileCacheFile());
					return;
				}
				pin(retained);
			}
		};
	}

	/** Every file {@code snapshots} name. Successive snapshots repeat most files, so each hash is pinned once. */
	static void pin(List<Snapshot> snapshots, ExpectedSizes retained) throws IOException {
		Map<String, Long> pinned = new HashMap<>();
		for (Snapshot snapshot : snapshots) {
			for (TrackedFile file : snapshot.tree().files()) pin(file, pinned, retained);
			if (snapshot.replaced() == null) continue;
			for (TrackedFile file : snapshot.replaced()) pin(file, pinned, retained);
		}
	}

	private static void pin(TrackedFile file, Map<String, Long> pinned, ExpectedSizes retained) throws IOException {
		Long known = pinned.put(file.sha1(), file.size());
		if (known != null && known.longValue() == file.size()) return;
		retained.optional(file.sha1(), file.size(), "instance timeline");
	}

	/** GC's timeline reader: a damaged timeline throws, because a sweep that cannot see every snapshot must refuse to run. */
	private static List<Snapshot> readForCollection(Path file) throws IOException {
		try {
			return log(file).observe(new Fold()::next);
		} catch (AppendLog.UnusableContentException e) {
			throw new IOException("Client instance timeline is unreadable; refusing to collect: " + file, e);
		}
	}

	/** Evidence files and directories are unique state kept for a human, so every hash they name stays reachable until they are removed. */
	static GcRoot evidenceRoot(ClientStorage storage) {
		return retained -> {
			Path history = storage.stateHistoryJournalFile().getParent();
			if (history == null || !Files.isDirectory(history, LinkOption.NOFOLLOW_LINKS)) return;
			List<Path> evidence;
			try (Stream<Path> paths = Files.list(history)) {
				evidence = paths
						.filter(path -> path.getFileName().toString().contains(DurableFiles.CORRUPT_ASIDE_MARKER))
						.toList();
			}
			for (Path path : evidence) {
				if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
					collectEvidenceHashes(path, retained);
				} else if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
					Files.walkFileTree(path, new SimpleFileVisitor<>() {
						@Override
						public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
							if (!attributes.isRegularFile()) {
								throw new IOException("State history evidence contains an unsupported entry: " + file);
							}
							collectEvidenceHashes(file, retained);
							return FileVisitResult.CONTINUE;
						}
					});
				} else {
					throw new IOException("State history evidence is not a file or directory: " + path);
				}
			}
		};
	}

	/** Evidence may be unparseable, which is why it is evidence, so the pin comes from a raw scan of every SHA-1 token it still names. */
	private static void collectEvidenceHashes(Path file, ExpectedSizes retained) throws IOException {
		// ISO_8859_1 maps every byte, so damaged evidence still yields its hex tokens.
		try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
			String line;
			while ((line = reader.readLine()) != null) {
				Matcher matcher = EVIDENCE_SHA1.matcher(line);
				while (matcher.find()) retained.optional(matcher.group(), -1, "state history evidence");
			}
		}
	}

	public Snapshot head() {
		if (entries.isEmpty()) throw new IllegalStateException("The instance timeline is empty");
		return entries.get(entries.size() - 1);
	}

	public Snapshot require(long seq) throws IOException {
		return entries.stream()
				.filter(entry -> entry.seq() == seq)
				.findFirst()
				.orElseThrow(() -> new IOException("No instance snapshot " + seq));
	}

	/** The newest snapshot's tree recorded under {@code treeSha1}, the name a restore transaction keeps across a crash. */
	public InstanceTree tree(String treeSha1) throws IOException {
		for (int index = entries.size() - 1; index >= 0; index--) {
			if (entries.get(index).tree().sha1().equals(treeSha1)) return entries.get(index).tree();
		}
		throw new IOException("No instance snapshot records tree " + treeSha1);
	}

	public synchronized Snapshot append(InstanceTree tree, Kind kind, String modpackId, String transactionId)
			throws IOException {
		return append(tree, Map.of(), kind, modpackId, transactionId);
	}

	synchronized Snapshot append(
			InstanceTree tree,
			Map<String, Map<String, MergeReceipt>> merges,
			Kind kind,
			String modpackId,
			String transactionId) throws IOException {
		long seq = entries.isEmpty() ? 1 : head().seq() + 1;
		return append(
				new Snapshot(seq, kind, modpackId, transactionId, Instant.now(), tree, true, null, Map.of(), merges));
	}

	synchronized Snapshot append(Snapshot entry) throws IOException {
		Objects.requireNonNull(entry, "entry");
		long expected = entries.isEmpty() ? 1 : head().seq() + 1;
		if (entry.seq() != expected) {
			throw new IOException("Snapshot " + entry.seq() + " does not follow " + (expected - 1));
		}
		writing(() -> log.append(encode(entry, entries.isEmpty() ? null : head())));
		List<Snapshot> updated = new ArrayList<>(entries);
		updated.add(entry);
		entries = List.copyOf(updated);
		rememberTimeline();
		return entry;
	}

	/** Rewrites the journal to {@code remaining}, used by forget-prefix and migration: the first remaining snapshot carries its whole tree. */
	public synchronized void replaceAll(List<Snapshot> remaining) throws IOException {
		if (remaining.isEmpty()) throw new IOException("The instance timeline cannot be empty after forget");
		List<Snapshot> rewritten = new ArrayList<>();
		List<ClientStorageJsons.SnapshotFields> lines = new ArrayList<>();
		for (Snapshot entry : remaining) {
			Snapshot previous = rewritten.isEmpty() ? null : rewritten.get(rewritten.size() - 1);
			rewritten.add(entry);
			lines.add(encode(entry, previous));
		}
		writing(() -> log.rewrite(lines));
		entries = List.copyOf(rewritten);
		rememberTimeline();
	}

	private void writing(Write write) throws IOException {
		TimelineStore.invalidate(file);
		try {
			write.run();
		} catch (IOException | RuntimeException e) {
			writeFailed = true;
			throw e;
		}
	}

	@FunctionalInterface
	private interface Write {
		void run() throws IOException;
	}
}
