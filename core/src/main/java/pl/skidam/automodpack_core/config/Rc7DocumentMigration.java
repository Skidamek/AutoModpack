package pl.skidam.automodpack_core.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.group.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;

/**
 * Upgrades the documents a v5.0.0-rc.7 build persisted in an older shape. Files this build owns outright - the client
 * active state and the server generation projection - convert in place once at their owner's initialization, with a
 * log receipt. Bytes that are address-checked elsewhere never converge: a head mirror must keep the served bytes
 * verbatim behind its etag, and a policy object's sha1 is its address, so those rewrite on the parsed tree at their
 * document's own read entry instead. Documents already in the current shape pass through untouched.
 */
public final class Rc7DocumentMigration {
	public interface PolicyLookup {
		GroupManifest generation(String modpackId, String contentToken) throws IOException;

		GroupManifest latest(String modpackId) throws IOException;
	}

	private static final Logger LOGGER = LogManager.getLogger(Rc7DocumentMigration.class);
	private static final List<String> LEGACY_SELECTED_GROUPS = List.of("selectedGroups", "requestedGroups");
	private static final List<String> LEGACY_EXCLUDED_GROUPS = List.of("excludedGroups");
	private static final List<String> LEGACY_SELECTED_CATEGORIES = List.of("selectedCategories", "requestedCategories");
	private static final String LEGACY_SELECTED_PLATFORM = "selectedPlatform";
	private Rc7DocumentMigration() {}

	/** Rewrites the rc.7 policy one head document carries, on the parsed tree before binding; true when it changed. */
	public static boolean headDocument(JsonObject document) {
		JsonElement policy = document.get("policy");
		return policy != null && policy.isJsonObject() && manifest(policy.getAsJsonObject());
	}

	/**
	 * Rewrites one rc.7 policy document on the parsed tree before binding; true when it changed. Policy objects are
	 * content-addressed, so they convert at read and never converge on disk.
	 */
	public static boolean policyDocument(JsonObject document) {
		return manifest(document);
	}

	/** Migrates the active pointer before readers start; unresolved category picks leave the original file intact. */
	public static void migrateActiveState(Path file, PolicyLookup policies) throws IOException {
		JsonObject document = readObject(file);
		if (document == null || !activeState(document, policies)) return;
		ConfigTools.writeAtomic(file, document);
		LOGGER.info("Migrated legacy rc.7 client active state to the current shape: {}", file);
	}

	/** Migrates the old desire store under the client storage lock, keeping its requested groups and expanding its own category choices. */
	public static void migrateClientSelections(Path file, PolicyLookup policies) throws IOException {
		JsonObject document = readObject(file);
		if (document == null) return;
		JsonElement version = document.get("DO_NOT_CHANGE_IT");
		if (version == null) return;
		if (!version.isJsonPrimitive() || !version.getAsJsonPrimitive().isNumber() || version.getAsInt() != 1)
			throw new IOException("Unsupported legacy client group selection version in " + file);
		SelectionJsons.ClientSelectionStoreFields migrated = new SelectionJsons.ClientSelectionStoreFields();
		JsonElement selections = document.get("selections");
		if (selections != null && !selections.isJsonNull()) {
			if (!selections.isJsonObject()) throw new IOException("Legacy client group selection 'selections' must be an object");
			for (var entry : selections.getAsJsonObject().entrySet()) {
				String modpackId = ModpackId.requireValid(entry.getKey());
				if (!entry.getValue().isJsonObject()) throw new IOException("Legacy client group selection for " + modpackId + " must be an object");
				JsonObject legacy = entry.getValue().getAsJsonObject();
				List<String> categories = values(strings(legacy, List.of("requestedCategories")));
				ClientPlatform platform = platform(legacy, "platform");
				List<String> enabled = values(strings(legacy, List.of("requestedGroups")));
				if (!categories.isEmpty()) {
					GroupManifest manifest = policies.latest(modpackId);
					platform = effectivePlatform(platform, manifest, categories);
					enabled = union(enabled, categoryMembers(manifest, categories, platform));
				}
				List<String> disabled = sortedDistinct(values(strings(legacy, List.of("excludedGroups"))));
				enabled = sortedDistinct(enabled);
				disabled.removeAll(enabled);
				migrated.selections.put(modpackId, new SelectionJsons.SelectionFields(enabled, disabled, platform == null ? null : platform.id()));
			}
		}
		migrated.selections = new LinkedHashMap<>(new TreeMap<>(migrated.selections));
		ConfigTools.writeAtomic(file, migrated);
		LOGGER.info("Migrated legacy rc.7 client group selections: {}", file);
	}

