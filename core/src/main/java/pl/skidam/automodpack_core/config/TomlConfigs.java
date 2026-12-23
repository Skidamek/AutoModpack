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
import java.util.Locale;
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
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.config.ServerConfigJsons.GroupDeclaration;
import pl.skidam.automodpack_core.config.ServerConfigJsons.ModpackFields;
import pl.skidam.automodpack_core.config.ServerConfigJsons.ServerConfigFieldsV3;
import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.OsPaths;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.loader.PinnedMods;
import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.CategoryFields;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.cstedit.CstException;
import pl.skidam.cstedit.DocPath;
import pl.skidam.cstedit.DocSchema;
import pl.skidam.cstedit.Document;
import pl.skidam.cstedit.ParseError;
import pl.skidam.cstedit.ParseResult;
import pl.skidam.cstedit.Value;
import pl.skidam.cstedit.ValueReader;
import pl.skidam.tomledit.TomlDocument;
import pl.skidam.tomledit.TomlEdit;

/**
 * The {@code toml-edit}-backed store for human-editable configs ({@code server.toml} and {@code client.toml}).
 *
 * <p>
 * Legacy predecessors ({@code server.conf}/{@code client.conf} from v5-rc, or v4 JSON files) are
 * migrated once on load into a fresh canonical {@code .toml} and renamed to {@code .backup}; after
 * that only {@code .toml} is read. Saves change only what differs in the existing
 * file, so user comments, blank lines, layout, and line endings survive.
 */
public final class TomlConfigs {
	private static final Logger LOGGER = LogManager.getLogger(TomlConfigs.class);
	private static final String BANNER = "AutoModpack configuration. Docs: https://moddedmc.wiki/en/project/automodpack/docs";

	private record Row<C>(
			String section,
			String key,
			Value defaultValue,
			String comment,
			List<String> legacyNames,
			BiConsumer<C, ValueReader> read,
			BiFunction<C, Value.Obj, Value> write,
			BiConsumer<C, JsonElement> legacyApply,
			Consumer<C> normalize) {}

	private static final List<String> NO_LEGACY = List.of();
	private static final ServerConfigFieldsV3 SERVER_DEFAULTS = new ServerConfigFieldsV3();
	private static final ClientConfigFieldsV3 CLIENT_DEFAULTS = new ClientConfigFieldsV3();

