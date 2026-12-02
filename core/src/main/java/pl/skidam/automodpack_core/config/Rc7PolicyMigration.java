package pl.skidam.automodpack_core.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Predicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.modpack.group.CategoryPickMode;

public final class Rc7PolicyMigration {
	private static final Logger LOGGER = LogManager.getLogger(Rc7PolicyMigration.class);

	private Rc7PolicyMigration() {}

	public static boolean headDocument(JsonObject document) {
		JsonElement policy = document.get("policy");
		return policy != null && policy.isJsonObject() && policyDocument(policy.getAsJsonObject());
	}

	/** Policy objects are content-addressed, so this conversion never rewrites their bytes. */
	public static boolean policyDocument(JsonObject document) {
		JsonElement categories = document.get("categories");
		if (document.has("groups") || categories == null || !categories.isJsonObject()) return false;
		JsonObject groups = new JsonObject();
		JsonObject migratedCategories = new JsonObject();
		Set<String> usedCategoryIds = new LinkedHashSet<>();
		for (var categoryEntry : categories.getAsJsonObject().entrySet()) {
			if (!categoryEntry.getValue().isJsonObject())
				throw new ConfigTools.ConfigParseException("A rc.7 manifest category must map group IDs to declarations: " + categoryEntry.getKey());
			JsonObject categoryGroups = categoryEntry.getValue().getAsJsonObject();
			if (categoryGroups.size() == 0) continue;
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

	public static void migrateProjection(Path file) throws IOException {
		JsonObject migrated = migrateFile(file, Rc7PolicyMigration::headDocument);
		if (migrated == null) return;
		ConfigTools.writeAtomicCompact(file, migrated);
		LOGGER.info("Migrated legacy rc.7 server generation projection to the current shape: {}", file);
	}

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

	private static JsonObject category(String rawName) {
		JsonObject category = new JsonObject();
		category.addProperty("name", rawName);
		category.addProperty("description", "");
		category.addProperty("pick", CategoryPickMode.ANY.name());
		return category;
	}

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
}
