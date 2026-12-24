package pl.skidam.automodpack_core.host;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.utils.ByteFormat;

/** Operator views and folder import for groups. */
public final class GroupInspector {
	private GroupInspector() {}

	public record ImportResult(List<String> imported, List<String> skipped, List<String> warnings) {}

	/** One group as a list shows it: its settings as declared, and only the files players get. */
	public record Summary(GroupManifest.Group group, boolean published, boolean missingFolder) {}

	/** Every declared group, then the published ones no longer declared. A pack this instance only relays has neither {@code modpack} nor {@code groupRoot}. */
	public static Map<String, Summary> summaries(
			ServerConfigJsons.ModpackFields modpack,
			GroupManifest published,
			Path groupRoot) {
		Map<String, GroupManifest.Group> publishedGroups = publishedGroups(published);
		Map<String, Summary> summaries = new LinkedHashMap<>();
		if (modpack != null && modpack.groups != null) {
			modpack.groups.forEach((id, group) -> {
				GroupManifest.Group served = publishedGroups.get(id);
				summaries.put(
						id,
						new Summary(
								declared(group, served == null ? Map.of() : served.files()), served != null,
								isFolderMissing(groupRoot, id)));
			});
		}
		publishedGroups.forEach((id, group) -> summaries.putIfAbsent(id, new Summary(group, true, false)));
		return summaries;
	}

	private static GroupManifest.Group declared(
			ServerConfigJsons.GroupDeclaration group,
			Map<String, GroupManifest.GroupFile> files) {
		Set<ClientPlatform> platforms = new TreeSet<>();
		if (group.compatiblePlatforms != null) {
			for (String platform : group.compatiblePlatforms) platforms.add(ClientPlatform.parse(platform));
		}
		return new GroupManifest.Group(
				group.name, group.description, group.category,
				group.selection == null ? GroupSelectionMode.OPTIONAL : group.selection, group.requires, platforms,
				files, group.conflicts);
	}

	/** One line per group, grouped by category; {@code published} and {@code groupRoot} may be null. */
	public static List<String> overview(
			ServerConfigJsons.ModpackFields modpack,
			GroupManifest published,
			Path groupRoot) {
		Map<String, GroupManifest.Group> publishedGroups = publishedGroups(published);
		Map<String, ServerConfigJsons.GroupDeclaration> groups = modpack == null || modpack.groups == null ? Map.of()
				: modpack.groups;
		Map<String, ModpackJsons.CompleteModpackContentFields.CategoryFields> categories = modpack == null
				|| modpack.categories == null ? Map.of() : modpack.categories;
		List<String> lines = new ArrayList<>();
		lines.add(
				"Modpack groups: " + groups.size() + " groups"
						+ (categories.isEmpty() ? "" : ", " + categories.size() + " categories"));
		boolean anyMissingOrEmpty = false;

		Map<String, List<Map.Entry<String, ServerConfigJsons.GroupDeclaration>>> byCategory = new LinkedHashMap<>();
		for (var entry : groups.entrySet()) {
			String cat = entry.getValue() == null || entry.getValue().category == null ? "" : entry.getValue().category;
			byCategory.computeIfAbsent(cat, ignored -> new ArrayList<>()).add(entry);
		}

		List<Map.Entry<String, ServerConfigJsons.GroupDeclaration>> uncategorized = byCategory
				.getOrDefault("", List.of());
		if (!uncategorized.isEmpty()) {
			String indent = categories.isEmpty() ? "  " : "    ";
			if (!categories.isEmpty()) lines.add("  (uncategorized):");
			anyMissingOrEmpty |= appendGroups(lines, indent, uncategorized, publishedGroups, groupRoot);
		}
		for (var catEntry : categories.entrySet()) {
			String catId = catEntry.getKey();
			ModpackJsons.CompleteModpackContentFields.CategoryFields cat = catEntry.getValue();
			String label = cat != null && cat.name != null && !cat.name.isBlank() ? cat.name + " (" + catId + ")"
					: catId;
			String pickSuffix = cat != null && cat.pick != null && cat.pick.isExclusive()
					? " [" + cat.pick.name().toLowerCase(Locale.ROOT) + "]"
					: "";
			lines.add("  " + label + pickSuffix + ":");
			anyMissingOrEmpty |= appendGroups(
					lines, "    ", byCategory.getOrDefault(catId, List.of()), publishedGroups, groupRoot);
		}
		if (anyMissingOrEmpty) {
			lines.add("Hint: remove [groups.<id>] from server.toml and run /automodpack generate to delete a group.");
		}
		return lines;
	}

	/** Everything about one group, down to its published files. */
	public static Optional<List<String>> detail(
			ServerConfigJsons.ModpackFields modpack,
			String groupId,
			GroupManifest published,
			Path groupRoot) {
		Optional<List<String>> lines = describe(modpack, groupId, published, groupRoot);
		GroupManifest.Group group = publishedGroups(published).get(groupId);
		if (lines.isPresent() && group != null) {
			lines.get().add("All files:");
			for (var file : new TreeMap<>(group.files()).entrySet()) {
				lines.get().add("  " + file.getKey() + " - " + ByteFormat.formatSize(file.getValue().size()));
			}
		}
		return lines;
	}

