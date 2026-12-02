package pl.skidam.automodpack_core.config;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSerializationContext;
import com.google.gson.JsonSerializer;
import com.google.gson.JsonSyntaxException;
import com.google.gson.annotations.SerializedName;

import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.utils.AddressHelpers;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.OsPaths;

public final class ConfigTools {
	/** The custom JSON shapes registered on {@link #GSON}; the same set defines which types key-reflection may not inspect. */
	private static final Map<Class<?>, Object> CUSTOM_JSON_ADAPTERS = Map.of(InetSocketAddress.class, new InetSocketAddressTypeAdapter(), ConnectionJsons.ConnectionInfo.class,
			new ConnectionInfoTypeAdapter(), ConnectionJsons.CertificateTrustEntry.class, new CertificateTrustEntryTypeAdapter());

	/**
	 * Stream-reader strictness for the integral types, registered because Gson 2.8.9 deserializing from a parsed tree
	 * instead of a string narrows every number through a double and silently truncates out-of-range or fractional
	 * literals - a hand-edited or corrupt config must fail loudly at parse, never take a truncated port or size.
	 */
	private static final Map<Class<?>, Object> STRICT_INTEGRAL_DESERIALIZERS = Map.of(byte.class, StrictIntegralDeserializer.BYTE, Byte.class, StrictIntegralDeserializer.BYTE,
			short.class, StrictIntegralDeserializer.SHORT, Short.class, StrictIntegralDeserializer.SHORT, int.class, StrictIntegralDeserializer.INT, Integer.class,
			StrictIntegralDeserializer.INT, long.class, StrictIntegralDeserializer.LONG, Long.class, StrictIntegralDeserializer.LONG);

	public static final Gson GSON = buildGson();

	/** Human {@code .conf} parse: unknown enum names still fail, case does not. Durable state stays on {@link #GSON}. */
	public static final Gson HUMAN = buildHumanGson();

	/** Strict-enums Gson without pretty printing, for JSON-lines documents where one line is one record. */
	public static final Gson COMPACT = strictEnums(new GsonBuilder().disableHtmlEscaping()).create();

	private ConfigTools() {}

	private static Gson buildGson() {
		GsonBuilder builder = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting();
		CUSTOM_JSON_ADAPTERS.forEach(builder::registerTypeAdapter);
		STRICT_INTEGRAL_DESERIALIZERS.forEach(builder::registerTypeAdapter);
		return strictEnums(builder).create();
	}

	private static Gson buildHumanGson() {
		GsonBuilder builder = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting();
		CUSTOM_JSON_ADAPTERS.forEach(builder::registerTypeAdapter);
		STRICT_INTEGRAL_DESERIALIZERS.forEach(builder::registerTypeAdapter);
		return builder.registerTypeHierarchyAdapter(Enum.class, new HumanEnumTypeAdapter()).create();
	}

	/** Registers the strict enum adapter every durable-state Gson must carry, so unknown enum names fail loudly instead of deserializing to null. */
	private static GsonBuilder strictEnums(GsonBuilder builder) {
		return builder.registerTypeHierarchyAdapter(Enum.class, new StrictEnumTypeAdapter());
	}

	public static <T> Optional<T> read(Path path, Class<T> type) {
		if (!Files.isRegularFile(path)) return Optional.empty();
		return Optional.of(deserialize(readTree(path, type), type, GSON));
	}

	/**
	 * Reads like {@link #read}, letting the document's reader rewrite an older persisted shape on the parsed tree
	 * before binding - the seam for shapes whose bytes can never converge on disk, because a mirror keeps the served
	 * bytes verbatim behind its etag and a content-addressed object's hash is its address.
	 */
	public static <T> Optional<T> read(Path path, Class<T> type, Consumer<JsonObject> legacyShapes) {
		if (!Files.isRegularFile(path)) return Optional.empty();
		return Optional.of(deserialize(legacyShapes(readTree(path, type), legacyShapes), type, GSON));
	}

