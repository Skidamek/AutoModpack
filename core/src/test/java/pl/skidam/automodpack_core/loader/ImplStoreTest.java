package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.bytes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.airlift.compress.zstd.ZstdOutputStream;

import pl.skidam.automodpack_core.utils.HashUtils;

/** How the impl store streams the content-addressed solid, reconstructs only the selected target's jar and rejects corruption. */
class ImplStoreTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void extractsOnlyActiveImplAndReplacesPreviousOnVersionSwitch() throws IOException {
		Outer outer = writeOuterJar(temporaryDirectory.resolve("outer.jar"), twoTargets(), false);
		Path cacheDir = temporaryDirectory.resolve("impl-cache");

		Path fabricJar = ImplStore.select(outer.jar(), "fabric", "26.2", cacheDir);
		assertArrayEquals(outer.expected().get("26.2-fabric"), Files.readAllBytes(fabricJar));
		assertEquals(
				List.of(fabricJar.getFileName().toString()), listJars(cacheDir),
				"unrelated impl must not be extracted");

		var mtimeBefore = Files.getLastModifiedTime(fabricJar);
		assertEqualsPath(fabricJar, ImplStore.select(outer.jar(), "fabric", "26.2", cacheDir));
		assertTrue(Files.getLastModifiedTime(fabricJar).equals(mtimeBefore), "the cache hit must not restage the jar");

