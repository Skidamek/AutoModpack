package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.bytes;

import java.util.List;

import org.junit.jupiter.api.Test;

/** How the impl manifest parses the content-addressed blob table, covers versions and resolves a loader and game version to an entry. */
class ImplManifestTest {
	private static final String DIGEST = "a".repeat(40);
	private static final String SLICE_A_SHA1 = "b".repeat(40);
	private static final String SLICE_B_SHA1 = "c".repeat(40);

	@Test
	void parsesEntriesAndSharedTables() {
		ImplManifest manifest = parse(manifestJson());

		assertEquals(2, manifest.format());
		assertEquals(DIGEST, manifest.digest());
		assertArrayEquals(new int[]{1024, 1, 512}, manifest.blobs());
		assertEquals(List.of("shared/A.class", "z/B.class"), manifest.paths());
		assertEquals(2, manifest.entries().size());
		ImplManifest.Entry first = manifest.entries()
				.stream()
				.filter(entry -> entry.id().equals("1.20.1-fabric"))
				.findFirst()
				.orElseThrow();
		assertEquals(List.of("1.20", "1.20.1"), first.covers());
		assertEquals(SLICE_A_SHA1, first.sha1());
		assertEquals(2048, first.length());
		assertEquals(List.of(new ImplManifest.EntryRef(0, 0), new ImplManifest.EntryRef(1, 1)), first.entries());
		ImplManifest.Entry second = manifest.entries()
				.stream()
				.filter(entry -> entry.id().equals("26.1-fabric"))
				.findFirst()
				.orElseThrow();
		assertEquals(List.of("~26.1"), second.covers());
		assertEquals(1024, second.length());
		assertEquals(List.of(new ImplManifest.EntryRef(0, 2)), second.entries());
	}

	@Test
	void resolvesPatchReleasesToTheCoveringTarget() {
		ImplManifest manifest = parse(manifestJson());

		assertEquals("26.1-fabric", manifest.entryFor("fabric", "26.1").id());
		assertEquals("26.1-fabric", manifest.entryFor("fabric", "26.1.2").id());
		assertEquals("26.1-fabric", manifest.entryFor("fabric", "26.1.3").id());
		assertEquals("26.1-fabric", manifest.entryFor("fabric", "26.1.2-rc1").id());
		assertEquals("1.20.1-fabric", manifest.entryFor("fabric", "1.20.1").id());
		assertEquals("1.20.1-fabric", manifest.entryFor("fabric", "1.20").id());
	}

	@Test
	void uncoveredVersionsCrashWithTheCoverage() {
		ImplManifest manifest = parse(manifestJson());

		IllegalStateException thrown = assertThrows(
				IllegalStateException.class, () -> manifest.entryFor("neoforge", "1.20.1"));
		assertTrue(thrown.getMessage().contains("1.20.1") && thrown.getMessage().contains("26.1-fabric [~26.1]"));
		assertThrows(IllegalStateException.class, () -> manifest.entryFor("fabric", "26.2"));
	}

	@Test
	void ambiguousCoverageCrashes() {
		ImplManifest manifest = parse(ambiguousManifestJson());

		IllegalStateException thrown = assertThrows(
				IllegalStateException.class, () -> manifest.entryFor("fabric", "26.1.1"));
		assertTrue(
				thrown.getMessage().contains("26.1-fabric") && thrown.getMessage().contains("26.1.1-fabric")
						&& thrown.getMessage().contains("ambiguous"));
		assertThrows(IllegalStateException.class, () -> manifest.entryFor("fabric", "26.1.1.5"));
		assertEquals("26.1-fabric", manifest.entryFor("fabric", "26.1").id());
	}

	@Test
	void coversAnswersWhatEntryForWouldMountWithoutCrashing() {
		ImplManifest manifest = parse(manifestJson());

		assertTrue(manifest.covers("fabric", "26.1.2"));
		assertTrue(manifest.covers("fabric", "1.20"));
		assertFalse(manifest.covers("neoforge", "26.1"));
		assertFalse(manifest.covers("fabric", "26.2"));
		assertFalse(manifest.covers("fabric", "25w14a"), "a snapshot name never resolves to an impl");
		assertFalse(parse(ambiguousManifestJson()).covers("fabric", "26.1.1"), "entryFor crashes on ambiguity");
	}

