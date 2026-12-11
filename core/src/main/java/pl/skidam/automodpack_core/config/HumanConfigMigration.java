package pl.skidam.automodpack_core.config;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.group.CategoryIds;
import pl.skidam.automodpack_core.modpack.group.LegacyPolicyMigration;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;

/** Imports v4 JSON and rc {@code .conf} configs when the {@code .toml} is missing. */
public final class HumanConfigMigration {
	private static final Logger LOGGER = LogManager.getLogger(HumanConfigMigration.class);
	private static final String DEFAULT_LEGACY_CATEGORY = "General";

	private HumanConfigMigration() {}

	private static final List<String> DROPPED_SERVER = List.of(
			"forceCopyFilesToStandardLocation", "nonModpackFilesToDelete", "updateIpsOnEveryStart",
			"autoExcludeUnnecessaryFiles");
	private static final List<String> DROPPED_CLIENT = List
			.of("selectedModpack", "installedModpacks", "allowRemoteNonModpackDeletions");

	public static ServerConfigJsons.ServerConfigFieldsV3 mapServer(JsonObject json) {
		ServerConfigJsons.ServerConfigFieldsV3 config = new ServerConfigJsons.ServerConfigFieldsV3();
		TomlConfigs.copyLegacyServer(json, config);
		ServerConfigJsons.ServerConfigFieldsV3 mapped = isV4Server(json) ? mapV4Server(json, config)
				: mapV5Server(json, config);
		applyTopLevelExclusion(mapped, json);
		return mapped;
	}

	private static void applyTopLevelExclusion(ServerConfigJsons.ServerConfigFieldsV3 config, JsonObject json) {
		JsonElement element = first(json, "auto-exclude-server-side-mods", "autoExcludeServerSideMods");
		if (element == null) return;
		if (!element.isJsonPrimitive()) {
			throw new ConfigTools.ConfigParseException(
					"auto-exclude-server-side-mods must be a boolean or mode name, got " + element);
		}
		JsonPrimitive primitive = element.getAsJsonPrimitive();
		if (primitive.isBoolean()) {
			config.modpack.autoExcludeServerSideMods = primitive.getAsBoolean() ? ServerSideModExclusion.METADATA
					: ServerSideModExclusion.DISABLED;
		} else {
			config.modpack.autoExcludeServerSideMods = ConfigTools
					.enumConstant(ServerSideModExclusion.class, primitive.getAsString());
		}
	}

	public static ClientConfigJsons.ClientConfigFieldsV3 mapClient(JsonObject json) {
		ClientConfigJsons.ClientConfigFieldsV3 config = new ClientConfigJsons.ClientConfigFieldsV3();
		TomlConfigs.copyLegacyClient(json, config);
		if (json.has("syncLoaderVersion")) {
			config.syncVersions = bool(json, "syncLoaderVersion", config.syncVersions);
		} else if (json.has("sync-loader-version")) {
			config.syncVersions = bool(json, "sync-loader-version", config.syncVersions);
		}
		for (String key : DROPPED_CLIENT) {
			if (json.has(key)) LOGGER.info("Dropping obsolete client config key {}", key);
		}
		return config;
	}

	private static boolean isV4Server(JsonObject json) {
		if (json.has("modpack") && json.get("modpack").isJsonObject()) return false;
		return json.has("modpackName") || json.has("syncedFiles") || json.has("requireAutoModpackOnClient");
	}

