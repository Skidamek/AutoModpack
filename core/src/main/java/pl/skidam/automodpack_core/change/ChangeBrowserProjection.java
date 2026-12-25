package pl.skidam.automodpack_core.change;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackContentType;

/**
 * Pure projections of a canonical {@link ChangeSet} for file browsers: every folder that holds files is one section
 * under its full path, so nothing nests. A section counts its own logical files once, even when a file has more than
 * one physical occurrence.
 */
public final class ChangeBrowserProjection {
	/** Root files, then mods, then the rest by segment, so a folder's subfolders follow it before a sibling whose name extends its own. */
	private static final Comparator<String> FOLDER_ORDER = Comparator.comparing((String path) -> !path.isEmpty())
			.thenComparing(path -> !(path + "/").startsWith("mods/"))
			.thenComparing(path -> path.replace('/', '\0'));

	private ChangeBrowserProjection() {}

	public static Projection project(ChangeSet changes, Filter filter) {
		Objects.requireNonNull(changes, "changes");
		Objects.requireNonNull(filter, "change filter");
		List<FileRow> files = visibleFiles(changes, filter);
		TreeMap<String, List<FileRow>> folders = new TreeMap<>(FOLDER_ORDER);
		for (FileRow file : files) folders.computeIfAbsent(file.folder(), ignored -> new ArrayList<>()).add(file);
		List<Row> rows = new ArrayList<>(visibleEffects(changes, filter));
		folders.forEach((folder, members) -> {
			// Files at the root of the game directory have no folder to name; "" sorts first, so they lead the list.
			if (!folder.isEmpty()) rows.add(new FolderRow(folder, aggregate(members)));
			members.stream().sorted(Comparator.comparing(FileRow::path)).forEach(rows::add);
		});
		return new Projection(rows, aggregate(files));
	}

	private static List<EffectRow> visibleEffects(ChangeSet changes, Filter filter) {
		if (!filter.contentKinds().isEmpty() || !filter.featureIds().isEmpty()) return List.of();
		List<EffectRow> visible = new ArrayList<>();
		for (ChangeSet.Effect effect : changes.effects()) {
			if (!effect.category().startsWith("pack.") && !effect.category().startsWith("category.")
					&& !effect.category().startsWith("group.")) {
				continue;
			}
			if (!filter.search().isBlank() && !Filter.contains(filter.search(), effect.category())
					&& !Filter.contains(filter.search(), effect.value())) {
				continue;
			}
			visible.add(new EffectRow("metadata/" + visible.size(), effect));
		}
		return List.copyOf(visible);
	}

	private static List<FileRow> visibleFiles(ChangeSet changes, Filter filter) {
		List<FileRow> visible = new ArrayList<>();
		for (ChangeSet.Change change : changes.changes()) {
			List<ChangeSet.Occurrence> occurrences = filter.visibleOccurrences(change);
			if (!occurrences.isEmpty()) visible.add(new FileRow(change.logicalPath(), change.kind(), occurrences));
		}
		return List.copyOf(visible);
	}

	private static Aggregate aggregate(Collection<FileRow> files) {
		long bytes = 0;
		EnumMap<ChangeSet.Kind, Long> kinds = new EnumMap<>(ChangeSet.Kind.class);
		for (FileRow file : files) {
			bytes = Math.addExact(bytes, file.size());
			kinds.merge(file.kind(), 1L, Long::sum);
		}
		return new Aggregate(files.size(), bytes, Collections.unmodifiableMap(kinds));
	}

	/** A file query. Empty sets mean no restriction; {@code source} is {@code null} for no restriction, TRUE for occurrences with references, FALSE for mods, resource packs and shader packs without one. */
	public record Filter(String search, Set<String> contentKinds, Set<String> featureIds, Boolean source) {
		public Filter {
			search = search == null ? "" : search.trim().toLowerCase(Locale.ROOT);
			contentKinds = normalized(contentKinds, true);
			featureIds = normalized(featureIds, false);
		}

		public static Filter all() {
			return new Filter("", Set.of(), Set.of(), null);
		}

		private List<ChangeSet.Occurrence> visibleOccurrences(ChangeSet.Change change) {
			List<ChangeSet.Occurrence> filtered = change.occurrences()
					.stream()
					.filter(this::matchesOccurrence)
					.toList();
			if (filtered.isEmpty() || search.isBlank() || contains(search, change.logicalPath())) return filtered;
			return filtered.stream().filter(this::matchesSearch).toList();
		}

