package pl.skidam.automodpack_core.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.modpack.group.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;

/**
 * Upgrades the documents a v5.0.0-rc.7 build persisted in an older shape. Files this build owns outright - the client
 * active state and the server generation projection - convert in place once at their owner's initialization, with a
 * log receipt. Bytes that are address-checked elsewhere never converge: a head mirror must keep the served bytes
 * verbatim behind its etag, and a policy object's sha1 is its address, so those rewrite on the parsed tree at their
 * document's own read entry instead. Documents already in the current shape pass through untouched.
 */
public final class Rc7DocumentMigration {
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

	/** Upgrades the client active state pointer rc.7 left behind, in place, once, at the storage's initialization under the mutation lock. */
	public static void migrateActiveState(Path file) throws IOException {
		JsonObject migrated = migrateFile(file, Rc7DocumentMigration::activeState);
		if (migrated != null) {
			ConfigTools.writeAtomic(file, migrated);
			LOGGER.info("Migrated legacy rc.7 client active state to the current shape: {}", file);
		}
	}

	/** Upgrades the server generation projection rc.7 left behind, in place, once, before the store's first load; the projection is the served head document. */
	public static void migrateProjection(Path file) throws IOException {
		JsonObject migrated = migrateFile(file, Rc7DocumentMigration::headDocument);
		if (migrated != null) {
			ConfigTools.writeAtomicCompact(file, migrated);
			LOGGER.info("Migrated legacy rc.7 server generation projection to the current shape: {}", file);
		}
	}

	private static boolean activeState(JsonObject document) {
		boolean converted = activePointer(document);
		JsonElement manifest = document.get("manifest");
		if (manifest != null && manifest.isJsonObject()) converted |= manifest(manifest.getAsJsonObject());
		return converted;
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
	private static boolean activePointer(JsonObject document) {
		if (document.has("selection")) return false;
		List<String> selectedGroups = strings(document, LEGACY_SELECTED_GROUPS);
		List<String> excludedGroups = strings(document, LEGACY_EXCLUDED_GROUPS);
		List<String> selectedCategories = strings(document, LEGACY_SELECTED_CATEGORIES);
		if (selectedGroups == null && excludedGroups == null && selectedCategories == null && !document.has(LEGACY_SELECTED_PLATFORM)) return false;

		// Category subscriptions are dropped; categories are chosen through their groups now.
		if (selectedCategories != null && !selectedCategories.isEmpty())
			LOGGER.info("Dropping rc.7 category subscriptions {}; categories are chosen through their groups now", selectedCategories);
		List<String> enabled = sortedDistinct(selectedGroups);
		List<String> disabled = sortedDistinct(excludedGroups);
		disabled.removeAll(enabled);

		JsonObject selection = new JsonObject();
		selection.add("enabled", array(enabled));
		selection.add("disabled", array(disabled));
		JsonElement platform = document.get(LEGACY_SELECTED_PLATFORM);
		if (platform != null && !platform.isJsonNull()) {
			if (!platform.isJsonPrimitive() || !platform.getAsJsonPrimitive().isString())
				throw new ConfigTools.ConfigParseException("A rc.7 active pointer has a non-string 'selectedPlatform'");
			String raw = platform.getAsString().strip();
			if (!raw.isEmpty()) selection.addProperty("platform", ClientPlatform.parse(raw).id());
		}

		document.remove(LEGACY_SELECTED_PLATFORM);
		for (String key : LEGACY_SELECTED_GROUPS) document.remove(key);
		for (String key : LEGACY_EXCLUDED_GROUPS) document.remove(key);
		for (String key : LEGACY_SELECTED_CATEGORIES) document.remove(key);
		document.add("selection", selection);
		return true;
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