	private static JsonElement readTree(Path path, Class<?> type) {
		String json;
		try {
			json = Files.readString(path, StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new ConfigException("Failed to read configuration " + path.toAbsolutePath().normalize(), e);
		}
		return parseTree(json, type);
	}

	private static JsonElement legacyShapes(JsonElement tree, Consumer<JsonObject> legacyShapes) {
		if (tree.isJsonObject()) legacyShapes.accept(tree.getAsJsonObject());
		return tree;
	}

	public static <T> T readOrCreate(Path path, Class<T> type, Supplier<T> defaults) {
		Optional<T> existing = read(path, type);
		if (existing.isPresent()) return existing.get();
		T value = defaults.get();
		try {
			writeAtomic(path, value);
			return value;
		} catch (IOException e) {
			throw new ConfigException("Failed to create configuration " + path.toAbsolutePath().normalize(), e);
		}
	}

	/**
	 * Reads one persisted-but-rebuildable state document: a missing file reads as empty, unusable content (including a
	 * non-regular path occupying the name) is set aside as evidence and also reads as empty, extra keys are absorbed
	 * with no log and no rewrite, and only real IO trouble of a regular file propagates. The mapper folds every content
	 * validation in; the state's owner stays the sole authority on what its document must look like. A failed aside is
	 * IO trouble, never empty. This leniency is for machine-written state only - user-owned config files take the
	 * strict {@link #read} path, which never sets anything aside.
	 */
	public static <F, S> Optional<S> readState(Path path, Class<F> type, String description, Function<F, S> fromFields) throws IOException {
		return readPersisted(path, type, description, fromFields, PersistFate.REBUILDABLE);
	}

	/**
	 * Reads one rebuildable cache document: a missing file reads as empty, unusable content is deleted and also reads
	 * as empty, extra keys are absorbed with no log and no rewrite, and only real IO trouble of a regular file
	 * propagates. A failed delete is IO trouble, never empty.
	 */
	public static <F, S> Optional<S> readCached(Path path, Class<F> type, String description, Function<F, S> fromFields) throws IOException {
		return readPersisted(path, type, description, fromFields, PersistFate.CACHE);
	}

	/**
	 * Reads unique client history (baseline, vault, overlay tombstones, the active pointer): missing still means
	 * never written, and unusable content fails this boot in place. No aside happens, so the evidence stays where
	 * the owner wrote it and every later boot keeps failing with the same cause instead of reading the history as
	 * empty; moving, fixing, or deleting the file is the explicit human decision that unblocks the next boot. Real
	 * IO trouble of a regular file propagates the same way.
	 */
	public static <F, S> Optional<S> readUnique(Path path, Class<F> type, String description, Function<F, S> fromFields) throws IOException {
		return readPersisted(path, type, description, fromFields, PersistFate.UNIQUE);
	}

	private enum PersistFate {
		REBUILDABLE, UNIQUE, CACHE
	}

	private static <F, S> Optional<S> readPersisted(Path path, Class<F> type, String description, Function<F, S> fromFields, PersistFate fate) throws IOException {
		if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
		if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
			IOException unusable = new IOException(description + " is not a regular file: " + path);
			return discardUnusable(path, description, unusable, fate);
		}
		try {
			return Optional.of(fromFields.apply(readDocument(path, type, description)));
		} catch (IOException e) {
			throw e;
		} catch (RuntimeException e) {
			return discardUnusable(path, description, e, fate);
		}
	}

	private static <S> Optional<S> discardUnusable(Path path, String description, Exception cause, PersistFate fate) throws IOException {
		if (fate == PersistFate.UNIQUE) throw cause instanceof IOException io ? io : new IOException(description + " is unusable; it fails every boot until a human moves, fixes, or deletes it: " + path, cause);
		if (fate == PersistFate.CACHE) {
			try {
				DurableFiles.discard(path);
			} catch (IOException discardFailure) {
				discardFailure.addSuppressed(cause);
				throw new IOException(description + " is unusable and could not be discarded: " + path, discardFailure);
			}
			return Optional.empty();
		}
		DurableFiles.setAside(path, description, cause);
		return Optional.empty();
	}

	/** Reads one regular file as JSON without wrapping physical IO in {@link ConfigException}. */
	private static <T> T readDocument(Path path, Class<T> type, String description) throws IOException {
		String json = Files.readString(path, StandardCharsets.UTF_8);
		if (json.isBlank()) throw new ConfigParseException(description + " is empty: " + path);
		return deserialize(parseTree(json, type), type, GSON);
	}

	public static <T> T parse(String json, Class<T> type) {
		return deserialize(parseTree(json, type), type, GSON);
	}

