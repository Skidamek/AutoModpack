package pl.skidam.automodpack_core.export;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup.CurseForgeFile;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup.PublicFile;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The exported files against Modrinth's modpack format version 1 and CurseForge's manifest version 1. */
class LauncherPacksTest {
	private static final GameVersion RUNNING = new GameVersion("1.21.1", "fabric", "0.16.9");
	private static final String URL = "https://cdn.modrinth.com/data/AANobbMI/versions/x/sodium.jar";
	/** The FIPS 180 test vector for "abc", so the digest is checked against the standard and not against itself. */
	private static final String ABC_SHA512 = "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a"
			+ "2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f";

	@TempDir
	Path directory;

	private final Set<ModpackContentItem> items = new LinkedHashSet<>();
	private final Map<String, PublicFile> known = new HashMap<>();

	@Test
	void theMrpackLinksWhatHasAUrlAndEmbedsTheRest() throws Exception {
		String linked = add("mods/sodium.jar", "abc", false);
		known.put(linked, new PublicFile(URL, null));
		String optedOut = add("mods/opted-out.jar", "opted out", false);
		known.put(optedOut, new PublicFile(null, new CurseForgeFile(1, 10, 6, "opted-out.jar")));
		add("mods/custom.jar", "custom", false);
		add("config/nested/example.toml", "key = 1", false);
		add("options.txt", "lang:pl_pl", true);
		// The same bytes as the linked mod, at paths launchers may not download to: a config and a file in the root.
		add("config/copy.bin", "abc", false);
		add("root.jar", "abc", false);

		LauncherPacks packs = write("pack", target());

		assertEquals(new LauncherPacks.Archive(archive("pack.mrpack"), 1, 5), packs.mrpack());
		assertEquals(List.of("options.txt"), packs.partialConfigs());
		Map<String, byte[]> entries = read(packs.mrpack().file());
		assertEquals(
				Set.of(
						"modrinth.index.json", "overrides/mods/custom.jar", "overrides/mods/opted-out.jar",
						"overrides/config/nested/example.toml", "overrides/config/copy.bin", "overrides/root.jar"),
				entries.keySet());
		assertArrayEquals(
				"key = 1".getBytes(StandardCharsets.UTF_8), entries.get("overrides/config/nested/example.toml"));

		JsonObject index = json(entries, "modrinth.index.json");
		assertEquals(1, index.get("formatVersion").getAsInt());
		assertEquals("minecraft", index.get("game").getAsString());
		assertEquals("a".repeat(7), index.get("versionId").getAsString());
		assertEquals("My <Pack>", index.get("name").getAsString());
		JsonArray files = index.getAsJsonArray("files");
		assertEquals(1, files.size());
		JsonObject file = files.get(0).getAsJsonObject();
		assertEquals("mods/sodium.jar", file.get("path").getAsString());
		assertEquals(3, file.get("fileSize").getAsLong());
		assertEquals(linked, file.getAsJsonObject("hashes").get("sha1").getAsString());
		assertEquals(ABC_SHA512, file.getAsJsonObject("hashes").get("sha512").getAsString());
		assertEquals(1, file.getAsJsonArray("downloads").size());
		assertEquals(URL, file.getAsJsonArray("downloads").get(0).getAsString());
	}

