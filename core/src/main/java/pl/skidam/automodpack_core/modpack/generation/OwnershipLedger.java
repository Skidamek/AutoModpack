package pl.skidam.automodpack_core.modpack.generation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import pl.skidam.automodpack_core.config.GenerationJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.utils.PathFold;

/** Immutable cumulative ownership projection for one modpack lineage. */
public record OwnershipLedger(String modpackId, NavigableMap<String, Entry> entries, String digest) {
	public enum Status {
		PRESENT, TOMBSTONE
	}

	public record Entry(String logicalPath, NavigableSet<ContentRef> historicalHashes, NavigableSet<String> historicalGroupIds, Status currentStatus) {
		public Entry {
			logicalPath = LogicalPath.normalize(logicalPath);
			historicalHashes = immutableContents(historicalHashes);
			historicalGroupIds = immutableStrings(historicalGroupIds);
			currentStatus = Objects.requireNonNull(currentStatus, "current status");
			if (historicalHashes.isEmpty()) throw new IllegalArgumentException("Ledger entry has no historical hashes");
			if (historicalGroupIds.isEmpty()) throw new IllegalArgumentException("Ledger entry has no historical groups");
		}

		private static NavigableSet<ContentRef> immutableContents(Collection<ContentRef> values) {
			TreeSet<ContentRef> result = new TreeSet<>();
			if (values != null) result.addAll(values);
			return Collections.unmodifiableNavigableSet(result);
		}

		private static NavigableSet<String> immutableStrings(Collection<String> values) {
			TreeSet<String> result = new TreeSet<>();
			if (values != null) result.addAll(values);
			return Collections.unmodifiableNavigableSet(result);
		}
	}

	public OwnershipLedger {
		ModpackId.requireValid(modpackId);
		TreeMap<String, Entry> sorted = new TreeMap<>();
		if (entries != null) sorted.putAll(entries);
		for (var entry : sorted.entrySet()) {
			if (!entry.getKey().equals(entry.getValue().logicalPath())) throw new IllegalArgumentException("Ledger entry key does not match logical path");
		}
		entries = Collections.unmodifiableNavigableMap(sorted);
		String expected = digestSorted(modpackId, sorted);
		if (digest == null || !digest.equals(expected)) throw new IllegalArgumentException("Ledger digest does not match content");
	}

	public OwnershipLedger(String modpackId, Map<String, Entry> entries) {
		this(modpackId, toNavigableMap(entries), digest(modpackId, entries));
	}

	public GenerationJsons.OwnershipLedgerFields toFields() {
		GenerationJsons.OwnershipLedgerFields fields = new GenerationJsons.OwnershipLedgerFields();
		fields.modpackId = modpackId;
		fields.entries = new ArrayList<>();
		for (Entry entry : entries.values()) {
			GenerationJsons.OwnershipLedgerFields.EntryFields serialized = new GenerationJsons.OwnershipLedgerFields.EntryFields();
			serialized.logicalPath = entry.logicalPath();
			serialized.historicalHashes = entry.historicalHashes().stream()
					.map(value -> new GenerationJsons.OwnershipLedgerFields.ContentFields(value.sha1(), value.size())).toList();
			serialized.historicalGroupIds = new TreeSet<>(entry.historicalGroupIds());
			serialized.currentStatus = entry.currentStatus().name();
			fields.entries.add(serialized);
		}
		fields.digest = digest;
		return fields;
	}

	public static OwnershipLedger fromFields(GenerationJsons.OwnershipLedgerFields fields) {
		if (fields == null || fields.entries == null) throw new IllegalArgumentException("Ownership ledger is missing");
		NavigableMap<String, Entry> entries = new TreeMap<>();
		for (GenerationJsons.OwnershipLedgerFields.EntryFields serialized : fields.entries) {
			if (serialized == null || serialized.historicalHashes == null) throw new IllegalArgumentException("Ownership ledger entry is incomplete");
			NavigableSet<ContentRef> hashes = new TreeSet<>();
			for (GenerationJsons.OwnershipLedgerFields.ContentFields content : serialized.historicalHashes) {
				if (content == null) throw new IllegalArgumentException("Ownership ledger content is incomplete");
				hashes.add(new ContentRef(content.sha1, content.size));
			}
			Entry entry = new Entry(serialized.logicalPath, hashes, new TreeSet<>(serialized.historicalGroupIds), parseStatus(serialized.currentStatus));
			if (entries.put(entry.logicalPath(), entry) != null) throw new IllegalArgumentException("Duplicate ledger path: " + entry.logicalPath());
		}
		return new OwnershipLedger(fields.modpackId, entries, fields.digest);
	}

