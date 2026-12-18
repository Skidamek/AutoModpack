package pl.skidam.automodpack_core.protocol;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.fs.JarUtils;

/**
 * Vanilla protocol numbers for the shipped versions, packed from stonecutter.properties.toml; a tilde key answers its
 * whole patch line ({@code 26.1.3} rides {@code ~26.1}). A single number answers the whole line; a list appends the
 * base version and then each next patch ({@code ~26.4 = [778, 779]} answers {@code 26.4} and {@code 26.4.1}). Exact
 * and tilde keys share one keyspace after the strip, but a version no cover names crashes in
 * {@code ImplManifest.entryFor} first, so only tilde-covered patch releases ever walk. The build fails on drift, and
 * this class works in preload, where Minecraft classes cannot load.
 */
public final class MinecraftProtocols {
	private static final String ENTRY = "mc-protocols.json";
	private static volatile Map<String, List<Integer>> table;

	private MinecraftProtocols() {}

	public static int forVersion(String minecraftVersion) {
		Map<String, List<Integer>> protocols = table;
		if (protocols == null) {
			synchronized (MinecraftProtocols.class) {
				if (table == null) table = readFromJar();
				protocols = table;
			}
		}
		String version = minecraftVersion;
		int suffix = version.indexOf('-');
		if (suffix >= 0) version = version.substring(0, suffix);
		String key = version;
		while (true) {
			List<Integer> values = protocols.get(key);
			if (values != null) {
				if (values.size() == 1) return values.get(0);
				int patch = patchIndex(key, version);
				if (patch >= 0 && patch < values.size()) return values.get(patch);
				throw unsupported(minecraftVersion, protocols);
			}
			int dot = key.lastIndexOf('.');
			if (dot < 0) throw unsupported(minecraftVersion, protocols);
			key = key.substring(0, dot);
		}
	}

	private static int patchIndex(String base, String version) {
		if (version.equals(base)) return 0;
		if (!version.startsWith(base + ".")) return -1;
		String patch = version.substring(base.length() + 1);
		if (patch.isEmpty() || patch.indexOf('.') >= 0) return -1;
		try {
			return Integer.parseInt(patch);
		} catch (NumberFormatException e) {
			return -1;
		}
	}

	private static IllegalArgumentException unsupported(String minecraftVersion, Map<String, List<Integer>> protocols) {
		return new IllegalArgumentException(
				"Unsupported Minecraft version: " + minecraftVersion + "; shipped: "
						+ String.join(", ", protocols.keySet()));
	}

	/** A failed read stays uncached so a retried handshake can succeed once the jar is readable. */
	private static Map<String, List<Integer>> readFromJar() {
		Path outerJar = JarUtils.getJarPath(MinecraftProtocols.class);
		try (ZipFile zip = new ZipFile(outerJar.toFile())) {
			ZipEntry entry = zip.getEntry(ENTRY);
			if (entry == null) {
				throw new IllegalStateException("Outer jar " + outerJar + " carries no protocol table at " + ENTRY);
			}
			Map<String, List<Integer>> protocols = new TreeMap<>();
			for (var field : JsonParser
					.parseString(new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8))
					.getAsJsonObject()
					.entrySet()) {
				String version = field.getKey();
				List<Integer> values = new ArrayList<>();
				if (field.getValue().isJsonArray()) {
					for (var element : field.getValue().getAsJsonArray()) values.add(element.getAsInt());
				} else {
					values.add(field.getValue().getAsInt());
				}
				if (values.isEmpty()) throw new IllegalStateException(ENTRY + " carries no protocol for " + version);
				protocols.put(version.startsWith("~") ? version.substring(1) : version, List.copyOf(values));
			}
			return Collections.unmodifiableMap(protocols);
		} catch (IOException e) {
			throw new IllegalStateException("Cannot read " + ENTRY + " from " + outerJar, e);
		}
	}
}
