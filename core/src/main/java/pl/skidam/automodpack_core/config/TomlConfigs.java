package pl.skidam.automodpack_core.config;

import static pl.skidam.automodpack_core.storage.StoragePaths.V4_CLIENT_CONFIG_ALT_FILE;
import static pl.skidam.automodpack_core.storage.StoragePaths.V4_CLIENT_CONFIG_FILE;
import static pl.skidam.automodpack_core.storage.StoragePaths.V4_SERVER_CONFIG_ALT_FILE;
import static pl.skidam.automodpack_core.storage.StoragePaths.V4_SERVER_CONFIG_FILE;
import static pl.skidam.automodpack_core.storage.StoragePaths.V5_RC_CLIENT_CONFIG_FILE;
import static pl.skidam.automodpack_core.storage.StoragePaths.V5_RC_SERVER_CONFIG_FILE;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.ObjIntConsumer;
import java.util.function.ObjLongConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.function.ToLongFunction;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.config.ModpackJsons.CompleteModpackContentFields.CategoryFields;
import pl.skidam.automodpack_core.config.ServerConfigJsons.GroupDeclaration;
import pl.skidam.automodpack_core.config.ServerConfigJsons.ModpackFields;
import pl.skidam.automodpack_core.config.ServerConfigJsons.ServerConfigFieldsV3;
import pl.skidam.automodpack_core.modpack.group.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.OsPaths;
import pl.skidam.tomledit.ConfigPath;
import pl.skidam.tomledit.Document;
import pl.skidam.tomledit.ParseError;
import pl.skidam.tomledit.ParseResult;
import pl.skidam.tomledit.ReconcilePolicy;
import pl.skidam.tomledit.TableReader;
import pl.skidam.tomledit.TomlEdit;
import pl.skidam.tomledit.TomlException;
import pl.skidam.tomledit.TomlSchema;
import pl.skidam.tomledit.TomlValue;

/**
 * The {@code toml-edit}-backed store for human-editable configs ({@code server.toml} and {@code client.toml}).
 *
 * <p>
 * Legacy predecessors ({@code server.conf}/{@code client.conf} from v5-rc, or v4 JSON files) are
 * migrated once on load into a fresh canonical {@code .toml} and renamed to {@code .backup}; after
 * that only {@code .toml} is read. Saves reconcile the existing document in place with
 * {@link ReconcilePolicy#SYNC} so user comments, blank lines, layout, and line endings survive.
 */
public final class TomlConfigs {
	private static final Logger LOGGER = LogManager.getLogger(TomlConfigs.class);
	private static final String BANNER = "AutoModpack configuration. Docs: https://moddedmc.wiki/en/project/automodpack/docs";

	private record Row<C>(String section, String key, TomlValue defaultValue, String comment, BiConsumer<C, TableReader> read, BiFunction<C, TomlValue.Table, TomlValue> write) {}