	private static final List<Row<ServerConfigFieldsV3>> SERVER_FIELDS = List.of(
			boolField(
					SERVER_DEFAULTS, null, "modpack-host", camel("modpackHost"), null, (c, v) -> c.modpackHost = v,
					c -> c.modpackHost),
			boolField(
					SERVER_DEFAULTS, null, "generate-modpack-on-start", camel("generateModpackOnStart"), null,
					(c, v) -> c.generateModpackOnStart = v, c -> c.generateModpackOnStart),
			boolField(
					SERVER_DEFAULTS, null, "require-automodpack", camel("requireModpack"), null,
					(c, v) -> c.requireAutoModpack = v, c -> c.requireAutoModpack),
			boolField(
					SERVER_DEFAULTS, null, "self-updater", camel("selfUpdater"), null, (c, v) -> c.selfUpdater = v,
					c -> c.selfUpdater),
			boolField(
					SERVER_DEFAULTS, null, "advertise-versions-to-sync", camel("advertiseVersionsToSync"),
					"tell clients the pack Minecraft and loader versions", (c, v) -> c.advertiseVersionsToSync = v,
					c -> c.advertiseVersionsToSync),
			boolField(
					SERVER_DEFAULTS, null, "auto-prune-storage", NO_LEGACY,
					"delete the files of old pack versions after a publish", (c, v) -> c.autoPruneStorage = v,
					c -> c.autoPruneStorage),
			new Row<>(
					null, "auto-prune-days", Value.integer(SERVER_DEFAULTS.autoPruneDays),
					"days to keep a pack version after a newer one replaced it (always keeps at least 5)", NO_LEGACY,
					(c, r) -> c.autoPruneDays = r.intVal("auto-prune-days", c.autoPruneDays),
					(c, existing) -> Value.integer(Math.max(0, c.autoPruneDays)), null,
					c -> c.autoPruneDays = Math.max(0, c.autoPruneDays)),
			new Row<>(
					"modpack", null, null,
					"host-modpack/<id>/ is included in full. from-server pulls extra files from the server root. exclude and editable apply to every group; groups can extend or negate (!) them.",
					NO_LEGACY, null, null, null, null),
			strField(
					SERVER_DEFAULTS, "modpack", "name", NO_LEGACY, null, (c, v) -> c.modpack.name = v,
					c -> c.modpack.name),
			enumField(
					SERVER_DEFAULTS, "modpack", "auto-exclude-server-side-mods", NO_LEGACY,
					"DISABLED ships every jar. METADATA and PLATFORMS drop dedicated-server jars on a best-effort basis. PLATFORMS_STRICT also drops server-side jars, which players then lack in singleplayer.",
					(c, v) -> c.modpack.autoExcludeServerSideMods = v, c -> c.modpack.autoExcludeServerSideMods),
			setField(
					SERVER_DEFAULTS, "modpack", "exclude", NO_LEGACY, null, (c, v) -> c.modpack.exclude = v,
					c -> c.modpack.exclude, rules -> normalizeRuleSet(rules, "modpack.exclude", "", null, false)),
			setField(
					SERVER_DEFAULTS, "modpack", "editable", NO_LEGACY, null, (c, v) -> c.modpack.editable = v,
					c -> c.modpack.editable, rules -> normalizeRuleSet(rules, "modpack.editable", "", null, false)),
			new Row<>(
					"modpack", "merge", null, null, NO_LEGACY,
					(c, r) -> c.modpack.merge = r.stringSet("merge", c.modpack.merge),
					(c, existing) -> !isEmpty(c.modpack.merge) || hasKey(existing, "merge")
							? stringArray(c.modpack.merge)
							: null,
					null,
					c -> c.modpack.merge = normalizeRuleSet(
							c.modpack.merge == null ? Set.of() : c.modpack.merge, "modpack.merge", "", null, false)),
			new Row<>(
					null, "categories", null, null, NO_LEGACY,
					(c, r) -> r.tableMap("categories")
							.ifPresent(
									map -> map.forEach(
											(id, reader) -> c.modpack.categories.put(id, readCategory(reader)))),
					(c, existing) -> mapToTable(
							"categories", c.modpack.categories, existing, TomlConfigs::categoryToTable),
					null, TomlConfigs::normalizeCategories),
			new Row<>(
					"groups", null, null,
					"Each group maps 1:1 to host-modpack/<id>/. selection: REQUIRED, RECOMMENDED, OPTIONAL, AUTOMATIC.",
					NO_LEGACY, null, null, null, null),
			new Row<>(
					null, "groups", null, null, NO_LEGACY,
					(c, r) -> r.tableMap("groups")
							.ifPresent(map -> map.forEach((id, reader) -> c.modpack.groups.put(id, readGroup(reader)))),
					(c, existing) -> mapToTable("groups", c.modpack.groups, existing, TomlConfigs::groupToTable), null,
					TomlConfigs::normalizeGroups),
			enumField(
					SERVER_DEFAULTS, "network", "connection-mode", NO_LEGACY,
					"HOLEPUNCH uses the Minecraft port. MAGIC can share it or use bind-port. HTTP uses bind-port.",
					(c, v) -> c.connectionMode = v, c -> c.connectionMode),
			strField(
					SERVER_DEFAULTS, "network", "bind-address", camel("bindAddress"), null, (c, v) -> c.bindAddress = v,
					c -> c.bindAddress),
			intField(
					SERVER_DEFAULTS, "network", "bind-port", camel("bindPort"), null, (c, v) -> c.bindPort = v,
					c -> c.bindPort),
			strField(
					SERVER_DEFAULTS, "network", "advertised-host", camel("advertisedEndpointHost"), null,
					(c, v) -> c.advertisedEndpointHost = v, c -> c.advertisedEndpointHost),
			intField(
					SERVER_DEFAULTS, "network", "advertised-port", camel("advertisedEndpointPort"), null,
					(c, v) -> c.advertisedEndpointPort = v, c -> c.advertisedEndpointPort),
			boolField(
					SERVER_DEFAULTS, "network", "disable-internal-tls", camel("disableInternalTLS"), null,
					(c, v) -> c.disableInternalTLS = v, c -> c.disableInternalTLS),
			boolField(
					SERVER_DEFAULTS, "network", "accept-proxy-protocol", camel("acceptProxyProtocol"), null,
					(c, v) -> c.acceptProxyProtocol = v, c -> c.acceptProxyProtocol),
			intField(
					SERVER_DEFAULTS, "network", "bandwidth-limit", camel("bandwidthLimit"), null,
					(c, v) -> c.bandwidthLimit = v, c -> c.bandwidthLimit),
			boolField(
					SERVER_DEFAULTS, "network", "fallback-downloads", NO_LEGACY,
					"only a fallback: players always try Modrinth and CurseForge first, and this host sends those files only if a site fails or is far slower; false never sends them",
					(c, v) -> c.fallbackDownloads = v, c -> c.fallbackDownloads),
			boolField(
					SERVER_DEFAULTS, "secrets", "validate", camel("validateSecrets"),
					"require a login-issued download secret", (c, v) -> c.validateSecrets = v, c -> c.validateSecrets),
			longField(
					SERVER_DEFAULTS, "secrets", "lifetime-hours", camel("secretLifetime"), null,
					(c, v) -> c.secretLifetime = v, c -> c.secretLifetime),
			boolField(
					SERVER_DEFAULTS, "nag", "enabled", camel("nagUnModdedClients"), null,
					(c, v) -> c.nagUnModdedClients = v, c -> c.nagUnModdedClients),
			strField(
					SERVER_DEFAULTS, "nag", "message", camel("nagMessage"), null, (c, v) -> c.nagMessage = v,
					c -> c.nagMessage),
			strField(
					SERVER_DEFAULTS, "nag", "clickable-message", camel("nagClickableMessage"), null,
					(c, v) -> c.nagClickableMessage = v, c -> c.nagClickableMessage),
			strField(
					SERVER_DEFAULTS, "nag", "clickable-link", camel("nagClickableLink"), null,
					(c, v) -> c.nagClickableLink = v, c -> c.nagClickableLink),
			strField(
					SERVER_DEFAULTS, "export-http", "directory", camel("exportHttpDirectory"), null,
					(c, v) -> c.exportHttpDirectory = v, c -> c.exportHttpDirectory),
			boolField(
					SERVER_DEFAULTS, "export-http", "include-all", camel("exportHttpIncludeAll"), null,
					(c, v) -> c.exportHttpIncludeAll = v, c -> c.exportHttpIncludeAll));

