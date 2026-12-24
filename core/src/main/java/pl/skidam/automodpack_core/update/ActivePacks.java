package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.storage.ModpackPathPolicy;

/**
 * The resource and shader packs the running game shows, read from the files the game itself keeps them in: the
 * {@code resourcePacks} line of {@code options.txt} and the Iris or Oculus properties. A change to any other pack takes
 * effect without the player noticing: the game picks it up only when the player chooses it.
 */
public record ActivePacks(Set<String> resourcePacks, Set<String> shaderPacks, boolean known) {
	private static final Logger LOGGER = LogManager.getLogger(ActivePacks.class);
	private static final String RESOURCE_PACKS = ModpackPathPolicy.RESOURCEPACKS_ROOT + "/";
	private static final String SHADER_PACKS = ModpackPathPolicy.SHADERPACKS_ROOT + "/";
	public static final List<String> SHADER_CONFIGS = List.of("config/iris.properties", "config/oculus.properties");

	public ActivePacks {
		resourcePacks = Set.copyOf(resourcePacks);
		shaderPacks = Set.copyOf(shaderPacks);
	}

	/** Whether {@code logicalPath} lives under {@code resourcepacks/}. */
	public static boolean isResourcePackPath(String logicalPath) {
		return resourcePackName(logicalPath) != null;
	}

	/** The resource pack a path under {@code resourcepacks/} belongs to, or null for any other path. */
	public static String resourcePackName(String logicalPath) {
		return packName(logicalPath, RESOURCE_PACKS);
	}

	/** Whether {@code logicalPath} lives under {@code shaderpacks/}. */
	public static boolean isShaderPackPath(String logicalPath) {
		return shaderPackName(logicalPath) != null;
	}

	/** Whether {@code logicalPath} is an Iris or Oculus properties file. */
	public static boolean isShaderConfigPath(String logicalPath) {
		return logicalPath != null && SHADER_CONFIGS.contains(logicalPath);
	}

	/**
	 * Whether a write to {@code logicalPath} changes nothing the running game shows: a resource or shader pack the game
	 * does not use. {@code options.txt} itself is never unnoticed, because it says which packs are used.
	 */
	public boolean unnoticed(String logicalPath) {
		if (!known) return false;
		String pack = resourcePackName(logicalPath);
		if (pack != null) return !resourcePacks.contains(pack);
		pack = shaderPackName(logicalPath);
		if (pack != null) return !shaderPacks.contains(pack);
		return false;
	}

	/** Whether {@code logicalPath} belongs to a resource pack currently enabled in {@code options.txt}. */
	public boolean isActiveResourcePack(String logicalPath) {
		String pack = resourcePackName(logicalPath);
		return pack != null && (!known || resourcePacks.contains(pack));
	}

	/** Whether {@code logicalPath} belongs to a shader pack (or its {@code <pack>.txt} settings) currently enabled. */
	public boolean isActiveShaderPath(String logicalPath) {
		String pack = shaderPackName(logicalPath);
		return pack != null && (!known || shaderPacks.contains(pack));
	}

	/** The first name below {@code root}: the pack a file or folder entry belongs to. */
	private static String packName(String logicalPath, String root) {
		if (logicalPath == null || !logicalPath.startsWith(root)) return null;
		String rest = logicalPath.substring(root.length());
		int slash = rest.indexOf('/');
		String name = slash < 0 ? rest : rest.substring(0, slash);
		return name.isEmpty() ? null : name;
	}

	/**
	 * The shader pack a path under {@code shaderpacks/} belongs to: Iris and Oculus store per-pack settings at
	 * {@code shaderpacks/<pack>.txt} alongside the zip or folder {@code shaderpacks/<pack>}. Null for any other path.
	 */
	public static String shaderPackName(String logicalPath) {
		String entry = packName(logicalPath, SHADER_PACKS);
		if (entry == null) return null;
		if (logicalPath.indexOf('/', SHADER_PACKS.length()) < 0 && entry.endsWith(".txt") && entry.length() > 4) {
			return entry.substring(0, entry.length() - 4);
		}
		return entry;
	}

	/** The packs in use; when their files cannot be read every pack counts as shown, so nothing applies unseen. */
	public static ActivePacks read(Path gameDirectory) {
		if (gameDirectory == null) return new ActivePacks(Set.of(), Set.of(), false);
		try {
			return new ActivePacks(
					resourcePacks(gameDirectory.resolve(ModpackPathPolicy.MINECRAFT_OPTIONS_FILE)),
					shaderPacks(gameDirectory), true);
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Could not read which packs the game uses; every pack change waits for the update stage", e);
			return new ActivePacks(Set.of(), Set.of(), false);
		}
	}

	/** The {@code file/} entries of the options' {@code resourcePacks} list; vanilla and mod-provided packs are not files. */
	private static Set<String> resourcePacks(Path options) throws IOException {
		Set<String> packs = new LinkedHashSet<>();
		if (!Files.isRegularFile(options, LinkOption.NOFOLLOW_LINKS)) return packs;
		for (String line : Files.readAllLines(options, StandardCharsets.UTF_8)) {
			if (!line.startsWith("resourcePacks:")) continue;
			JsonElement list = JsonParser.parseString(line.substring("resourcePacks:".length()));
			if (!(list instanceof JsonArray array)) throw new IOException("resourcePacks is not a list: " + line);
			for (JsonElement entry : array) {
				String id = entry.isJsonPrimitive() ? entry.getAsString() : "";
				if (id.startsWith("file/")) packs.add(id.substring("file/".length()));
			}
		}
		return packs;
	}

	/** The pack a shader mod has on, from its properties; none when no shader mod config says shaders are enabled. */
	private static Set<String> shaderPacks(Path gameDirectory) throws IOException {
		Set<String> packs = new LinkedHashSet<>();
		for (String config : SHADER_CONFIGS) {
			Path file = gameDirectory.resolve(config);
			if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
			Properties properties = new Properties();
			try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
				properties.load(reader);
			}
			String pack = properties.getProperty("shaderPack", "").strip();
			if (!pack.isEmpty() && !"false".equalsIgnoreCase(properties.getProperty("enableShaders", "true").strip())) {
				packs.add(pack);
			}
		}
		return packs;
	}
}
