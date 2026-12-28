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
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
import pl.skidam.automodpack_core.text.PlainText;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.cstedit.ParseResult;
import pl.skidam.cstedit.Value;
import pl.skidam.tomledit.TomlDocument;
import pl.skidam.tomledit.TomlEdit;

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
	/** Where a jar tells FML which jars inside it to load; they can lie anywhere in it. */
	private static final String JARJAR_METADATA = JARJAR_PREFIX + "metadata.json";

	private FileInspection() {}

	/**
	 * Legacy Forge displayTest, strictest entry wins. Only {@code META-INF/mods.toml} carries the key; NeoForge dropped it.
	 */
	private enum DisplayTest {
		IGNORE_SERVER_VERSION, IGNORE_ALL_VERSION, MATCH_VERSION, NONE;

		/** What a mod entry declares: an absent key means {@link #MATCH_VERSION}, an unknown value {@link #NONE}. */
		static DisplayTest of(String declared) {
			if (declared == null) return MATCH_VERSION;
			String name = declared.trim().toUpperCase(Locale.ROOT);
			return Arrays.stream(values()).filter(test -> test.name().equals(name)).findFirst().orElse(NONE);
		}

		boolean permitsClientAbsence() {
			return this == IGNORE_SERVER_VERSION || this == IGNORE_ALL_VERSION;
		}
	}

	private record ModMetadata(
			String loader,
			String modId,
			String version,
			Set<String> provides,
			Set<String> deps,
			ModEnvironment environment,
			Set<String> declaredJars,
			DisplayTest displayTest,
			List<DeclaredMod> mods) {
		ModMetadata {
			declaredJars = declaredJars == null ? Set.of() : Set.copyOf(declaredJars);
		}

		/** The mod's own id and every id it provides. */
		Set<String> ids() {
			Set<String> ids = new HashSet<>(provides);
			ids.add(modId);
			return ids;
		}
	}

	/** What a nested jar holds: its own facts, or null when it declares no mod, and every mod in it either way. */
	private record NestedJar(JarFacts facts, List<DeclaredMod> mods) {
		private static final NestedJar UNREADABLE = new NestedJar(null, List.of());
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
	 * One open answers every fact about the file, and reads each nested jar once.
	 */
	private static JarFacts facts(Path file, String hash) {
		if (isJarInvalid(file)) return JarFacts.absent();

		try (ZipFile zip = open(file)) {
			ModMetadata meta = getModMetadata(zip);
			Set<String> services = getServices(zip, LoaderServicePaths.ALL_SERVICES);
			boolean loaderArtifact = isLoaderArtifact(zip);
			Map<String, NestedJar> jarJar = new LinkedHashMap<>();
			for (ZipEntry entry : jarJarEntries(zip)) jarJar.put(entry.getName(), readNested(zip, entry));
			List<JarFacts> nested = jarJar.values().stream().map(NestedJar::facts).filter(Objects::nonNull).toList();
			List<NestedJar> declared = meta == null ? List.of()
					: List.copyOf(declaredJars(zip, meta.declaredJars()).values());
			Map<String, NestedJar> loaded = declaredJars(zip, jarJarPaths(zip, jarJar.keySet()));
			loaded.putAll(jarJar);
			List<DeclaredMod> mods = modsOf(meta, declared, loaded.values());
			boolean discoverable = !services.isEmpty() || loaderArtifact || !nested.isEmpty();
			Set<String> loaders = compatibleLoaders(zip, discoverable);
			JarFacts described = meta == null ? null : completeMod(zip, meta, declared, hash, file);
			if (described == null) described = singleCompleteJarJarMod(nested, hash, file);
			return described != null ? described.withIncomingFacts(services, loaders, mods)
					: JarFacts.absent(discoverable, services, loaders, mods);
		} catch (IOException e) {
			LOGGER.debug("Failed to inspect mod file: {}", file);
			return JarFacts.absent();
		}
	}

	private static JarFacts completeMod(
			ZipFile zip,
			ModMetadata meta,
			List<NestedJar> declared,
			String hash,
			Path file) {
		if (meta.modId() == null) return null;
		if (meta.version() == null) {
			LOGGER.error("Incomplete mod info for file: {} (ID: {}, Ver: {})", file, meta.modId(), meta.version());
			return null;
		}
		// Only a client-optional display test can be overruled by nested jars; every other answer is final without listing them.
		boolean nested = meta.displayTest() != null && meta.displayTest().permitsClientAbsence()
				&& !jarJarEntries(zip).isEmpty();
		return new JarFacts(
				true, meta.ids(), hash, meta.version(), file, meta.deps(), factsOf(declared), meta.modId(),
				meta.environment(), clientPresence(meta.displayTest(), nested), Set.of(), Set.of(), List.of());
	}

	private static Set<JarFacts> factsOf(List<NestedJar> jars) {
		return jars.stream().map(NestedJar::facts).filter(Objects::nonNull).collect(Collectors.toSet());
	}

	/** The direct {@code META-INF/jarjar} jar entries. */
	private static List<? extends ZipEntry> jarJarEntries(ZipFile zip) {
		return zip.stream()
				.filter(
						entry -> !entry.isDirectory() && JarUtils.hasJarExtension(entry.getName())
								&& entry.getName().startsWith(JARJAR_PREFIX)
								&& entry.getName().indexOf('/', JARJAR_PREFIX.length()) < 0)
				.toList();
	}

	/** Reads one nested entry, logging and skipping an unreadable jar. */
	private static NestedJar readNested(ZipFile zip, ZipEntry entry) {
		try (InputStream is = zip.getInputStream(entry)) {
			return readModFromStream(Path.of(entry.getName()), is);
		} catch (IOException e) {
			LOGGER.debug("Skipping unreadable JarJar nested jar: {}", entry.getName(), e);
			return NestedJar.UNREADABLE;
		}
	}

	/** The existence probe that stops at the first nested mod, never parsing the whole nested tree when the root describes itself. */
	private static boolean hasJarJarMod(ZipFile zip) {
		for (ZipEntry nested : jarJarEntries(zip)) {
			if (readNested(zip, nested).facts() != null) return true;
		}
		return false;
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
				complete.id(), complete.environment(), complete.clientPresence(), Set.of(), Set.of(), List.of());
	}

	/**
	 * The one definition of which loaders take a jar: the loader whose metadata file it ships, and Forge and NeoForge for any jar they discover without one of their own (loader services, an FMLModType loader artifact,
	 * or a JarJar nested mod).
	 */
	private static Set<String> compatibleLoaders(ZipFile zip, boolean discoverable) {
		Set<String> loaders = new HashSet<>();
		for (LoaderMetadata location : METADATA_LOCATIONS) {
			if (zip.getEntry(location.path()) != null) loaders.add(location.loader());
		}
		if (discoverable) {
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
	private static Map<String, NestedJar> declaredJars(ZipFile zip, Set<String> declaredJars) {
		Map<String, NestedJar> jars = new LinkedHashMap<>();
		for (String declared : declaredJars) {
			ZipEntry entry = declared == null || declared.isBlank() ? null : zip.getEntry(entryName(declared));
			if (entry == null || entry.isDirectory() || !JarUtils.hasJarExtension(entry.getName())) continue;
			jars.put(entry.getName(), readNested(zip, entry));
		}
		return jars;
	}

	/** The jars FML's bundling metadata names, without the ones already read. */
	private static Set<String> jarJarPaths(ZipFile zip, Set<String> alreadyRead) throws IOException {
		ZipEntry entry = zip.getEntry(JARJAR_METADATA);
		if (entry == null) return Set.of();
		try (InputStream input = zip.getInputStream(entry)) {
			Set<String> paths = jarJarPaths(input.readAllBytes());
			paths.removeAll(alreadyRead);
			return paths;
		}
	}

	private static Set<String> jarJarPaths(byte[] metadata) {
		Set<String> paths = new LinkedHashSet<>();
		try {
			JsonObject json = ConfigTools.COMPACT
					.fromJson(new String(metadata, StandardCharsets.UTF_8), JsonObject.class);
			for (JsonElement jar : json.getAsJsonArray("jars")) {
				paths.add(entryName(jar.getAsJsonObject().get("path").getAsString()));
			}
		} catch (RuntimeException e) {
			LOGGER.debug("Skipping unreadable {}: {}", JARJAR_METADATA, e.getMessage());
		}
		return paths;
	}

	/** Fabric loads the jars its metadata declares, FML the ones that are JarJar'ed. */
	private static List<DeclaredMod> modsOf(
			ModMetadata metadata,
			Collection<NestedJar> declared,
			Collection<NestedJar> jarJar) {
		List<DeclaredMod> mods = new ArrayList<>(metadata == null ? List.of() : metadata.mods());
		boolean fabric = metadata != null && metadata.loader().equals("fabric");
		for (NestedJar jar : fabric ? declared : jarJar) jar.mods().forEach(mod -> mods.add(mod.asNested()));
		return mods;
	}

	/** Reads a JAR from an InputStream (recursively) without mounting it as a FileSystem. */
	private static NestedJar readModFromStream(Path virtualPath, InputStream is) {

		// ZipInputStream must NOT close the underlying stream if it's a child stream
		ZipInputStream zis = new ZipInputStream(is);
		byte[] metadataBytes = null;
		String metadataName = null;
		String manifestVersion = null;
		Map<String, NestedJar> nestedChildren = new LinkedHashMap<>();
		Set<String> jarJarPaths = Set.of();

		try {
			for (ZipEntry entry; (entry = zis.getNextEntry()) != null;) {
				String name = entry.getName();
				if (isMetadataFilename(name) && preferredMetadata(name, metadataName)) {
					metadataName = name;
					metadataBytes = zis.readAllBytes();
				} else if (MANIFEST_PATH.equals(name)) {
					manifestVersion = new Manifest(new ByteArrayInputStream(zis.readAllBytes())).getMainAttributes()
							.getValue("Implementation-Version");
				} else if (JARJAR_METADATA.equals(name)) {
					jarJarPaths = jarJarPaths(zis.readAllBytes());
				} else if (JarUtils.hasJarExtension(name)) {
					// Wrap ZIS to protect current stream position
					NestedJar child = readModFromStream(virtualPath.resolve(name), new FilterInputStream(zis) {
						@Override
						public void close() {}
					});
					nestedChildren.put(name, child);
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
		Set<String> declaredJars = metadata == null ? Set.of() : metadata.declaredJars();
		List<NestedJar> declared = new ArrayList<>();
		List<NestedJar> jarJar = new ArrayList<>();
		for (var child : nestedChildren.entrySet()) {
			if (declaredJars.contains(child.getKey())) declared.add(child.getValue());
			if (jarJarPaths.contains(child.getKey()) || child.getKey().startsWith(JARJAR_PREFIX)) {
				jarJar.add(child.getValue());
			}
		}
		List<DeclaredMod> mods = modsOf(metadata, declared, jarJar);
		if (metadata == null || metadata.modId() == null) return new NestedJar(null, mods);

		JarFacts facts = new JarFacts(
				true, metadata.ids(), null, metadata.version(), virtualPath, metadata.deps(), factsOf(declared),
				metadata.modId(), metadata.environment(), clientPresence(metadata.displayTest(), false), Set.of(),
				Set.of(), List.of());
		return new NestedJar(facts, mods);
	}

	/** The same probe from an already-open archive, so a caller that reads services does not mount the jar again. */
	static boolean hasNestedModWithSameId(ZipFile zip) {
		ModMetadata metadata = getModMetadata(zip);
		if (metadata == null || metadata.modId() == null) return false;

		Set<String> rootIds = metadata.ids();
		return zip.stream()
				.filter(entry -> !entry.isDirectory() && JarUtils.hasJarExtension(entry.getName()))
				.map(entry -> readNested(zip, entry).facts())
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
			ParseResult<TomlDocument> parsed = TomlEdit.parse(bytes);
			if (!parsed.isOk()) {
				LOGGER.error("TOML Parse Error: {}", parsed.error());
				return null;
			}
			Value.Obj root = parsed.document().tree();
			List<Value.Obj> mods = tomlTables(root, "mods");
			if (mods.isEmpty()) return null;

			String modId = null;
			String version = "1";
			Set<String> provides = new HashSet<>();
			DisplayTest displayTest = null;
			for (Value.Obj mod : mods) {
				if (modId == null) modId = mod.getString("modId").orElse(null);
				version = tomlVersion(mod, version, jarVersion);
				provides.addAll(stringArray(mod.getArray("provides").orElse(null)));
				// Legacy Forge reads displayTest per mod entry and refuses unknown values; NeoForge dropped the key
				// entirely, so only mods.toml promises anything by it. A multi-mod jar keeps its strictest entry.
				if (!neoforgeSemantics) {
					displayTest = strictest(displayTest, DisplayTest.of(mod.getString("displayTest").orElse(null)));
				}
			}

			// [[dependencies.<modId>]] is keyed by the mod's own id. side on a minecraft/forge/neoforge row is which
			// physical side that dependency is checked on, not whether this jar loads on the client.
			Set<String> deps = modId == null ? Set.of() : tomlDeps(root, modId, neoforgeSemantics);
			return new ModMetadata(
					neoforgeSemantics ? "neoforge" : "forge", modId, version, provides, deps, ModEnvironment.UNIVERSAL,
					Set.of(), displayTest, tomlMods(root, mods, neoforgeSemantics, jarVersion));
		} catch (Exception e) {
			LOGGER.error("TOML Parse Error: {}", e.getMessage());
			return null;
		}
	}

	/** FML gives a jar without an {@code Implementation-Version} this version, and lets it pass every range. */
	private static final String NO_JAR_VERSION = "0.0NONE";

	private static List<DeclaredMod> tomlMods(
			Value.Obj root,
			List<Value.Obj> mods,
			boolean neoforgeSemantics,
			String jarVersion) {
		String loader = neoforgeSemantics ? "neoforge" : "forge";
		String fromJar = jarVersion == null || jarVersion.isBlank() ? NO_JAR_VERSION : jarVersion;
		List<DeclaredMod> declared = new ArrayList<>();
		for (Value.Obj mod : mods) {
			String id = mod.getString("modId").orElse(null);
			if (id == null) continue;
			List<ModRequirement> requirements = new ArrayList<>();
			Value.Obj dependencies = root.getObject("dependencies").orElse(null);
			for (Value.Obj dep : dependencies == null ? List.<Value.Obj>of() : tomlTables(dependencies, id)) {
				String depId = dep.getString("modId").orElse(null);
				ModRequirement.Kind kind = tomlKind(dep, neoforgeSemantics);
				if (depId == null || kind == null) continue;
				if ("SERVER".equalsIgnoreCase(dep.getString("side").orElse(null))) continue;
				String range = dep.getString("versionRange").orElse("");
				requirements.add(new ModRequirement(kind, depId, range.isBlank() ? List.of() : List.of(range)));
			}
			// FML matches dependencies by mod id alone, so a provided id never satisfies one.
			declared.add(
					new DeclaredMod(
							loader, id, mod.getString("displayName").orElse(null), tomlVersion(mod, "1", fromJar),
							Set.of(), ModEnvironment.UNIVERSAL, false, requirements));
		}
		return declared;
	}

	private static ModRequirement.Kind tomlKind(Value.Obj dep, boolean neoforgeSemantics) {
		if (dependencyRequired(dep, neoforgeSemantics)) return ModRequirement.Kind.REQUIRED;
		String type = dep.getString("type").orElse("optional").toLowerCase(Locale.ROOT);
		return switch (type) {
			case "optional" -> ModRequirement.Kind.OPTIONAL;
			case "incompatible" -> ModRequirement.Kind.INCOMPATIBLE;
			default -> null;
		};
	}

	private static String tomlVersion(Value.Obj mod, String fallback, String jarVersion) {
		String declared = mod.getString("version").orElse(null);
		if (declared == null) return fallback;
		if (!declared.equals("${file.jarVersion}")) return declared;
		return jarVersion == null || jarVersion.isBlank() ? fallback : jarVersion;
	}

	private static Set<String> tomlDeps(Value.Obj root, String modId, boolean neoforgeSemantics) {
		Set<String> deps = new HashSet<>();
		Value.Obj depRoot = root.getObject("dependencies").orElse(null);
		if (depRoot == null) return deps;
		for (Value.Obj dep : tomlTables(depRoot, modId)) {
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
	private static boolean dependencyRequired(Value.Obj dep, boolean neoforgeSemantics) {
		String type = dep.getString("type").orElse(null);
		if (type != null) return "required".equalsIgnoreCase(type);
		if (neoforgeSemantics) return true;
		return dep.getBoolean("mandatory").orElse(true);
	}

	private static Set<String> stringArray(Value.Arr array) {
		Set<String> values = new HashSet<>();
		if (array == null) return values;
		for (Value element : array.elements()) {
			if (element instanceof Value.Str s) values.add(s.value());
		}
		return values;
	}

	private static DisplayTest strictest(DisplayTest current, DisplayTest candidate) {
		return current == null || candidate.ordinal() > current.ordinal() ? candidate : current;
	}

	/** The loaders and the game, which every mod needs. */
	private static final Set<String> PLATFORM_IDS = Set
			.of("minecraft", "java", "fabricloader", "fabric-loader", "forge", "neoforge", "quilt_loader");
	/** A mod's metadata is a few KiB; more than this is not shown. */
	private static final int MAX_DESCRIPTION_BYTES = 1024 * 1024;

	/** What the archive's mod metadata tells a player, or null when it has none that can be read. */
	static ModDescription describe(ZipFile zip) {
		String path = getMetadataPath(zip);
		ZipEntry entry = path == null ? null : zip.getEntry(path);
		if (entry == null || entry.getSize() > MAX_DESCRIPTION_BYTES) return null;
		ModMetadata metadata = getModMetadata(zip);
		if (metadata == null || metadata.mods().isEmpty()) return null;
		DeclaredMod mod = metadata.mods().get(0);
		List<String> needs = mod.requirements()
				.stream()
				.filter(need -> need.kind() == ModRequirement.Kind.REQUIRED && !PLATFORM_IDS.contains(need.modId()))
				.map(need -> PlainText.oneLine(need.modId()))
				.sorted()
				.toList();
		List<String> authors = List.of();
		String text = "";
		ModEnvironment environment = ModEnvironment.UNKNOWN;
		try (InputStream in = zip.getInputStream(entry)) {
			byte[] bytes = in.readNBytes(MAX_DESCRIPTION_BYTES);
			if (path.endsWith(".toml")) {
				Value.Obj root = TomlEdit.parse(bytes).document().tree();
				Value.Obj declared = tomlTables(root, "mods").get(0);
				String credits = declared.getString("authors").or(() -> root.getString("authors")).orElse("");
				authors = credits.isBlank() ? List.of() : List.of(credits);
				text = declared.getString("description").orElse("");
			} else {
				JsonObject json = ConfigTools.COMPACT
						.fromJson(new String(bytes, StandardCharsets.UTF_8), JsonObject.class);
				authors = jsonNames(json.get("authors"));
				JsonElement description = json.get("description");
				if (description != null && description.isJsonPrimitive()) text = description.getAsString();
				JsonElement side = json.get("environment");
				boolean everywhere = side == null || side.getAsString().equals("*");
				environment = everywhere ? ModEnvironment.UNIVERSAL : mod.environment();
			}
		} catch (IOException | RuntimeException e) {
			LOGGER.debug("Could not read the description in {}", zip.getName(), e);
		}
		return new ModDescription(
				PlainText.oneLine(mod.name()), PlainText.oneLine(mod.version()),
				authors.stream().map(PlainText::oneLine).filter(author -> !author.isEmpty()).toList(), environment,
				needs, PlainText.oneLine(text));
	}

	/** Fabric authors: plain names or objects with one. */
	private static List<String> jsonNames(JsonElement people) {
		List<String> names = new ArrayList<>();
		if (people == null || !people.isJsonArray()) return names;
		for (JsonElement person : people.getAsJsonArray()) {
			JsonElement name = person.isJsonObject() ? person.getAsJsonObject().get("name") : person;
			if (name != null && name.isJsonPrimitive()) names.add(name.getAsString());
		}
		return names;
	}

	private static List<Value.Obj> tomlTables(Value.Obj parent, String key) {
		Value.Arr array = parent.getArray(key).orElse(null);
		if (array == null) return List.of();
		List<Value.Obj> out = new ArrayList<>();
		for (Value elem : array.elements()) {
			if (elem instanceof Value.Obj t) out.add(t);
		}
		return out;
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
			String id = getJsonString(json, "id");
			String version = getJsonString(json, "version");
			Set<String> provides = jsonArrayIds(json.get("provides"));
			ModEnvironment environment = json.has("environment")
					? ModEnvironment.of(json.get("environment").getAsString())
					: ModEnvironment.UNIVERSAL;
			List<ModRequirement> requirements = new ArrayList<>();
			addJsonRequirements(requirements, ModRequirement.Kind.REQUIRED, depends);
			addJsonRequirements(requirements, ModRequirement.Kind.INCOMPATIBLE, json.get("breaks"));
			List<DeclaredMod> mods = id == null || version == null ? List.of()
					: List.of(
							new DeclaredMod(
									"fabric", id, getJsonString(json, "name"), version, provides, environment, false,
									requirements));
			return new ModMetadata(
					"fabric", id, version, provides,
					depends != null && depends.isJsonObject() ? new HashSet<>(depends.getAsJsonObject().keySet())
							: jsonArrayIds(depends),
					environment, jsonJars(json), null, mods);
		} catch (Exception e) {
			LOGGER.error("JSON Parse Error: {}", e.getMessage());
			return null;
		}
	}

	private static void addJsonRequirements(
			List<ModRequirement> requirements,
			ModRequirement.Kind kind,
			JsonElement declared) {
		if (declared == null) return;
		if (declared.isJsonArray()) {
			// Quilt style: [{"id": "x", "versions": ">=1" | [..], "optional": true}, "plain-id"]
			for (JsonElement element : declared.getAsJsonArray()) {
				if (element.isJsonPrimitive()) {
					requirements.add(new ModRequirement(kind, element.getAsString(), List.of()));
					continue;
				}
				JsonElement id = element.isJsonObject() ? element.getAsJsonObject().get("id") : null;
				if (id == null || !id.isJsonPrimitive()) continue;
				JsonObject object = element.getAsJsonObject();
				JsonElement optional = object.get("optional");
				if (optional != null && optional.isJsonPrimitive() && optional.getAsBoolean()) continue;
				JsonElement versions = object.get("versions");
				List<String> ranges = new ArrayList<>();
				if (versions != null && versions.isJsonArray()) {
					for (JsonElement range : versions.getAsJsonArray()) {
						if (range.isJsonPrimitive()) ranges.add(range.getAsString());
					}
				} else if (versions != null && versions.isJsonPrimitive()) {
					ranges.add(versions.getAsString());
				}
				requirements.add(new ModRequirement(kind, id.getAsString(), ranges));
			}
			return;
		}
		if (!declared.isJsonObject()) return;
		for (var entry : declared.getAsJsonObject().entrySet()) {
			List<String> ranges = new ArrayList<>();
			if (entry.getValue().isJsonArray()) {
				for (JsonElement range : entry.getValue().getAsJsonArray()) {
					if (range.isJsonPrimitive()) ranges.add(range.getAsString());
				}
			} else if (entry.getValue().isJsonPrimitive()) {
				ranges.add(entry.getValue().getAsString());
			}
			requirements.add(new ModRequirement(kind, entry.getKey(), ranges));
		}
	}

	/** Ids from a fabric {@code provides} or {@code depends} array; an entry is a plain id or an object carrying one. */
	private static Set<String> jsonArrayIds(JsonElement element) {
		Set<String> ids = new HashSet<>();
		if (element == null || !element.isJsonArray()) return ids;
		for (JsonElement entry : element.getAsJsonArray()) {
			JsonElement id = entry.isJsonObject() ? entry.getAsJsonObject().get("id") : null;
			if (id != null && id.isJsonPrimitive()) {
				ids.add(id.getAsString());
			} else if (entry.isJsonPrimitive()) {
				ids.add(entry.getAsString());
			}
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
		return METADATA_LOCATIONS.stream()
				.map(LoaderMetadata::path)
				.filter(path -> zip.getEntry(path) != null)
				.min(Comparator.comparingInt(FileInspection::metadataRank))
				.orElse(null);
	}

	/** Zip entry names never carry a leading slash; a caller's service path may. */
	static String entryName(String path) {
		return path.startsWith("/") ? path.substring(1) : path;
	}

	/** Whether a metadata file replaces the one found so far, by the order {@link #getMetadataPath} opens them in. */
	private static boolean preferredMetadata(String name, String current) {
		return current == null || metadataRank(name) < metadataRank(current);
	}

	private static int metadataRank(String name) {
		String loader = getLoader();
		for (int index = 0; index < METADATA_LOCATIONS.size(); index++) {
			LoaderMetadata location = METADATA_LOCATIONS.get(index);
			if (location.path().equals(entryName(name))) return location.loader().equals(loader) ? -1 : index;
		}
		return METADATA_LOCATIONS.size();
	}

	private static boolean isMetadataFilename(String name) {
		return metadataRank(name) < METADATA_LOCATIONS.size();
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