	private static final List<Row<ServerConfigFieldsV3>> SERVER_FIELDS = List.of(
			boolField(null, "modpack-host", true, null, (c, v) -> c.modpackHost = v, c -> c.modpackHost),
			boolField(null, "generate-modpack-on-start", true, null, (c, v) -> c.generateModpackOnStart = v, c -> c.generateModpackOnStart),
			boolField(null, "require-modpack", true, null, (c, v) -> c.requireModpack = v, c -> c.requireModpack),
			boolField(null, "self-updater", false, null, (c, v) -> c.selfUpdater = v, c -> c.selfUpdater),
			setField(null, "accepted-loaders", Set.of(), "extra loaders allowed to join; this server's loader is always accepted", (c, v) -> c.acceptedLoaders = v, c -> c.acceptedLoaders),
			boolField(null, "advertise-versions-to-sync", true, "tell clients the pack Minecraft and loader versions", (c, v) -> c.advertiseVersionsToSync = v, c -> c.advertiseVersionsToSync),
			new Row<>("modpack", null, null,
					"host-modpack/<id>/ is included in full. from-server pulls extra files from the server root. exclude and editable apply to every group; groups can extend or negate (!) them.", null, null),
			strField("modpack", "name", "", null, (c, v) -> c.modpack.name = v, c -> c.modpack.name),
			enumField("modpack", "auto-exclude-server-side-mods", ServerSideModExclusion.METADATA,
					"DISABLED ships every jar. METADATA and PLATFORMS drop dedicated-server jars on a best-effort basis.", (c, v) -> c.modpack.autoExcludeServerSideMods = v,
					c -> c.modpack.autoExcludeServerSideMods),
			setField("modpack", "exclude", ServerConfigJsons.FACTORY_EXCLUDE, null, (c, v) -> c.modpack.exclude = v, c -> c.modpack.exclude),
			setField("modpack", "editable", ServerConfigJsons.FACTORY_EDITABLE, null, (c, v) -> c.modpack.editable = v, c -> c.modpack.editable),
			new Row<>(null, "categories", null, null,
					(c, r) -> r.tableMap("categories").ifPresent(map -> map.forEach((id, reader) -> c.modpack.categories.put(id, readCategory(reader)))),
					(c, existing) -> mapToTable("categories", c.modpack.categories, existing, TomlConfigs::categoryToTable)),
			new Row<>("groups", null, null, "Each group maps 1:1 to host-modpack/<id>/. selection: REQUIRED, RECOMMENDED, OPTIONAL, AUTOMATIC.", null, null),
			new Row<>(null, "groups", null, null, (c, r) -> r.tableMap("groups").ifPresent(map -> map.forEach((id, reader) -> c.modpack.groups.put(id, readGroup(reader)))),
					(c, existing) -> mapToTable("groups", c.modpack.groups, existing, TomlConfigs::groupToTable)),
			enumField("network", "connection-mode", ModpackConnectionMode.HOLEPUNCH, "HOLEPUNCH uses the Minecraft port. MAGIC can share it or use bind-port. HTTP uses bind-port.",
					(c, v) -> c.connectionMode = v, c -> c.connectionMode),
			strField("network", "bind-address", "", null, (c, v) -> c.bindAddress = v, c -> c.bindAddress),
			intField("network", "bind-port", -1, null, (c, v) -> c.bindPort = v, c -> c.bindPort),
			strField("network", "advertised-host", "", null, (c, v) -> c.advertisedEndpointHost = v, c -> c.advertisedEndpointHost),
			intField("network", "advertised-port", -1, null, (c, v) -> c.advertisedEndpointPort = v, c -> c.advertisedEndpointPort),
			boolField("network", "disable-internal-tls", false, null, (c, v) -> c.disableInternalTLS = v, c -> c.disableInternalTLS),
			boolField("network", "accept-proxy-protocol", false, null, (c, v) -> c.acceptProxyProtocol = v, c -> c.acceptProxyProtocol),
			intField("network", "bandwidth-limit", 0, null, (c, v) -> c.bandwidthLimit = v, c -> c.bandwidthLimit),
			boolField("secrets", "validate", true, "require a login-issued download secret", (c, v) -> c.validateSecrets = v, c -> c.validateSecrets),
			longField("secrets", "lifetime-hours", 336, null, (c, v) -> c.secretLifetime = v, c -> c.secretLifetime),
			boolField("nag", "enabled", true, null, (c, v) -> c.nagUnModdedClients = v, c -> c.nagUnModdedClients),
			strField("nag", "message", "Install the AutoModpack mod to get this server's modpack!", null, (c, v) -> c.nagMessage = v, c -> c.nagMessage),
			strField("nag", "clickable-message", "Click here to get the AutoModpack!", null, (c, v) -> c.nagClickableMessage = v, c -> c.nagClickableMessage),
			strField("nag", "clickable-link", "https://modrinth.com/project/automodpack", null, (c, v) -> c.nagClickableLink = v, c -> c.nagClickableLink),
			strField("export-http", "directory", "", null, (c, v) -> c.exportHttpDirectory = v, c -> c.exportHttpDirectory),
			boolField("export-http", "include-all", false, null, (c, v) -> c.exportHttpIncludeAll = v, c -> c.exportHttpIncludeAll));