	/** Binds an already parsed tree, for a reader that inspected the document itself before deciding which shape to bind. */
	public static <T> T parse(JsonElement tree, Class<T> type) {
		return deserialize(tree, type, GSON);
	}

	/** Parses like {@link #parse}, with the same reader-supplied rewrite of older persisted shapes as {@link #read(Path, Class, Consumer)}. */
	public static <T> T parse(String json, Class<T> type, Consumer<JsonObject> legacyShapes) {
		return deserialize(legacyShapes(parseTree(json, type), legacyShapes), type, GSON);
	}

	/** Human {@code .conf} JSON: enum names match without regard to case, unknown names still fail. */
	public static <T> T parseHuman(String json, Class<T> type) {
		return deserialize(parseTree(json, type), type, HUMAN);
	}

	private static JsonElement parseTree(String json, Class<?> type) {
		if (json == null) throw new ConfigParseException("Configuration JSON is null");
		try {
			return JsonParser.parseString(json);
		} catch (JsonParseException e) {
			throw new ConfigParseException("Invalid JSON for " + type.getSimpleName(), e);
		}
	}

	private static <T> T deserialize(JsonElement tree, Class<T> type, Gson gson) {
		try {
			T value = gson.fromJson(tree, type);
			if (value == null) throw new ConfigParseException("Configuration JSON produced null for " + type.getSimpleName());
			return value;
		} catch (JsonParseException e) {
			throw new ConfigParseException("Invalid JSON for " + type.getSimpleName(), e);
		}
	}

	/** JSON paths present in the document that match no field of the target class, so Gson silently drops them; empty for invalid JSON, which {@link #parse} reports instead. */
	public static List<String> unknownKeys(String json, Class<?> type) {
		try {
			return unknownKeys(JsonParser.parseString(json), type);
		} catch (JsonParseException e) {
			return List.of();
		}
	}

	private static List<String> unknownKeys(JsonElement tree, Class<?> type) {
		List<String> unknown = new ArrayList<>();
		collectUnknownKeys(tree, type, "", unknown);
		return unknown;
	}

	/**
	 * Walks one JSON document against a type and collects the paths that match no field. Public so an
	 * {@link UnknownKeyScanner} can hand the generic reflection back in for the parts of its shape that are plain.
	 */
	public static void collectUnknownKeys(JsonElement element, Type type, String prefix, List<String> unknown) {
		if (type instanceof ParameterizedType parameterized) {
			Class<?> raw = (Class<?>) parameterized.getRawType();
			Type[] arguments = parameterized.getActualTypeArguments();
			if (element.isJsonArray() && Collection.class.isAssignableFrom(raw)) {
				JsonArray array = element.getAsJsonArray();
				for (int index = 0; index < array.size(); index++) collectUnknownKeys(array.get(index), arguments[0], prefix + "[" + index + "]", unknown);
			} else if (element.isJsonObject() && Map.class.isAssignableFrom(raw) && arguments[0] == String.class) {
				for (var entry : element.getAsJsonObject().entrySet()) collectUnknownKeys(entry.getValue(), arguments[1], prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey(), unknown);
			}
			return;
		}
		if (!(type instanceof Class<?> raw) || !element.isJsonObject()) return;
		if (OPAQUE_JSON_TYPES.contains(raw)) {
			// reflection cannot read a custom-JSON shape, so the type itself keeps the unknown-key warning honest
			if (CUSTOM_JSON_ADAPTERS.get(raw) instanceof UnknownKeyScanner scanner) scanner.collectUnknownKeys(element, prefix, unknown);
			return;
		}
		if (!isInspectable(raw)) return;
		Map<String, Field> fields = jsonFieldNames(raw);
		for (var entry : element.getAsJsonObject().entrySet()) {
			String path = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
			Field field = fields.get(entry.getKey());
			if (field == null) unknown.add(path);
			else collectUnknownKeys(entry.getValue(), field.getGenericType(), path, unknown);
		}
	}

	/** Types key-reflection may not inspect, derived from the {@link #CUSTOM_JSON_ADAPTERS} registry; JSON primitives are excluded separately. */
	private static final Set<Class<?>> OPAQUE_JSON_TYPES = CUSTOM_JSON_ADAPTERS.keySet();

