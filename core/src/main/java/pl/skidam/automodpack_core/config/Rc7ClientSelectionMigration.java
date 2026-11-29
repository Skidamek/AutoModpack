package pl.skidam.automodpack_core.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;

public final class Rc7ClientSelectionMigration {
	public interface PolicyLookup {
		GroupManifest generation(String modpackId, String contentToken) throws IOException;

		GroupManifest latest(String modpackId) throws IOException;
	}

	private static final Logger LOGGER = LogManager.getLogger(Rc7ClientSelectionMigration.class);
	private static final List<String> LEGACY_SELECTED_GROUPS = List.of("selectedGroups", "requestedGroups");
	private static final List<String> LEGACY_EXCLUDED_GROUPS = List.of("excludedGroups");
	private static final List<String> LEGACY_SELECTED_CATEGORIES = List.of("selectedCategories", "requestedCategories");
	private static final String LEGACY_SELECTED_PLATFORM = "selectedPlatform";

	private Rc7ClientSelectionMigration() {}

	/** Keeps the source file intact when a category pick cannot be resolved. */
	public static void migrateActiveState(Path file, PolicyLookup policies) throws IOException {
		JsonObject document = readObject(file);
		if (document == null || !activeState(document, policies)) return;
		ConfigTools.writeAtomic(file, document);
		LOGGER.info("Migrated legacy rc.7 client active state to the current shape: {}", file);
	}

	/** Caller must hold ClientStorageMutation while migrating the desired-selection store. */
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

	/**
	 * Converts one legacy instance tree document in memory. The tree's owner proves its stored hash first, because the
	 * migrated shape can never replace the file: the file is named by the hash of the bytes rc.7 wrote.
	 *
	 * <p>
	 * A tree no generation catalogue can answer records no selection instead of failing the read: snapshots outlive the
	 * generations they ran, and one unresolvable rc.7 category pick must not fail every boot. No selection is the shape
	 * written before the selection became part of the identity, whose applied answer falls back to the stored desire.
	 */
	public static void instanceTree(JsonObject document, PolicyLookup policies) {
		if (document.has("selection") || !hasLegacySelection(document)) return;
		// rc.7 recorded a selection only for the tree that ran a pack; one without a pack records none at all.
		if (!hasActivePack(document)) {
			removeLegacySelection(document);
			return;
		}
		String modpackId = document.get("activeModpackId").getAsString();
		try {
			List<String> categories = values(strings(document, LEGACY_SELECTED_CATEGORIES));
			GroupManifest catalogue = categories.isEmpty() ? null : policies.generation(modpackId, string(document, "contentToken"));
			activePointer(document, catalogue, null);
		} catch (IOException unresolved) {
			LOGGER.warn("The instance tree of {} records no applied selection, its rc.7 selection cannot be resolved: {}", modpackId, unresolved.getMessage());
			removeLegacySelection(document);
		}
	}

	private static boolean activeState(JsonObject document, PolicyLookup policies) throws IOException {
		JsonElement manifestElement = document.get("manifest");
		boolean converted = manifestElement != null && manifestElement.isJsonObject() && Rc7PolicyMigration.policyDocument(manifestElement.getAsJsonObject());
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
		removeLegacySelection(document);
		document.add("selection", selection);
		return true;
	}

	private static boolean hasActivePack(JsonObject document) {
		JsonElement active = document.get("activeModpackId");
		return active != null && active.isJsonPrimitive() && active.getAsJsonPrimitive().isString() && !active.getAsString().isBlank();
	}

	private static boolean hasLegacySelection(JsonObject document) {
		for (String key : LEGACY_SELECTED_GROUPS) if (document.has(key)) return true;
		for (String key : LEGACY_EXCLUDED_GROUPS) if (document.has(key)) return true;
		for (String key : LEGACY_SELECTED_CATEGORIES) if (document.has(key)) return true;
		return false;
	}

	private static void removeLegacySelection(JsonObject document) {
		for (String key : LEGACY_SELECTED_GROUPS) document.remove(key);
		for (String key : LEGACY_EXCLUDED_GROUPS) document.remove(key);
		for (String key : LEGACY_SELECTED_CATEGORIES) document.remove(key);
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
		JsonElement value = document.get(key);
		return value == null || value.isJsonNull() ? null : platform(value, key);
	}

	private static ClientPlatform platform(JsonElement value, String key) {
		if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
			throw new ConfigTools.ConfigParseException("A rc.7 selection has a non-string '" + key + "'");
		String raw = value.getAsString().strip();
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

	private static List<String> strings(JsonObject document, List<String> keys) {
		for (String key : keys) {
			JsonElement element = document.get(key);
			if (element == null || element.isJsonNull()) continue;
			if (!element.isJsonArray()) throw new ConfigTools.ConfigParseException("A rc.7 selection has a non-array '" + key + "'");
			List<String> values = new ArrayList<>();
			for (JsonElement item : element.getAsJsonArray()) {
				if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString())
					throw new ConfigTools.ConfigParseException("A rc.7 selection has a non-string entry in '" + key + "'");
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
