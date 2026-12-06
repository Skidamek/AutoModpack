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
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.ObjIntConsumer;
import java.util.function.ObjLongConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.function.ToLongFunction;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonObject;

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
	private static final Kind<ServerConfigFieldsV3> SERVER = new Kind<>(SERVER_FIELDS, SERVER_SCHEMA, () -> {
		ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
		config.modpack = new ModpackFields();
		return config;
	}, config -> {
		if (config.modpack == null) config.modpack = new ModpackFields();
	}, HumanConfigMigration::mapServer);
	private static final Kind<ClientConfigFieldsV3> CLIENT = new Kind<>(CLIENT_FIELDS, CLIENT_SCHEMA, ClientConfigFieldsV3::new, config -> {}, HumanConfigMigration::mapClient);

	private record Kind<C>(List<Row<C>> rows, TomlSchema schema, Supplier<C> readDefaults, Consumer<C> prepare, Function<JsonObject, C> fromLegacy) {}

	private TomlConfigs() {}

	/**
	 * Reads one human config; empty when neither it nor a legacy predecessor exists,
	 * {@link ConfigTools.ConfigParseException} with position when corrupt. Reading a canonical
	 * {@code .toml} never writes; only one-shot legacy migrations ({@code .conf} or {@code .json}) write.
	 */
	public static <T> Optional<T> read(Path path, Class<T> type) {
		Kind<T> kind = kind(type);
		if (Files.isRegularFile(path)) return Optional.of(readToml(path, kind));
		Path confSource = legacyConfSource(path);
		if (confSource != null) return Optional.of(migrateLegacyConf(path, confSource, kind));
		Path jsonSource = firstJsonSource(path);
		if (jsonSource != null) return Optional.of(migrateJson(path, jsonSource, kind));
		return Optional.empty();
	}

	/** Reads a human config, generating it when missing. */
	public static <T> T readOrCreate(Path path, Class<T> type, Supplier<T> defaults) {
		Optional<T> existing = read(path, type);
		if (existing.isPresent()) return existing.get();
		T value = defaults.get();
		writeFresh(path, value, kind(type));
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
			bytes = canonicalBytes(config, SERVER);
		}
		OsPaths.requirePublishableConfig(path);
		DurableFiles.writeAtomic(path, bytes);
	}

	private static Document parseExistingForEdit(Path path) throws IOException {
		return parse(Files.readAllBytes(path), "Cannot save " + path.getFileName() + ": the file is corrupt at line ", "; fix or remove the file and retry");
	}

	private static <T> byte[] prepareSaveBytes(Path path, T model, Class<T> type) throws IOException {
		Kind<T> kind = kind(type);
		if (!Files.isRegularFile(path)) return canonicalBytes(model, kind);
		Document document = parseExistingForEdit(path);
		try {
			kind.prepare().accept(model);
			kind.schema().apply(document, writeFields(model, document.tree(), kind.rows()), ReconcilePolicy.SYNC);
		} catch (TomlException e) {
			throw new ConfigTools.ConfigParseException("Cannot save " + path.getFileName() + ": " + e.getMessage(), e);
		}
		return document.text();
	}

	// ------------------------------------------------------------------ TOML read / write

	private static <T> T readToml(Path path, Kind<T> kind) {
		byte[] bytes;
		try {
			bytes = Files.readAllBytes(path);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to read configuration " + path.toAbsolutePath().normalize(), e);
		}
		Document document = parse(bytes, "Invalid configuration " + path.getFileName() + " at line ", "");
		try {
			// The document is authoritative: a table it does not declare stays at the field defaults, and groups it does not declare do not exist.
			T config = kind.readDefaults().get();
			TableReader reader = document.reader();
			readFields(config, reader, kind.rows());
			warnUnknownKeys(reader, path);
			return config;
		} catch (TomlException e) {
			throw new ConfigTools.ConfigParseException("Invalid configuration " + path.getFileName() + ": " + e.getMessage(), e);
		}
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

	private static void warnUnknownKeys(TableReader root, Path path) {
		List<ConfigPath> unknown = root.unknownKeys();
		if (!unknown.isEmpty()) LOGGER.warn("{}: unknown keys ignored: {}", path.getFileName(), String.join(", ", unknown.stream().map(ConfigPath::toString).toList()));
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

	private static TomlValue.Array stringArray(Collection<String> values) {
		TomlValue.Array arr = TomlValue.array();
		if (values != null) values.stream().filter(Objects::nonNull).forEach(value -> arr.add(TomlValue.str(value)));
		return arr;
	}

	private static String nonNull(String s) {
		return s == null ? "" : s;
	}

	private static <T> byte[] canonicalBytes(T model, Kind<T> kind) {
		kind.prepare().accept(model);
		return kind.schema().canonical(writeFields(model, null, kind.rows()));
	}

	private static <T> void writeFresh(Path path, T model, Kind<T> kind) {
		try {
			OsPaths.requirePublishableConfig(path);
			DurableFiles.writeAtomic(path, canonicalBytes(model, kind));
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to create configuration " + path.toAbsolutePath().normalize(), e);
		}
	}

	@SuppressWarnings("unchecked")
	private static <T> Kind<T> kind(Class<T> type) {
		if (type == ServerConfigFieldsV3.class) return (Kind<T>) SERVER;
		if (type == ClientConfigFieldsV3.class) return (Kind<T>) CLIENT;
		throw new ConfigTools.ConfigException("Unsupported TOML config type: " + type.getSimpleName());
	}

	private static Document parse(byte[] bytes, String prefix, String suffix) {
		ParseResult result = TomlEdit.parse(bytes);
		if (result.isOk()) return result.document();
		ParseError error = result.error();
		throw new ConfigTools.ConfigParseException(prefix + error.line() + ":" + error.column() + " (" + error.kind() + "): " + error.message() + suffix);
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
		List<String> sources = name.equals("server.toml")
				? List.of(V4_SERVER_CONFIG_FILE.getFileName().toString(), V4_SERVER_CONFIG_ALT_FILE.getFileName().toString())
				: name.equals("client.toml") ? List.of(V4_CLIENT_CONFIG_FILE.getFileName().toString(), V4_CLIENT_CONFIG_ALT_FILE.getFileName().toString()) : List.of();
		for (String source : sources) {
			Path candidate = canonical.resolveSibling(source);
			if (Files.isRegularFile(candidate)) return candidate;
		}
		return null;
	}

	private static <T> T migrateLegacyConf(Path canonical, Path confSource, Kind<T> kind) {
		byte[] bytes;
		try {
			bytes = Files.readAllBytes(confSource);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to read legacy configuration " + confSource.toAbsolutePath().normalize(), e);
		}
		return migrate(canonical, confSource, LegacyConfParser.parse(bytes, confSource.getFileName().toString()), kind);
	}

	private static <T> T migrateJson(Path canonical, Path jsonSource, Kind<T> kind) {
		return migrate(canonical, jsonSource, readJsonObject(jsonSource), kind);
	}

	private static <T> T migrate(Path canonical, Path legacySource, JsonObject object, Kind<T> kind) {
		T model = kind.fromLegacy().apply(object);
		writeFresh(canonical, model, kind);
		backupLegacy(legacySource);
		LOGGER.info("Migrated legacy {} to {}", legacySource.getFileName(), canonical.getFileName());
		return model;
	}

	private static JsonObject readJsonObject(Path path) {
		try {
			return ConfigTools.parse(Files.readString(path, StandardCharsets.UTF_8), JsonObject.class);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to read configuration " + path.toAbsolutePath().normalize(), e);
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