	private static ServerConfigJsons.ServerConfigFieldsV3 mapV4Server(
			JsonObject json,
			ServerConfigJsons.ServerConfigFieldsV3 config) {
		String name = string(json.get("modpackName"));
		if (name != null) config.modpack.name = name;
		config.requireAutoModpack = bool(json, "requireAutoModpackOnClient", config.requireAutoModpack);
		String address = string(json.get("addressToSend"));
		if (address != null) config.advertisedEndpointHost = address;
		config.advertisedEndpointPort = integer(json, "portToSend", config.advertisedEndpointPort);
		config.connectionMode = mapV4ConnectionMode(json, config.bindPort);
		ServerConfigJsons.GroupDeclaration main = config.modpack.groups
				.computeIfAbsent("main", ignored -> new ServerConfigJsons.GroupDeclaration());
		main.selection = GroupSelectionMode.REQUIRED;
		List<String> synced = stringList(json.get("syncedFiles"));
		if (synced != null) main.fromServer = stripLeadingSlashes(synced);
		List<String> editable = stringList(json.get("allowEditsInFiles"));
		if (editable != null) config.modpack.editable = stripLeadingSlashes(editable);
		boolean skipJunk = !bool(json, "autoExcludeUnnecessaryFiles", true);
		config.modpack.exclude = skipJunk ? new LinkedHashSet<>()
				: new LinkedHashSet<>(ServerConfigJsons.FACTORY_JUNK_EXCLUDE);
		logDropped(json, DROPPED_SERVER);
		return config;
	}

	private static ModpackConnectionMode mapV4ConnectionMode(JsonObject json, int bindPort) {
		if (!json.has("requireMagicPackets") || !json.get("requireMagicPackets").isJsonPrimitive()) {
			ModpackConnectionMode existing = connectionMode(json);
			return existing == null ? ModpackConnectionMode.HOLEPUNCH : existing;
		}
		boolean requireMagic = bool(json, "requireMagicPackets", false);
		if (!requireMagic && bindPort != -1) return ModpackConnectionMode.HTTP;
		return ModpackConnectionMode.HOLEPUNCH;
	}

	private static ServerConfigJsons.ServerConfigFieldsV3 mapV5Server(
			JsonObject json,
			ServerConfigJsons.ServerConfigFieldsV3 config) {
		if (json.has("syncLoaderVersion") && !json.has("advertiseVersionsToSync")
				&& !json.has("advertise-versions-to-sync")) {
			config.advertiseVersionsToSync = bool(json, "syncLoaderVersion", config.advertiseVersionsToSync);
		}
		if (json.has("modpackName") && (config.modpack.name == null || config.modpack.name.isEmpty())) {
			String leftover = string(json.get("modpackName"));
			if (leftover != null) config.modpack.name = leftover;
		}
		JsonElement modpack = json.get("modpack");
		if (modpack != null && modpack.isJsonObject()) {
			config.modpack = mapModpack(modpack.getAsJsonObject(), config.modpack.name);
		} else {
			// rc groups did not inherit the pack-wide exclude/editable lists.
			config.modpack.exclude = Set.of();
			config.modpack.editable = Set.of();
		}
		ModpackConnectionMode mode = connectionMode(json);
		if (mode != null) config.connectionMode = mode;
		logDropped(json, DROPPED_SERVER);
		return config;
	}

