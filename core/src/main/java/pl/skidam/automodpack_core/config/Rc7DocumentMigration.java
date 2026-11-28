package pl.skidam.automodpack_core.config;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.TypeAdapter;
import com.google.gson.TypeAdapterFactory;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;

import pl.skidam.automodpack_core.modpack.group.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;

/**
 * Rewrites rc.7 manifests and active pointers into the current shape on the parsed tree, before binding. Documents
 * already in the current shape pass through. Registered on {@link ConfigTools#GSON} as a type factory: every
 * migratable document rewrites itself while Gson binds it, so a manifest nested inside a head document or an active
 * pointer migrates through its own binding and no reader knows the migration exists.
 */
final class Rc7DocumentMigration {
	private static final Logger LOGGER = LogManager.getLogger(Rc7DocumentMigration.class);
	/** The persisted document types an rc.7 build wrote in an older shape. */
	private static final Set<Class<?>> MIGRATABLE_DOCUMENTS = Set.of(ModpackJsons.CompleteModpackContentFields.class, ClientStorageJsons.ClientGenerationStateFields.class);
	private static final List<String> LEGACY_SELECTED_GROUPS = List.of("selectedGroups", "requestedGroups");
	private static final List<String> LEGACY_EXCLUDED_GROUPS = List.of("excludedGroups");
	private static final List<String> LEGACY_SELECTED_CATEGORIES = List.of("selectedCategories", "requestedCategories");
	private static final String LEGACY_SELECTED_PLATFORM = "selectedPlatform";

	private Rc7DocumentMigration() {}

	/** Binds each migratable document after rewriting its tree; the delegate skips this factory, so the binding is the durable Gson's own. */
	static TypeAdapterFactory factory() {
		return new TypeAdapterFactory() {
			@Override
			public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
				if (!MIGRATABLE_DOCUMENTS.contains(type.getRawType())) return null;
				TypeAdapter<T> binding = gson.getDelegateAdapter(this, type);
				return new TypeAdapter<>() {
					@Override
					public void write(JsonWriter out, T value) throws IOException {
						binding.write(out, value);
					}

					@Override
					public T read(JsonReader in) throws IOException {
						JsonElement tree = JsonParser.parseReader(in);
						rewrite(tree, type.getRawType());
						return binding.fromJsonTree(tree);
					}
				};
			}
		};
	}

	static void rewrite(JsonElement tree, Class<?> type) {
		if (!tree.isJsonObject()) return;
		JsonObject document = tree.getAsJsonObject();
		if (type == ModpackJsons.CompleteModpackContentFields.class) manifest(document);
		else if (type == ClientStorageJsons.ClientGenerationStateFields.class) activePointer(document);
	}

	/** rc.7 categories were keyed by display name and held the group declarations. */
	private static void manifest(JsonObject document) {
		JsonElement categories = document.get("categories");
		if (document.has("groups") || categories == null || !categories.isJsonObject()) return;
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
	private static void activePointer(JsonObject document) {
		if (document.has("selection")) return;
		List<String> selectedGroups = strings(document, LEGACY_SELECTED_GROUPS);
		List<String> excludedGroups = strings(document, LEGACY_EXCLUDED_GROUPS);
		List<String> selectedCategories = strings(document, LEGACY_SELECTED_CATEGORIES);
		if (selectedGroups == null && excludedGroups == null && selectedCategories == null && !document.has(LEGACY_SELECTED_PLATFORM)) return;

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