	/**
	 * A custom-JSON type whose shape reflection cannot read keeps its unknown-key warning by walking its own members
	 * and calling {@link #collectUnknownKeys} back for the parts of its shape that are plain.
	 */
	public interface UnknownKeyScanner {
		void collectUnknownKeys(JsonElement element, String prefix, List<String> unknown);
	}

	private static boolean isInspectable(Class<?> raw) {
		return !raw.isPrimitive() && !raw.isArray() && !raw.isEnum() && !raw.isInterface() && !OPAQUE_JSON_TYPES.contains(raw) && raw != String.class && raw != Boolean.class
				&& raw != Character.class && !Number.class.isAssignableFrom(raw);
	}

	/** Per-class JSON name to field maps, cached because a single document scan revisits the same class at every nested JSON object. */
	private static final ConcurrentHashMap<Class<?>, Map<String, Field>> JSON_FIELDS = new ConcurrentHashMap<>();

	private static Map<String, Field> jsonFieldNames(Class<?> raw) {
		return JSON_FIELDS.computeIfAbsent(raw, type -> {
			Map<String, Field> names = new HashMap<>();
			for (Field field : type.getDeclaredFields()) {
				if (Modifier.isStatic(field.getModifiers()) || Modifier.isTransient(field.getModifiers()) || field.isSynthetic()) continue;
				SerializedName serializedName = field.getAnnotation(SerializedName.class);
				if (serializedName == null) names.put(field.getName(), field);
				else {
					names.put(serializedName.value(), field);
					for (String alternate : serializedName.alternate()) names.put(alternate, field);
				}
			}
			return names;
		});
	}

	/** Machine-read durable documents serialize compact: nobody hand-edits them, and their bytes are written and re-parsed per apply. */
	public static void writeAtomicCompact(Path path, Object value) throws IOException {
		DurableFiles.writeAtomic(path, COMPACT.toJson(value).getBytes(StandardCharsets.UTF_8));
	}

	public static void writeAtomic(Path path, Object value) throws IOException {
		OsPaths.requirePublishableConfig(path);
		DurableFiles.writeAtomic(path, GSON.toJson(value).getBytes(StandardCharsets.UTF_8));
	}

	/** Publishes rebuildable cache records: atomic replace without any fsync, because a lost or torn write only costs a recompute. */
	public static void writeCached(Path path, Object value) throws IOException {
		OsPaths.requirePublishableConfig(path);
		DurableFiles.writeVolatile(path, GSON.toJson(value).getBytes(StandardCharsets.UTF_8));
	}

	private static class InetSocketAddressTypeAdapter implements JsonSerializer<InetSocketAddress> {
		@Override
		public JsonElement serialize(InetSocketAddress source, Type type, JsonSerializationContext context) {
			return new JsonPrimitive(AddressHelpers.formatAddress(source));
		}
	}

	private static class ConnectionInfoTypeAdapter implements JsonSerializer<ConnectionJsons.ConnectionInfo>, JsonDeserializer<ConnectionJsons.ConnectionInfo> {
		@Override
		public JsonElement serialize(ConnectionJsons.ConnectionInfo source, Type type, JsonSerializationContext context) {
			JsonObject object = new JsonObject();
			if (source.origin != null) object.addProperty("origin", AddressHelpers.formatAddress(source.origin));
			if (source.endpoint != null) object.addProperty("endpoint", AddressHelpers.formatAddress(source.endpoint));
			object.add("connectionMode", context.serialize(source.connectionMode));
			if (!source.approvedOrigins().isEmpty()) {
				JsonArray approved = new JsonArray();
				source.approvedOrigins().forEach(approved::add);
				object.add("approvedOrigins", approved);
			}
			return object;
		}