		private boolean matchesOccurrence(ChangeSet.Occurrence occurrence) {
			return (contentKinds.isEmpty() || contentKinds.contains(occurrence.contentKind()))
					&& (featureIds.isEmpty() || occurrence.featureIds().stream().anyMatch(featureIds::contains))
					&& (source == null || (source ? !occurrence.references().isEmpty()
							: occurrence.references().isEmpty()
									&& ModpackContentType.isPublishable(occurrence.logicalPath())));
		}

		private boolean matchesSearch(ChangeSet.Occurrence occurrence) {
			return contains(search, occurrence.location()) || contains(search, occurrence.contentKind())
					|| occurrence.featureIds().stream().anyMatch(value -> contains(search, value));
		}

		private static boolean contains(String query, String value) {
			return value != null && value.toLowerCase(Locale.ROOT).contains(query);
		}

		private static Set<String> normalized(Collection<String> values, boolean lowerCase) {
			TreeSet<String> normalized = new TreeSet<>();
			for (String value : values == null ? List.<String>of() : values) {
				if (value == null || value.isBlank()) continue;
				normalized.add(lowerCase ? value.trim().toLowerCase(Locale.ROOT) : value.trim());
			}
			return Collections.unmodifiableSet(normalized);
		}
	}

	public record Projection(List<Row> rows, Aggregate total) {
		public Projection {
			rows = List.copyOf(rows);
			total = Objects.requireNonNull(total, "projection total");
		}

		public List<FileRow> files() {
			return rows.stream().filter(FileRow.class::isInstance).map(FileRow.class::cast).toList();
		}

		public List<EffectRow> effects() {
			return rows.stream().filter(EffectRow.class::isInstance).map(EffectRow.class::cast).toList();
		}

		/** Returns these sections with the files of the supplied folders hidden; totals remain the full query totals. */
		public Projection collapse(Set<String> collapsedFolders) {
			return new Projection(
					rows.stream()
							.filter(row -> !(row instanceof FileRow file && collapsedFolders.contains(file.folder())))
							.toList(),
					total);
		}
	}

	public sealed interface Row permits FileRow, FolderRow, EffectRow {
		String path();
	}

	public record FileRow(String path, ChangeSet.Kind kind, List<ChangeSet.Occurrence> occurrences) implements Row {
		public FileRow {
			path = LogicalPath.requireCanonical(path);
			kind = Objects.requireNonNull(kind, "file row change kind");
			occurrences = List.copyOf(occurrences);
		}

		/** The folder that holds the file, or "" at the root of the game directory. */
		public String folder() {
			return path.substring(0, Math.max(0, path.lastIndexOf('/')));
		}

		/** The hash of the state this row writes: the first occurrence's after-hash, falling back to its before-hash, else {@code null}. */
		public String writtenHash() {
			ChangeSet.Occurrence occurrence = occurrences.get(0);
			return occurrence.afterHash() != null ? occurrence.afterHash() : occurrence.beforeHash();
		}

		/** The hash of the file a changed one replaces, or {@code null} when this row replaces none. */
		public String beforeHash() {
			return kind == ChangeSet.Kind.MODIFIED ? occurrences.get(0).beforeHash() : null;
		}

		public long size() {
			return occurrences.stream().mapToLong(ChangeSet.Occurrence::size).max().orElse(0);
		}

		/** The largest recorded size of the state this row replaces, or {@code null} when no occurrence knows its before-state. */
		public Long beforeSize() {
			return occurrences.stream()
					.map(ChangeSet.Occurrence::beforeSize)
					.filter(Objects::nonNull)
					.max(Comparator.naturalOrder())
					.orElse(null);
		}

		public Set<String> contentKinds() {
			TreeSet<String> kinds = new TreeSet<>();
			for (ChangeSet.Occurrence occurrence : occurrences) kinds.add(occurrence.contentKind());
			return Collections.unmodifiableSet(kinds);
		}

		public Set<String> features() {
			TreeSet<String> features = new TreeSet<>();
			for (ChangeSet.Occurrence occurrence : occurrences) features.addAll(occurrence.featureIds());
			return Collections.unmodifiableSet(features);
		}
	}

	public record FolderRow(String path, Aggregate aggregate) implements Row {
		public FolderRow {
			path = LogicalPath.requireCanonical(path);
			aggregate = Objects.requireNonNull(aggregate, "folder aggregate");
		}
	}

	public record EffectRow(String path, ChangeSet.Effect effect) implements Row {
		public EffectRow {
			path = Objects.requireNonNull(path, "effect row path");
			effect = Objects.requireNonNull(effect, "change effect");
		}
	}

	/** How many files there are, in total and per change kind, and their bytes. */
	public record Aggregate(long fileCount, long byteCount, Map<ChangeSet.Kind, Long> byKind) {
		public long count(ChangeSet.Kind kind) {
			return byKind.getOrDefault(kind, 0L);
		}
	}
}