	public static OwnershipLedger empty(String modpackId) {
		return new OwnershipLedger(modpackId, Map.of());
	}

	/**
	 * The tombstones a client holding {@code since} has not seen: all of them for another pack or none, else paths deleted,
	 * or shipped again and deleted, after it. One whose spelling is, or folds onto, a path the client ships is that file on
	 * an insensitive disk, so it never names a file to delete.
	 */
	public List<Entry> tombstonesSince(OwnershipLedger since, Collection<String> shippedPaths) {
		Set<String> shipped = new HashSet<>();
		for (String path : shippedPaths) shipped.add(PathFold.key(LogicalPath.normalize(path)));
		List<Entry> unseen = new ArrayList<>();
		for (Entry entry : entries.values()) {
			if (entry.currentStatus() != Status.TOMBSTONE || shipped.contains(PathFold.key(entry.logicalPath()))) continue;
			Entry seen = since == null || !since.modpackId().equals(modpackId) ? null : since.entries().get(entry.logicalPath());
			if (seen != null && seen.currentStatus() == Status.TOMBSTONE && seen.historicalHashes().containsAll(entry.historicalHashes())) continue;
			unseen.add(entry);
		}
		return unseen;
	}

	public static OwnershipLedger materialize(OwnershipLedger parent, GroupManifest manifest) {
		Objects.requireNonNull(parent, "parent");
		Objects.requireNonNull(manifest, "manifest");
		if (!parent.modpackId().equals(manifest.modpackId())) throw new IllegalArgumentException("Ledger and catalogue modpack IDs disagree");
		TreeMap<String, Entry> entries = new TreeMap<>(parent.entries());
		Set<String> shipped = new TreeSet<>();
		for (var group : manifest.groups().entrySet())
			for (var file : group.getValue().files().entrySet()) {
				String path = LogicalPath.normalize(file.getKey());
				shipped.add(path);
				ContentRef content = new ContentRef(file.getValue().sha1().toLowerCase(Locale.ROOT), file.getValue().size());
				Entry old = entries.get(path);
				TreeSet<ContentRef> hashes = old == null ? new TreeSet<>() : new TreeSet<>(old.historicalHashes());
				hashes.add(content);
				TreeSet<String> groups = old == null ? new TreeSet<>() : new TreeSet<>(old.historicalGroupIds());
				groups.add(group.getKey());
				entries.put(path, new Entry(path, hashes, groups, Status.PRESENT));
			}
		for (Entry entry : List.copyOf(entries.values()))
			if (entry.currentStatus() == Status.PRESENT && !shipped.contains(entry.logicalPath()))
				entries.put(entry.logicalPath(), new Entry(entry.logicalPath(), entry.historicalHashes(), entry.historicalGroupIds(), Status.TOMBSTONE));
		return new OwnershipLedger(manifest.modpackId(), entries);
	}

	public static String digest(String modpackId, Map<String, Entry> entries) {
		TreeMap<String, Entry> sorted = new TreeMap<>();
		if (entries != null) sorted.putAll(entries);
		return digestSorted(modpackId, sorted);
	}

	private static String digestSorted(String modpackId, NavigableMap<String, Entry> sorted) {
		CanonicalEncoder encoder = new CanonicalEncoder().string("automodpack-ownership-ledger-v1").string(modpackId);
		encoder.integer(sorted.size());
		for (Entry entry : sorted.values()) {
			encoder.string(entry.logicalPath()).integer(entry.historicalHashes().size());
			for (ContentRef content : entry.historicalHashes()) encoder.string(content.sha1()).longValue(content.size());
			encoder.integer(entry.historicalGroupIds().size());
			for (String group : entry.historicalGroupIds()) encoder.string(group);
			/* Publication IDs are provenance metadata. Excluding them avoids a digest/identity cycle. */
			encoder.string(entry.currentStatus().name());
		}
		return encoder.sha1();
	}

	private static NavigableMap<String, Entry> toNavigableMap(Map<String, Entry> entries) {
		return entries == null ? new TreeMap<>() : new TreeMap<>(entries);
	}

	private static Status parseStatus(String value) {
		try {
			return Status.valueOf(value);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException("Invalid ownership ledger status", e);
		}
	}

}