	private static final List<Row<ClientConfigFieldsV3>> CLIENT_FIELDS = List.of(
			boolField(null, "update-selected-modpack-on-launch", true, "fetch and apply the pack during launch", (c, v) -> c.updateSelectedModpackOnLaunch = v, c -> c.updateSelectedModpackOnLaunch),
			boolField(null, "self-updater", false, null, (c, v) -> c.selfUpdater = v, c -> c.selfUpdater),
			boolField(null, "sync-automodpack-version", true, null, (c, v) -> c.syncAutoModpackVersion = v, c -> c.syncAutoModpackVersion),
			boolField(null, "sync-versions", true, null, (c, v) -> c.syncVersions = v, c -> c.syncVersions),
			boolField(null, "play-music", true, null, (c, v) -> c.playMusic = v, c -> c.playMusic),
			boolField(null, "show-modpack-settings-button", true, null, (c, v) -> c.showModpackSettingsButton = v, c -> c.showModpackSettingsButton),
			boolField(null, "auto-prune-storage", true, "automatically prune old timeline snapshots and unreachable cached files", (c, v) -> c.autoPruneStorage = v, c -> c.autoPruneStorage),
			new Row<>(null, "auto-prune-days", TomlValue.integer(30), "days to keep timeline snapshots before auto-pruning (always keeps at least 10)",
					(c, r) -> c.autoPruneDays = Math.max(0, r.intVal("auto-prune-days", c.autoPruneDays)), (c, existing) -> TomlValue.integer(Math.max(0, c.autoPruneDays))),
			listField(null, "pinned-mod-ids", List.of(), "mod ids that keep loading from this instance's own mods folder", (c, v) -> c.pinnedModIds = v, c -> c.pinnedModIds));

	private static final TomlSchema SERVER_SCHEMA = schema(SERVER_FIELDS);
	private static final TomlSchema CLIENT_SCHEMA = schema(CLIENT_FIELDS);

	private TomlConfigs() {}

	/**
	 * Reads one human config; empty when neither it nor a legacy predecessor exists,
	 * {@link ConfigTools.ConfigParseException} with position when corrupt. Reading a canonical
	 * {@code .toml} never writes; only one-shot legacy migrations ({@code .conf} or {@code .json}) write.
	 */
	public static <T> Optional<T> read(Path path, Class<T> type) {
		if (Files.isRegularFile(path)) return Optional.of(readToml(path, type));
		Path confSource = legacyConfSource(path);
		if (confSource != null) return Optional.of(migrateLegacyConf(path, confSource, type));
		Path jsonSource = firstJsonSource(path);
		if (jsonSource != null) return Optional.of(migrateJson(path, jsonSource, type));
		return Optional.empty();
	}

	/** Reads a human config, generating it when missing. */
	public static <T> T readOrCreate(Path path, Class<T> type, Supplier<T> defaults) {
		Optional<T> existing = read(path, type);
		if (existing.isPresent()) return existing.get();
		T value = defaults.get();
		writeFresh(path, value, type);
		return value;
	}

	/**
	 * Saves by reconciliation: the current document is reconciled with {@code model} using
	 * {@link ReconcilePolicy#SYNC}, missing declared fields are materialized with their defaults and
	 * comments, and the result is written atomically. A corrupt existing file fails loudly.
	 */
	public static <T> void save(Path path, T model, Class<T> type, Supplier<T> defaults) throws IOException {
		byte[] bytes = prepareSaveBytes(path, model, type);
		OsPaths.requirePublishableConfig(path);
		DurableFiles.writeAtomic(path, bytes);
	}