	@Test
	void splitOffPatchLineResolvesWithoutAmbiguity() {
		ImplManifest manifest = parse(splitManifestJson());

		assertEquals("26.1-fabric", manifest.entryFor("fabric", "26.1").id());
		assertEquals("26.1.1-fabric", manifest.entryFor("fabric", "26.1.1").id());
		assertEquals("26.1.1-fabric", manifest.entryFor("fabric", "26.1.2").id());
		assertEquals("26.1.1-fabric", manifest.entryFor("fabric", "26.1.9.9").id());
		assertThrows(IllegalStateException.class, () -> manifest.entryFor("fabric", "26.2"));
		assertEquals("26.1-fabric", manifest.entryFor("fabric", "26.1-rc1").id());
	}

	@Test
	void parsesTheResolutionHeaderWithoutBlobOrEntryTables() {
		ImplManifest header = ImplManifest.parseHeader(bytes(headerJson()));

		assertEquals(2, header.format());
		assertEquals(DIGEST, header.digest());
		assertTrue(header.blobs().length == 0 && header.paths().isEmpty());
		ImplManifest.Entry first = header.entries()
				.stream()
				.filter(entry -> entry.id().equals("1.20.1-fabric"))
				.findFirst()
				.orElseThrow();
		assertEquals(List.of("1.20", "1.20.1"), first.covers());
		assertEquals(SLICE_A_SHA1, first.sha1());
		assertEquals(2048, first.length());
		assertTrue(first.entries().isEmpty());
		assertEquals("26.1-fabric", header.entryFor("fabric", "26.1.2").id());
		assertThrows(IllegalStateException.class, () -> header.entryFor("neoforge", "1.20.1"));
	}

	@Test
	void rejectsMalformedHeaders() {
		assertThrows(IllegalStateException.class, () -> parseHeader("not json"));
		assertThrows(
				IllegalStateException.class, () -> parseHeader(headerJson().replace("\"format\":2", "\"format\":1")));
		assertThrows(IllegalStateException.class, () -> parseHeader(headerJson().replace(DIGEST, "zz")));
		assertThrows(
				IllegalStateException.class,
				() -> parseHeader(
						headerJson().replace(
								headerImpl("26.1-fabric", "[\"~26.1\"]", SLICE_B_SHA1, 1024),
								headerImpl("1.20.1-fabric", "[\"~26.1\"]", SLICE_B_SHA1, 1024))));
		assertThrows(
				IllegalStateException.class,
				() -> parseHeader(headerJson().replace("\"covers\":[\"~26.1\"]", "\"covers\":[\"26\"]")));
		assertThrows(
				IllegalStateException.class,
				() -> parseHeader(headerJson().replace("\"length\":1024", "\"length\":-1")));
		assertThrows(IllegalStateException.class, () -> parseHeader(headerJson().replace(",\"length\":1024", "")));
	}

