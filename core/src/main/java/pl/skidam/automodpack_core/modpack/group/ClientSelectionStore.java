package pl.skidam.automodpack_core.modpack.group;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.SelectionJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;

/**
 * The persisted per-modpack group selection: the player's sparse override ({@code enabled}/{@code disabled}/{@code platform}),
 * written at every consent moment.
 */
public final class ClientSelectionStore {
	private static final Logger LOGGER = LogManager.getLogger(ClientSelectionStore.class);
	/** v5.0.0-rc.7 wrote {@code requestedGroups}/{@code excludedGroups}/{@code requestedCategories}; the picker now stores the same intent sparsely. */
	private static final int LEGACY_FILE_VERSION = 1;
	private final Path path;

	public ClientSelectionStore(Path path) {
		this.path = Objects.requireNonNull(path);
	}

	public Optional<SelectionIntent> get(String modpackId) {
		ModpackId.requireValid(modpackId);
		SelectionJsons.ClientSelectionStoreFields fields = read();
		SelectionJsons.SelectionFields selection = fields.selections.get(modpackId);
		return selection == null ? Optional.empty() : Optional.of(selection.toIntent());
	}

	/** Records the desire verbatim: the store is the player's declared choice, and the last consent wins. */
	public void put(String modpackId, SelectionIntent target) throws IOException {
		ModpackId.requireValid(modpackId);
		Objects.requireNonNull(target);
		SelectionJsons.ClientSelectionStoreFields fields = read();
		fields.selections.put(modpackId, SelectionJsons.SelectionFields.from(target));
		fields.selections = new LinkedHashMap<>(new TreeMap<>(fields.selections));
		ConfigTools.writeAtomic(path, fields);
	}

	/** Clears the desire: the player asked for the pack to go. */
	public void remove(String modpackId) throws IOException {
		ModpackId.requireValid(modpackId);
		SelectionJsons.ClientSelectionStoreFields fields = read();
		if (fields.selections.remove(modpackId) == null) return;
		fields.selections = new LinkedHashMap<>(new TreeMap<>(fields.selections));
		ConfigTools.writeAtomic(path, fields);
	}

	private SelectionJsons.ClientSelectionStoreFields read() {
		try {
			Optional<SelectionJsons.ClientSelectionStoreFields> migrated = migrateLegacyV1();
			if (migrated.isPresent()) return migrated.get();
			SelectionJsons.ClientSelectionStoreFields fields = ConfigTools.readState(path, SelectionJsons.ClientSelectionStoreFields.class, "Client group selection", ClientSelectionStore::validated)
					.orElseGet(SelectionJsons.ClientSelectionStoreFields::new);
			if (fields.selections == null) fields.selections = new LinkedHashMap<>();
			return fields;
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to read configuration " + path.toAbsolutePath().normalize(), e);
		}
	}

	/** Rewrites a rc.7 document in place; anything unreadable falls through to {@link ConfigTools#readState} so the corrupt-aside path owns it. */
	private Optional<SelectionJsons.ClientSelectionStoreFields> migrateLegacyV1() throws IOException {
		if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
		JsonElement document;
		try {
			document = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8));
		} catch (RuntimeException corrupt) {
			return Optional.empty();
		}
		if (!document.isJsonObject()) return Optional.empty();
		JsonObject object = document.getAsJsonObject();
		JsonElement version = object.get("DO_NOT_CHANGE_IT");
		if (version == null || !version.isJsonPrimitive() || !version.getAsJsonPrimitive().isNumber() || version.getAsInt() != LEGACY_FILE_VERSION) return Optional.empty();

		SelectionJsons.ClientSelectionStoreFields migrated;
		try {
			migrated = validated(migrateV1(object));
		} catch (RuntimeException invalid) {
			return Optional.empty();
		}
		try {
			ConfigTools.writeAtomic(path, migrated);
		} catch (IOException readOnly) {
			LOGGER.warn("Migrated client group selection in memory but could not rewrite {}: {}", path, readOnly.getMessage());
		}
		return Optional.of(migrated);
	}

	private static SelectionJsons.ClientSelectionStoreFields migrateV1(JsonObject document) {
		SelectionJsons.ClientSelectionStoreFields fields = new SelectionJsons.ClientSelectionStoreFields();
		JsonElement selections = document.get("selections");
		if (selections == null || selections.isJsonNull()) return fields;
		if (!selections.isJsonObject()) throw new IllegalArgumentException("Legacy client group selection 'selections' must be an object");
		for (var entry : selections.getAsJsonObject().entrySet()) {
			String modpackId = ModpackId.requireValid(entry.getKey());
			JsonElement value = entry.getValue();
			if (!value.isJsonObject()) throw new IllegalArgumentException("Legacy client group selection for " + modpackId + " must be an object");
			JsonObject legacy = value.getAsJsonObject();
			List<String> enabled = sortedDistinct(strings(legacy, "requestedGroups", modpackId));
			List<String> disabled = new ArrayList<>(sortedDistinct(strings(legacy, "excludedGroups", modpackId)));
			disabled.removeAll(enabled);
			List<String> categories = strings(legacy, "requestedCategories", modpackId);
			if (!categories.isEmpty()) LOGGER.info("Dropping legacy category subscriptions {} for modpack {}; categories are now chosen through their groups", categories, modpackId);
			fields.selections.put(modpackId, new SelectionJsons.SelectionFields(enabled, disabled, platform(legacy, modpackId)));
		}
		return fields;
	}

	private static String platform(JsonObject legacy, String modpackId) {
		JsonElement platform = legacy.get("platform");
		if (platform == null || platform.isJsonNull()) return null;
		if (!platform.isJsonPrimitive() || !platform.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Legacy client group selection for " + modpackId + " has a non-string 'platform'");
		String raw = platform.getAsString().strip();
		return raw.isEmpty() ? null : ClientPlatform.parse(raw).id();
	}

	private static List<String> strings(JsonObject legacy, String key, String modpackId) {
		JsonElement element = legacy.get(key);
		if (element == null || element.isJsonNull()) return List.of();
		if (!element.isJsonArray()) throw new IllegalArgumentException("Legacy client group selection for " + modpackId + " has a non-array '" + key + "'");
		List<String> values = new ArrayList<>();
		for (JsonElement item : element.getAsJsonArray()) if (item.isJsonPrimitive() && item.getAsJsonPrimitive().isString()) values.add(item.getAsString());
		return values;
	}

	private static List<String> sortedDistinct(List<String> values) {
		return values.stream().filter(value -> !value.isBlank()).distinct().sorted().toList();
	}

	/** The document's completeness contract: unusable content is set aside as evidence and reads as no selection. */
	private static SelectionJsons.ClientSelectionStoreFields validated(SelectionJsons.ClientSelectionStoreFields fields) {
		if (fields.DO_NOT_CHANGE_IT != 2) throw new IllegalArgumentException("Client group selection file version " + fields.DO_NOT_CHANGE_IT + " is not supported");
		if (fields.selections == null) fields.selections = new LinkedHashMap<>();
		for (var entry : fields.selections.entrySet()) {
			ModpackId.requireValid(entry.getKey());
			SelectionJsons.SelectionFields value = entry.getValue();
			if (value == null || value.enabled == null || value.disabled == null)
				throw new IllegalArgumentException("Selection entry for " + entry.getKey() + " is incomplete");
			value.toIntent();
		}
		return fields;
	}
}