	private static final List<Row<ClientConfigFieldsV3>> CLIENT_FIELDS = List.of(
			boolField(
					CLIENT_DEFAULTS, null, "update-selected-modpack-on-launch", camel("updateSelectedModpackOnLaunch"),
					"fetch and apply the pack during launch", (c, v) -> c.updateSelectedModpackOnLaunch = v,
					c -> c.updateSelectedModpackOnLaunch),
			boolField(
					CLIENT_DEFAULTS, null, "load-packs-only-on-their-server", NO_LEGACY,
					"experimental: load a pack when joining its server and unload it when leaving, with a mod that can load mods while the game runs, such as Hotwire",
					(c, v) -> c.loadPacksOnlyOnTheirServer = v, c -> c.loadPacksOnlyOnTheirServer),
			boolField(
					CLIENT_DEFAULTS, null, "self-updater", camel("selfUpdater"), null, (c, v) -> c.selfUpdater = v,
					c -> c.selfUpdater),
			boolField(
					CLIENT_DEFAULTS, null, "sync-automodpack-version",
					List.of("syncAutoModpackVersion", "sync-automodpack-version"), null,
					(c, v) -> c.syncAutoModpackVersion = v, c -> c.syncAutoModpackVersion),
			boolField(
					CLIENT_DEFAULTS, null, "sync-versions", List.of("sync-versions"), null,
					(c, v) -> c.syncVersions = v, c -> c.syncVersions),
			boolField(
					CLIENT_DEFAULTS, null, "play-music", camel("playMusic"), null, (c, v) -> c.playMusic = v,
					c -> c.playMusic),
			boolField(
					CLIENT_DEFAULTS, null, "show-modpack-settings-button", camel("showModpackSettingsButton"), null,
					(c, v) -> c.showModpackSettingsButton = v, c -> c.showModpackSettingsButton),
			boolField(
					CLIENT_DEFAULTS, null, "share-generated-modpack", NO_LEGACY,
					"share the pack made from this instance with players who join your worlds, while no modpack is active",
					(c, v) -> c.shareGeneratedModpack = v, c -> c.shareGeneratedModpack),
			boolField(
					CLIENT_DEFAULTS, null, "auto-prune-storage", NO_LEGACY,
					"automatically prune old timeline snapshots, old pack versions and unreachable cached files",
					(c, v) -> c.autoPruneStorage = v, c -> c.autoPruneStorage),
			new Row<>(
					null, "auto-prune-days", Value.integer(CLIENT_DEFAULTS.autoPruneDays),
					"days to keep a snapshot or pack version after a newer one replaced it (always keeps at least 10 snapshots and 5 versions)",
					NO_LEGACY, (c, r) -> c.autoPruneDays = r.intVal("auto-prune-days", c.autoPruneDays),
					(c, existing) -> Value.integer(Math.max(0, c.autoPruneDays)), null,
					c -> c.autoPruneDays = Math.max(0, c.autoPruneDays)),
			listField(
					CLIENT_DEFAULTS, null, "pinned-mod-ids", camel("pinnedModIds"),
					"mod ids that keep loading from this instance's own mods folder", (c, v) -> c.pinnedModIds = v,
					c -> c.pinnedModIds, values -> new ArrayList<>(PinnedMods.normalize(values))));

	/**
	 * Read like any field, but kept out of the schema: a fresh {@code server.toml} never shows them, and a save writes
	 * one only when the document already has it or it is set.
	 */
	private static final List<Row<ServerConfigFieldsV3>> SERVER_HIDDEN_FIELDS = List.of(
			new Row<>(
					null, "force-update-by-rejoin", null, null, NO_LEGACY,
					(c, r) -> c.forceUpdateByRejoin = r.bool("force-update-by-rejoin", c.forceUpdateByRejoin),
					(c, existing) -> c.forceUpdateByRejoin || hasKey(existing, "force-update-by-rejoin")
							? Value.bool(c.forceUpdateByRejoin)
							: null,
					null, null));
	private static final List<Row<ServerConfigFieldsV3>> SERVER_ROWS = concat(SERVER_FIELDS, SERVER_HIDDEN_FIELDS);
	private static final DocSchema SERVER_SCHEMA = schema(SERVER_FIELDS);
	private static final DocSchema CLIENT_SCHEMA = schema(CLIENT_FIELDS);
	private static final Kind<ServerConfigFieldsV3> SERVER = new Kind<>(SERVER_ROWS, SERVER_SCHEMA, () -> {
		ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
		config.modpack = new ModpackFields();
		return config;
	}, config -> { if (config.modpack == null) config.modpack = new ModpackFields(); },
			HumanConfigMigration::mapServer);
	private static final Kind<ClientConfigFieldsV3> CLIENT = new Kind<>(
			CLIENT_FIELDS, CLIENT_SCHEMA, ClientConfigFieldsV3::new, config -> {}, HumanConfigMigration::mapClient);

