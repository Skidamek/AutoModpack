package pl.skidam.automodpack_core.loader;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.tomledit.ParseResult;
import pl.skidam.tomledit.TomlEdit;
import pl.skidam.tomledit.TomlValue;

/**
 * The one jar extractor behind {@link JarFacts}. It opens each archive once as a {@link ZipFile}, reads the metadata
 * the running loader prefers, and answers every fact the value carries. Nothing outside this package calls it
 * directly: callers hold {@link JarFacts} or ask {@link ModFileCache} for the cached copy.
 */
final class FileInspection {
	private static final Logger LOGGER = LogManager.getLogger(FileInspection.class);

	private static final Set<String> LOADER_ARTIFACT_TYPES = Set.of("GAMELIBRARY", "LIBRARY", "LANGPROVIDER");
	private static final String MANIFEST_PATH = "META-INF/MANIFEST.MF";
	private static final String JARJAR_PREFIX = "META-INF/jarjar/";

	private FileInspection() {}

	/**
	 * Legacy Forge displayTest, strictest entry wins. Only {@code META-INF/mods.toml} carries the key; NeoForge dropped it.
	 */
	private enum DisplayTest {
		IGNORE_SERVER_VERSION, IGNORE_ALL_VERSION, MATCH_VERSION, NONE;

		static DisplayTest byName(String name) {
			if (name == null) return null;
			String trimmed = name.trim().toUpperCase(Locale.ROOT);
			return Arrays.stream(values()).filter(test -> test.name().equals(trimmed)).findFirst().orElse(null);
		}

		boolean permitsClientAbsence() {
			return this == IGNORE_SERVER_VERSION || this == IGNORE_ALL_VERSION;
		}
	}

	private record ModMetadata(
			String modId,
			String version,
			Set<String> provides,
			Set<String> deps,
			ModEnvironment environment,
			Set<String> declaredJars,
			DisplayTest displayTest) {
		ModMetadata {
			declaredJars = declaredJars == null ? Set.of() : Set.copyOf(declaredJars);
		}
	}

	private record LoaderMetadata(String loader, String path) {}

	/** Every recognized mod-metadata location, in probe order. */
	private static final List<LoaderMetadata> METADATA_LOCATIONS = List.of(
			new LoaderMetadata("neoforge", "META-INF/neoforge.mods.toml"),
			new LoaderMetadata("fabric", "fabric.mod.json"), new LoaderMetadata("forge", "META-INF/mods.toml"));

	static String getLoader() {
		Environment environment = Environment.installed();
		return environment == null ? null : environment.loader();
	}

	static JarFacts inspect(Path file, FileCache cache) {
		return inspect(file, null, cache);
	}

	/** Same as {@link #inspect(Path, FileCache)}, reusing a caller-verified SHA-1 so CAS objects are never re-hashed. */
	static JarFacts inspect(Path file, String knownHash, FileCache cache) {
		if (isJarInvalid(file)) return JarFacts.absent();

		String hash = knownHash != null && HashUtils.isSha1(knownHash) ? HashUtils.normalizeSha1(knownHash)
				: FileIntegrity.identityHash(file, cache);
		if (hash == null) {
			LOGGER.error("Failed to get hash for file: {}", file);
			return JarFacts.absent();
		}
		return facts(file, hash);
	}

	/** One mount without hashing, for a caller that only needs the classification and the loader set. */
	static JarFacts inspectWithoutHash(Path file) {
		return facts(file, null);
	}

	/** Whether the file is a mod or an early-service jar, with no cache and no metadata: for loader call sites that only need the yes. */
	static boolean isMod(Path file) {
		if (isJarInvalid(file)) return false;
		try (ZipFile zip = open(file)) {
			return getModMetadata(zip) != null || !getServices(zip, LoaderServicePaths.ALL_SERVICES).isEmpty()
					|| isLoaderArtifact(zip) || hasJarJarMod(zip);
		} catch (IOException e) {
			return false;
		}
	}

