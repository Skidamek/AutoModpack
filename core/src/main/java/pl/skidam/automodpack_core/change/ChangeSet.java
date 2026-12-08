package pl.skidam.automodpack_core.change;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The immutable, logical view of a set of file changes: one change per logical path, carrying every physical
 * occurrence, its group provenance, and the plan's effects.
 */
public final class ChangeSet {
	private static final Comparator<Change> CHANGE_ORDER = Comparator
			.comparingInt((Change change) -> change.kind().sortOrder())
			.thenComparing(Change::logicalPath);
	private static final Comparator<Occurrence> OCCURRENCE_ORDER = Comparator.comparing(Occurrence::location)
			.thenComparing(Occurrence::logicalPath)
			.thenComparingLong(Occurrence::size)
			.thenComparing(occurrence -> Objects.toString(occurrence.beforeHash(), ""))
			.thenComparing(occurrence -> Objects.toString(occurrence.afterHash(), ""))
			.thenComparing(Occurrence::contentKind)
			.thenComparing(occurrence -> String.join("\u0000", occurrence.featureIds()));

	private List<Change> changes;
	private List<Effect> effects;

	public ChangeSet() {}

	public ChangeSet(List<Change> changes, List<Effect> effects) {
		this.changes = List.copyOf(changes);
		this.effects = List.copyOf(effects);
	}

	public List<Change> changes() {
		return changes;
	}

	public List<Effect> effects() {
		return effects;
	}

	public ChangeSet validated() {
		if (changes == null || effects == null) throw new IllegalArgumentException("Change set fields are incomplete");
		List<Change> normalizedChanges = new ArrayList<>(changes.size());
		for (Change change : changes) normalizedChanges.add(Objects.requireNonNull(change, "change").validated());
		List<Effect> normalizedEffects = new ArrayList<>(effects.size());
		for (Effect effect : effects) normalizedEffects.add(Objects.requireNonNull(effect, "effect").validated());
		return of(normalizedChanges, normalizedEffects);
	}

	public static ChangeSet empty() {
		return new ChangeSet(List.of(), List.of());
	}

	/** Creates a set and folds repeated logical paths while retaining every occurrence. */
	public static ChangeSet of(Collection<Change> changes, Collection<Effect> effects) {
		Map<String, Change> grouped = new TreeMap<>();
		for (Change change : changes) {
			grouped.merge(Objects.requireNonNull(change, "change").logicalPath(), change, ChangeSet::merge);
		}
		List<Change> normalized = new ArrayList<>(grouped.values());
		normalized.sort(CHANGE_ORDER);
		Map<String, Effect> unique = new LinkedHashMap<>();
		if (effects != null) {
			for (Effect effect : effects) {
				if (effect != null) unique.putIfAbsent(effect.category() + "\u0000" + effect.value(), effect);
			}
		}
		List<Effect> normalizedEffects = new ArrayList<>(unique.values());
		normalizedEffects.sort(Comparator.comparing(Effect::category).thenComparing(Effect::value));
		return new ChangeSet(normalized, normalizedEffects);
	}

	public static ChangeSet of(Collection<Change> changes) {
		return of(changes, List.of());
	}

	private static Change merge(Change first, Change second) {
		List<Occurrence> occurrences = new ArrayList<>(first.occurrences().size() + second.occurrences().size());
		occurrences.addAll(first.occurrences());
		occurrences.addAll(second.occurrences());
		return new Change(first.logicalPath(), Kind.combine(first.kind(), second.kind()), occurrences);
	}

	/** Creates the canonical current-state view of a complete modpack catalogue. */
	public static ChangeSet catalogue(GroupManifest manifest) {
		return catalogue(manifest, Kind.PRESERVED);
	}

	/** Creates a catalogue of the given kind. First-install review uses {@link Kind#ADDED}. */
	public static ChangeSet catalogue(GroupManifest manifest, Kind kind) {
		return catalogue(manifest, kind, null);
	}

	public static ChangeSet catalogue(GroupManifest manifest, Kind kind, Set<String> groupIds) {
		Objects.requireNonNull(manifest, "catalogue manifest");
		Objects.requireNonNull(kind, "catalogue kind");
		List<Change> changes = new ArrayList<>();
		for (var group : manifest.groups().entrySet()) {
			if (groupIds != null && !groupIds.contains(group.getKey())) continue;
			for (var file : group.getValue().files().entrySet()) {
				GroupManifest.GroupFile value = file.getValue();
				changes.add(
						new Change(
								file.getKey(), kind,
								List.of(
										new Occurrence(
												"catalogue", file.getKey(), value.size(), null, null, value.sha1(),
												ModpackContentType.kindForPath(file.getKey()), List.of(group.getKey()),
												List.of()))));
			}
		}
		return of(changes);
	}