	/** One group's settings, rules and totals. */
	private static Optional<List<String>> describe(
			ServerConfigJsons.ModpackFields modpack,
			String groupId,
			GroupManifest published,
			Path groupRoot) {
		ServerConfigJsons.GroupDeclaration declaration = modpack != null && modpack.groups != null
				? modpack.groups.get(groupId)
				: null;
		GroupManifest.Group publishedGroup = publishedGroups(published).get(groupId);
		if (declaration == null && publishedGroup == null) return Optional.empty();

		List<String> lines = new ArrayList<>();
		if (declaration == null) {
			lines.add("Group " + groupId + (modpack == null ? "" : " is published but missing from the server config"));
			addField(lines, "Category", publishedGroup.category());
			addField(lines, "Name", publishedGroup.name());
			addField(lines, "Description", publishedGroup.description());
			lines.add("Selection: " + selectionLabel(publishedGroup.selection()));
			addJoined(lines, "Platforms", platforms(publishedGroup));
			addJoined(lines, "Requires", publishedGroup.requires());
			addJoined(lines, "Conflicts", publishedGroup.conflicts());
		} else {
			String catSuffix = declaration.category == null || declaration.category.isBlank() ? ""
					: " (category " + declaration.category + ")";
			lines.add("Group " + groupId + catSuffix);
			addField(lines, "Name", declaration.name);
			addField(lines, "Description", declaration.description);
			lines.add("Selection: " + selectionLabel(declaration.selection));
			lines.add(
					"Auto-exclude server mods: "
							+ (declaration.autoExcludeServerSideMods != null ? declaration.autoExcludeServerSideMods
									: "inherited (" + modpack.autoExcludeServerSideMods + ")"));
			addJoined(lines, "Platforms", declaration.compatiblePlatforms);
			addJoined(lines, "Requires", declaration.requires);
			addJoined(lines, "Conflicts", declaration.conflicts);
			addRules(lines, "From server", declaration.fromServer);
			addRules(lines, "Exclude", declaration.exclude);
			addRules(lines, "Editable", declaration.editable);
			addRules(lines, "Merge", declaration.merge);
			if (isFolderMissing(groupRoot, groupId)) {
				lines.add(
						"Warning: host-modpack/" + groupId + "/ does not exist (remove [groups." + groupId
								+ "] from server.toml to delete this group)");
			}
		}
		if (publishedGroup == null) lines.add("Published: (not published yet)");
		else {
			filesSection(lines, publishedGroup);
			if (publishedGroup.files().isEmpty() && declaration != null) {
				lines.add(
						"Warning: group has no published files (add files or remove [groups." + groupId
								+ "] from server.toml to delete it)");
			}
		}
		return Optional.of(lines);
	}

	public static ImportResult importFolders(
			Path serverConfigFile,
			Path groupRoot,
			ServerConfigJsons.ModpackFields modpack,
			String singleFolder) throws IOException {
		List<String> imported = new ArrayList<>();
		List<String> skipped = new ArrayList<>();
		List<String> warnings = new ArrayList<>();
		if (!Files.isDirectory(groupRoot)) {
			warnings.add("host-modpack directory does not exist: " + groupRoot);
			return new ImportResult(imported, skipped, warnings);
		}

		Set<String> declared = modpack != null && modpack.groups != null ? modpack.groups.keySet() : Set.of();
		Map<String, ServerConfigJsons.GroupDeclaration> toInsert = new TreeMap<>();
		if (singleFolder != null && !singleFolder.isBlank()) {
			Path target = groupRoot.resolve(singleFolder).normalize();
			if (!GroupManifestValidator.isValidIdentifier(singleFolder)) {
				warnings.add(
						"Invalid group ID '" + singleFolder
								+ "' (allowed: lowercase [a-z0-9][a-z0-9_-]*, no reserved names)");
			} else if (!target.startsWith(groupRoot) || !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
				warnings.add("Folder does not exist under host-modpack/: " + singleFolder);
			} else if (declared.contains(singleFolder)) {
				skipped.add(singleFolder + " (already declared)");
			} else {
				toInsert.put(singleFolder, new ServerConfigJsons.GroupDeclaration());
				imported.add(singleFolder);
			}
		} else {
			for (Path dir : undeclaredFolders(groupRoot, declared)) {
				String name = dir.getFileName().toString();
				if (!GroupManifestValidator.isValidIdentifier(name)) {
					warnings.add("Skipped invalid folder name '" + name + "'");
					continue;
				}
				if (FileTrees.containsNoFiles(dir)) {
					skipped.add(name + " (empty folder)");
					continue;
				}
				toInsert.put(name, new ServerConfigJsons.GroupDeclaration());
				imported.add(name);
			}
		}

		if (!toInsert.isEmpty()) TomlConfigs.insertImportedGroups(serverConfigFile, toInsert);
		return new ImportResult(List.copyOf(imported), List.copyOf(skipped), List.copyOf(warnings));
	}