	/**
	 * One open answers every fact about the file. When the jar describes itself, the JarJar probe stops at the first
	 * nested mod instead of parsing the whole nested tree (P1-22); only a metadata-free wrapper walks every nested jar.
	 */
	private static JarFacts facts(Path file, String hash) {
		if (isJarInvalid(file)) return JarFacts.absent();

		try (ZipFile zip = open(file)) {
			ModMetadata meta = getModMetadata(zip);
			Set<String> services = getServices(zip, LoaderServicePaths.ALL_SERVICES);
			boolean loaderArtifact = isLoaderArtifact(zip);
			JarFacts described = meta == null ? null : completeMod(zip, meta, hash, file);
			if (described != null) {
				return described.withIncomingFacts(
						services, compatibleLoaders(zip, !services.isEmpty(), loaderArtifact, hasJarJarMod(zip)));
			}

			List<JarFacts> nested = scanJarJarMods(zip);
			JarFacts single = singleCompleteJarJarMod(nested, hash, file);
			Set<String> loaders = compatibleLoaders(zip, !services.isEmpty(), loaderArtifact, !nested.isEmpty());
			if (single != null) return single.withIncomingFacts(services, loaders);
			return JarFacts.absent(!services.isEmpty() || loaderArtifact || !nested.isEmpty(), services, loaders);
		} catch (IOException e) {
			LOGGER.debug("Failed to inspect mod file: {}", file);
			return JarFacts.absent();
		}
	}

	private static JarFacts completeMod(ZipFile zip, ModMetadata meta, String hash, Path file) {
		if (meta.modId() == null) return null;
		if (meta.version() == null) {
			LOGGER.error("Incomplete mod info for file: {} (ID: {}, Ver: {})", file, meta.modId(), meta.version());
			return null;
		}
		Set<String> ids = new HashSet<>(meta.provides());
		ids.add(meta.modId());
		// Only a client-optional display test can be overruled by nested jars; every other answer is final without listing them.
		boolean nested = meta.displayTest() != null && meta.displayTest().permitsClientAbsence()
				&& !jarJarEntries(zip).isEmpty();
		return new JarFacts(
				true, ids, hash, meta.version(), file, meta.deps(), scanForNestedMods(zip, meta.declaredJars()),
				meta.modId(), meta.environment(), clientPresence(meta.displayTest(), nested), Set.of(), Set.of());
	}

	/** The direct {@code META-INF/jarjar} jar entries, as the zipfs directory stream used to list them. */
	private static List<? extends ZipEntry> jarJarEntries(ZipFile zip) {
		return zip.stream()
				.filter(
						entry -> !entry.isDirectory() && JarUtils.hasJarExtension(entry.getName())
								&& entry.getName().startsWith(JARJAR_PREFIX)
								&& entry.getName().indexOf('/', JARJAR_PREFIX.length()) < 0)
				.toList();
	}

	/** Reads one nested entry, logging and skipping an unreadable jar; {@code null} is not a mod. */
	private static JarFacts readNested(ZipFile zip, ZipEntry entry) {
		try (InputStream is = zip.getInputStream(entry)) {
			return readModFromStream(Path.of(entry.getName()), is);
		} catch (IOException e) {
			LOGGER.debug("Skipping unreadable JarJar nested jar: {}", entry.getName(), e);
			return null;
		}
	}

	/** The existence probe that stops at the first nested mod, never parsing the whole nested tree when the root describes itself. */
	private static boolean hasJarJarMod(ZipFile zip) {
		for (ZipEntry nested : jarJarEntries(zip)) {
			if (readNested(zip, nested) != null) return true;
		}
		return false;
	}

	private static List<JarFacts> scanJarJarMods(ZipFile zip) {
		List<JarFacts> mods = new ArrayList<>();
		for (ZipEntry entry : jarJarEntries(zip)) {
			JarFacts nested = readNested(zip, entry);
			if (nested != null) mods.add(nested);
		}
		return mods;
	}

	private static JarFacts singleCompleteJarJarMod(List<JarFacts> jarJarMods, String hash, Path file) {
		JarFacts complete = null;
		for (JarFacts nested : jarJarMods) {
			if (!nested.hasMetadata() || nested.version() == null) continue;
			if (complete != null) return null;
			complete = nested;
		}
		if (complete == null) return null;
		return new JarFacts(
				true, complete.ids(), hash, complete.version(), file, complete.deps(), complete.nestedMods(),
				complete.id(), complete.environment(), complete.clientPresence(), Set.of(), Set.of());
	}