		@Override
		public ConnectionJsons.ConnectionInfo deserialize(JsonElement json, Type type, JsonDeserializationContext context) throws JsonParseException {
			if (!json.isJsonObject()) throw new JsonParseException("ConnectionInfo must be an object");
			JsonObject object = json.getAsJsonObject();
			try {
				InetSocketAddress origin = parseAddress(object, "origin", "serverAddress", true);
				InetSocketAddress endpoint = parseAddress(object, "endpoint", "hostAddress", false);
				JsonElement modeElement = object.get("connectionMode");
				ModpackConnectionMode connectionMode = modeElement == null || modeElement.isJsonNull()
						? ModpackConnectionMode.HOLEPUNCH
						: context.deserialize(modeElement, ModpackConnectionMode.class);
				ConnectionJsons.ConnectionInfo connection = new ConnectionJsons.ConnectionInfo(origin, endpoint, connectionMode, null);
				JsonElement approved = object.get("approvedOrigins");
				if (approved != null && approved.isJsonArray()) for (JsonElement element : approved.getAsJsonArray()) if (element.isJsonPrimitive()) connection.approveOrigin(element.getAsString());
				return connection;
			} catch (IllegalArgumentException e) {
				throw new JsonParseException("Invalid ConnectionInfo", e);
			}
		}

		private InetSocketAddress parseAddress(JsonObject object, String name, String alternate, boolean origin) {
			JsonElement value = object.has(name) ? object.get(name) : object.get(alternate);
			if (value == null || value.isJsonNull()) return null;
			return origin ? AddressHelpers.parseOrigin(value.getAsString()) : AddressHelpers.parseEndpoint(value.getAsString());
		}
	}

	private static class CertificateTrustEntryTypeAdapter implements JsonDeserializer<ConnectionJsons.CertificateTrustEntry> {
		@Override
		public ConnectionJsons.CertificateTrustEntry deserialize(JsonElement json, Type type, JsonDeserializationContext context) throws JsonParseException {
			if (json.isJsonPrimitive()) return new ConnectionJsons.CertificateTrustEntry(json.getAsString(), ConnectionJsons.Reason.TOFU.name());
			var object = json.getAsJsonObject();
			String reason = object.has("reason") ? object.get("reason").getAsString() : ConnectionJsons.Reason.TOFU.name();
			return new ConnectionJsons.CertificateTrustEntry(object.get("fingerprint").getAsString(), reason);
		}
	}

	/** What the stream reader ({@code JsonReader#nextInt}) yields for a literal read as an {@code int}: narrowing to int must lose nothing, or the read fails. */
	private static int streamInt(String literal) {
		double value = Double.parseDouble(literal);
		int narrowed = (int) value;
		if (narrowed != value) throw new NumberFormatException("Expected an int but was " + literal);
		return narrowed;
	}

	/**
	 * What the stream reader ({@code JsonReader#nextLong}) yields for a literal read as a {@code long}: whole literals keep full precision, anything else must narrow to long without loss. The exact decimal path matters
	 * at the boundary: {@code (long)} would saturate 2^63 to Long.MAX_VALUE and then compare equal to its own double.
	 */
	private static long streamLong(String literal) {
		try {
			return Long.parseLong(literal);
		} catch (NumberFormatException notAWholeLiteral) {
			try {
				return new BigDecimal(literal).longValueExact();
			} catch (NumberFormatException | ArithmeticException lostOrFractional) {
				throw new NumberFormatException("Expected a long but was " + literal);
			}
		}
	}

	/**
	 * Enforces the stream reader's number grammar on integral fields deserialized from a parsed tree, where Gson 2.8.9's
	 * own adapters would otherwise read the tree's numbers leniently and accept what the string path has always refused.
	 */
	private static final class StrictIntegralDeserializer implements JsonDeserializer<Number> {
		static final StrictIntegralDeserializer BYTE = new StrictIntegralDeserializer("an int", literal -> (byte) streamInt(literal));
		static final StrictIntegralDeserializer SHORT = new StrictIntegralDeserializer("an int", literal -> (short) streamInt(literal));
		static final StrictIntegralDeserializer INT = new StrictIntegralDeserializer("an int", ConfigTools::streamInt);
		static final StrictIntegralDeserializer LONG = new StrictIntegralDeserializer("a long", ConfigTools::streamLong);

		private final String expected;
		private final Function<String, Number> reader;

		private StrictIntegralDeserializer(String expected, Function<String, Number> reader) {
			this.expected = expected;
			this.reader = reader;
		}

		@Override
		public Number deserialize(JsonElement json, Type type, JsonDeserializationContext context) {
			if (json.isJsonNull()) return null;
			if (!json.isJsonPrimitive() || json.getAsJsonPrimitive().isBoolean()) throw new IllegalStateException("Expected " + expected + " but was " + token(json));
			try {
				return reader.apply(json.getAsString());
			} catch (NumberFormatException e) {
				throw new JsonSyntaxException(e);
			}
		}