	private static ServerConfigJsons.ModpackFields mapModpack(JsonObject json, String existingName) {
		ServerConfigJsons.ModpackFields fields = new ServerConfigJsons.ModpackFields();
		fields.exclude = Set.of();
		fields.editable = Set.of();
		String name = string(json.get("name"));
		fields.name = name != null ? name : existingName;

		Map<String, Map<String, ServerConfigJsons.GroupDeclaration>> legacyCategories = new LinkedHashMap<>();
		Map<String, ServerConfigJsons.GroupDeclaration> uncategorized = new LinkedHashMap<>();
		for (var entry : json.entrySet()) {
			if (entry.getKey().equals("name") || !entry.getValue().isJsonObject()) continue;
			JsonObject object = entry.getValue().getAsJsonObject();
			if (looksLikeGroup(object)) {
				uncategorized.put(entry.getKey(), mapGroup(object, entry.getKey()));
			} else {
				Map<String, ServerConfigJsons.GroupDeclaration> groups = new LinkedHashMap<>();
				for (var group : object.entrySet()) {
					if (group.getValue().isJsonObject()) {
						groups.put(group.getKey(), mapGroup(group.getValue().getAsJsonObject(), group.getKey()));
					}
				}
				if (!groups.isEmpty()) legacyCategories.put(entry.getKey(), groups);
			}
		}

		boolean hasCustomCategory = legacyCategories.keySet()
				.stream()
				.anyMatch(cat -> !cat.equals(DEFAULT_LEGACY_CATEGORY));
		Set<String> usedCategoryIds = new HashSet<>();
		for (var catEntry : legacyCategories.entrySet()) {
			String rawCategory = catEntry.getKey();
			Map<String, ServerConfigJsons.GroupDeclaration> groups = catEntry.getValue();
			// A category of nothing but REQUIRED groups is flattened away: every one of them is always installed, so the legacy section had no pick to offer and the groups belong under Included automatically.
			boolean flatten = (rawCategory.equals(DEFAULT_LEGACY_CATEGORY) && !hasCustomCategory)
					|| groups.values().stream().noneMatch(g -> g.selection != GroupSelectionMode.REQUIRED);
			String categoryId = "";
			if (!flatten) {
				categoryId = CategoryIds.slugify(rawCategory, usedCategoryIds);
				ModpackJsons.CompleteModpackContentFields.CategoryFields cat = new ModpackJsons.CompleteModpackContentFields.CategoryFields();
				cat.name = rawCategory;
				fields.categories.put(categoryId, cat);
			}
			for (var grpEntry : groups.entrySet()) {
				ServerConfigJsons.GroupDeclaration g = grpEntry.getValue();
				if (!categoryId.isEmpty() && g.selection != GroupSelectionMode.REQUIRED) g.category = categoryId;
				if (fields.groups.containsKey(grpEntry.getKey())) {
					LOGGER.warn(
							"Duplicate group ID '{}' in legacy category '{}'; the later definition wins",
							grpEntry.getKey(), rawCategory);
				}
				fields.groups.put(grpEntry.getKey(), g);
			}
		}
		fields.groups.putAll(uncategorized);

		if (fields.groups.isEmpty()) {
			fields.groups.put("main", new ServerConfigJsons.GroupDeclaration());
		}
		return fields;
	}

	private static boolean looksLikeGroup(JsonObject object) {
		return object.has("from-server") || object.has("fromServer") || object.has("syncedFiles")
				|| object.has("exclude") || object.has("excludedFiles") || object.has("editable")
				|| object.has("allowEditsInFiles") || object.has("displayName") || object.has("display-name")
				|| object.has("required") || object.has("defaultSelected") || object.has("default-selected")
				|| object.has("selection") || object.has("breaksWith") || object.has("breaks-with")
				|| object.has("requires") || object.has("compatiblePlatforms") || object.has("compatible-platforms")
				|| object.has("description") || object.has("auto-exclude-server-side-mods")
				|| object.has("autoExcludeServerSideMods");
	}

