package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileCache.StatSnapshot;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Fingerprint-keyed memory of the instance timeline and its lightweight receipt view. A warm journal file costs one
 * stat per read while its full {@link FileCache.FileFingerprint} matches and is not racy; a changed file is parsed once
 * and replaces the entry. Entries are bounded LRU because a long-lived process may revisit many game instances.
 */
final class TimelineStore {
	private static final int MAX_ENTRIES = 64;

	private static final Memo<List<Snapshot>> FULL = new Memo<>();
	private static final Memo<Map<String, Long>> RECEIPTS = new Memo<>();

	/** One parse per path, answered only while the file is provably the one that was parsed. */
	private static final class Memo<T> {
		private record Parsed<T>(FileCache.FileFingerprint fingerprint, long validatedAtNanos, T parsed) {}

		private final Map<Path, Parsed<T>> entries = new LinkedHashMap<>(16, 0.75f, true) {
			@Override
			protected boolean removeEldestEntry(Map.Entry<Path, Parsed<T>> eldest) {
				return size() > MAX_ENTRIES;
			}
		};

		synchronized T lookup(Path file, FileCache.FileFingerprint fingerprint) {
			Parsed<T> entry = entries.get(key(file));
			return entry != null && sameFingerprint(entry.fingerprint(), fingerprint, entry.validatedAtNanos())
					? entry.parsed()
					: null;
		}

		synchronized void store(Path file, FileCache.FileFingerprint fingerprint, long validatedAtNanos, T parsed) {
			entries.put(key(file), new Parsed<>(fingerprint, validatedAtNanos, parsed));
		}

		synchronized void remove(Path file) {
			entries.remove(key(file));
		}

		private static Path key(Path file) {
			return file.toAbsolutePath().normalize();
		}
	}

	private TimelineStore() {}

	static List<Snapshot> lookupFull(Path file, FileCache.FileFingerprint fingerprint) {
		return FULL.lookup(file, fingerprint);
	}

	static void storeFull(
			Path file,
			FileCache.FileFingerprint fingerprint,
			long validatedAtNanos,
			List<Snapshot> entries) {
		FULL.store(file, fingerprint, validatedAtNanos, List.copyOf(entries));
	}

	static void invalidate(Path file) {
		FULL.remove(file);
		RECEIPTS.remove(file);
	}

	/** The timeline's pinned object references for a receipt, parsed straight from the schema-3 delta lines without proving trees. */
	static Map<String, Long> receiptPins(Path file, Path clockAnchor) throws IOException {
		StatSnapshot snapshot;
		try {
			snapshot = FileCache.statSnapshot(file);
		} catch (NoSuchFileException missing) {
			return Map.of();
		}
		if (!snapshot.isTrackedRegularFile()) {
			throw new IOException("Client instance timeline is unreadable; refusing to collect: " + file);
		}
		Map<String, Long> cached = RECEIPTS.lookup(file, snapshot.fingerprint());
		if (cached != null) return cached;
		ReceiptFold fold = new ReceiptFold();
		ClientStateJournal.observe(file, fold::next);
		Map<String, Long> pins = Collections.unmodifiableMap(new TreeMap<>(fold.pins));
		RECEIPTS.store(file, snapshot.fingerprint(), FileCache.clockStamp(clockAnchor), pins);
		return pins;
	}

	static void pinReceipt(Path file, ExpectedSizes retained, Path clockAnchor) throws IOException {
		for (Map.Entry<String, Long> pin : receiptPins(file, clockAnchor).entrySet()) {
			retained.optional(pin.getKey(), pin.getValue(), "instance timeline");
		}
	}

	static boolean sameFingerprint(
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

		String next(String line) {
			ClientStorageJsons.SnapshotFields fields = ClientStateJournal.parseLine(line, previousSeq);
			if (fields.tree.files == null) {
				throw new IllegalArgumentException("Snapshot " + fields.seq + " carries no tree");
			}
			ClientStateJournal.kind(fields.kind);
			ClientStateJournal.instant(fields.createdAt);
			fields.tree.files.forEach(this::pin);
			if (fields.replaced != null) fields.replaced.forEach(this::pin);
			previousSeq = fields.seq;
			return line;
		}

		private void pin(ClientStorageJsons.InstanceTreeFields.FileFields row) {
			TrackedFile file = InstanceTree.tracked(row);
			String hash = HashUtils.normalizeSha1(file.sha1());
			long size = file.size();
			Long previous = pins.get(hash);
			if (previous != null && previous >= 0 && size >= 0 && previous.longValue() != size) {
				throw new IllegalArgumentException("Conflicting object sizes for " + hash);
			}
			if (previous == null || previous == -1 && size >= 0) pins.put(hash, size);
		}
	}
}