	/**
	 * The one definition of which loaders take a jar: the loader whose metadata file it ships, and Forge and NeoForge for any jar they discover without one of their own (loader services, an FMLModType loader artifact,
	 * or a JarJar nested mod).
	 */
	private static Set<String> compatibleLoaders(
			ZipFile zip,
			boolean shipsServices,
			boolean loaderArtifact,
			boolean jarJarMod) {
		Set<String> loaders = new HashSet<>();
		for (LoaderMetadata location : METADATA_LOCATIONS) {
			if (zip.getEntry(location.path()) != null) loaders.add(location.loader());
		}
		if (shipsServices || loaderArtifact || jarJarMod) {
			loaders.add("forge");
			loaders.add("neoforge");
		}
		return loaders;
	}

	/** The version a mod jar declares, read without hashing or a cache; early boot uses this. */
	static String getModVersion(Path file) {
		if (isJarInvalid(file)) return null;
		try (ZipFile zip = open(file)) {
			ModMetadata meta = getModMetadata(zip);
			return meta == null ? null : meta.version();
		} catch (IOException e) {
			LOGGER.error("Error reading mod file {}: {}", file, e.getMessage());
			return null;
		}
	}

	private static boolean isJarInvalid(Path file) {
		if (file == null || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return true;
		if (JarUtils.hasJarExtension(file)) return false;
		try (InputStream input = Files.newInputStream(file)) {
			int first = input.read();
			int second = input.read();
			int third = input.read();
			int fourth = input.read();
			return !(first == 'P' && second == 'K'
					&& ((third == 3 && fourth == 4) || (third == 5 && fourth == 6) || (third == 7 && fourth == 8)));
		} catch (IOException e) {
			return true;
		}
	}

	private static ZipFile open(Path file) throws IOException {
		return new ZipFile(file.toFile(), StandardCharsets.UTF_8);
	}

	/** Scans the declared nested JAR entries directly by path instead of walking every entry in the archive. */
	private static Set<JarFacts> scanForNestedMods(ZipFile zip, Set<String> declaredJars) {
		if (declaredJars == null || declaredJars.isEmpty()) return Set.of();
		return declaredJars.stream()
				.filter(declared -> declared != null && !declared.isBlank())
				.map(declared -> zip.getEntry(entryName(declared)))
				.filter(entry -> entry != null && !entry.isDirectory() && JarUtils.hasJarExtension(entry.getName()))
				.map(entry -> readNested(zip, entry))
				.filter(Objects::nonNull)
				.collect(Collectors.toSet());
	}

	/** Reads a JAR from an InputStream (recursively) without mounting it as a FileSystem. */
	private static JarFacts readModFromStream(Path virtualPath, InputStream is) {

		// ZipInputStream must NOT close the underlying stream if it's a child stream
		ZipInputStream zis = new ZipInputStream(is);
		byte[] metadataBytes = null;
		String metadataName = null;
		String manifestVersion = null;
		Map<String, JarFacts> nestedChildren = new HashMap<>();

		try {
			for (ZipEntry entry; (entry = zis.getNextEntry()) != null;) {
				String name = entry.getName();
				if (isMetadataFilename(name)) {
					metadataName = name;
					metadataBytes = zis.readAllBytes();
				} else if (MANIFEST_PATH.equals(name)) {
					manifestVersion = new Manifest(new ByteArrayInputStream(zis.readAllBytes())).getMainAttributes()
							.getValue("Implementation-Version");
				} else if (JarUtils.hasJarExtension(name)) {
					// Wrap ZIS to protect current stream position
					JarFacts child = readModFromStream(virtualPath.resolve(name), new FilterInputStream(zis) {
						@Override
						public void close() {}
					});
					if (child != null) nestedChildren.put(name, child);
				}
			}
		} catch (IOException e) {
			LOGGER.debug("Error processing stream for {}", virtualPath);
		}

		ModMetadata metadata = null;
		if (metadataBytes != null && metadataName.endsWith(".toml")) {
			metadata = parseTomlMetadata(metadataBytes, metadataName.endsWith("neoforge.mods.toml"), manifestVersion);
		} else if (metadataBytes != null) {
			metadata = parseJsonMetadata(
					new BufferedReader(new StringReader(new String(metadataBytes, StandardCharsets.UTF_8))));
		}
		if (metadata == null || metadata.modId() == null) return null;

		Set<String> ids = new HashSet<>(metadata.provides());
		ids.add(metadata.modId());
		Set<String> declaredJars = metadata.declaredJars();
		Set<JarFacts> nestedMods = nestedChildren.entrySet()
				.stream()
				.filter(child -> declaredJars.contains(child.getKey()))
				.map(Map.Entry::getValue)
				.collect(Collectors.toSet());
		return new JarFacts(
				true, ids, null, metadata.version(), virtualPath, metadata.deps(), nestedMods, metadata.modId(),
				metadata.environment(), clientPresence(metadata.displayTest(), false), Set.of(), Set.of());
	}

	/** The same probe from an already-open archive, so a caller that reads services does not mount the jar again. */
	static boolean hasNestedModWithSameId(ZipFile zip) {
		ModMetadata metadata = getModMetadata(zip);
		if (metadata == null || metadata.modId() == null) return false;

		Set<String> rootIds = new HashSet<>(metadata.provides());
		rootIds.add(metadata.modId());
		return zip.stream()
				.filter(entry -> !entry.isDirectory() && JarUtils.hasJarExtension(entry.getName()))
				.map(entry -> readNested(zip, entry))
				.anyMatch(nested -> nested != null && !Collections.disjoint(rootIds, nested.ids()));
	}

	private static ModMetadata getModMetadata(ZipFile zip) {
		String metaPath = getMetadataPath(zip);
		ZipEntry entry = metaPath == null ? null : zip.getEntry(metaPath);
		if (entry == null) return null;
		try {
			if (metaPath.endsWith(".toml")) {
				try (InputStream in = zip.getInputStream(entry)) {
					String manifestVersion = manifestAttribute(zip, "Implementation-Version");
					boolean neoforgeSemantics = Path.of(metaPath).getFileName().toString().equals("neoforge.mods.toml");
					return parseTomlMetadata(in.readAllBytes(), neoforgeSemantics, manifestVersion);
				}
			}
			try (BufferedReader reader = new BufferedReader(
					new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8))) {
				return parseJsonMetadata(reader);
			}
		} catch (IOException e) {
			LOGGER.error("Error parsing metadata {}: {}", metaPath, e.getMessage());
			return null;
		}
	}

