package pl.skidam.automodpack_core.modpack.generation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiConsumer;

import pl.skidam.automodpack_core.modpack.group.GroupManifest;

/** The served content of one generation: every unique (path, bytes) triple. Path is unique within a group, not across exclusive groups. */
public record ContentTree(NavigableMap<String, NavigableSet<ContentRef>> files) {
	private static final String TOKEN_DOMAIN = "automodpack-content-v1";
	private static final NavigableSet<ContentRef> NO_FILES = Collections.unmodifiableNavigableSet(new TreeSet<>());
	public ContentTree {
		TreeMap<String, NavigableSet<ContentRef>> copy = new TreeMap<>();
		if (files != null) for (var entry : files.entrySet()) {
			if (entry.getValue() == null || entry.getValue().isEmpty()) continue;
			copy.put(entry.getKey(), Collections.unmodifiableNavigableSet(new TreeSet<>(entry.getValue())));
		}
		files = Collections.unmodifiableNavigableMap(copy);
	}

	/** Number of unique (path, sha1, size) triples. */
	public int size() {
		int count = 0;
		for (NavigableSet<ContentRef> variants : files.values()) count += variants.size();
		return count;
	}

	/** The content token: the canonical identity of exactly this served file set. */
	public String token() {
		CanonicalEncoder encoder = new CanonicalEncoder().string(TOKEN_DOMAIN).integer(size());
		forEach((path, file) -> encoder.string(path).string(file.sha1()).longValue(file.size()));
		return encoder.sha1();
	}

	public void forEach(BiConsumer<String, ContentRef> consumer) {
		for (var entry : files.entrySet()) for (ContentRef file : entry.getValue()) consumer.accept(entry.getKey(), file);
	}

	public Set<String> objectHashes() {
		TreeSet<String> hashes = new TreeSet<>();
		for (NavigableSet<ContentRef> variants : files.values()) for (ContentRef file : variants) hashes.add(file.sha1());
		return hashes;
	}

	public NavigableSet<ContentRef> filesAt(String path) {
		NavigableSet<ContentRef> variants = files.get(path);
		return variants == null ? NO_FILES : variants;
	}

	/**
	 * Unique-path edit is {@code CHANGED}. A new variant at an existing path is {@code ADDED}. Removing one variant is
	 * {@code REMOVED}. Two groups sharing identical bytes at one path are one triple.
	 */
	public List<JournalEntry.Change> diff(ContentTree after) {
		Objects.requireNonNull(after, "after");
		List<JournalEntry.Change> changes = new ArrayList<>();
		TreeSet<String> paths = new TreeSet<>();
		paths.addAll(files.keySet());
		paths.addAll(after.files.keySet());
		for (String path : paths) {
			NavigableSet<ContentRef> before = filesAt(path);
			NavigableSet<ContentRef> next = after.filesAt(path);
			if (before.size() == 1 && next.size() == 1 && !before.first().equals(next.first())) {
				ContentRef oldFile = before.first();
				ContentRef newFile = next.first();
				changes.add(new JournalEntry.Change(path, oldFile.sha1(), oldFile.size(), newFile.sha1(), newFile.size()));
				continue;
			}
			for (ContentRef oldFile : before) if (!next.contains(oldFile)) changes.add(JournalEntry.Change.removed(path, oldFile.sha1(), oldFile.size()));
			for (ContentRef newFile : next) if (!before.contains(newFile)) changes.add(JournalEntry.Change.added(path, newFile.sha1(), newFile.size()));
		}
		return changes;
	}

	public static ContentTree fromManifest(GroupManifest manifest) {
		Objects.requireNonNull(manifest, "manifest");
		Builder builder = builder();
		for (var group : manifest.groups().entrySet()) {
			for (var file : group.getValue().files().entrySet()) builder.add(file.getKey(), new ContentRef(file.getValue().sha1(), file.getValue().size()));
		}
		return builder.build();
	}

	public static ContentTree empty() {
		return new ContentTree(new TreeMap<>());
	}

	public static Builder builder() {
		return new Builder();
	}

	/** The content token of the served file set described by a policy document. */
	public static String tokenOf(GroupManifest manifest) {
		return fromManifest(manifest).token();
	}

	public static final class Builder {
		private final TreeMap<String, TreeSet<ContentRef>> files = new TreeMap<>();

		public Builder add(String path, ContentRef file) {
			files.computeIfAbsent(path, ignored -> new TreeSet<>()).add(file);
			return this;
		}

		public Builder apply(JournalEntry.Change change) {
			Objects.requireNonNull(change, "change");
			return switch (change.kind()) {
				case ADDED -> add(change.path(), new ContentRef(change.toSha1(), change.toSize()));
				case REMOVED -> remove(change.path(), change.fromSha1(), change.fromSize());
				case CHANGED -> {
					remove(change.path(), change.fromSha1(), change.fromSize());
					add(change.path(), new ContentRef(change.toSha1(), change.toSize()));
					yield this;
				}
			};
		}

		public ContentTree build() {
			TreeMap<String, NavigableSet<ContentRef>> snapshot = new TreeMap<>();
			for (var entry : files.entrySet()) snapshot.put(entry.getKey(), entry.getValue());
			return new ContentTree(snapshot);
		}

		private Builder remove(String path, String sha1, long size) {
			TreeSet<ContentRef> variants = files.get(path);
			ContentRef file = new ContentRef(sha1, size);
			if (variants == null || !variants.remove(file)) throw new IllegalArgumentException("Journal change removes missing content for path '" + path + "'");
			if (variants.isEmpty()) files.remove(path);
			return this;
		}
	}
}