	/** Returns a copy with references supplied for each physical occurrence. */
	public ChangeSet withReferences(ReferenceProvider provider) {
		Objects.requireNonNull(provider, "reference provider");
		List<Change> referenced = new ArrayList<>(changes.size());
		for (Change change : changes) {
			List<Occurrence> occurrences = new ArrayList<>(change.occurrences().size());
			for (Occurrence occurrence : change.occurrences()) {
				List<String> references = new ArrayList<>(occurrence.references());
				List<String> supplied = provider.references(occurrence.location(), occurrence.logicalPath());
				if (supplied != null) {
					for (String reference : supplied) {
						if (reference != null && !reference.isBlank() && !references.contains(reference)) {
							references.add(reference);
						}
					}
				}
				occurrences.add(occurrence.withReferences(references));
			}
			referenced.add(new Change(change.logicalPath(), change.kind(), occurrences));
		}
		return of(referenced, effects);
	}

	public ChangeSet withEffects(Collection<Effect> additionalEffects) {
		List<Effect> combined = new ArrayList<>(effects);
		if (additionalEffects != null) {
			for (Effect effect : additionalEffects) {
				if (effect != null) combined.add(effect);
			}
		}
		return of(changes, combined);
	}

	public Summary summary() {
		Map<Kind, Integer> counts = new EnumMap<>(Kind.class);
		for (Change change : changes) counts.merge(change.kind(), 1, Integer::sum);
		int preserved = 0;
		for (Kind kind : List
				.of(Kind.PRESERVED, Kind.PRESERVED_CHANGED, Kind.PRESERVED_UNAVAILABLE, Kind.PRESERVED_OUTSIDE)) {
			preserved += counts.getOrDefault(kind, 0);
		}
		return new Summary(
				counts.getOrDefault(Kind.ADDED, 0), counts.getOrDefault(Kind.MODIFIED, 0),
				counts.getOrDefault(Kind.REMOVED, 0), preserved, counts.getOrDefault(Kind.UNSAFE, 0),
				counts.getOrDefault(Kind.METADATA_ONLY, 0), effects.size());
	}

	@FunctionalInterface
	public interface ReferenceProvider {
		List<String> references(String location, String logicalPath);
	}

	public enum Kind {
		UNSAFE(0),
		REMOVED(1),
		ADDED(2),
		MODIFIED(2),
		METADATA_ONLY(2),
		PRESERVED_CHANGED(3),
		PRESERVED_UNAVAILABLE(3),
		PRESERVED_OUTSIDE(3),
		PRESERVED(3);

		private final int sortOrder;

		Kind(int sortOrder) {
			this.sortOrder = sortOrder;
		}

		private int sortOrder() {
			return sortOrder;
		}

		private static Kind combine(Kind first, Kind second) {
			if (first == UNSAFE || second == UNSAFE) return UNSAFE;
			if (first == MODIFIED || second == MODIFIED) return MODIFIED;
			if (first == ADDED && second == REMOVED || first == REMOVED && second == ADDED) return MODIFIED;
			if (first == ADDED || second == ADDED) return ADDED;
			if (first == REMOVED || second == REMOVED) return REMOVED;
			if (first == METADATA_ONLY || second == METADATA_ONLY) return METADATA_ONLY;
			if (first == PRESERVED_CHANGED || second == PRESERVED_CHANGED) return PRESERVED_CHANGED;
			if (first == PRESERVED_UNAVAILABLE || second == PRESERVED_UNAVAILABLE) return PRESERVED_UNAVAILABLE;
			if (first == PRESERVED_OUTSIDE || second == PRESERVED_OUTSIDE) return PRESERVED_OUTSIDE;
			return PRESERVED;
		}
	}

	public static final class Change {
		private String logicalPath;
		private Kind kind;
		private List<Occurrence> occurrences;

		public Change() {}

		public Change(String logicalPath, Kind kind, List<Occurrence> occurrences) {
			this.logicalPath = LogicalPath.requireCanonical(logicalPath);
			this.kind = Objects.requireNonNull(kind, "change kind");
			if (occurrences == null || occurrences.isEmpty()) {
				throw new IllegalArgumentException("Change has no physical occurrences");
			}
			List<Occurrence> normalized = new ArrayList<>(occurrences.size());
			for (Occurrence occurrence : occurrences) {
				Objects.requireNonNull(occurrence, "change occurrence");
				if (!this.logicalPath.equals(occurrence.logicalPath())) {
					throw new IllegalArgumentException("Change occurrence path does not match logical path");
				}
				normalized.add(occurrence.validated());
			}
			normalized.sort(OCCURRENCE_ORDER);
			this.occurrences = List.copyOf(normalized);
		}