	private static String manifestAttribute(ZipFile zip, String key) {
		ZipEntry entry = zip.getEntry(MANIFEST_PATH);
		if (entry == null) return null;
		try (InputStream in = zip.getInputStream(entry)) {
			return new Manifest(in).getMainAttributes().getValue(key);
		} catch (IOException e) {
			LOGGER.debug("Could not read {} from {}", key, zip.getName(), e);
			return null;
		}
	}

	private static boolean isLoaderArtifact(ZipFile zip) {
		String type = manifestAttribute(zip, "FMLModType");
		return type != null && !type.isBlank() && LOADER_ARTIFACT_TYPES.contains(type.strip().toUpperCase(Locale.ROOT));
	}

	private static ModMetadata parseTomlMetadata(byte[] bytes, boolean neoforgeSemantics, String jarVersion) {
		try {
			ParseResult parsed = TomlEdit.parse(bytes);
			if (!parsed.isOk()) {
				LOGGER.error("TOML Parse Error: {}", parsed.error());
				return null;
			}
			TomlValue.Table root = parsed.document().tree();
			List<TomlValue.Table> mods = tomlTables(root, "mods");
			if (mods.isEmpty()) return null;

			String modId = null;
			String version = "1";
			Set<String> provides = new HashSet<>();
			DisplayTest displayTest = null;
			for (TomlValue.Table mod : mods) {
				if (modId == null) modId = mod.getString("modId").orElse(null);
				version = tomlVersion(mod, version, jarVersion);
				provides.addAll(stringArray(mod.getArray("provides").orElse(null)));
				// Legacy Forge reads displayTest per mod entry and refuses unknown values; NeoForge dropped the key
				// entirely, so only mods.toml promises anything by it. A multi-mod jar keeps its strictest entry.
				if (!neoforgeSemantics) {
					displayTest = strictest(displayTest, displayTestOf(mod.getString("displayTest").orElse(null)));
				}
			}

			// [[dependencies.<modId>]] is keyed by the mod's own id. side on a minecraft/forge/neoforge row is which
			// physical side that dependency is checked on, not whether this jar loads on the client.
			Set<String> deps = modId == null ? Set.of() : tomlDeps(root, modId, neoforgeSemantics);
			return new ModMetadata(modId, version, provides, deps, ModEnvironment.UNIVERSAL, Set.of(), displayTest);
		} catch (Exception e) {
			LOGGER.error("TOML Parse Error: {}", e.getMessage());
			return null;
		}
	}