	/** Appends new {@code [groups.<id>]} tables, leaving existing entries and comments untouched. */
	public static void insertImportedGroups(Path path, Map<String, GroupDeclaration> imported) throws IOException {
		if (imported == null || imported.isEmpty()) return;
		byte[] bytes;
		if (Files.isRegularFile(path)) {
			Document document = parseExistingForEdit(path);
			try {
				document.atomic(d -> {
					for (var entry : imported.entrySet()) {
						if (entry.getValue() == null) continue;
						d.ensure(ConfigPath.of("groups", entry.getKey()), groupToTable(entry.getValue(), null), null);
					}
				});
			} catch (TomlException e) {
				throw new ConfigTools.ConfigParseException("Cannot update " + path.getFileName() + ": " + e.getMessage(), e);
			}
			bytes = document.text();
		} else {
			ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
			config.modpack.groups.putAll(imported);
			bytes = canonicalBytes(config, ServerConfigFieldsV3.class);
		}
		OsPaths.requirePublishableConfig(path);
		DurableFiles.writeAtomic(path, bytes);
	}

	private static Document parseExistingForEdit(Path path) throws IOException {
		byte[] bytes = Files.readAllBytes(path);
		ParseResult result = TomlEdit.parse(bytes);
		if (!result.isOk()) {
			ParseError error = result.error();
			throw new ConfigTools.ConfigParseException("Cannot save " + path.getFileName() + ": the file is corrupt at line " + error.line() + ":"
					+ error.column() + " (" + error.kind() + "): " + error.message() + "; fix or remove the file and retry");
		}
		return result.document();
	}

	private static <T> byte[] prepareSaveBytes(Path path, T model, Class<T> type) throws IOException {
		if (!Files.isRegularFile(path)) {
			return canonicalBytes(model, type);
		}
		Document document = parseExistingForEdit(path);
		try {
			if (type == ServerConfigFieldsV3.class) {
				ServerConfigFieldsV3 server = (ServerConfigFieldsV3) model;
				SERVER_SCHEMA.apply(document, serverToTable(server, document.tree()), ReconcilePolicy.SYNC);
			} else if (type == ClientConfigFieldsV3.class) {
				ClientConfigFieldsV3 client = (ClientConfigFieldsV3) model;
				CLIENT_SCHEMA.apply(document, clientToTable(client), ReconcilePolicy.SYNC);
			} else {
				throw new ConfigTools.ConfigException("Unsupported TOML config type: " + type.getSimpleName());
			}
		} catch (TomlException e) {
			throw new ConfigTools.ConfigParseException("Cannot save " + path.getFileName() + ": " + e.getMessage(), e);
		}
		return document.text();
	}

	// ------------------------------------------------------------------ TOML read / write

	@SuppressWarnings("unchecked")
	private static <T> T readToml(Path path, Class<T> type) {
		byte[] bytes;
		try {
			bytes = Files.readAllBytes(path);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to read configuration " + path.toAbsolutePath().normalize(), e);
		}
		Document document = parseDocument(path, bytes);
		try {
			if (type == ServerConfigFieldsV3.class) return (T) readServerTable(document.reader(), path);
			if (type == ClientConfigFieldsV3.class) return (T) readClientTable(document.reader(), path);
			throw new ConfigTools.ConfigException("Unsupported TOML config type: " + type.getSimpleName());
		} catch (TomlException e) {
			throw new ConfigTools.ConfigParseException("Invalid configuration " + path.getFileName() + ": " + e.getMessage(), e);
		}
	}

	private static ServerConfigFieldsV3 readServerTable(TableReader root, Path path) {
		ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
		// The document is authoritative: a table it does not declare stays at the field defaults, and groups it does not declare do not exist.
		config.modpack = new ModpackFields();
		readFields(config, root, SERVER_FIELDS);
		warnUnknownKeys(root, path);
		return config;
	}

	private static CategoryFields readCategory(TableReader r) {
		CategoryFields c = new CategoryFields();
		c.name = r.string("name", c.name);
		c.description = r.string("description", c.description);
		c.pick = r.enumVal("pick", CategoryPickMode.class, c.pick);
		return c;
	}

