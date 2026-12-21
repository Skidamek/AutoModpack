package pl.skidam.automodpack_core.modpack;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.modpack.MrpackExporter.GameVersion;
import pl.skidam.automodpack_core.modpack.MrpackExporter.Links;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The .mrpack archive against the Modrinth modpack format: modrinth.index.json version 1 plus overrides/. */
class MrpackExporterTest {
	private static final GameVersion RUNNING = new GameVersion("1.21.1", "fabric", "0.16.9");
	private static final String URL = "https://cdn.modrinth.com/data/AANobbMI/versions/x/sodium.jar";
	/** The FIPS 180 test vector for "abc", so the digest is checked against the standard and not against itself. */
	private static final String ABC_SHA512 = "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a"
			+ "2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f";

	@TempDir
	Path directory;

	private final Set<ModpackContentItem> items = new LinkedHashSet<>();

	@Test
	void linksPlatformFilesEmbedsTheRestAndLeavesPartialConfigsOut() throws Exception {
		String linked = add("mods/sodium.jar", "abc", false);
		add("mods/custom.jar", "custom", false);
		add("config/nested/example.toml", "key = 1", false);
		add("options.txt", "lang:pl_pl", true);
		// The same bytes as the linked mod, at paths launchers may not download to: a config and a file in the root.
		add("config/copy.bin", "abc", false);
		add("root.jar", "abc", false);

		Path archive = directory.resolve("out/pack.mrpack");
		MrpackExporter.Receipt receipt = export(target(), files -> {
			assertEquals(Set.of("abc".length(), "custom".length()), sizes(files), "only platform files are asked for");
			return Map.of(linked, List.of(URL, "https://edge.forgecdn.net/files/1/2/sodium.jar"));
		}, archive);

		assertEquals(1, receipt.linked());
		assertEquals(4, receipt.embedded());
		assertEquals(List.of("options.txt"), receipt.partialConfigs());
		Map<String, byte[]> entries = read(archive);
		assertEquals(
				Set.of(
						"modrinth.index.json", "overrides/mods/custom.jar", "overrides/config/nested/example.toml",
						"overrides/config/copy.bin", "overrides/root.jar"),
				entries.keySet());
		assertArrayEquals(
				"key = 1".getBytes(StandardCharsets.UTF_8), entries.get("overrides/config/nested/example.toml"));

		JsonObject index = index(entries);
		assertEquals(1, index.get("formatVersion").getAsInt());
		assertEquals("minecraft", index.get("game").getAsString());
		assertEquals("a".repeat(40), index.get("versionId").getAsString());
		assertEquals("My <Pack>", index.get("name").getAsString());
		JsonArray files = index.getAsJsonArray("files");
		assertEquals(1, files.size());
		JsonObject file = files.get(0).getAsJsonObject();
		assertEquals("mods/sodium.jar", file.get("path").getAsString());
		assertEquals(3, file.get("fileSize").getAsLong());
		assertEquals(linked, file.getAsJsonObject("hashes").get("sha1").getAsString());
		assertEquals(ABC_SHA512, file.getAsJsonObject("hashes").get("sha512").getAsString());
		assertEquals(URL, file.getAsJsonArray("downloads").get(0).getAsString(), "ATLauncher reads only the first");
		assertEquals(2, file.getAsJsonArray("downloads").size());
	}

	@Test
	void namesTheLoaderTheWayTheFormatDoes() throws Exception {
		for (Map.Entry<String, String> loader : Map
				.of("fabric", "fabric-loader", "forge", "forge", "neoforge", "neoforge")
				.entrySet()) {
			ModpackContentFields target = target();
			target.mcVersion = "1.20.1";
			target.loader = loader.getKey();
			target.loaderVersion = "47.4.0";
			JsonObject dependencies = exportedDependencies(target, RUNNING);
			assertEquals("1.20.1", dependencies.get("minecraft").getAsString());
			assertEquals("47.4.0", dependencies.get(loader.getValue()).getAsString());
			assertEquals(2, dependencies.size());
		}
	}

	@Test
	void aPackWithoutAdvertisedVersionsNeedsTheRunningGame() throws Exception {
		JsonObject dependencies = exportedDependencies(target(), RUNNING);
		assertEquals("1.21.1", dependencies.get("minecraft").getAsString());
		assertEquals("0.16.9", dependencies.get("fabric-loader").getAsString());

		// Without the versions the Modrinth App refuses the pack, and without a loader version it installs vanilla.
		Path archive = directory.resolve("unknown.mrpack");
		for (GameVersion unknown : List.of(
				new GameVersion(null, null, null), new GameVersion("1.21.1", "fabric", null),
				new GameVersion("1.21.1", "rift", "1"))) {
			assertThrows(
					IOException.class,
					() -> MrpackExporter.export(target(), "My Pack", unknown, this::object, Links.NONE, archive));
			assertTrue(Files.notExists(archive));
		}
	}