	private static String tomlVersion(TomlValue.Table mod, String fallback, String jarVersion) {
		String declared = mod.getString("version").orElse(null);
		if (declared == null) return fallback;
		if (!declared.equals("${file.jarVersion}")) return declared;
		return jarVersion == null || jarVersion.isBlank() ? fallback : jarVersion;
	}

	private static Set<String> tomlDeps(TomlValue.Table root, String modId, boolean neoforgeSemantics) {
		Set<String> deps = new HashSet<>();
		TomlValue.Table depRoot = root.getTable("dependencies").orElse(null);
		if (depRoot == null) return deps;
		for (TomlValue.Table dep : tomlTables(depRoot, modId)) {
			String depId = dep.getString("modId").orElse(null);
			if (depId != null && dependencyRequired(dep, neoforgeSemantics)) deps.add(depId);
		}
		return deps;
	}

	/**
	 * NeoForge 20.5+ reads neoforge.mods.toml, gates on type alone and never reads mandatory; legacy Forge reads
	 * META-INF/mods.toml and gates on mandatory (absent means true). Type wins when both exist. The metadata file names
	 * the semantics, so a jar parses the same on every loader, a fabric client planning a neoforge pack included.
	 */
	private static boolean dependencyRequired(TomlValue.Table dep, boolean neoforgeSemantics) {
		String type = dep.getString("type").orElse(null);
		if (type != null) return "required".equalsIgnoreCase(type);
		if (neoforgeSemantics) return true;
		return dep.getBoolean("mandatory").orElse(true);
	}

	private static Set<String> stringArray(TomlValue.Array array) {
		Set<String> values = new HashSet<>();
		if (array == null) return values;
		for (TomlValue element : array.elements()) {
			if (element instanceof TomlValue.Str s) values.add(s.value());
		}
		return values;
	}

	private static DisplayTest strictest(DisplayTest current, DisplayTest candidate) {
		return current == null || candidate.ordinal() > current.ordinal() ? candidate : current;
	}

	private static List<TomlValue.Table> tomlTables(TomlValue.Table parent, String key) {
		TomlValue.Array array = parent.getArray(key).orElse(null);
		if (array == null) return List.of();
		List<TomlValue.Table> out = new ArrayList<>();
		for (TomlValue elem : array.elements()) {
			if (elem instanceof TomlValue.Table t) out.add(t);
		}
		return out;
	}

	private static DisplayTest displayTestOf(String value) {
		if (value == null) return DisplayTest.MATCH_VERSION;
		DisplayTest test = DisplayTest.byName(value);
		return test == null ? DisplayTest.NONE : test;
	}

	private static ClientPresence clientPresence(DisplayTest displayTest, boolean shipsNestedJars) {
		if (displayTest == null) return ClientPresence.OPTIONAL;
		if (shipsNestedJars) return ClientPresence.REQUIRED;
		return displayTest.permitsClientAbsence() ? ClientPresence.OPTIONAL : ClientPresence.REQUIRED;
	}