	private static GroupDeclaration readGroup(TableReader r) {
		GroupDeclaration g = new GroupDeclaration();
		g.name = r.string("name", g.name);
		g.description = r.string("description", g.description);
		g.category = r.string("category", g.category);
		g.selection = r.enumVal("selection", GroupSelectionMode.class, g.selection);
		g.autoExcludeServerSideMods = r.enumVal("auto-exclude-server-side-mods", ServerSideModExclusion.class).orElse(null);
		g.requires = r.stringSet("requires", g.requires);
		g.conflicts = r.stringSet("conflicts", g.conflicts);
		g.compatiblePlatforms = r.stringSet("compatible-platforms", g.compatiblePlatforms);
		g.fromServer = r.stringSet("from-server", g.fromServer);
		g.exclude = r.stringSet("exclude", g.exclude);
		g.editable = r.stringSet("editable", g.editable);
		return g;
	}

	private static ClientConfigFieldsV3 readClientTable(TableReader root, Path path) {
		ClientConfigFieldsV3 config = new ClientConfigFieldsV3();
		readFields(config, root, CLIENT_FIELDS);
		warnUnknownKeys(root, path);
		return config;
	}

	private static void warnUnknownKeys(TableReader root, Path path) {
		List<ConfigPath> unknown = root.unknownKeys();
		if (unknown.isEmpty()) return;
		List<String> names = new ArrayList<>(unknown.size());
		for (ConfigPath p : unknown) names.add(p.toString());
		LOGGER.warn("{}: unknown keys ignored: {}", path.getFileName(), String.join(", ", names));
	}

	private static <C> Row<C> boolField(String section, String key, boolean defaultValue, String comment, BiConsumer<C, Boolean> setter, Predicate<C> getter) {
		return new Row<>(section, key, TomlValue.bool(defaultValue), comment, (c, r) -> setter.accept(c, r.bool(key, getter.test(c))), (c, existing) -> TomlValue.bool(getter.test(c)));
	}

	private static <C> Row<C> intField(String section, String key, int defaultValue, String comment, ObjIntConsumer<C> setter, ToIntFunction<C> getter) {
		return new Row<>(section, key, TomlValue.integer(defaultValue), comment, (c, r) -> setter.accept(c, r.intVal(key, getter.applyAsInt(c))), (c, existing) -> TomlValue.integer(getter.applyAsInt(c)));
	}

	private static <C> Row<C> longField(String section, String key, long defaultValue, String comment, ObjLongConsumer<C> setter, ToLongFunction<C> getter) {
		return new Row<>(section, key, TomlValue.integer(defaultValue), comment, (c, r) -> setter.accept(c, r.longVal(key, getter.applyAsLong(c))), (c, existing) -> TomlValue.integer(getter.applyAsLong(c)));
	}

	private static <C> Row<C> strField(String section, String key, String defaultValue, String comment, BiConsumer<C, String> setter, Function<C, String> getter) {
		return new Row<>(section, key, TomlValue.str(defaultValue), comment, (c, r) -> setter.accept(c, r.string(key, getter.apply(c))), (c, existing) -> TomlValue.str(nonNull(getter.apply(c))));
	}

	private static <C, E extends Enum<E>> Row<C> enumField(String section, String key, E defaultValue, String comment, BiConsumer<C, E> setter, Function<C, E> getter) {
		Class<E> type = defaultValue.getDeclaringClass();
		return new Row<>(section, key, TomlValue.str(defaultValue.name()), comment, (c, r) -> setter.accept(c, r.enumVal(key, type, getter.apply(c))),
				(c, existing) -> TomlValue.str(Objects.requireNonNullElse(getter.apply(c), defaultValue).name()));
	}

	private static <C> Row<C> setField(String section, String key, Collection<String> defaultValue, String comment, BiConsumer<C, Set<String>> setter, Function<C, Set<String>> getter) {
		Set<String> defaults = new LinkedHashSet<>(defaultValue);
		return new Row<>(section, key, stringArray(defaultValue), comment, (c, r) -> setter.accept(c, r.stringSet(key, defaults)), (c, existing) -> stringArray(getter.apply(c)));
	}