		Path neoforgeJar = ImplStore.select(outer.jar(), "neoforge", "26.3", cacheDir);
		assertArrayEquals(outer.expected().get("26.3-neoforge"), Files.readAllBytes(neoforgeJar));
		assertFalse(Files.exists(fabricJar), "previous version impl must be removed on switch");
	}

	@Test
	void leavesNoLockFileInsideThePublishedCache() throws IOException {
		Outer outer = writeOuterJar(temporaryDirectory.resolve("lockless.jar"), twoTargets(), false);
		Path cacheDir = temporaryDirectory.resolve("impl-cache-lockless");

		Path implJar = ImplStore.select(outer.jar(), "fabric", "26.2", cacheDir);

		assertArrayEquals(outer.expected().get("26.2-fabric"), Files.readAllBytes(implJar));
		assertFalse(
				Files.exists(cacheDir.resolve("stamp.json.lock")),
				"the stamp read must not create a lock inside the cache");
		try (var files = Files.list(cacheDir)) {
			assertFalse(
					files.anyMatch(path -> path.getFileName().toString().endsWith(".lock")),
					"a lock inside the cache tree blocks the Windows rename");
		}
	}

	@Test
	void rejectsCorruptBlob() throws IOException {
		Outer outer = writeOuterJar(temporaryDirectory.resolve("corrupt.jar"), twoTargets(), true);
		Path cacheDir = temporaryDirectory.resolve("impl-cache");

		assertThrows(IllegalStateException.class, () -> ImplStore.select(outer.jar(), "neoforge", "26.3", cacheDir));
		assertTrue(listJars(cacheDir).isEmpty(), "a corrupt solid must publish no impl jar");
	}

	@Test
	void warmCacheHitNeverParsesTheManifest() throws IOException {
		Outer outer = writeOuterJar(temporaryDirectory.resolve("warm.jar"), twoTargets(), false);
		Path cacheDir = temporaryDirectory.resolve("impl-cache-warm");
		Path first = ImplStore.select(outer.jar(), "fabric", "26.2", cacheDir);

		// The header alone resolves this launch and validates the stamp, so a corrupt manifest must stay unread.
		replaceEntry(outer.jar(), "impl/manifest.json", bytes("{not json"));
		var mtimeBefore = Files.getLastModifiedTime(first);

		Path second = ImplStore.select(outer.jar(), "fabric", "26.2", cacheDir);

		assertEqualsPath(first, second);
		assertArrayEquals(outer.expected().get("26.2-fabric"), Files.readAllBytes(second));
		assertTrue(Files.getLastModifiedTime(second).equals(mtimeBefore), "a warm hit must not rebuild the impl jar");
	}

	@Test
	void keepsACompleteContentKeyedJarWhenTheStampWasLost() throws IOException {
		Outer outer = writeOuterJar(temporaryDirectory.resolve("stamp-loss.jar"), twoTargets(), false);
		Path cacheDir = temporaryDirectory.resolve("impl-cache-stamp-loss");
		Path first = ImplStore.select(outer.jar(), "fabric", "26.2", cacheDir);
		var mtimeBefore = Files.getLastModifiedTime(first);

		Files.delete(cacheDir.resolve("stamp.json"));

		Path second = ImplStore.select(outer.jar(), "fabric", "26.2", cacheDir);

		assertEqualsPath(first, second);
		assertArrayEquals(outer.expected().get("26.2-fabric"), Files.readAllBytes(second));
		assertTrue(
				Files.getLastModifiedTime(second).equals(mtimeBefore),
				"the published jar is complete and must not be rebuilt");
		assertTrue(Files.exists(cacheDir.resolve("stamp.json")), "the lost stamp must be republished");
	}

	@Test
	void restageLeavesAJarHeldByASiblingAndSweepsItOnALaterLaunch() throws IOException {
		Outer outer = writeOuterJar(temporaryDirectory.resolve("locked-stale.jar"), twoTargets(), false);
		Path cacheDir = temporaryDirectory.resolve("impl-cache-locked");
		Path fabricJar = ImplStore.select(outer.jar(), "fabric", "26.2", cacheDir);
		String fabricName = fabricJar.getFileName().toString();

		// A non-empty directory named *.jar cannot be deleted, which is the portable stand-in for an NTFS jar held
		// open by a sibling JVM: the sweep must leave it alone instead of failing the restage.
		Path heldBySibling = cacheDir.resolve("locked-by-sibling.jar");
		Files.createDirectories(heldBySibling);
		Files.writeString(heldBySibling.resolve("open-handle"), "sibling JVM");

		Path neoforgeJar = ImplStore.select(outer.jar(), "neoforge", "26.3", cacheDir);

		assertArrayEquals(outer.expected().get("26.3-neoforge"), Files.readAllBytes(neoforgeJar));
		assertFalse(Files.exists(cacheDir.resolve(fabricName)), "the previous content-keyed jar must be swept");
		assertTrue(Files.isDirectory(heldBySibling), "a jar a sibling still holds open must survive this launch");

		// The sibling exits and its handle goes away; the next restage must finish the cleanup.
		Files.delete(heldBySibling.resolve("open-handle"));
		Path fabricAgain = ImplStore.select(outer.jar(), "fabric", "26.2", cacheDir);

		assertArrayEquals(outer.expected().get("26.2-fabric"), Files.readAllBytes(fabricAgain));
		assertFalse(Files.exists(heldBySibling), "an unlocked stale jar must be swept on a later launch");
	}

	@Test
	void headerAndManifestMustAgree() throws IOException {
		Outer outer = writeOuterJar(temporaryDirectory.resolve("drifted.jar"), twoTargets(), false);
		Path cacheDir = temporaryDirectory.resolve("impl-cache-drifted");
		String header = headerJson(outer.solid(), List.copyOf(outer.expected().keySet()), outer.expected());
		replaceEntry(outer.jar(), "impl/header.json", bytes(header.replace(sha1(outer.solid()), "b".repeat(40))));

		assertThrows(IllegalStateException.class, () -> ImplStore.select(outer.jar(), "fabric", "26.2", cacheDir));
		assertTrue(listJars(cacheDir).isEmpty(), "a jar whose header disagrees with its manifest must publish nothing");
	}

	private static Map<String, Map<String, byte[]>> twoTargets() {
		byte[] manifest = bytes("Manifest-Version: 1.0\n");
		byte[] common = repeatBytes((byte) 0x11, 4096);
		byte[] fabricOnly = repeatBytes((byte) 0x22, 2048);
		byte[] neoforgeOnly = repeatBytes((byte) 0x33, 3072);
		Map<String, Map<String, byte[]>> targets = new TreeMap<>();
		targets.put(
				"26.2-fabric",
				new TreeMap<>(
						Map.of(
								"META-INF/MANIFEST.MF", manifest, "fabric/Empty.txt", new byte[0],
								"fabric/FabricOnly.class", fabricOnly, "shared/Common.class", common)));
		targets.put(
				"26.3-neoforge",
				new TreeMap<>(
						Map.of(
								"META-INF/MANIFEST.MF", manifest, "neoforge/NeoOnly.class", neoforgeOnly,
								"shared/Common.class", common)));
		return targets;
	}

	private static void assertEqualsPath(Path expected, Path actual) {
		assertEquals(expected.toAbsolutePath().normalize(), actual.toAbsolutePath().normalize());
	}

	private static byte[] repeatBytes(byte value, int length) {
		byte[] out = new byte[length];
		for (int index = 0; index < length; index++) out[index] = (byte) (value + (index % 13));
		return out;
	}

	private static List<String> listJars(Path cacheDir) throws IOException {
		if (!Files.isDirectory(cacheDir)) return List.of();
		try (var files = Files.list(cacheDir)) {
			return files.map(path -> path.getFileName().toString())
					.filter(name -> name.endsWith(".jar"))
					.sorted()
					.toList();
		}
	}

	/** Rewrites one entry of a test outer jar, keeping every other entry byte-identical. */
	private static void replaceEntry(Path jar, String name, byte[] content) throws IOException {
		Path rewritten = jar.resolveSibling(jar.getFileName() + ".rewritten");
		try (ZipFile source = new ZipFile(jar.toFile());
				ZipOutputStream target = new ZipOutputStream(Files.newOutputStream(rewritten))) {
			for (ZipEntry entry : Collections.list(source.entries())) {
				if (entry.isDirectory()) continue;
				target.putNextEntry(new ZipEntry(entry.getName()));
				target.write(entry.getName().equals(name) ? content : source.getInputStream(entry).readAllBytes());
				target.closeEntry();
			}
		}
		Files.move(rewritten, jar, StandardCopyOption.REPLACE_EXISTING);
	}

	private record Outer(Path jar, Map<String, byte[]> expected, byte[] solid) {}

	private static Outer writeOuterJar(Path jar, Map<String, Map<String, byte[]>> targets, boolean corruptBlob)
			throws IOException {
		List<String> ids = targets.keySet().stream().sorted().toList();
		List<String> paths = targets.values()
				.stream()
				.flatMap(entries -> entries.keySet().stream())
				.distinct()
				.sorted()
				.toList();
		Map<String, Integer> pathIndexes = new HashMap<>();
		for (int index = 0; index < paths.size(); index++) pathIndexes.put(paths.get(index), index);

		List<byte[]> blobs = new ArrayList<>();
		Map<String, Integer> blobIndexes = new HashMap<>();
		Map<String, List<int[]>> refsById = new LinkedHashMap<>();
		for (String id : ids) refsById.put(id, new ArrayList<>());
		for (String path : paths) {
			for (int idIndex = ids.size() - 1; idIndex >= 0; idIndex--) {
				String id = ids.get(idIndex);
				byte[] payload = targets.get(id).get(path);
				if (payload == null) continue;
				String key = sha1(payload);
				Integer blobIndex = blobIndexes.get(key);
				if (blobIndex == null) {
					blobIndex = blobs.size();
					blobs.add(payload);
					blobIndexes.put(key, blobIndex);
				}
				refsById.get(id).add(new int[]{pathIndexes.get(path), blobIndex});
			}
		}

		ByteArrayOutputStream solidOut = new ByteArrayOutputStream();
		for (byte[] blob : blobs) solidOut.write(blob);
		byte[] solid = solidOut.toByteArray();
		if (corruptBlob) solid[0] ^= 0x01;

		Map<String, byte[]> expected = new LinkedHashMap<>();
		for (String id : ids) expected.put(id, storedJar(targets.get(id)));
		String manifest = manifestJson(solid, blobs, paths, ids, refsById, expected);
		String header = headerJson(solid, ids, expected);

		ByteArrayOutputStream compressed = new ByteArrayOutputStream();
		try (ZstdOutputStream zstd = new ZstdOutputStream(compressed)) {
			zstd.write(solid);
		}
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			zip.putNextEntry(new ZipEntry("impl/header.json"));
			zip.write(bytes(header));
			zip.closeEntry();
			zip.putNextEntry(new ZipEntry("impl/manifest.json"));
			zip.write(bytes(manifest));
			zip.closeEntry();
			zip.putNextEntry(new ZipEntry("impl/all.zst"));
			zip.write(compressed.toByteArray());
			zip.closeEntry();
		}
		return new Outer(jar, expected, solid);
	}

	private static String manifestJson(
			byte[] solid,
			List<byte[]> blobs,
			List<String> paths,
			List<String> ids,
			Map<String, List<int[]>> refsById,
			Map<String, byte[]> expected) {
		StringBuilder json = new StringBuilder();
		json.append("{\"format\":2,\"digest\":\"").append(sha1(solid)).append("\",\"blobs\":[");
		for (int index = 0; index < blobs.size(); index++) {
			if (index > 0) json.append(',');
			json.append(blobs.get(index).length);
		}
		json.append("],\"paths\":[");
		for (int index = 0; index < paths.size(); index++) {
			if (index > 0) json.append(',');
			json.append('"').append(paths.get(index)).append('"');
		}
		json.append("],\"impls\":[");
		for (int idIndex = 0; idIndex < ids.size(); idIndex++) {
			String id = ids.get(idIndex);
			if (idIndex > 0) json.append(',');
			byte[] jar = expected.get(id);
			json.append("{\"id\":\"")
					.append(id)
					.append("\",\"covers\":[\"~")
					.append(id, 0, id.indexOf('-'))
					.append("\"],\"sha1\":\"")
					.append(sha1(jar))
					.append("\",\"length\":")
					.append(jar.length)
					.append(",\"entries\":[");
			List<int[]> refs = refsById.get(id);
			for (int refIndex = 0; refIndex < refs.size(); refIndex++) {
				if (refIndex > 0) json.append(',');
				json.append('[').append(refs.get(refIndex)[0]).append(',').append(refs.get(refIndex)[1]).append(']');
			}
			json.append("]}");
		}
		return json.append("]}").toString();
	}

	private static String headerJson(byte[] solid, List<String> ids, Map<String, byte[]> expected) {
		StringBuilder json = new StringBuilder();
		json.append("{\"format\":2,\"digest\":\"").append(sha1(solid)).append("\",\"impls\":[");
		for (int index = 0; index < ids.size(); index++) {
			if (index > 0) json.append(',');
			String id = ids.get(index);
			byte[] jar = expected.get(id);
			json.append("{\"id\":\"")
					.append(id)
					.append("\",\"covers\":[\"~")
					.append(id, 0, id.indexOf('-'))
					.append("\"],\"sha1\":\"")
					.append(sha1(jar))
					.append("\",\"length\":")
					.append(jar.length)
					.append('}');
		}
		return json.append("]}").toString();
	}

	private record JarRecord(byte[] name, int flags, long crc, int size, long offset) {}

	/** The same deterministic STORED layout TightZipWriter gives the optimized impls, so the manifest SHA-1 is reproducible. */
	private static byte[] storedJar(Map<String, byte[]> entries) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		List<JarRecord> records = new ArrayList<>();
		long offset = 0L;
		for (Map.Entry<String, byte[]> entry : new TreeMap<>(entries).entrySet()) {
			byte[] name = entry.getKey().getBytes(StandardCharsets.UTF_8);
			byte[] payload = entry.getValue();
			int flags = name.length != entry.getKey().length() ? 0x0800 : 0;
			long crc = crc32(payload);
			ByteBuffer local = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
			local.putInt(0x04034B50);
			local.putShort((short) 20);
			local.putShort((short) flags);
			local.putShort((short) ZipEntry.STORED);
			local.putShort((short) 0);
			local.putShort((short) 0x0021);
			local.putInt((int) crc);
			local.putInt(payload.length);
			local.putInt(payload.length);
			local.putShort((short) name.length);
			local.putShort((short) 0);
			out.write(local.array());
			out.write(name);
			out.write(payload);
			records.add(new JarRecord(name, flags, crc, payload.length, offset));
			offset += 30L + name.length + payload.length;
		}
		long centralStart = offset;
		long centralSize = 0L;
		for (JarRecord record : records) {
			ByteBuffer central = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN);
			central.putInt(0x02014B50);
			central.putShort((short) 20);
			central.putShort((short) 20);
			central.putShort((short) record.flags());
			central.putShort((short) ZipEntry.STORED);
			central.putShort((short) 0);
			central.putShort((short) 0x0021);
			central.putInt((int) record.crc());
			central.putInt(record.size());
			central.putInt(record.size());
			central.putShort((short) record.name().length);
			central.putShort((short) 0);
			central.putShort((short) 0);
			central.putShort((short) 0);
			central.putShort((short) 0);
			central.putInt(0);
			central.putInt((int) record.offset());
			out.write(central.array());
			out.write(record.name());
			centralSize += 46L + record.name().length;
		}
		ByteBuffer eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
		eocd.putInt(0x06054B50);
		eocd.putShort((short) 0);
		eocd.putShort((short) 0);
		eocd.putShort((short) records.size());
		eocd.putShort((short) records.size());
		eocd.putInt((int) centralSize);
		eocd.putInt((int) centralStart);
		eocd.putShort((short) 0);
		out.write(eocd.array());
		return out.toByteArray();
	}

	private static long crc32(byte[] payload) {
		CRC32 crc = new CRC32();
		crc.update(payload, 0, payload.length);
		return crc.getValue();
	}

	private static String sha1(byte[] bytes) {
		return HexFormat.of().formatHex(HashUtils.newSha1Digest().digest(bytes));
	}
}