	/** Upgrades the server generation projection rc.7 left behind, in place, once, before the store's first load; the projection is the served head document. */
	public static void migrateProjection(Path file) throws IOException {
		JsonObject migrated = migrateFile(file, Rc7DocumentMigration::headDocument);
		if (migrated != null) {
			ConfigTools.writeAtomicCompact(file, migrated);
			LOGGER.info("Migrated legacy rc.7 server generation projection to the current shape: {}", file);
		}
	}

	private static boolean activeState(JsonObject document, PolicyLookup policies) throws IOException {
		JsonElement manifestElement = document.get("manifest");
		boolean converted = manifestElement != null && manifestElement.isJsonObject() && manifest(manifestElement.getAsJsonObject());
		List<String> selectedCategories = strings(document, LEGACY_SELECTED_CATEGORIES);
		if (selectedCategories != null && !selectedCategories.isEmpty()) {
			GroupManifest catalogue;
			if (manifestElement != null && manifestElement.isJsonObject()) catalogue = currentManifest(manifestElement.getAsJsonObject());
			else catalogue = policies.generation(string(document, "modpackId"), string(document, "contentToken"));
			ClientPlatform platform = effectivePlatform(platform(document, LEGACY_SELECTED_PLATFORM), catalogue, selectedCategories);
			converted |= activePointer(document, catalogue, platform);
		} else {
			converted |= activePointer(document, null, platform(document, LEGACY_SELECTED_PLATFORM));
		}
		return converted;
	}

	private static JsonObject readObject(Path file) throws IOException {
		if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
		try {
			JsonElement tree = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
			return tree.isJsonObject() ? tree.getAsJsonObject() : null;
		} catch (RuntimeException invalid) {
			return null;
		}
	}

	private static GroupManifest currentManifest(JsonObject manifest) {
		return GroupManifestValidator.validate(ConfigTools.parse(manifest.toString(), ModpackJsons.CompleteModpackContentFields.class));
	}

	/** Parses the file and applies the upgrade; null when the file is absent, unreadable, or already current - unreadable content stays put for the strict read to report. */
	private static JsonObject migrateFile(Path file, Predicate<JsonObject> shapes) throws IOException {
		if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
		JsonElement tree;
		try {
			tree = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
		} catch (IOException | RuntimeException unreadable) {
			return null;
		}
		if (!tree.isJsonObject()) return null;
		JsonObject document = tree.getAsJsonObject();
		try {
			return shapes.test(document) ? document : null;
		} catch (RuntimeException invalid) {
			return null;
		}
	}