	private static <C> Row<C> listField(String section, String key, List<String> defaultValue, String comment, BiConsumer<C, List<String>> setter, Function<C, List<String>> getter) {
		return new Row<>(section, key, stringArray(defaultValue), comment, (c, r) -> setter.accept(c, r.stringList(key, defaultValue)), (c, existing) -> stringArray(getter.apply(c)));
	}

	private static TomlSchema schema(List<? extends Row<?>> rows) {
		TomlSchema.Builder builder = TomlSchema.builder().banner(BANNER);
		for (Row<?> row : rows) {
			if (row.key() == null) {
				builder.comment(ConfigPath.of(row.section()), row.comment());
				continue;
			}
			ConfigPath path = row.section() == null ? ConfigPath.of(row.key()) : ConfigPath.of(row.section(), row.key());
			if (row.defaultValue() == null) builder.dynamicTable(path);
			else builder.field(path, row.defaultValue(), row.comment());
		}
		return builder.build();
	}

	private static <C> void readFields(C config, TableReader root, List<Row<C>> rows) {
		Map<String, TableReader> sections = new HashMap<>();
		for (Row<C> row : rows) {
			if (row.read() == null) continue;
			TableReader reader = row.section() == null ? root : sections.computeIfAbsent(row.section(), root::tableOrEmpty);
			row.read().accept(config, reader);
		}
	}

	private static <C> TomlValue.Table writeFields(C config, TomlValue.Table existingTree, List<Row<C>> rows) {
		TomlValue.Table root = TomlValue.table();
		Map<String, TomlValue.Table> sections = new HashMap<>();
		for (Row<C> row : rows) {
			if (row.write() == null) continue;
			TomlValue value = row.write().apply(config, existingTree);
			if (value == null) continue;
			if (row.section() == null) root.put(row.key(), value);
			else sections.computeIfAbsent(row.section(), section -> {
				TomlValue.Table table = TomlValue.table();
				root.put(section, table);
				return table;
			}).put(row.key(), value);
		}
		return root;
	}

	private static TomlValue.Table serverToTable(ServerConfigFieldsV3 c, TomlValue.Table existingTree) {
		if (c.modpack == null) c.modpack = new ModpackFields();
		return writeFields(c, existingTree, SERVER_FIELDS);
	}

	private static <T> TomlValue.Table mapToTable(String key, Map<String, T> values, TomlValue.Table existingTree, BiFunction<T, TomlValue.Table, TomlValue.Table> toTable) {
		if (values == null || values.isEmpty()) return null;
		TomlValue.Table existing = childTable(existingTree, key);
		TomlValue.Table table = TomlValue.table();
		for (var entry : values.entrySet()) {
			if (entry.getValue() == null) continue;
			table.put(entry.getKey(), toTable.apply(entry.getValue(), childTable(existing, entry.getKey())));
		}
		return table.members().isEmpty() && existing == null ? null : table;
	}

	private static TomlValue.Table categoryToTable(CategoryFields cat, TomlValue.Table existing) {
		TomlValue.Table t = TomlValue.table();
		CategoryPickMode pick = cat.pick != null ? cat.pick : CategoryPickMode.ANY;
		if (hasKey(existing, "name") || !nonNull(cat.name).isEmpty()) t.put("name", TomlValue.str(nonNull(cat.name)));
		if (hasKey(existing, "description") || !nonNull(cat.description).isEmpty()) t.put("description", TomlValue.str(nonNull(cat.description)));
		if (hasKey(existing, "pick") || pick != CategoryPickMode.ANY || t.members().isEmpty()) t.put("pick", TomlValue.str(pick.name()));
		return t;
	}