	private static ServerConfigJsons.GroupDeclaration mapGroup(JsonObject json, String groupId) {
		ServerConfigJsons.GroupDeclaration group = new ServerConfigJsons.GroupDeclaration();
		String displayName = string(first(json, "displayName", "display-name", "name"));
		if (displayName != null) group.name = displayName;
		String description = string(json.get("description"));
		if (description != null) group.description = description;
		if (json.has("selection")) {
			group.selection = enumValue(json.get("selection"), GroupSelectionMode.class, "Group selection");
		} else if (json.has("required") || json.has("defaultSelected") || json.has("default-selected")) {
			group.selection = LegacyPolicyMigration.fromLegacyPair(json, "Group '" + groupId + "'");
		}
		JsonElement exclusion = first(json, "auto-exclude-server-side-mods", "autoExcludeServerSideMods");
		if (exclusion != null) {
			group.autoExcludeServerSideMods = enumValue(
					exclusion, ServerSideModExclusion.class, "auto-exclude-server-side-mods");
		}
		List<String> conflicts = stringList(first(json, "breaksWith", "breaks-with"));
		if (conflicts != null) group.conflicts = new LinkedHashSet<>(conflicts);
		List<String> requires = stringList(json.get("requires"));
		if (requires != null) group.requires = new LinkedHashSet<>(requires);
		List<String> platforms = stringList(first(json, "compatiblePlatforms", "compatible-platforms"));
		if (platforms != null) group.compatiblePlatforms = new LinkedHashSet<>(platforms);
		List<String> fromServer = stringList(first(json, "from-server", "fromServer", "syncedFiles"));
		if (fromServer != null) group.fromServer = stripLeadingSlashes(fromServer);
		List<String> exclude = stringList(first(json, "exclude", "excludedFiles"));
		if (exclude != null) group.exclude = stripLeadingSlashes(exclude);
		List<String> editable = stringList(first(json, "editable", "allowEditsInFiles"));
		if (editable != null) group.editable = stripLeadingSlashes(editable);
		return group;
	}

	/** The value must be a string naming a mode - Gson would otherwise hand a null or an object to a raw runtime exception instead of the parse failure. */
	private static <E extends Enum<E>> E enumValue(JsonElement element, Class<E> type, String what) {
		if (!element.isJsonPrimitive()) {
			throw new ConfigTools.ConfigParseException(what + " must be a string value, got " + element);
		}
		return ConfigTools.enumConstant(type, element.getAsString());
	}

	private static boolean bool(JsonObject json, String key, boolean fallback) throws ConfigTools.ConfigParseException {
		JsonElement element = json.get(key);
		if (element == null || element.isJsonNull()) return fallback;
		if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isBoolean()) return element.getAsBoolean();
		throw new ConfigTools.ConfigParseException(key + " must be a boolean, got " + element);
	}

	private static int integer(JsonObject json, String key, int fallback) throws ConfigTools.ConfigParseException {
		JsonElement element = json.get(key);
		if (element == null || element.isJsonNull()) return fallback;
		if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()) return element.getAsInt();
		throw new ConfigTools.ConfigParseException(key + " must be an integer, got " + element);
	}

	private static Set<String> stripLeadingSlashes(List<String> rules) {
		LinkedHashSet<String> out = new LinkedHashSet<>();
		for (String rule : rules) {
			if (rule == null) continue;
			boolean negated = rule.startsWith("!");
			String body = negated ? rule.substring(1) : rule;
			while (body.startsWith("/")) body = body.substring(1);
			out.add((negated ? "!" : "") + body);
		}
		return out;
	}

	private static ModpackConnectionMode connectionMode(JsonObject json) {
		JsonElement element = first(json, "connectionMode", "connection-mode");
		if (element == null || !element.isJsonPrimitive()) return null;
		String raw = element.getAsString();
		if ("DIRECT".equals(raw)) return ModpackConnectionMode.HTTP;
		return ConfigTools.enumConstant(ModpackConnectionMode.class, raw);
	}

	private static JsonElement first(JsonObject json, String... names) {
		for (String name : names) {
			if (json.has(name)) return json.get(name);
		}
		return null;
	}

	private static String string(JsonElement element) {
		return element != null && element.isJsonPrimitive() ? element.getAsString() : null;
	}

	private static List<String> stringList(JsonElement element) {
		if (element == null || !element.isJsonArray()) return null;
		List<String> out = new ArrayList<>();
		for (JsonElement item : element.getAsJsonArray()) {
			if (item.isJsonPrimitive() && item.getAsJsonPrimitive().isString()) out.add(item.getAsString());
		}
		return out;
	}

	private static void logDropped(JsonObject json, List<String> keys) {
		for (String key : keys) {
			if (json.has(key)) LOGGER.info("Dropping obsolete server config key {}", key);
		}
	}
}
