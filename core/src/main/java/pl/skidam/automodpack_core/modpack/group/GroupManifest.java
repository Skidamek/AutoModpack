package pl.skidam.automodpack_core.modpack.group;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;

/** The groups of one generation, with optional categories they reference by id. Insertion order is the declared order. */
public record GroupManifest(
		String modpackId,
		String modpackName,
		String automodpackVersion,
		String loader,
		String loaderVersion,
		String mcVersion,
		Map<String, Category> categories,
		Map<String, Group> groups) {
	public GroupManifest {
		categories = immutableMap(categories);
		groups = immutableMap(groups);
	}

	public Set<ClientPlatform> declaredPlatforms() {
		Set<ClientPlatform> platforms = new TreeSet<>();
		for (Group group : groups.values()) platforms.addAll(group.compatiblePlatforms());
		return platforms;
	}

	public Set<ClientPlatform> coveredPlatforms() {
		Set<ClientPlatform> platforms = new TreeSet<>(ClientPlatform.builtIns());
		platforms.addAll(declaredPlatforms());
		return platforms;
	}

	public boolean hasDeclaredPlatforms() {
		return groups.values().stream().anyMatch(group -> !group.compatiblePlatforms().isEmpty());
	}

	public boolean hasChoosableGroups() {
		return groups.values().stream().anyMatch(group -> group.selection().choosable());
	}

	public Category categoryOf(String groupId) {
		Group group = groups.get(groupId);
		if (group == null || group.category().isEmpty()) return null;
		return categories.get(group.category());
	}

	/** The groups declared in one category, in declared order; "" names the uncategorized groups. */
	public List<String> groupsOf(String categoryId) {
		String wanted = categoryId == null ? "" : categoryId;
		List<String> members = new ArrayList<>();
		for (var entry : groups.entrySet()) {
			if (wanted.equals(entry.getValue().category())) members.add(entry.getKey());
		}
		return List.copyOf(members);
	}

	public String displayName(String groupId) {
		Group group = groups.get(groupId);
		return group == null || group.name().isBlank() ? groupId : group.name();
	}

	public String categoryDisplayName(String categoryId) {
		Category category = categories.get(categoryId);
		return category == null || category.name().isBlank() ? categoryId : category.name();
	}

	/** Logical paths shipped as partial-config merges in any group of this manifest. */
	public Set<String> mergedPaths() {
		Set<String> merged = new TreeSet<>();
		for (Group group : groups.values()) {
			for (var entry : group.files().entrySet()) {
				if (entry.getValue().merge()) merged.add(entry.getKey());
			}
		}
		return Set.copyOf(merged);
	}

	/** Conflicts are declared on one side only; this returns the other side too. */
	public Set<String> conflictsOf(String groupId) {
		Set<String> conflicts = new TreeSet<>();
		if (!groups.containsKey(groupId)) return conflicts;
		conflicts.addAll(groups.get(groupId).conflicts());
		for (var entry : groups.entrySet()) {
			if (entry.getValue().conflicts().contains(groupId)) conflicts.add(entry.getKey());
		}
		conflicts.remove(groupId);
		return conflicts;
	}

	/** The group plus every group it requires, transitively; an unknown id contributes only itself. */
	public Set<String> activationClosure(String groupId) {
		Set<String> closure = new LinkedHashSet<>();
		ArrayDeque<String> queue = new ArrayDeque<>();
		closure.add(groupId);
		queue.addLast(groupId);
		while (!queue.isEmpty()) {
			Group group = groups.get(queue.removeFirst());
			if (group == null) continue;
			for (String dependency : group.requires()) {
				if (closure.add(dependency)) queue.addLast(dependency);
			}
		}
		return closure;
	}

	public ModpackJsons.CompleteModpackContentFields toFields() {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = modpackId;
		fields.modpackName = modpackName;
		fields.automodpackVersion = automodpackVersion;
		fields.loader = loader;
		fields.loaderVersion = loaderVersion;
		fields.mcVersion = mcVersion;

		Map<String, ModpackJsons.CompleteModpackContentFields.CategoryFields> serializedCategories = new LinkedHashMap<>();
		for (var entry : categories.entrySet()) {
			Category category = entry.getValue();
			ModpackJsons.CompleteModpackContentFields.CategoryFields serialized = new ModpackJsons.CompleteModpackContentFields.CategoryFields();
			serialized.name = category.name();
			serialized.description = category.description();
			serialized.pick = category.pick();
			serializedCategories.put(entry.getKey(), serialized);
		}
		fields.categories = serializedCategories;

		Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> serializedGroups = new LinkedHashMap<>();
		for (var entry : groups.entrySet()) {
			Group group = entry.getValue();
			ModpackJsons.CompleteModpackContentFields.ModpackGroupFields serialized = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
			serialized.name = group.name();
			serialized.description = group.description();
			serialized.category = group.category();
			serialized.selection = group.selection();
			serialized.requires = new LinkedHashSet<>(group.requires());
			serialized.conflicts = new LinkedHashSet<>(group.conflicts());
			serialized.compatiblePlatforms = group.compatiblePlatforms()
					.stream()
					.map(ClientPlatform::id)
					.collect(LinkedHashSet::new, LinkedHashSet::add, LinkedHashSet::addAll);
			writeFiles(serialized, group.files());
			serializedGroups.put(entry.getKey(), serialized);
		}
		fields.groups = serializedGroups;

		return fields;
	}

	public static void writeFiles(
			ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group,
			Map<String, GroupFile> files) {
		group.files = new LinkedHashMap<>();
		group.merges = null;
		for (var entry : files.entrySet()) {
			GroupFile file = entry.getValue();
			if (file.merge() && group.merges == null) group.merges = new LinkedHashMap<>();
			(file.merge() ? group.merges : group.files).put(
					entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
							String.valueOf(file.size()), file.editable(), file.sha1(), file.murmur()));
		}
	}

	private static <T> Map<String, T> immutableMap(Map<String, T> input) {
		Map<String, T> ordered = new LinkedHashMap<>();
		if (input != null) ordered.putAll(input);
		return Collections.unmodifiableMap(ordered);
	}

	private static Set<String> immutableSet(Collection<String> input) {
		Set<String> ordered = new LinkedHashSet<>();
		if (input != null) ordered.addAll(input);
		return Collections.unmodifiableSet(ordered);
	}

	private static Set<ClientPlatform> immutablePlatforms(Collection<ClientPlatform> input) {
		if (input == null || input.isEmpty()) return Set.of();
		Set<ClientPlatform> platforms = new TreeSet<>();
		platforms.addAll(input);
		return Collections.unmodifiableSet(platforms);
	}

	public record Category(String name, String description, CategoryPickMode pick) {
		public Category {
			name = name == null ? "" : name;
			description = description == null ? "" : description;
			pick = Objects.requireNonNull(pick, "pick");
		}

		public boolean hasSameMetadata(Category other) {
			return other != null && Objects.equals(name, other.name) && Objects.equals(description, other.description)
					&& pick == other.pick;
		}
	}

	public record Group(
			String name,
			String description,
			String category,
			GroupSelectionMode selection,
			Set<String> requires,
			Set<ClientPlatform> compatiblePlatforms,
			Map<String, GroupFile> files,
			Set<String> conflicts) {
		public Group {
			name = name == null ? "" : name;
			description = description == null ? "" : description;
			category = category == null ? "" : category;
			selection = Objects.requireNonNull(selection, "selection");
			requires = immutableSet(requires);
			compatiblePlatforms = immutablePlatforms(compatiblePlatforms);
			files = immutableMap(files);
			conflicts = immutableSet(conflicts);
		}

		public Group(String name, String description, String category, GroupSelectionMode selection,
				Set<String> requires, Set<ClientPlatform> compatiblePlatforms, Map<String, GroupFile> files) {
			this(name, description, category, selection, requires, compatiblePlatforms, files, Set.of());
		}

		public boolean alwaysInstalled() {
			return selection.alwaysInstalled();
		}

		public boolean arrivesSelected() {
			return selection.arrivesSelected();
		}

		/** Platform-agnostic groups support everything; platform-specific ones need a matching detected or chosen platform. */
		public boolean supports(ClientPlatform platform) {
			return compatiblePlatforms.isEmpty() || (platform != null && compatiblePlatforms.contains(platform));
		}

		public boolean hasSameMetadata(Group other) {
			return other != null && Objects.equals(name, other.name) && Objects.equals(description, other.description)
					&& Objects.equals(category, other.category) && selection == other.selection
					&& Objects.equals(requires, other.requires)
					&& Objects.equals(compatiblePlatforms, other.compatiblePlatforms)
					&& Objects.equals(conflicts, other.conflicts);
		}
	}

	public record GroupFile(long size, boolean editable, boolean merge, String sha1, String murmur) {
		public GroupFile(long size, boolean editable, String sha1, String murmur) {
			this(size, editable, false, sha1, murmur);
		}

		public boolean sameEffectiveState(GroupFile other) {
			return other != null && size == other.size && editable == other.editable && merge == other.merge
					&& sha1.equalsIgnoreCase(other.sha1);
		}
	}
}