	private static TomlValue.Table groupToTable(GroupDeclaration g, TomlValue.Table existing) {
		TomlValue.Table t = TomlValue.table();
		GroupSelectionMode selection = g.selection != null ? g.selection : GroupSelectionMode.OPTIONAL;
		if (hasKey(existing, "name") || !nonNull(g.name).isEmpty()) t.put("name", TomlValue.str(nonNull(g.name)));
		if (hasKey(existing, "description") || !nonNull(g.description).isEmpty()) t.put("description", TomlValue.str(nonNull(g.description)));
		if (hasKey(existing, "category") || !nonNull(g.category).isEmpty()) t.put("category", TomlValue.str(nonNull(g.category)));
		if (g.autoExcludeServerSideMods != null) t.put("auto-exclude-server-side-mods", TomlValue.str(g.autoExcludeServerSideMods.name()));
		if (hasKey(existing, "requires") || !isEmpty(g.requires)) t.put("requires", stringArray(g.requires));
		if (hasKey(existing, "conflicts") || !isEmpty(g.conflicts)) t.put("conflicts", stringArray(g.conflicts));
		if (hasKey(existing, "compatible-platforms") || !isEmpty(g.compatiblePlatforms)) t.put("compatible-platforms", stringArray(g.compatiblePlatforms));
		if (hasKey(existing, "from-server") || !isEmpty(g.fromServer)) t.put("from-server", stringArray(g.fromServer));
		if (hasKey(existing, "exclude") || !isEmpty(g.exclude)) t.put("exclude", stringArray(g.exclude));
		if (hasKey(existing, "editable") || !isEmpty(g.editable)) t.put("editable", stringArray(g.editable));
		if (hasKey(existing, "selection") || selection != GroupSelectionMode.OPTIONAL || t.members().isEmpty()) t.put("selection", TomlValue.str(selection.name()));
		return t;
	}

	private static TomlValue.Table childTable(TomlValue.Table parent, String key) {
		if (parent == null) return null;
		return parent.get(key) instanceof TomlValue.Table child ? child : null;
	}

	private static boolean hasKey(TomlValue.Table table, String key) {
		return table != null && table.get(key) != null;
	}

	private static boolean isEmpty(Collection<String> values) {
		return values == null || values.isEmpty();
	}

	private static TomlValue.Table clientToTable(ClientConfigFieldsV3 c) {
		return writeFields(c, null, CLIENT_FIELDS);
	}

	private static TomlValue.Array stringArray(Collection<String> values) {
		TomlValue.Array arr = TomlValue.array();
		if (values != null) {
			for (String v : values) {
				if (v != null) arr.add(TomlValue.str(v));
			}
		}
		return arr;
	}

	private static String nonNull(String s) {
		return s == null ? "" : s;
	}

	private static <T> byte[] canonicalBytes(T model, Class<T> type) {
		if (type == ServerConfigFieldsV3.class) return SERVER_SCHEMA.canonical(serverToTable((ServerConfigFieldsV3) model, null));
		if (type == ClientConfigFieldsV3.class) return CLIENT_SCHEMA.canonical(clientToTable((ClientConfigFieldsV3) model));
		throw new ConfigTools.ConfigException("Unsupported TOML config type: " + type.getSimpleName());
	}

	private static <T> void writeFresh(Path path, T model, Class<T> type) {
		try {
			OsPaths.requirePublishableConfig(path);
			DurableFiles.writeAtomic(path, canonicalBytes(model, type));
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to create configuration " + path.toAbsolutePath().normalize(), e);
		}
	}

	private static Document parseDocument(Path path, byte[] bytes) {
		ParseResult result = TomlEdit.parse(bytes);
		if (!result.isOk()) {
			ParseError error = result.error();
			throw new ConfigTools.ConfigParseException("Invalid configuration " + path.getFileName() + " at line " + error.line() + ":" + error.column() + " ("
					+ error.kind() + "): " + error.message());
		}
		return result.document();
	}

	// ------------------------------------------------------------------ one-shot legacy migrations (.conf and .json -> .toml)