	/** rc.7 categories were keyed by display name and held the group declarations. */
	private static boolean manifest(JsonObject document) {
		JsonElement categories = document.get("categories");
		if (document.has("groups") || categories == null || !categories.isJsonObject()) return false;
		JsonObject groups = new JsonObject();
		JsonObject migratedCategories = new JsonObject();
		Set<String> usedCategoryIds = new LinkedHashSet<>();
		for (var categoryEntry : categories.getAsJsonObject().entrySet()) {
			if (!categoryEntry.getValue().isJsonObject())
				throw new ConfigTools.ConfigParseException("A rc.7 manifest category must map group IDs to declarations: " + categoryEntry.getKey());
			JsonObject categoryGroups = categoryEntry.getValue().getAsJsonObject();
			if (categoryGroups.isEmpty()) continue;
			String rawName = categoryEntry.getKey();
			String categoryId = rawName.isBlank() ? "" : CategoryIds.slugify(rawName, usedCategoryIds);
			if (!categoryId.isEmpty()) migratedCategories.add(categoryId, category(rawName));
			for (var groupEntry : categoryGroups.entrySet()) {
				if (groups.has(groupEntry.getKey())) throw new ConfigTools.ConfigParseException("A rc.7 manifest declares group '" + groupEntry.getKey() + "' more than once");
				groups.add(groupEntry.getKey(), group(groupEntry.getKey(), groupEntry.getValue(), categoryId));
			}
		}
		document.add("categories", migratedCategories);
		document.add("groups", groups);
		return true;
	}

	private static JsonObject category(String rawName) {
		JsonObject category = new JsonObject();
		category.addProperty("name", rawName);
		category.addProperty("description", "");
		category.addProperty("pick", CategoryPickMode.ANY.name());
		return category;
	}

	/** The rc.7 flag pair becomes a selection mode; {@code breaksWith} becomes {@code conflicts}. */
	private static JsonObject group(String id, JsonElement declaration, String categoryId) {
		if (!declaration.isJsonObject()) throw new ConfigTools.ConfigParseException("A rc.7 manifest group must be an object: " + id);
		JsonObject legacy = declaration.getAsJsonObject();
		if (!legacy.has("required") || !legacy.has("defaultSelected"))
			throw new ConfigTools.ConfigParseException("A rc.7 manifest group without its selection flags cannot be read: " + id);
		JsonObject group = new JsonObject();
		copy(legacy, "displayName", group, "name");
		copy(legacy, "description", group, "description");
		if (!categoryId.isEmpty()) group.addProperty("category", categoryId);
		group.addProperty("selection", GroupSelectionMigration.fromLegacyPair(legacy, "Group '" + id + "'").name());
		copy(legacy, "requires", group, "requires");
		copy(legacy, "breaksWith", group, "conflicts");
		copy(legacy, "compatiblePlatforms", group, "compatiblePlatforms");
		copy(legacy, "files", group, "files");
		return group;
	}

	private static void copy(JsonObject source, String sourceKey, JsonObject target, String targetKey) {
		JsonElement value = source.get(sourceKey);
		if (value != null && !value.isJsonNull()) target.add(targetKey, value);
	}

	/** rc.7 stored three flat lists and a platform; the pointer now nests one selection object. */
	private static boolean activePointer(JsonObject document, GroupManifest catalogue, ClientPlatform platform) throws IOException {
		if (document.has("selection")) return false;
		List<String> selectedGroups = strings(document, LEGACY_SELECTED_GROUPS);
		List<String> excludedGroups = strings(document, LEGACY_EXCLUDED_GROUPS);
		List<String> selectedCategories = strings(document, LEGACY_SELECTED_CATEGORIES);
		if (selectedGroups == null && excludedGroups == null && selectedCategories == null && !document.has(LEGACY_SELECTED_PLATFORM)) return false;

		List<String> expandedCategories = selectedCategories == null || selectedCategories.isEmpty() ? List.of() : categoryMembers(catalogue, selectedCategories, platform);
		List<String> enabled = sortedDistinct(union(selectedGroups, expandedCategories));
		List<String> disabled = sortedDistinct(excludedGroups);
		disabled.removeAll(enabled);

		JsonObject selection = new JsonObject();
		selection.add("enabled", array(enabled));
		selection.add("disabled", array(disabled));
		if (platform != null) selection.addProperty("platform", platform.id());

		document.remove(LEGACY_SELECTED_PLATFORM);
		for (String key : LEGACY_SELECTED_GROUPS) document.remove(key);
		for (String key : LEGACY_EXCLUDED_GROUPS) document.remove(key);
		for (String key : LEGACY_SELECTED_CATEGORIES) document.remove(key);
		document.add("selection", selection);
		return true;
	}