	@Test
	void rejectsMalformedManifests() {
		assertInvalid("not json");
		assertInvalid("{\"digest\":\"" + DIGEST + "\"}");
		assertInvalid(manifestJson().replace("\"format\":2", "\"format\":1"));
		assertInvalid("{\"format\":2,\"impls\":[]}");
		assertInvalid(manifestJson().replace(DIGEST, "zz"));
		assertInvalid(manifestJson().replace("[1024,1,512]", "[-1,1,512]"));
		assertInvalid(manifestJson().replace("[1024,1,512]", "[1.5,1,512]"));
		assertInvalid(
				manifestJson()
						.replace("[\"shared/A.class\",\"z/B.class\"]", "[\"shared/A.class\",\"shared/A.class\"]"));
		assertInvalid(manifestJson().replace("[\"shared/A.class\",\"z/B.class\"]", "[\"\",\"z/B.class\"]"));
		assertInvalid(manifestJson().replace(SLICE_A_SHA1, "zz"));
		assertInvalid(manifestJson().replace(",\"length\":2048", ""));
		assertInvalid(manifestJson().replace("\"length\":2048", "\"length\":-1"));
		assertInvalid(manifestJson().replace("[[0,0],[1,1]]", "[[2,0],[1,1]]"));
		assertInvalid(manifestJson().replace("[[0,0],[1,1]]", "[[0,3],[1,1]]"));
		assertInvalid(manifestJson().replace("[[0,0],[1,1]]", "[[1,1],[0,0]]"));
		assertInvalid(manifestJson().replace("[[0,0],[1,1]]", "[[0,0,1],[1,1]]"));
		assertInvalid(manifestJson().replace("[[0,0],[1,1]]", "[[0]]"));
		assertInvalid(manifestJson().replace("\"covers\":[\"1.20\",\"1.20.1\"]", "\"covers\":[\"26\"]"));
		assertInvalid(manifestJson().replace("\"covers\":[\"~26.1\"]", "\"covers\":[\"~\"]"));
		assertInvalid(
				manifest(
						"[1,2]", "[\"shared/A.class\",\"z/B.class\"]",
						impl("26.1-fabric", "[\"~26.1\"]", SLICE_A_SHA1, 1, "[[0,0]]")));
		assertInvalid(
				manifest(
						"[1]", "[\"shared/A.class\",\"z/B.class\"]",
						impl("26.1-fabric", "[\"~26.1\"]", SLICE_A_SHA1, 1, "[[0,0]]")));
		assertInvalid(
				manifest(
						"[1]", "[\"shared/A.class\"]", impl("26.1-fabric", "[\"~26.1\"]", SLICE_A_SHA1, 1, "[[0,0]]"),
						impl("26.1-fabric", "[\"~26.1.1\"]", SLICE_B_SHA1, 1, "[[0,0]]")));
	}

	private static void assertInvalid(String json) {
		assertThrows(IllegalStateException.class, () -> parse(json), json);
	}

	private static ImplManifest parse(String json) {
		return ImplManifest.parse(bytes(json));
	}

	private static ImplManifest parseHeader(String json) {
		return ImplManifest.parseHeader(bytes(json));
	}

	private static String headerJson() {
		return "{\"format\":2,\"digest\":\"" + DIGEST + "\",\"impls\":["
				+ headerImpl("1.20.1-fabric", "[\"1.20\",\"1.20.1\"]", SLICE_A_SHA1, 2048) + ","
				+ headerImpl("26.1-fabric", "[\"~26.1\"]", SLICE_B_SHA1, 1024) + "]}";
	}

	private static String headerImpl(String id, String covers, String sha1, long length) {
		return "{\"id\":\"" + id + "\",\"covers\":" + covers + ",\"sha1\":\"" + sha1 + "\",\"length\":" + length + "}";
	}

	private static String manifestJson() {
		return manifest(
				"[1024,1,512]", "[\"shared/A.class\",\"z/B.class\"]",
				impl("1.20.1-fabric", "[\"1.20\",\"1.20.1\"]", SLICE_A_SHA1, 2048, "[[0,0],[1,1]]"),
				impl("26.1-fabric", "[\"~26.1\"]", SLICE_B_SHA1, 1024, "[[0,2]]"));
	}

	private static String ambiguousManifestJson() {
		return manifest(
				"[1]", "[\"shared/A.class\"]", impl("26.1-fabric", "[\"~26.1\"]", SLICE_A_SHA1, 1, "[[0,0]]"),
				impl("26.1.1-fabric", "[\"~26.1.1\"]", SLICE_B_SHA1, 8191, "[[0,0]]"));
	}

	private static String splitManifestJson() {
		return manifest(
				"[1]", "[\"shared/A.class\"]", impl("26.1-fabric", "[\"26.1\"]", SLICE_A_SHA1, 1, "[[0,0]]"),
				impl("26.1.1-fabric", "[\"~26.1.1\"]", SLICE_B_SHA1, 8191, "[[0,0]]"));
	}

	private static String manifest(String blobs, String paths, String... impls) {
		return "{\"format\":2,\"digest\":\"" + DIGEST + "\",\"blobs\":" + blobs + ",\"paths\":" + paths + ",\"impls\":["
				+ String.join(",", impls) + "]}";
	}

	private static String impl(String id, String covers, String sha1, long length, String entries) {
		return "{\"id\":\"" + id + "\",\"covers\":" + covers + ",\"sha1\":\"" + sha1 + "\",\"length\":" + length
				+ ",\"entries\":" + entries + "}";
	}
}