	private static Path legacyConfSource(Path canonical) {
		String name = canonical.getFileName().toString();
		Path candidate = null;
		if (name.equals("server.toml")) candidate = canonical.resolveSibling(V5_RC_SERVER_CONFIG_FILE.getFileName());
		else if (name.equals("client.toml")) candidate = canonical.resolveSibling(V5_RC_CLIENT_CONFIG_FILE.getFileName());
		return candidate != null && Files.isRegularFile(candidate) ? candidate : null;
	}

	private static Path firstJsonSource(Path canonical) {
		String name = canonical.getFileName().toString();
		List<Path> sources;
		if (name.equals("server.toml")) sources = List.of(canonical.resolveSibling(V4_SERVER_CONFIG_FILE.getFileName()), canonical.resolveSibling(V4_SERVER_CONFIG_ALT_FILE.getFileName()));
		else if (name.equals("client.toml")) sources = List.of(canonical.resolveSibling(V4_CLIENT_CONFIG_FILE.getFileName()), canonical.resolveSibling(V4_CLIENT_CONFIG_ALT_FILE.getFileName()));
		else return null;
		for (Path source : sources) if (Files.isRegularFile(source)) return source;
		return null;
	}

	private static <T> T migrateLegacyConf(Path canonical, Path confSource, Class<T> type) {
		byte[] bytes;
		try {
			bytes = Files.readAllBytes(confSource);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to read legacy configuration " + confSource.toAbsolutePath().normalize(), e);
		}
		JsonObject object = LegacyConfParser.parse(bytes, confSource.getFileName().toString());
		T model = mapLegacyObject(canonical, confSource, object, type);
		LOGGER.info("Migrated legacy {} to {}", confSource.getFileName(), canonical.getFileName());
		return model;
	}

	private static <T> T migrateJson(Path canonical, Path jsonSource, Class<T> type) {
		JsonObject object = readJsonObject(jsonSource);
		T model = mapLegacyObject(canonical, jsonSource, object, type);
		LOGGER.info("Migrated legacy {} to {}", jsonSource.getFileName(), canonical.getFileName());
		return model;
	}

	@SuppressWarnings("unchecked")
	private static <T> T mapLegacyObject(Path canonical, Path legacySource, JsonObject object, Class<T> type) {
		T model;
		if (type == ServerConfigFieldsV3.class) {
			model = (T) HumanConfigMigration.mapServer(object);
		} else if (type == ClientConfigFieldsV3.class) {
			model = (T) HumanConfigMigration.mapClient(object);
		} else {
			throw new ConfigTools.ConfigException("Cannot migrate " + legacySource.getFileName() + " to " + type.getSimpleName());
		}
		writeFresh(canonical, model, type);
		backupLegacy(legacySource);
		return model;
	}

	private static JsonObject readJsonObject(Path path) {
		String text;
		try {
			text = Files.readString(path, StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to read configuration " + path.toAbsolutePath().normalize(), e);
		}
		try {
			JsonElement tree = JsonParser.parseString(text);
			if (tree == null || !tree.isJsonObject()) throw new ConfigTools.ConfigParseException("Configuration JSON is not an object: " + path.getFileName());
			return tree.getAsJsonObject();
		} catch (JsonSyntaxException e) {
			throw new ConfigTools.ConfigParseException("Invalid JSON for " + path.getFileName(), e);
		}
	}

	private static void backupLegacy(Path legacySource) {
		Path backup = uniqueBackup(legacySource);
		try {
			Files.move(legacySource, backup);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to rename " + legacySource.getFileName() + " to " + backup.getFileName(), e);
		}
	}

	private static Path uniqueBackup(Path source) {
		Path first = source.resolveSibling(source.getFileName() + ".backup");
		if (!Files.exists(first)) return first;
		for (int n = 2;; n++) {
			Path candidate = source.resolveSibling(source.getFileName() + ".backup-" + n);
			if (!Files.exists(candidate)) return candidate;
		}
	}
}