	@Test
	void theZipNamesCurseForgeFilesOnlyWhereALauncherPutsThemBack() throws Exception {
		curseForge("mods/sodium.jar", new CurseForgeFile(1, 10, 6, "sodium.jar"));
		curseForge("resourcepacks/Faithful 1.21.zip", new CurseForgeFile(2, 20, 12, "Faithful 1.21.zip"));
		curseForge("shaderpacks/bsl.zip", new CurseForgeFile(3, 30, 6552, "bsl.zip"));
		// Named in the manifest, each of these would land under another path, or replace the project's first file.
		curseForge("mods/renamed.jar", new CurseForgeFile(4, 40, 6, "original.jar"));
		curseForge("mods/nested/deep.jar", new CurseForgeFile(5, 50, 6, "deep.jar"));
		curseForge("resourcepacks/datapack.zip", new CurseForgeFile(6, 60, 6945, "datapack.zip"));
		curseForge("mods/sodium-extra.jar", new CurseForgeFile(1, 11, 6, "sodium-extra.jar"));
		add("mods/modrinth-only.jar", "modrinth-only", false);
		add("config/example.toml", "key = 1", false);

		LauncherPacks packs = write("pack", target());

		assertEquals(archive("pack.zip"), packs.curseForge().file());
		Map<String, byte[]> entries = read(packs.curseForge().file());
		JsonObject manifest = json(entries, "manifest.json");
		assertEquals("minecraftModpack", manifest.get("manifestType").getAsString());
		assertEquals(1, manifest.get("manifestVersion").getAsInt());
		assertEquals("overrides", manifest.get("overrides").getAsString());
		Set<List<Integer>> named = new LinkedHashSet<>();
		for (JsonElement element : manifest.getAsJsonArray("files")) {
			JsonObject file = element.getAsJsonObject();
			assertTrue(file.get("required").getAsBoolean());
			named.add(List.of(file.get("projectID").getAsInt(), file.get("fileID").getAsInt()));
		}
		Set<String> embedded = entries.keySet()
				.stream()
				.filter(name -> name.startsWith("overrides/"))
				.map(name -> name.substring("overrides/".length()))
				.collect(Collectors.toSet());
		assertEquals(3, packs.curseForge().linked());
		assertEquals(6, packs.curseForge().embedded());
		// Items are sorted by path, so the project's first file is mods/sodium-extra.jar.
		assertEquals(Set.of(List.of(1, 11), List.of(2, 20), List.of(3, 30)), named);
		assertEquals(
				Set.of(
						"mods/sodium.jar", "mods/renamed.jar", "mods/nested/deep.jar", "resourcepacks/datapack.zip",
						"mods/modrinth-only.jar", "config/example.toml"),
				embedded);
	}

	@Test
	void bothFormatsNameTheGameTheirOwnWay() throws Exception {
		for (Map.Entry<String, String> loader : Map
				.of("fabric", "fabric-loader", "forge", "forge", "neoforge", "neoforge")
				.entrySet()) {
			ModpackContentFields target = target();
			target.mcVersion = "1.20.1";
			target.loader = loader.getKey();
			target.loaderVersion = "47.4.0";
			LauncherPacks packs = write("game", target);

			JsonObject dependencies = dependencies(packs);
			assertEquals("1.20.1", dependencies.get("minecraft").getAsString());
			assertEquals("47.4.0", dependencies.get(loader.getValue()).getAsString());
			assertEquals(2, dependencies.size());

			JsonObject minecraft = json(read(packs.curseForge().file()), "manifest.json").getAsJsonObject("minecraft");
			assertEquals("1.20.1", minecraft.get("version").getAsString());
			JsonObject modLoader = minecraft.getAsJsonArray("modLoaders").get(0).getAsJsonObject();
			assertEquals(loader.getKey() + "-47.4.0", modLoader.get("id").getAsString());
			assertTrue(modLoader.get("primary").getAsBoolean());
		}
	}

	@Test
	void aPackWithoutAdvertisedVersionsNeedsTheRunningGame() throws Exception {
		JsonObject dependencies = dependencies(write("running", target()));
		assertEquals("1.21.1", dependencies.get("minecraft").getAsString());
		assertEquals("0.16.9", dependencies.get("fabric-loader").getAsString());

		// Without the versions the Modrinth App refuses the pack, and without a loader version it installs vanilla.
		for (GameVersion unknown : List.of(
				new GameVersion(null, null, null), new GameVersion("1.21.1", "fabric", null),
				new GameVersion("1.21.1", "rift", "1"))) {
			assertThrows(IOException.class, () -> write("unknown", target(), unknown));
			assertTrue(Files.notExists(archive("unknown.mrpack")));
			assertTrue(Files.notExists(archive("unknown.zip")));
		}
	}