	private record Kind<C>(
			List<Row<C>> rows,
			DocSchema schema,
			Supplier<C> readDefaults,
			Consumer<C> prepare,
			Function<JsonObject, C> fromLegacy) {}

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
	 * Updates the existing file to match {@code model}, adding missing fields with their comments, and writes it
	 * atomically. A corrupt existing file fails loudly.
	 */
	public static <T> void save(Path path, T model, Class<T> type) throws IOException {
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
						d.ensure(DocPath.of("groups", entry.getKey()), groupToTable(entry.getValue(), null));
					}
				});
			} catch (CstException e) {
				throw new ConfigTools.ConfigParseException(
						"Cannot update " + path.getFileName() + ": " + e.getMessage(), e);
			}
			bytes = document.bytes();
		} else {
			ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
			config.modpack.groups.putAll(imported);
			bytes = canonicalBytes(config, SERVER);
		}
		OsPaths.requirePublishableConfig(path);
		DurableFiles.writeAtomic(path, bytes);
	}

	private static Document parseExistingForEdit(Path path) throws IOException {
		return parse(
				Files.readAllBytes(path), "Cannot save " + path.getFileName() + ": the file is corrupt at line ",
				"; fix or remove the file and retry");
	}

	private static <T> byte[] prepareSaveBytes(Path path, T model, Class<T> type) throws IOException {
		Kind<T> kind = kind(type);
		if (!Files.isRegularFile(path)) return canonicalBytes(model, kind);
		Document document = parseExistingForEdit(path);
		try {
			kind.prepare().accept(model);
			kind.schema().apply(document, writeFields(model, document.tree(), kind.rows()));
		} catch (CstException e) {
			throw new ConfigTools.ConfigParseException("Cannot save " + path.getFileName() + ": " + e.getMessage(), e);
		}
		return document.bytes();
	}

	// ------------------------------------------------------------------ TOML read / write

	private static <T> T readToml(Path path, Kind<T> kind) {
		byte[] bytes;
		try {
			bytes = Files.readAllBytes(path);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException(
					"Failed to read configuration " + path.toAbsolutePath().normalize(), e);
		}
		Document document = parse(bytes, "Invalid configuration " + path.getFileName() + " at line ", "");
		try {
			// The document is authoritative: a table it does not declare stays at the field defaults, and groups it does not declare do not exist.
			T config = kind.readDefaults().get();
			ValueReader reader = document.reader();
			readFields(config, reader, kind.rows());
			normalize(config, kind);
			warnUnknownKeys(reader, path);
			return config;
		} catch (CstException e) {
			throw new ConfigTools.ConfigParseException(
					"Invalid configuration " + path.getFileName() + ": " + e.getMessage(), e);
		}
	}

	private static CategoryFields readCategory(ValueReader r) {
		CategoryFields c = new CategoryFields();
		c.name = r.string("name", c.name);
		c.description = r.string("description", c.description);
		c.pick = r.enumVal("pick", CategoryPickMode.class, c.pick);
		return c;
	}

	private static GroupDeclaration readGroup(ValueReader r) {
		GroupDeclaration g = new GroupDeclaration();
		g.name = r.string("name", g.name);
		g.description = r.string("description", g.description);
		g.category = r.string("category", g.category);
		g.selection = r.enumVal("selection", GroupSelectionMode.class, g.selection);
		g.autoExcludeServerSideMods = r.enumVal("auto-exclude-server-side-mods", ServerSideModExclusion.class)
				.orElse(null);
		g.requires = r.stringSet("requires", g.requires);
		g.conflicts = r.stringSet("conflicts", g.conflicts);
		g.compatiblePlatforms = r.stringSet("compatible-platforms", g.compatiblePlatforms);
		g.fromServer = r.stringSet("from-server", g.fromServer);
		g.exclude = r.stringSet("exclude", g.exclude);
		g.editable = r.stringSet("editable", g.editable);
		g.merge = r.stringSet("merge", g.merge);
		return g;
	}

	private static void warnUnknownKeys(ValueReader root, Path path) {
		List<DocPath> unknown = root.unknownKeys();
		if (!unknown.isEmpty()) {
			LOGGER.warn(
					"{}: unknown keys ignored: {}", path.getFileName(),
					String.join(", ", unknown.stream().map(DocPath::toString).toList()));
		}
	}

	private static <C> Row<C> boolField(
			C defaults,
			String section,
			String key,
			List<String> legacyNames,
			String comment,
			BiConsumer<C, Boolean> setter,
			Predicate<C> getter) {
		boolean defaultValue = getter.test(defaults);
		return new Row<>(
				section, key, Value.bool(defaultValue), comment, legacyNames,
				(c, r) -> setter.accept(c, r.bool(key, getter.test(c))), (c, existing) -> Value.bool(getter.test(c)),
				(c, element) -> {
					if (element.isJsonPrimitive()) setter.accept(c, element.getAsBoolean());
				}, null);
	}

	private static <C> Row<C> intField(
			C defaults,
			String section,
			String key,
			List<String> legacyNames,
			String comment,
			ObjIntConsumer<C> setter,
			ToIntFunction<C> getter) {
		int defaultValue = getter.applyAsInt(defaults);
		return new Row<>(
				section, key, Value.integer(defaultValue), comment, legacyNames,
				(c, r) -> setter.accept(c, r.intVal(key, getter.applyAsInt(c))),
				(c, existing) -> Value.integer(getter.applyAsInt(c)), (c, element) -> {
					if (element.isJsonPrimitive()) setter.accept(c, element.getAsInt());
				}, null);
	}

	private static <C> Row<C> longField(
			C defaults,
			String section,
			String key,
			List<String> legacyNames,
			String comment,
			ObjLongConsumer<C> setter,
			ToLongFunction<C> getter) {
		long defaultValue = getter.applyAsLong(defaults);
		return new Row<>(
				section, key, Value.integer(defaultValue), comment, legacyNames,
				(c, r) -> setter.accept(c, r.longVal(key, getter.applyAsLong(c))),
				(c, existing) -> Value.integer(getter.applyAsLong(c)), (c, element) -> {
					if (element.isJsonPrimitive()) setter.accept(c, element.getAsLong());
				}, null);
	}

	private static <C> Row<C> strField(
			C defaults,
			String section,
			String key,
			List<String> legacyNames,
			String comment,
			BiConsumer<C, String> setter,
			Function<C, String> getter) {
		String defaultValue = nonNull(getter.apply(defaults));
		return new Row<>(
				section, key, Value.str(defaultValue), comment, legacyNames,
				(c, r) -> setter.accept(c, r.string(key, getter.apply(c))),
				(c, existing) -> Value.str(nonNull(getter.apply(c))), (c, element) -> {
					if (element.isJsonPrimitive()) setter.accept(c, element.getAsString());
				}, null);
	}

	private static <C, E extends Enum<E>> Row<C> enumField(
			C defaults,
			String section,
			String key,
			List<String> legacyNames,
			String comment,
			BiConsumer<C, E> setter,
			Function<C, E> getter) {
		E defaultValue = getter.apply(defaults);
		Class<E> type = defaultValue.getDeclaringClass();
		return new Row<>(
				section, key, Value.str(defaultValue.name()), comment, legacyNames,
				(c, r) -> setter.accept(c, r.enumVal(key, type, getter.apply(c))),
				(c, existing) -> Value.str(Objects.requireNonNullElse(getter.apply(c), defaultValue).name()),
				(c, element) -> {
					if (element.isJsonPrimitive()) {
						setter.accept(c, ConfigTools.enumConstant(type, element.getAsString()));
					}
				}, c -> { if (getter.apply(c) == null) setter.accept(c, defaultValue); });
	}

	private static <C> Row<C> setField(
			C defaults,
			String section,
			String key,
			List<String> legacyNames,
			String comment,
			BiConsumer<C, Set<String>> setter,
			Function<C, Set<String>> getter,
			UnaryOperator<Set<String>> normalize) {
		Set<String> defaultValues = getter.apply(defaults);
		Set<String> fallback = defaultValues == null ? Set.of() : new LinkedHashSet<>(defaultValues);
		return new Row<>(
				section, key, stringArray(fallback), comment, legacyNames,
				(c, r) -> setter.accept(c, r.stringSet(key, fallback)), (c, existing) -> stringArray(getter.apply(c)),
				(c, element) -> {
					List<String> values = stringList(element);
					if (values != null) setter.accept(c, new LinkedHashSet<>(values));
				}, normalize == null ? null : c -> setter.accept(c, normalize.apply(getter.apply(c))));
	}

	private static <C> Row<C> listField(
			C defaults,
			String section,
			String key,
			List<String> legacyNames,
			String comment,
			BiConsumer<C, List<String>> setter,
			Function<C, List<String>> getter,
			UnaryOperator<List<String>> normalize) {
		List<String> defaultValues = getter.apply(defaults);
		List<String> fallback = defaultValues == null ? List.of() : new ArrayList<>(defaultValues);
		return new Row<>(
				section, key, stringArray(fallback), comment, legacyNames,
				(c, r) -> setter.accept(c, r.stringList(key, fallback)), (c, existing) -> stringArray(getter.apply(c)),
				(c, element) -> {
					List<String> values = stringList(element);
					if (values != null) setter.accept(c, values);
				}, normalize == null ? null : c -> setter.accept(c, normalize.apply(getter.apply(c))));
	}

	private static <C> void normalize(C config, Kind<C> kind) {
		kind.prepare().accept(config);
		for (Row<C> row : kind.rows()) {
			if (row.normalize() != null) row.normalize().accept(config);
		}
	}

	private static void normalizeCategories(ServerConfigFieldsV3 config) {
		for (var entry : config.modpack.categories.entrySet()) {
			if (entry.getValue() == null) {
				throw new ConfigTools.ConfigParseException(
						"Category '" + entry.getKey() + "' is null; declare it or remove the entry");
			}
		}
	}

	private static void normalizeGroups(ServerConfigFieldsV3 config) {
		for (var entry : config.modpack.groups.entrySet()) {
			GroupDeclaration group = entry.getValue();
			if (group == null) {
				throw new ConfigTools.ConfigParseException(
						"Group '" + entry.getKey() + "' is null; declare it or remove the entry");
			}
			Pattern ownGroupPrefix = Pattern
					.compile("^/?automodpack/host-modpack/" + Pattern.quote(entry.getKey()) + "(?:/|$)");
			group.fromServer = normalizeRuleSet(group.fromServer, "from-server", entry.getKey(), ownGroupPrefix, true);
			group.exclude = normalizeRuleSet(group.exclude, "exclude", entry.getKey(), ownGroupPrefix, false);
			group.editable = normalizeRuleSet(group.editable, "editable", entry.getKey(), ownGroupPrefix, false);
			group.merge = normalizeRuleSet(group.merge, "merge", entry.getKey(), ownGroupPrefix, false);
		}
	}

	/**
	 * Normalizes one rule set: logs away null and blank entries, strips leading slashes and the host-modpack group
	 * prefix. A '!' rule stays put and keeps its set-local meaning: in from-server it excepts the path from the synced
	 * set only - the group directory may still provide it - while exclude keeps it from clients entirely, so moving one
	 * to the other would change what ships. from-server entries under the group directory are dropped instead of
	 * stripped: the directory is included in full, so a synced rule there can only be redundant.
	 */
	private static Set<String> normalizeRuleSet(
			Set<String> ruleSet,
			String configKey,
			String groupId,
			Pattern ownGroupPrefix,
			boolean dropOwnGroupPaths) {
		Set<String> normalized = new LinkedHashSet<>();
		for (String rule : ruleSet == null ? Set.<String>of() : ruleSet) {
			String path = clean(rule, configKey);
			if (path == null) continue;
			boolean negated = path.startsWith("!");
			String body = negated ? path.substring(1) : path;
			while (body.startsWith("/")) body = body.substring(1);
			if (body.startsWith("automodpack/host-modpack/")) {
				if (ownGroupPrefix != null && ownGroupPrefix.matcher(body).find()) {
					if (dropOwnGroupPaths) {
						LOGGER.info(
								"Removed redundant {} entry '{}': the group directory under '/automodpack/host-modpack/' is included in full.",
								configKey, rule);
					} else {
						String remainder = ownGroupPrefix.matcher(body).replaceFirst("");
						while (remainder.startsWith("/")) remainder = remainder.substring(1);
						while (remainder.contains("**/**")) remainder = remainder.replace("**/**", "**");
						if (remainder.isBlank() || remainder.equals("**") || remainder.equals("**/*")) {
							LOGGER.warn(
									"Ignored {} entry '{}': a whole-directory host-modpack rule would also match every synced path.",
									configKey, rule);
						} else {
							normalized.add((negated ? "!" : "") + remainder);
						}
					}
				} else {
					// Another group's directory cannot be spelled in this group's relative space; stripping it would
					// silently rebind the rule to this group's files. Keep it verbatim and tell the server owner.
					String target = groupId.isEmpty() ? "pack-level rules must stay group-relative"
							: "host-modpack rules must name their own group '" + groupId + "'";
					LOGGER.warn("Kept {} entry '{}' verbatim: {}.", configKey, rule, target);
					normalized.add((negated ? "!" : "") + body);
				}
				continue;
			}
			normalized.add((negated ? "!" : "") + body);
		}
		return normalized;
	}

	/** Trims one rule and strips its leading slashes; null (logged) when the rule is null or blank. */
	private static String clean(String rule, String configKey) {
		if (rule == null) {
			LOGGER.warn("Ignored null entry in {}.", configKey);
			return null;
		}
		String trimmed = rule.trim();
		if (trimmed.isEmpty()) {
			LOGGER.warn("Ignored empty entry in {}.", configKey);
			return null;
		}
		trimmed = trimmed.replace('\\', '/');
		while (trimmed.startsWith("/")) trimmed = trimmed.substring(1);
		return trimmed;
	}

	private static <T> List<T> concat(List<T> first, List<T> second) {
		List<T> all = new ArrayList<>(first);
		all.addAll(second);
		return List.copyOf(all);
	}

	private static List<String> camel(String camelCase) {
		return List.of(camelCase, kebab(camelCase));
	}

	private static String kebab(String camelCase) {
		return camelCase.replaceAll("([a-z0-9])([A-Z])", "$1-$2")
				.replaceAll("([A-Z]+)([A-Z][a-z])", "$1-$2")
				.toLowerCase(Locale.ROOT);
	}

	static void copyLegacyServer(JsonObject json, ServerConfigFieldsV3 config) {
		copyLegacy(json, config, SERVER_FIELDS);
	}

	static void copyLegacyClient(JsonObject json, ClientConfigFieldsV3 config) {
		copyLegacy(json, config, CLIENT_FIELDS);
	}

	private static <C> void copyLegacy(JsonObject json, C config, List<Row<C>> rows) {
		for (Row<C> row : rows) {
			if (row.legacyNames().isEmpty()) continue;
			JsonElement element = first(json, row.legacyNames());
			if (element != null && row.legacyApply() != null) row.legacyApply().accept(config, element);
		}
	}

	static JsonElement first(JsonObject json, List<String> names) {
		for (String name : names) {
			if (json.has(name)) return json.get(name);
		}
		return null;
	}

	static List<String> stringList(JsonElement element) {
		if (element == null || !element.isJsonArray()) return null;
		List<String> out = new ArrayList<>();
		for (JsonElement item : element.getAsJsonArray()) {
			if (item.isJsonPrimitive() && item.getAsJsonPrimitive().isString()) out.add(item.getAsString());
		}
		return out;
	}

	private static DocSchema schema(List<? extends Row<?>> rows) {
		DocSchema.Builder builder = DocSchema.builder().banner(BANNER);
		for (Row<?> row : rows) {
			if (row.key() == null) {
				builder.comment(DocPath.of(row.section()), row.comment());
				continue;
			}
			DocPath path = row.section() == null ? DocPath.of(row.key()) : DocPath.of(row.section(), row.key());
			if (row.defaultValue() == null) builder.dynamicTable(path);
			else builder.field(path, row.defaultValue(), row.comment());
		}
		return builder.build();
	}

	private static <C> void readFields(C config, ValueReader root, List<Row<C>> rows) {
		Map<String, ValueReader> sections = new HashMap<>();
		for (Row<C> row : rows) {
			if (row.read() == null) continue;
			ValueReader reader = row.section() == null ? root
					: sections.computeIfAbsent(row.section(), root::tableOrEmpty);
			row.read().accept(config, reader);
		}
	}

	private static <C> Value.Obj writeFields(C config, Value.Obj existingTree, List<Row<C>> rows) {
		Value.Obj root = Value.obj();
		Map<String, Value.Obj> sections = new HashMap<>();
		for (Row<C> row : rows) {
			if (row.write() == null) continue;
			Value value = row.write().apply(config, existingTree);
			if (value == null) continue;
			if (row.section() == null) root.put(row.key(), value);
			else {
				sections.computeIfAbsent(row.section(), section -> {
					Value.Obj table = Value.obj();
					root.put(section, table);
					return table;
				}).put(row.key(), value);
			}
		}
		return root;
	}

	private static <T> Value.Obj mapToTable(
			String key,
			Map<String, T> values,
			Value.Obj existingTree,
			BiFunction<T, Value.Obj, Value.Obj> toTable) {
		if (values == null || values.isEmpty()) return null;
		Value.Obj existing = childTable(existingTree, key);
		Value.Obj table = Value.obj();
		for (var entry : values.entrySet()) {
			if (entry.getValue() == null) continue;
			table.put(entry.getKey(), toTable.apply(entry.getValue(), childTable(existing, entry.getKey())));
		}
		return table.members().isEmpty() && existing == null ? null : table;
	}

	private static Value.Obj categoryToTable(CategoryFields cat, Value.Obj existing) {
		Value.Obj t = Value.obj();
		CategoryPickMode pick = cat.pick != null ? cat.pick : CategoryPickMode.ANY;
		if (hasKey(existing, "name") || !nonNull(cat.name).isEmpty()) t.put("name", Value.str(nonNull(cat.name)));
		if (hasKey(existing, "description") || !nonNull(cat.description).isEmpty()) {
			t.put("description", Value.str(nonNull(cat.description)));
		}
		if (hasKey(existing, "pick") || pick != CategoryPickMode.ANY || t.members().isEmpty()) {
			t.put("pick", Value.str(pick.name()));
		}
		return t;
	}

	private static Value.Obj groupToTable(GroupDeclaration g, Value.Obj existing) {
		Value.Obj t = Value.obj();
		GroupSelectionMode selection = g.selection != null ? g.selection : GroupSelectionMode.OPTIONAL;
		if (hasKey(existing, "name") || !nonNull(g.name).isEmpty()) t.put("name", Value.str(nonNull(g.name)));
		if (hasKey(existing, "description") || !nonNull(g.description).isEmpty()) {
			t.put("description", Value.str(nonNull(g.description)));
		}
		if (hasKey(existing, "category") || !nonNull(g.category).isEmpty()) {
			t.put("category", Value.str(nonNull(g.category)));
		}
		if (g.autoExcludeServerSideMods != null) {
			t.put("auto-exclude-server-side-mods", Value.str(g.autoExcludeServerSideMods.name()));
		}
		if (hasKey(existing, "requires") || !isEmpty(g.requires)) t.put("requires", stringArray(g.requires));
		if (hasKey(existing, "conflicts") || !isEmpty(g.conflicts)) t.put("conflicts", stringArray(g.conflicts));
		if (hasKey(existing, "compatible-platforms") || !isEmpty(g.compatiblePlatforms)) {
			t.put("compatible-platforms", stringArray(g.compatiblePlatforms));
		}
		if (hasKey(existing, "from-server") || !isEmpty(g.fromServer)) t.put("from-server", stringArray(g.fromServer));
		if (hasKey(existing, "exclude") || !isEmpty(g.exclude)) t.put("exclude", stringArray(g.exclude));
		if (hasKey(existing, "editable") || !isEmpty(g.editable)) t.put("editable", stringArray(g.editable));
		if (hasKey(existing, "merge") || !isEmpty(g.merge)) t.put("merge", stringArray(g.merge));
		if (hasKey(existing, "selection") || selection != GroupSelectionMode.OPTIONAL || t.members().isEmpty()) {
			t.put("selection", Value.str(selection.name()));
		}
		return t;
	}

	private static Value.Obj childTable(Value.Obj parent, String key) {
		if (parent == null) return null;
		return parent.get(key) instanceof Value.Obj child ? child : null;
	}

	private static boolean hasKey(Value.Obj table, String key) {
		return table != null && table.get(key) != null;
	}

	private static boolean isEmpty(Collection<String> values) {
		return values == null || values.isEmpty();
	}

	private static Value.Arr stringArray(Collection<String> values) {
		Value.Arr arr = Value.arr();
		if (values != null) values.stream().filter(Objects::nonNull).forEach(value -> arr.add(Value.str(value)));
		return arr;
	}

	private static String nonNull(String s) {
		return s == null ? "" : s;
	}

	private static <T> byte[] canonicalBytes(T model, Kind<T> kind) {
		normalize(model, kind);
		return kind.schema().write(writeFields(model, null, kind.rows()), TomlEdit::write);
	}

	private static <T> void writeFresh(Path path, T model, Kind<T> kind) {
		try {
			OsPaths.requirePublishableConfig(path);
			DurableFiles.writeAtomic(path, canonicalBytes(model, kind));
		} catch (IOException e) {
			throw new ConfigTools.ConfigException(
					"Failed to create configuration " + path.toAbsolutePath().normalize(), e);
		}
	}

	@SuppressWarnings("unchecked")
	private static <T> Kind<T> kind(Class<T> type) {
		if (type == ServerConfigFieldsV3.class) return (Kind<T>) SERVER;
		if (type == ClientConfigFieldsV3.class) return (Kind<T>) CLIENT;
		throw new ConfigTools.ConfigException("Unsupported TOML config type: " + type.getSimpleName());
	}

	private static Document parse(byte[] bytes, String prefix, String suffix) {
		ParseResult<TomlDocument> result = TomlEdit.parse(bytes);
		if (result.isOk()) return result.document();
		ParseError error = result.error();
		throw new ConfigTools.ConfigParseException(
				prefix + error.line() + ":" + error.column() + " (" + error.kind() + "): " + error.message() + suffix);
	}

	// ------------------------------------------------------------------ one-shot legacy migrations (.conf and .json -> .toml)

	private static Path legacyConfSource(Path canonical) {
		String name = canonical.getFileName().toString();
		Path candidate = null;
		if (name.equals("server.toml")) {
			candidate = canonical.resolveSibling(V5_RC_SERVER_CONFIG_FILE.getFileName());
		} else if (name.equals("client.toml")) {
			candidate = canonical.resolveSibling(V5_RC_CLIENT_CONFIG_FILE.getFileName());
		}
		return candidate != null && Files.isRegularFile(candidate) ? candidate : null;
	}

	private static Path firstJsonSource(Path canonical) {
		String name = canonical.getFileName().toString();
		List<String> sources;
		if (name.equals("server.toml")) {
			sources = List.of(
					V4_SERVER_CONFIG_FILE.getFileName().toString(), V4_SERVER_CONFIG_ALT_FILE.getFileName().toString());
		} else if (name.equals("client.toml")) {
			sources = List.of(
					V4_CLIENT_CONFIG_FILE.getFileName().toString(), V4_CLIENT_CONFIG_ALT_FILE.getFileName().toString());
		} else {
			sources = List.of();
		}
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
			throw new ConfigTools.ConfigException(
					"Failed to read legacy configuration " + confSource.toAbsolutePath().normalize(), e);
		}
		return migrate(canonical, confSource, LegacyConfParser.parse(bytes, confSource.getFileName().toString()), kind);
	}

	private static <T> T migrateJson(Path canonical, Path jsonSource, Kind<T> kind) {
		return migrate(canonical, jsonSource, readJsonObject(jsonSource), kind);
	}

	private static <T> T migrate(Path canonical, Path legacySource, JsonObject object, Kind<T> kind) {
		T model = kind.fromLegacy().apply(object);
		normalize(model, kind);
		writeFresh(canonical, model, kind);
		backupLegacy(legacySource);
		LOGGER.info("Migrated legacy {} to {}", legacySource.getFileName(), canonical.getFileName());
		return model;
	}

	private static JsonObject readJsonObject(Path path) {
		try {
			return ConfigTools.parse(Files.readString(path, StandardCharsets.UTF_8), JsonObject.class);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException(
					"Failed to read configuration " + path.toAbsolutePath().normalize(), e);
		}
	}

	private static void backupLegacy(Path legacySource) {
		Path backup = uniqueBackup(legacySource);
		try {
			Files.move(legacySource, backup);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException(
					"Failed to rename " + legacySource.getFileName() + " to " + backup.getFileName(), e);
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