	private static ModMetadata parseJsonMetadata(BufferedReader reader) {
		try {
			JsonObject json = ConfigTools.COMPACT.fromJson(reader, JsonObject.class);
			JsonElement depends = json.get("depends");
			return new ModMetadata(
					getJsonString(json, "id"), getJsonString(json, "version"), jsonArrayIds(json.get("provides")),
					depends != null && depends.isJsonObject() ? new HashSet<>(depends.getAsJsonObject().keySet())
							: jsonArrayIds(depends),
					json.has("environment") ? ModEnvironment.of(json.get("environment").getAsString())
							: ModEnvironment.UNIVERSAL,
					jsonJars(json), null);
		} catch (Exception e) {
			LOGGER.error("JSON Parse Error: {}", e.getMessage());
			return null;
		}
	}

	/** Ids from a fabric {@code provides} or {@code depends} array; an entry is a plain id or an object carrying one. */
	private static Set<String> jsonArrayIds(JsonElement element) {
		Set<String> ids = new HashSet<>();
		if (element == null || !element.isJsonArray()) return ids;
		for (JsonElement entry : element.getAsJsonArray()) {
			ids.add(entry.isJsonObject() ? entry.getAsJsonObject().get("id").getAsString() : entry.getAsString());
		}
		return ids;
	}

	private static Set<String> jsonJars(JsonObject json) {
		Set<String> declaredJars = new HashSet<>();
		JsonElement jars = json.get("jars");
		if (jars == null || !jars.isJsonArray()) return declaredJars;
		for (JsonElement element : jars.getAsJsonArray()) {
			JsonElement file = element.isJsonObject() ? element.getAsJsonObject().get("file") : null;
			if (file != null && file.isJsonPrimitive() && !file.getAsString().isBlank()) {
				declaredJars.add(file.getAsString());
			}
		}
		return declaredJars;
	}

	private static String getJsonString(JsonObject obj, String key) {
		return obj.has(key) ? obj.get(key).getAsString() : null;
	}

	private static String getMetadataPath(ZipFile zip) {
		String loader = getLoader();
		String preferredEntry = null;
		for (LoaderMetadata location : METADATA_LOCATIONS) {
			if (location.loader().equals(loader)) {
				preferredEntry = location.path();
				break;
			}
		}
		if (preferredEntry != null && zip.getEntry(preferredEntry) != null) return preferredEntry;
		for (LoaderMetadata location : METADATA_LOCATIONS) {
			if (!location.path().equals(preferredEntry) && zip.getEntry(location.path()) != null) {
				return location.path();
			}
		}
		return null;
	}

	/** Zip entry names never carry a leading slash; a caller's service path may. */
	static String entryName(String path) {
		return path.startsWith("/") ? path.substring(1) : path;
	}

	private static boolean isMetadataFilename(String name) {
		if (name == null) return false;
		String path = entryName(name);
		for (LoaderMetadata location : METADATA_LOCATIONS) {
			if (location.path().equals(path)) return true;
		}
		return false;
	}

	/**
	 * The {@code ofInterest} loader-service files this jar provides, both at its root and inside any
	 * {@code META-INF/jarjar} nested jars. Callers pass whichever set is relevant to them (e.g. a
	 * loader module's own known/handleable services) instead of a hardcoded loader namespace.
	 */
	static Set<String> getServices(ZipFile zip, Set<String> ofInterest) {
		Set<String> found = new HashSet<>();

		// Root entries
		for (String service : ofInterest) {
			if (zip.getEntry(entryName(service)) != null) found.add(service);
		}

		// Nested JARs in META-INF/jarjar (direct children, as the zipfs directory stream sees them)
		for (ZipEntry nested : jarJarEntries(zip)) collectNestedJarServices(zip, nested, ofInterest, found);

		return found;
	}

	private static void collectNestedJarServices(
			ZipFile zip,
			ZipEntry nestedJar,
			Set<String> known,
			Set<String> found) {
		try (InputStream is = zip.getInputStream(nestedJar);
				BufferedInputStream bis = new BufferedInputStream(is);
				ZipInputStream nested = new ZipInputStream(bis)) {

			ZipEntry entry;
			while ((entry = nested.getNextEntry()) != null) {
				String name = entryName(entry.getName());
				for (String service : known) {
					if (entryName(service).equals(name)) found.add(service);
				}
			}
		} catch (IOException e) {
			LOGGER.error("Error reading nested JAR {}: {}", nestedJar.getName(), e.getMessage());
		}
	}
}
