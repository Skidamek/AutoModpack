package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.json.AppendLog;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Fingerprint-keyed memory of the instance timeline and its lightweight receipt view. A warm journal file costs one
 * stat per read while its full {@link FileCache.FileFingerprint} matches and is not racy; a changed file is parsed once
 * and replaces the entry. Entries are bounded LRU because a long-lived process may revisit many game instances.
 */
final class TimelineStore {
	private static final int MAX_ENTRIES = 64;
	private static final Map<Path, FullEntry> FULL = new LinkedHashMap<>(16, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<Path, FullEntry> eldest) {
			return size() > MAX_ENTRIES;
		}
	};
	private static final Map<Path, ReceiptEntry> RECEIPTS = new LinkedHashMap<>(16, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<Path, ReceiptEntry> eldest) {
			return size() > MAX_ENTRIES;
		}
	};

	private record FullEntry(FileCache.FileFingerprint fingerprint, long validatedAtNanos, List<Snapshot> entries) {}

	private record ReceiptEntry(FileCache.FileFingerprint fingerprint, long validatedAtNanos, Map<String, Long> pins) {}

	private TimelineStore() {}

	static List<Snapshot> lookupFull(Path file, FileCache.FileFingerprint fingerprint) {
		Path key = key(file);
		synchronized (FULL) {
			FullEntry entry = FULL.get(key);
			if (entry != null && sameFingerprint(entry.fingerprint(), fingerprint, entry.validatedAtNanos())) {
				return entry.entries();
			}
		}
		return null;
	}

	static void storeFull(
			Path file,
			FileCache.FileFingerprint fingerprint,
			long validatedAtNanos,
			List<Snapshot> entries) {
		if (fingerprint == null) return;
		Path key = key(file);
		synchronized (FULL) {
			FULL.put(key, new FullEntry(fingerprint, validatedAtNanos, List.copyOf(entries)));
		}
	}

	static void invalidate(Path file) {
		Path key = key(file);
		synchronized (FULL) {
			FULL.remove(key);
		}
		synchronized (RECEIPTS) {
			RECEIPTS.remove(key);
		}
	}

	/** The timeline's pinned object references for a receipt, parsed straight from the schema-3 delta lines without proving trees. */
	static Map<String, Long> receiptPins(Path file, Path clockAnchor) throws IOException {
		FileCache.StatSnapshot snapshot;
		try {
			snapshot = FileCache.statSnapshot(file);
		} catch (NoSuchFileException missing) {
			return Map.of();
		}
		if (!snapshot.isTrackedRegularFile()) {
			throw new IOException("Client instance timeline is unreadable; refusing to collect: " + file);
		}
		FileCache.FileFingerprint fingerprint = snapshot.fingerprint();
		Path key = key(file);
		synchronized (RECEIPTS) {
			ReceiptEntry cached = RECEIPTS.get(key);
			if (cached != null && sameFingerprint(cached.fingerprint(), fingerprint, cached.validatedAtNanos())) {
				return cached.pins();
			}
		}
		ReceiptFold fold = new ReceiptFold();
		try {
			log(file).observe(fold::next);
		} catch (AppendLog.UnusableContentException e) {
			throw new IOException("Client instance timeline is unreadable; refusing to collect: " + file, e);
		}
		long validatedAt = FileCache.clockStamp(clockAnchor);
		Map<String, Long> pins = Collections.unmodifiableMap(new TreeMap<>(fold.pins));
		synchronized (RECEIPTS) {
			RECEIPTS.put(key, new ReceiptEntry(fingerprint, validatedAt, pins));
		}
		return pins;
	}

	static void pinReceipt(Path file, ExpectedSizes retained, Path clockAnchor) throws IOException {
		for (Map.Entry<String, Long> pin : receiptPins(file, clockAnchor).entrySet()) {
			retained.optional(pin.getKey(), pin.getValue(), "instance timeline");
		}
	}

	private static AppendLog log(Path file) {
		return new AppendLog(file, "Instance timeline", AppendLog.Fate.UNIQUE);
	}

	private static Path key(Path file) {
		return file.toAbsolutePath().normalize();
	}

	private static boolean sameFingerprint(
			FileCache.FileFingerprint left,
			FileCache.FileFingerprint right,
			long validatedAtNanos) {
		return left != null && left.equals(right) && !FileCache.isRacyWorktree(right, validatedAtNanos);
	}

	/**
	 * Walks schema-3 snapshot lines without folding trees or recomputing their canonical SHA-1 proofs: every hash a
	 * snapshot still names already sits in the first full line or in a later delta line, so pinning each line's rows
	 * covers the whole timeline while keeping the boot receipt parse-only.
	 */
	private static final class ReceiptFold {
		private final Map<String, Long> pins = new TreeMap<>();
		private long previousSeq = ClientStateJournal.NO_PARENT;
		private boolean first = true;

		String next(String line) {
			ClientStorageJsons.SnapshotFields fields = ConfigTools.COMPACT
					.fromJson(line, ClientStorageJsons.SnapshotFields.class);
			if (fields == null) throw new IllegalArgumentException("Snapshot is missing");
			if (fields.schemaVersion != 3) {
				if (fields.schemaVersion > 3) {
					throw new AppendLog.SchemaAheadException(
							"Instance timeline snapshot schema " + fields.schemaVersion + " is newer than 3");
				}
				throw new IllegalArgumentException("Unsupported snapshot schema " + fields.schemaVersion);
			}
			if (fields.parentSeq != previousSeq) {
				throw new IllegalArgumentException(
						"Snapshot " + fields.seq + " does not follow snapshot " + previousSeq);
			}
			if (fields.tree == null || fields.tree.files == null) {
				throw new IllegalArgumentException("Snapshot " + fields.seq + " carries no tree");
			}
			if (fields.delta && first) {
				throw new IllegalArgumentException("The first snapshot " + fields.seq + " carries only changes");
			}
			Kind kind = Kind.parseDeclared(fields.kind);
			if (kind == null) throw new IllegalArgumentException("Snapshot is missing its kind");
			instant(fields.createdAt);
			for (ClientStorageJsons.InstanceTreeFields.FileFields row : fields.tree.files) {
				if (row == null) throw new IllegalArgumentException("Instance tree holds a missing row");
				new InstanceTree.TrackedFile(root(row.root), row.overlayPackId, present(row.path), row.sha1, row.size);
				pin(row.sha1, row.size);
			}
			previousSeq = fields.seq;
			first = false;
			return line;
		}

		private void pin(String sha1, long size) {
			String hash = HashUtils.normalizeSha1(sha1);
			Long previous = pins.get(hash);
			if (previous == null) {
				pins.put(hash, size);
				return;
			}
			if (previous >= 0 && size >= 0 && previous.longValue() != size) {
				throw new IllegalArgumentException("Conflicting object sizes for " + hash);
			}
			if (previous == -1 && size >= 0) pins.put(hash, size);
		}

		private static Root root(String name) {
			try {
				return Root.valueOf(present(name));
			} catch (IllegalArgumentException e) {
				throw new IllegalArgumentException("Unknown tree root '" + name + "'", e);
			}
		}

		private static String present(String value) {
			if (value == null) throw new IllegalArgumentException("Instance tree holds a missing value");
			return value;
		}

		private static Instant instant(String value) {
			try {
				return Instant.parse(value);
			} catch (DateTimeParseException | NullPointerException e) {
				throw new IllegalArgumentException("Invalid snapshot timestamp", e);
			}
		}
	}
}