	/** The folders an import would declare as groups; without a {@code groupRoot} there are none. */
	public static List<String> newFolders(ServerConfigJsons.ModpackFields modpack, Path groupRoot) throws IOException {
		if (groupRoot == null || !Files.isDirectory(groupRoot)) return List.of();
		List<String> names = new ArrayList<>();
		for (Path dir : undeclaredFolders(groupRoot, modpack.groups == null ? Set.of() : modpack.groups.keySet())) {
			String name = dir.getFileName().toString();
			if (GroupManifestValidator.isValidIdentifier(name) && !FileTrees.containsNoFiles(dir)) names.add(name);
		}
		return names;
	}

	private static List<Path> undeclaredFolders(Path groupRoot, Set<String> declared) throws IOException {
		try (Stream<Path> stream = Files.list(groupRoot)) {
			return stream.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
					.filter(path -> !declared.contains(path.getFileName().toString()))
					.sorted()
					.toList();
		}
	}

	private static boolean appendGroups(
			List<String> lines,
			String indent,
			List<Map.Entry<String, ServerConfigJsons.GroupDeclaration>> groups,
			Map<String, GroupManifest.Group> publishedGroups,
			Path groupRoot) {
		boolean anyMissingOrEmpty = false;
		for (var group : groups) {
			GroupManifest.Group pub = publishedGroups.get(group.getKey());
			boolean missingFolder = isFolderMissing(groupRoot, group.getKey());
			if (missingFolder || (pub != null && pub.files().isEmpty())) anyMissingOrEmpty = true;
			lines.add(indent + summaryLine(group.getKey(), group.getValue(), pub, missingFolder));
		}
		return anyMissingOrEmpty;
	}

	private static boolean isFolderMissing(Path groupRoot, String groupId) {
		if (groupRoot == null || groupId == null || groupId.isBlank()) return false;
		Path dir = groupRoot.resolve(groupId).normalize();
		return !dir.startsWith(groupRoot) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS);
	}

	private static String summaryLine(
			String groupId,
			ServerConfigJsons.GroupDeclaration declaration,
			GroupManifest.Group published,
			boolean missingFolder) {
		StringBuilder line = new StringBuilder(groupId);
		if (declaration.name != null && !declaration.name.isBlank()) line.append(" - ").append(declaration.name);
		line.append(" [").append(selectionLabel(declaration.selection)).append("]");
		if (declaration.compatiblePlatforms != null && !declaration.compatiblePlatforms.isEmpty()) {
			line.append(" [").append(joined(declaration.compatiblePlatforms)).append("]");
		}
		if (published == null) line.append(" (not published yet)");
		else {
			line.append(" ")
					.append(published.files().size())
					.append(" files, ")
					.append(ByteFormat.formatSize(totalSize(published)));
		}
		if (missingFolder) {
			line.append(" [missing folder]");
		} else if (published != null && published.files().isEmpty()) {
			line.append(" [empty]");
		}
		return line.toString();
	}

	private static void filesSection(List<String> lines, GroupManifest.Group group) {
		lines.add("Published files: " + group.files().size() + " files, " + ByteFormat.formatSize(totalSize(group)));
		Map<String, long[]> byType = new TreeMap<>();
		for (var file : group.files().entrySet()) {
			long[] countAndBytes = byType
					.computeIfAbsent(ModpackContentType.kindForPath(file.getKey()), ignored -> new long[2]);
			countAndBytes[0]++;
			countAndBytes[1] += file.getValue().size();
		}
		for (var type : byType.entrySet()) {
			lines.add(
					"  " + type.getKey() + ": " + type.getValue()[0] + " files, "
							+ ByteFormat.formatSize(type.getValue()[1]));
		}
	}

	private static Map<String, GroupManifest.Group> publishedGroups(GroupManifest published) {
		return published == null ? Map.of() : published.groups();
	}

	private static Set<String> platforms(GroupManifest.Group group) {
		return group.compatiblePlatforms()
				.stream()
				.map(ClientPlatform::id)
				.collect(Collectors.toCollection(TreeSet::new));
	}

	private static long totalSize(GroupManifest.Group group) {
		long total = 0;
		for (GroupManifest.GroupFile file : group.files().values()) total += file.size();
		return total;
	}

	private static String selectionLabel(GroupSelectionMode selection) {
		return selection == null ? "optional" : selection.name().toLowerCase(Locale.ROOT);
	}

	private static void addField(List<String> lines, String label, String value) {
		if (value != null && !value.isBlank()) lines.add(label + ": " + value);
	}

	private static void addJoined(List<String> lines, String label, Set<String> values) {
		if (values != null && !values.isEmpty()) lines.add(label + ": " + joined(values));
	}

	/** Rule sets always print, an empty one as {@code (none)}: an empty rule is a deliberate posture, not missing data. */
	private static void addRules(List<String> lines, String label, Set<String> rules) {
		lines.add(label + ": " + (rules == null || rules.isEmpty() ? "(none)" : joined(rules)));
	}

	private static String joined(Set<String> values) {
		return String.join(", ", new TreeSet<>(values));
	}
}