		public Change validated() {
			return new Change(logicalPath, kind, occurrences);
		}

		public String logicalPath() {
			return logicalPath;
		}

		public Kind kind() {
			return kind;
		}

		public List<Occurrence> occurrences() {
			return occurrences;
		}
	}

	public static final class Occurrence {
		private String location;
		private String logicalPath;
		private long size;
		private Long beforeSize;
		private String beforeHash;
		private String afterHash;
		private String contentKind;
		private List<String> featureIds;
		private List<String> references;

		public Occurrence() {}

		public Occurrence(String location, String logicalPath, long size, Long beforeSize, String beforeHash,
				String afterHash, String contentKind, List<String> featureIds, List<String> references) {
			if (location == null || location.isBlank()) {
				throw new IllegalArgumentException("Change occurrence location is missing");
			}
			this.location = location.trim();
			this.logicalPath = LogicalPath.requireCanonical(logicalPath);
			if (size < 0) throw new IllegalArgumentException("Change occurrence size is negative");
			this.size = size;
			if (beforeSize != null && beforeSize < 0) {
				throw new IllegalArgumentException("Change occurrence before size is negative");
			}
			this.beforeSize = beforeSize;
			this.beforeHash = normalizeHash(beforeHash, "before hash");
			this.afterHash = normalizeHash(afterHash, "after hash");
			this.contentKind = normalizeContentKind(contentKind, this.logicalPath);
			this.featureIds = normalizedValues(featureIds, true);
			this.references = normalizedValues(references, false);
		}

		public Occurrence validated() {
			return new Occurrence(
					location, logicalPath, size, beforeSize, beforeHash, afterHash, contentKind, featureIds,
					references);
		}

		public String location() {
			return location;
		}

		public String logicalPath() {
			return logicalPath;
		}

		public long size() {
			return size;
		}

		public Long beforeSize() {
			return beforeSize;
		}

		public String beforeHash() {
			return beforeHash;
		}

		public String afterHash() {
			return afterHash;
		}

		public String contentKind() {
			return contentKind;
		}

		public List<String> featureIds() {
			return featureIds;
		}

		public List<String> references() {
			return references;
		}

		public Occurrence withReferences(List<String> newReferences) {
			return new Occurrence(
					location, logicalPath, size, beforeSize, beforeHash, afterHash, contentKind, featureIds,
					newReferences);
		}
	}

	public static final class Effect {
		private String category;
		private String value;

		public Effect() {}

		public Effect(String category, String value) {
			if (category == null || category.isBlank()) {
				throw new IllegalArgumentException("Change effect category is missing");
			}
			if (value == null || value.isBlank()) throw new IllegalArgumentException("Change effect value is missing");
			this.category = category.trim();
			this.value = value.trim();
		}

		/** The effect marking that applying the change requires a launch restart, reasoned by the named restart reason. */
		public static Effect restart(String reason) {
			return new Effect("restart", reason);
		}

		public Effect validated() {
			return new Effect(category, value);
		}

		public String category() {
			return category;
		}

		public String value() {
			return value;
		}

		@Override
		public boolean equals(Object object) {
			return object instanceof Effect other && Objects.equals(category, other.category)
					&& Objects.equals(value, other.value);
		}

		@Override
		public int hashCode() {
			return Objects.hash(category, value);
		}
	}

	public record Summary(
			int addedFiles,
			int modifiedFiles,
			int removedFiles,
			int preservedFiles,
			int unsafeFiles,
			int metadataOnlyFiles,
			int effectCount) {}

	private static String normalizeHash(String value, String label) {
		if (value == null || value.isBlank()) return null;
		String normalized = value.trim().toLowerCase(Locale.ROOT);
		if (!HashUtils.isSha1(normalized)) throw new IllegalArgumentException("Invalid " + label);
		return normalized;
	}

	private static String normalizeContentKind(String value, String logicalPath) {
		if (value == null || value.isBlank()) {
			return ModpackPathPolicy.isModPath(logicalPath) ? ModpackContentType.MOD
					: ModpackPathPolicy.typeForPath(logicalPath);
		}
		return value.trim().toLowerCase(Locale.ROOT);
	}

	private static List<String> normalizedValues(Collection<String> values, boolean sort) {
		List<String> normalized = new ArrayList<>();
		if (values != null) {
			for (String value : values) {
				if (value != null && !value.isBlank() && !normalized.contains(value.trim())) {
					normalized.add(value.trim());
				}
			}
		}
		if (sort) normalized.sort(String::compareTo);
		return List.copyOf(normalized);
	}
}