		private static String token(JsonElement json) {
			if (json.isJsonObject()) return "BEGIN_OBJECT";
			if (json.isJsonArray()) return "BEGIN_ARRAY";
			return "BOOLEAN";
		}
	}

	/**
	 * Matches one enum constant by name or {@code @SerializedName}, ignoring case but not membership; unknown names fail the parse. A human types configs by hand, so case never decides membership - it only forgives it.
	 */
	public static <E extends Enum<E>> E enumConstant(Class<E> type, String name) {
		try {
			return Enum.valueOf(type, name);
		} catch (IllegalArgumentException exactMiss) {
			for (E constant : type.getEnumConstants()) {
				if (constant.name().equalsIgnoreCase(name)) return constant;
				SerializedName serializedName = serializedAnnotation(type, constant.name());
				if (serializedName != null && (serializedName.value().equalsIgnoreCase(name) || containsIgnoreCase(serializedName.alternate(), name))) return constant;
			}
			throw new ConfigParseException("Unknown " + type.getSimpleName() + " value '" + name + "'");
		}
	}

	/**
	 * One enum constant of a durable document, by exact name. A state document reading "holepunch" where it wrote
	 * "HOLEPUNCH" is corrupt, and this adapter is the tripwire that says so: refusing loudly is the whole point, so it
	 * refuses instead of guessing, and it reports the failure as the parse error it is rather than leaving every caller
	 * to wrap an IllegalArgumentException.
	 */
	public static final class StrictEnumTypeAdapter implements JsonDeserializer<Enum<?>> {
		@Override
		@SuppressWarnings({"unchecked", "rawtypes"})
		public Enum<?> deserialize(JsonElement json, Type type, JsonDeserializationContext context) throws JsonParseException {
			if (!json.isJsonPrimitive()) throw new JsonParseException("Enum " + ((Class<?>) type).getSimpleName() + " value must be a string name");
			String name = json.getAsString();
			try {
				return Enum.valueOf((Class<? extends Enum>) type, name);
			} catch (IllegalArgumentException unknown) {
				throw new JsonParseException("Unknown " + ((Class<?>) type).getSimpleName() + " value '" + name + "'", unknown);
			}
		}
	}

	/** Human config enums: the same membership as {@link StrictEnumTypeAdapter}, matched without regard to case. */
	public static final class HumanEnumTypeAdapter implements JsonDeserializer<Enum<?>> {
		@Override
		@SuppressWarnings({"unchecked", "rawtypes"})
		public Enum<?> deserialize(JsonElement json, Type type, JsonDeserializationContext context) throws JsonParseException {
			if (!json.isJsonPrimitive()) throw new JsonParseException("Enum " + ((Class<?>) type).getSimpleName() + " value must be a string name");
			try {
				return enumConstant((Class<? extends Enum>) type, json.getAsString());
			} catch (ConfigParseException e) {
				throw new JsonParseException(e.getMessage(), e);
			}
		}
	}

	/** A flag that must be a real boolean: Gson's lenient getAsBoolean reads "yes" as false, which would silently drop a setting the operator wrote. */
	public static boolean strictBoolean(JsonObject json, String key, String context) {
		JsonElement element = json.get(key);
		if (element == null) return false;
		if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) throw new ConfigParseException(context + " must have a boolean '" + key + "', got " + element);
		return element.getAsBoolean();
	}

	private static SerializedName serializedAnnotation(Class<?> type, String constantName) {
		try {
			return type.getField(constantName).getAnnotation(SerializedName.class);
		} catch (NoSuchFieldException e) {
			return null;
		}
	}

	private static boolean containsIgnoreCase(String[] values, String name) {
		for (String value : values) if (value.equalsIgnoreCase(name)) return true;
		return false;
	}

	public static class ConfigException extends RuntimeException {
		public ConfigException(String message) {
			super(message);
		}

		public ConfigException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	/** A configuration file's content is unparseable: wrong JSON shape, unknown value, or unusable result; distinct from IO trouble so callers can move broken files aside without hiding read failures. */
	public static class ConfigParseException extends ConfigException {
		public ConfigParseException(String message) {
			super(message);
		}

		public ConfigParseException(String message, Throwable cause) {
			super(message, cause);
		}
	}
}