	@Test
	void theSamePackIsTheSameFilesInEveryTimezone() throws Exception {
		add("mods/b.jar", "b", false);
		add("mods/a.jar", "a", false);
		TimeZone previous = TimeZone.getDefault();
		LauncherPacks first;
		LauncherPacks second;
		try {
			TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"));
			first = write("first", target());
			TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"));
			second = write("second", target());
		} finally {
			TimeZone.setDefault(previous);
		}
		assertArrayEquals(Files.readAllBytes(first.mrpack().file()), Files.readAllBytes(second.mrpack().file()));
		assertArrayEquals(
				Files.readAllBytes(first.curseForge().file()), Files.readAllBytes(second.curseForge().file()));
	}

	@Test
	void damagedOrMissingObjectsFailWithoutTouchingTheEarlierExport() throws Exception {
		String sha1 = add("mods/a.jar", "good", false);
		LauncherPacks packs = write("pack", target());
		byte[] mrpack = Files.readAllBytes(packs.mrpack().file());
		byte[] curseForge = Files.readAllBytes(packs.curseForge().file());

		Files.writeString(object(sha1), "evil", StandardCharsets.UTF_8);
		assertTrue(assertThrows(IOException.class, () -> write("pack", target())).getMessage().contains("mods/a.jar"));
		known.put(sha1, new PublicFile(URL, null));
		assertThrows(
				IOException.class, () -> write("pack", target()),
				"a link to bytes the pack never held is as wrong as embedding them");
		Files.delete(object(sha1));
		known.clear();
		assertThrows(IOException.class, () -> write("pack", target()));

		assertArrayEquals(mrpack, Files.readAllBytes(packs.mrpack().file()));
		assertArrayEquals(curseForge, Files.readAllBytes(packs.curseForge().file()));
		try (var left = Files.list(packs.mrpack().file().getParent())) {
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

	private void curseForge(String path, CurseForgeFile file) throws IOException {
		known.put(add(path, path, false), new PublicFile(null, file));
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

	private Path archive(String name) {
		return directory.resolve(StoragePaths.EXPORTS_DIR).resolve(name).toAbsolutePath().normalize();
	}

	private ModpackContentFields target() {
		ModpackContentFields target = new ModpackContentFields(items);
		target.contentToken = "a".repeat(40);
		return target;
	}

	private LauncherPacks write(String fileName, ModpackContentFields target) throws IOException {
		return write(fileName, target, RUNNING);
	}

	private LauncherPacks write(String fileName, ModpackContentFields target, GameVersion running) throws IOException {
		return LauncherPacks
				.write(directory, fileName, "My <Pack>", target, running, this::object, new PlatformSourceLookup() {
					@Override
					public Map<String, Long> platformSizes(Collection<Query> queries) {
						return Map.of();
					}

					@Override
					public Map<String, PublicFile> publicFiles(Collection<Query> queries) {
						return known;
					}
				});
	}

	private static JsonObject dependencies(LauncherPacks packs) throws IOException {
		return json(read(packs.mrpack().file()), "modrinth.index.json").getAsJsonObject("dependencies");
	}

	private static JsonObject json(Map<String, byte[]> entries, String name) {
		return ConfigTools.GSON.fromJson(new String(entries.get(name), StandardCharsets.UTF_8), JsonObject.class);
	}

	private static Map<String, byte[]> read(Path archive) throws IOException {
		Map<String, byte[]> entries = new TreeMap<>();
		try (ZipFile zip = new ZipFile(archive.toFile())) {
			for (var entry : zip.stream().toList()) {
				entries.put(entry.getName(), zip.getInputStream(entry).readAllBytes());
			}
		}
		return entries;
	}
}