	@Test
	void theSamePackIsTheSameFileInEveryTimezone() throws Exception {
		add("mods/b.jar", "b", false);
		add("mods/a.jar", "a", false);
		TimeZone previous = TimeZone.getDefault();
		try {
			TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"));
			export(target(), Links.NONE, directory.resolve("first.mrpack"));
			TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"));
			export(target(), Links.NONE, directory.resolve("second.mrpack"));
		} finally {
			TimeZone.setDefault(previous);
		}
		assertArrayEquals(
				Files.readAllBytes(directory.resolve("first.mrpack")),
				Files.readAllBytes(directory.resolve("second.mrpack")));
	}

	@Test
	void damagedOrMissingObjectsFailWithoutTouchingTheEarlierExport() throws Exception {
		String sha1 = add("mods/a.jar", "good", false);
		Path archive = directory.resolve("pack.mrpack");
		export(target(), Links.NONE, archive);
		byte[] earlier = Files.readAllBytes(archive);

		Files.writeString(object(sha1), "evil", StandardCharsets.UTF_8);
		assertTrue(
				assertThrows(IOException.class, () -> export(target(), Links.NONE, archive)).getMessage()
						.contains("mods/a.jar"));
		assertThrows(
				IOException.class, () -> export(target(), files -> Map.of(sha1, List.of(URL)), archive),
				"a link to bytes the pack never held is as wrong as embedding them");
		Files.delete(object(sha1));
		assertThrows(IOException.class, () -> export(target(), Links.NONE, archive));

		assertArrayEquals(earlier, Files.readAllBytes(archive));
		try (var left = Files.list(directory)) {
			assertTrue(left.noneMatch(path -> path.toString().endsWith(".tmp")), "no temporary stays behind");
		}
	}

	@Test
	void fileNamesStayInsideTheirFolderOnEverySystem() {
		assertEquals("My Pack", LauncherArchive.fileName("My Pack", "abc1234"));
		assertEquals("..-..-a-b--c-", LauncherArchive.fileName("../..\\a:b\n*c?", "abc1234"));
		assertEquals("abc1234", LauncherArchive.fileName("  ", "abc1234"));
		String emoji = "\uD83D\uDE00";
		assertEquals(emoji.repeat(40), LauncherArchive.fileName(emoji.repeat(41), "abc1234"));
	}

	private static Set<Integer> sizes(Iterable<MrpackExporter.StoredFile> files) {
		Set<Integer> sizes = new LinkedHashSet<>();
		files.forEach(file -> sizes.add((int) file.size()));
		return sizes;
	}

	private String add(String path, String content, boolean merge) throws IOException {
		String sha1 = HashUtils.sha1(content);
		Files.createDirectories(object(sha1).getParent());
		Files.writeString(object(sha1), content, StandardCharsets.UTF_8);
		items.add(new ModpackContentItem(path, content.length(), false, merge, sha1, null, null));
		return sha1;
	}

	private Path object(String sha1) {
		return directory.resolve("objects").resolve(sha1);
	}

	private ModpackContentFields target() {
		ModpackContentFields target = new ModpackContentFields(items);
		target.contentToken = "a".repeat(40);
		return target;
	}

	private MrpackExporter.Receipt export(ModpackContentFields target, Links links, Path archive) throws IOException {
		return MrpackExporter.export(target, "My <Pack>", RUNNING, this::object, links, archive);
	}

	private JsonObject exportedDependencies(ModpackContentFields target, GameVersion running) throws IOException {
		Path archive = directory.resolve("dependencies.mrpack");
		MrpackExporter.export(target, "My Pack", running, this::object, Links.NONE, archive);
		return index(read(archive)).getAsJsonObject("dependencies");
	}

	private static JsonObject index(Map<String, byte[]> entries) {
		return ConfigTools.GSON
				.fromJson(new String(entries.get("modrinth.index.json"), StandardCharsets.UTF_8), JsonObject.class);
	}

	static Map<String, byte[]> read(Path archive) throws IOException {
		Map<String, byte[]> entries = new TreeMap<>();
		try (ZipFile zip = new ZipFile(archive.toFile())) {
			for (var entry : zip.stream().toList()) {
				entries.put(entry.getName(), zip.getInputStream(entry).readAllBytes());
			}
		}
		return entries;
	}
}
