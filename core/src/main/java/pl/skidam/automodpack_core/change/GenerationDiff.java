package pl.skidam.automodpack_core.change;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Function;

import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.storage.ModpackContentType;

/** A deterministic, complete-catalogue diff between two generation states. */
public record GenerationDiff(
		List<FileChange> files,
		MetadataSummary packMetadata,
		MetadataSummary categoryMetadata,
		MetadataSummary groupMetadata) {
	private static final Map<String, Function<GroupManifest, Object>> PACK_FIELDS = Map.of(
			"modpackId", GroupManifest::modpackId, "modpackName", GroupManifest::modpackName, "automodpackVersion",
			GroupManifest::automodpackVersion, "loader", GroupManifest::loader, "loaderVersion",
			GroupManifest::loaderVersion, "mcVersion", GroupManifest::mcVersion);

	public GenerationDiff {
		files = files == null ? List.of()
				: files.stream()
						.sorted(
								Comparator.comparing(FileChange::groupId)
										.thenComparing(FileChange::logicalPath)
										.thenComparingInt(change -> change.classification().ordinal())
										.thenComparing(change -> Objects.toString(change.before(), ""))
										.thenComparing(change -> Objects.toString(change.after(), "")))
						.toList();
		packMetadata = Objects.requireNonNull(packMetadata);
		categoryMetadata = Objects.requireNonNull(categoryMetadata);
		groupMetadata = Objects.requireNonNull(groupMetadata);
	}

	public static GenerationDiff between(GroupManifest parent, GroupManifest child) {
		Objects.requireNonNull(child, "child");
		Map<FileKey, GroupManifest.GroupFile> before = files(parent);
		Map<FileKey, GroupManifest.GroupFile> after = files(child);
		List<FileChange> changes = new ArrayList<>();
		TreeSet<FileKey> keys = new TreeSet<>(before.keySet());
		keys.addAll(after.keySet());
		for (FileKey key : keys) {
			GroupManifest.GroupFile oldFile = before.get(key);
			GroupManifest.GroupFile newFile = after.get(key);
			FileClassification classification;
			if (oldFile == null) {
				classification = FileClassification.ADDED;
			} else if (newFile == null) {
				classification = FileClassification.REMOVED;
			} else if (!sameBytes(oldFile, newFile)) {
				classification = FileClassification.MODIFIED;
			} else if (!oldFile.equals(newFile)) {
				classification = FileClassification.METADATA_ONLY;
			} else {
				continue;
			}
			changes.add(new FileChange(key.groupId(), key.logicalPath(), classification, oldFile, newFile));
		}
		return new GenerationDiff(
				changes, packSummary(parent, child),
				compareKeys(
						parent == null ? Map.of() : parent.categories(), child.categories(),
						GroupManifest.Category::hasSameMetadata),
				compareKeys(
						parent == null ? Map.of() : parent.groups(), child.groups(),
						GroupManifest.Group::hasSameMetadata));
	}

	public Summary summary() {
		ChangeSet.Summary summary = changeSet().summary();
		return new Summary(
				summary.addedFiles(), summary.modifiedFiles(), summary.removedFiles(), summary.metadataOnlyFiles(),
				summary.effectCount());
	}

	/** Returns the canonical logical change model used by previews, history, and changelogs. */
	public ChangeSet changeSet() {
		List<ChangeSet.Change> changes = new ArrayList<>(files.size());
		for (FileChange change : files) {
			GroupManifest.GroupFile before = change.before();
			GroupManifest.GroupFile after = change.after();
			long size = after == null ? before.size() : after.size();
			ChangeSet.Occurrence occurrence = new ChangeSet.Occurrence(
					"catalogue", change.logicalPath(), size, null, before == null ? null : before.sha1(),
					after == null ? null : after.sha1(), ModpackContentType.kindForPath(change.logicalPath()),
					List.of(change.groupId()), List.of());
			changes.add(new ChangeSet.Change(change.logicalPath(), change.classification().kind, List.of(occurrence)));
		}
		List<ChangeSet.Effect> effects = new ArrayList<>();
		appendMetadataEffects(effects, "pack", packMetadata);
		appendMetadataEffects(effects, "category", categoryMetadata);
		appendMetadataEffects(effects, "group", groupMetadata);
		return ChangeSet.of(changes, effects);
	}

	/** Returns deterministic text for an operator-facing generation change summary. */
	public List<String> humanReadableChanges() {
		List<String> changes = new ArrayList<>();
		packMetadata.each((action, value) -> changes.add(action.action + " pack metadata '" + value + "'"));
		categoryMetadata.each((action, value) -> changes.add(action.action + " category '" + value + "'"));
		groupMetadata.each((action, value) -> changes.add(action.action + " group '" + value + "'"));
		for (FileChange change : files) {
			changes.add(
					change.classification().action + " file '" + change.groupId() + "/" + change.logicalPath() + "'");
		}
		return changes.isEmpty() ? List.of("No catalogue changes.") : List.copyOf(changes);
	}

	private static void appendMetadataEffects(List<ChangeSet.Effect> effects, String kind, MetadataSummary summary) {
		summary.each(
				(action, value) -> effects
						.add(new ChangeSet.Effect(kind + "." + action.name().toLowerCase(Locale.ROOT), value)));
	}

	public enum FileClassification {
		ADDED(ChangeSet.Kind.ADDED, "Added"),
		MODIFIED(ChangeSet.Kind.MODIFIED, "Changed"),
		REMOVED(ChangeSet.Kind.REMOVED, "Removed"),
		METADATA_ONLY(ChangeSet.Kind.METADATA_ONLY, "Changed metadata for");

		private final ChangeSet.Kind kind;
		private final String action;

		FileClassification(ChangeSet.Kind kind, String action) {
			this.kind = kind;
			this.action = action;
		}
	}

	public record FileChange(
			String groupId,
			String logicalPath,
			FileClassification classification,
			GroupManifest.GroupFile before,
			GroupManifest.GroupFile after) {
		public FileChange {
			groupId = Objects.requireNonNull(groupId);
			logicalPath = Objects.requireNonNull(logicalPath);
			classification = Objects.requireNonNull(classification);
			if ((before == null) != (classification == FileClassification.ADDED)
					|| (after == null) != (classification == FileClassification.REMOVED)) {
				throw new IllegalArgumentException("File change endpoints do not match " + classification);
			}
		}
	}

	public record MetadataSummary(List<String> added, List<String> modified, List<String> removed) {
		public MetadataSummary {
			added = sorted(added);
			modified = sorted(modified);
			removed = sorted(removed);
		}

		private void each(BiConsumer<FileClassification, String> visitor) {
			added.forEach(value -> visitor.accept(FileClassification.ADDED, value));
			modified.forEach(value -> visitor.accept(FileClassification.MODIFIED, value));
			removed.forEach(value -> visitor.accept(FileClassification.REMOVED, value));
		}
	}

	public record Summary(
			int addedFiles,
			int modifiedFiles,
			int removedFiles,
			int metadataOnlyFiles,
			int metadataChanges) {}

	private static MetadataSummary packSummary(GroupManifest parent, GroupManifest child) {
		if (parent == null) return new MetadataSummary(List.of("pack"), List.of(), List.of());
		List<String> modified = new ArrayList<>();
		PACK_FIELDS.forEach((name, field) -> {
			if (!Objects.equals(field.apply(parent), field.apply(child))) modified.add(name);
		});
		return new MetadataSummary(List.of(), modified, List.of());
	}

	private static <T> MetadataSummary compareKeys(
			Map<String, T> before,
			Map<String, T> after,
			BiPredicate<T, T> equal) {
		List<String> added = new ArrayList<>();
		List<String> modified = new ArrayList<>();
		List<String> removed = new ArrayList<>();
		TreeSet<String> keys = new TreeSet<>(before.keySet());
		keys.addAll(after.keySet());
		for (String key : keys) {
			if (!before.containsKey(key)) {
				added.add(key);
			} else if (!after.containsKey(key)) {
				removed.add(key);
			} else if (!equal.test(before.get(key), after.get(key))) {
				modified.add(key);
			}
		}
		return new MetadataSummary(added, modified, removed);
	}

	private static boolean sameBytes(GroupManifest.GroupFile before, GroupManifest.GroupFile after) {
		return before.size() == after.size() && before.sha1().equalsIgnoreCase(after.sha1());
	}

	private static Map<FileKey, GroupManifest.GroupFile> files(GroupManifest manifest) {
		TreeMap<FileKey, GroupManifest.GroupFile> result = new TreeMap<>();
		if (manifest != null) {
			for (var group : manifest.groups().entrySet()) {
				for (var file : group.getValue().files().entrySet()) {
					result.put(new FileKey(group.getKey(), file.getKey()), file.getValue());
				}
			}
		}
		return result;
	}

	private record FileKey(String groupId, String logicalPath) implements Comparable<FileKey> {
		private static final Comparator<FileKey> ORDER = Comparator.comparing(FileKey::groupId)
				.thenComparing(FileKey::logicalPath);

		@Override
		public int compareTo(FileKey other) {
			return ORDER.compare(this, other);
		}
	}

	private static List<String> sorted(Collection<String> values) {
		return values == null ? List.of() : values.stream().sorted().toList();
	}
}