	private static List<String> categoryMembers(GroupManifest manifest, List<String> selectedCategories, ClientPlatform platform) throws IOException {
		List<String> members = new ArrayList<>();
		for (String category : selectedCategories) {
			for (String groupId : manifest.groupsOf(categoryId(manifest, category))) {
				GroupManifest.Group group = manifest.groups().get(groupId);
				if (group.selection().choosable() && group.supports(platform)) members.add(groupId);
			}
		}
		return sortedDistinct(members);
	}

	private static String categoryId(GroupManifest manifest, String category) throws IOException {
		return manifest.categories().entrySet().stream()
				.filter(entry -> entry.getKey().equals(category) || entry.getValue().name().equals(category))
				.map(Map.Entry::getKey).findFirst()
				.orElseThrow(() -> new IOException("Legacy category selection '" + category + "' cannot be mapped in modpack " + manifest.modpackId()));
	}

	private static ClientPlatform effectivePlatform(ClientPlatform stored, GroupManifest manifest, List<String> categories) throws IOException {
		if (stored != null) return stored;
		ClientPlatform current = ClientPlatform.current();
		if (current != null) return current;
		for (String category : categories) {
			String categoryId = categoryId(manifest, category);
			for (String groupId : manifest.groupsOf(categoryId)) {
				if (!manifest.groups().get(groupId).compatiblePlatforms().isEmpty())
					throw new IOException("Legacy category selection for " + manifest.modpackId() + " has no recorded platform");
			}
		}
		return null;
	}

	private static ClientPlatform platform(JsonObject document, String key) {
		JsonElement platform = document.get(key);
		if (platform == null || platform.isJsonNull()) return null;
		if (!platform.isJsonPrimitive() || !platform.getAsJsonPrimitive().isString())
			throw new ConfigTools.ConfigParseException("A rc.7 selection has a non-string '" + key + "'");
		String raw = platform.getAsString().strip();
		return raw.isEmpty() ? null : ClientPlatform.parse(raw);
	}

	private static String string(JsonObject document, String key) throws IOException {
		JsonElement value = document.get(key);
		if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString() || value.getAsString().isBlank())
			throw new IOException("Legacy active state is missing its " + key);
		return value.getAsString();
	}

	private static List<String> union(List<String> first, List<String> second) {
		List<String> joined = new ArrayList<>();
		if (first != null) joined.addAll(first);
		if (second != null) joined.addAll(second);
		return joined;
	}

	private static List<String> values(List<String> values) {
		return values == null ? List.of() : values;
	}

	private static JsonArray array(List<String> values) {
		JsonArray array = new JsonArray();
		for (String value : values) array.add(value);
		return array;
	}

	/** Null when the key is absent, empty when the list is. */
	private static List<String> strings(JsonObject document, List<String> keys) {
		for (String key : keys) {
			JsonElement element = document.get(key);
			if (element == null || element.isJsonNull()) continue;
			if (!element.isJsonArray()) throw new ConfigTools.ConfigParseException("A rc.7 active pointer has a non-array '" + key + "'");
			List<String> values = new ArrayList<>();
			for (JsonElement item : element.getAsJsonArray()) {
				if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString())
					throw new ConfigTools.ConfigParseException("A rc.7 active pointer has a non-string entry in '" + key + "'");
				values.add(item.getAsString());
			}
			return values;
		}
		return null;
	}

	private static List<String> sortedDistinct(List<String> values) {
		if (values == null) return new ArrayList<>();
		return new ArrayList<>(values.stream().filter(value -> !value.isBlank()).distinct().sorted().toList());
	}
}
