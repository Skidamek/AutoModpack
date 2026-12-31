package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import pl.skidam.automodpack_core.Sha1CollisionFixture;
import pl.skidam.automodpack_core.delta.ZipDelta;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.GroupFileFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.ModpackGroupFields;
import pl.skidam.automodpack_core.modpack.candidate.CandidateBuildException;
import pl.skidam.automodpack_core.modpack.candidate.CandidateSource;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.candidate.ServerObjectStore;
import pl.skidam.automodpack_core.modpack.candidate.StableSourceSnapshotter;
import pl.skidam.automodpack_core.modpack.candidate.StagedObject;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.platforms.ModrinthAPI;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.protocol.DocumentFetch;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;

/**
 * End-to-end collision defenses using the real SHAttered SHA-1 collision pair, plus rc.12 head compatibility pinned
 * to v5.0.0-rc.12's exact GenerationJsons.HeadDocumentFields shape.
 */
class CollisionEndToEndTest {

	@TempDir
	Path tempDir;

	@Test
	void platformServingTwinFallsBackToServerCopy() throws Exception {
		AtomicInteger platformHits = new AtomicInteger();
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/twin.jar", exchange -> {
			platformHits.incrementAndGet();
			exchange.sendResponseHeaders(200, Sha1CollisionFixture.A.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(Sha1CollisionFixture.A);
			}
		});
		server.start();
		try {
			int port = server.getAddress().getPort();
			Path dataRoot = tempDir.resolve("fallback-data");
			DataRootResolver.Layout layout = new DataRootResolver.Layout(dataRoot);
			Path staging = Files.createDirectories(layout.stagingDirectory());
			Identity identity = Identity.of(dataRoot);
			FetchManager fetcher = new FetchManager(List.of(), identity.platforms);
			DownloadManager manager = new DownloadManager(
					Sha1CollisionFixture.B.length, layout, staging, fetcher, identity.files);
			AtomicInteger hostHits = new AtomicInteger();
			manager.attachTransport(servingBytes(Sha1CollisionFixture.B, hostHits));

			AtomicBoolean succeeded = new AtomicBoolean();
			AtomicBoolean failed = new AtomicBoolean();
			manager.enqueueOnly(
					"mods/real.jar", Sha1CollisionFixture.SHA1, Sha1CollisionFixture.SHA512_B, null, "mod",
					List.of(
							new DownloadSource(
									"http://127.0.0.1:" + port + "/twin.jar", DownloadSource.Provider.MODRINTH)),
					Sha1CollisionFixture.B.length, null, () -> succeeded.set(true), category -> failed.set(true));
			manager.startQueued();
			manager.joinAll();
			manager.finish();

			assertTrue(platformHits.get() >= 1, "platform twin source must have been attempted");
			assertEquals(1, hostHits.get(), "client must fall back to the server copy");
			assertTrue(succeeded.get(), "server copy must satisfy SHA-512 verification");
			assertFalse(failed.get());
			assertNull(manager.firstCollision(), "falling back from a platform twin is not a terminal collision");
			assertArrayEquals(Sha1CollisionFixture.B, Files.readAllBytes(layout.objectFile(Sha1CollisionFixture.SHA1)));
		} finally {
			server.stop(0);
		}
	}

	@Test
	void serverServingTwinOfModrinthListedFileCountsAsUnlisted() throws Exception {
		Path dataRoot = tempDir.resolve("unlisted-data");
		Identity identity = Identity.of(dataRoot);
		PlatformCache cache = identity.platforms;

		// Modrinth genuinely lists twin A; the server head offers twin B under the same SHA-1.
		ModrinthAPI modrinthA = new ModrinthAPI(
				"proj-real", "https://cdn.modrinth.com/data/proj-real/a.jar", "1.0.0", "a.jar",
				Sha1CollisionFixture.A.length, Sha1CollisionFixture.SHA1, "client", Sha1CollisionFixture.SHA512_A);
		FetchManager.Lookups lookups = new FetchManager.Lookups(
				hashes -> List.of(modrinthA), ids -> Map.of("proj-real", "real-mod"), murmurs -> List.of());

		ModpackJsons.CompleteModpackContentFields policy = new ModpackJsons.CompleteModpackContentFields();
		policy.modpackId = ModpackId.generate();
		policy.modpackName = "Twin Pack";
		ModpackGroupFields group = new ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = Map.of(
				"mods/mod.jar", new GroupFileFields(
						String.valueOf(Sha1CollisionFixture.B.length), false, Sha1CollisionFixture.SHA1, null));
		policy.groups = Map.of("main", group);
		GenerationJsons.HeadDocumentFields head = TestPacks.head(GroupManifestValidator.validate(policy));
		head.sha512 = Map.of(Sha1CollisionFixture.SHA1, Sha1CollisionFixture.SHA512_B);
		SelectedModpackTarget target = SelectedModpackTarget.prepareDefault(head, ClientPlatform.LINUX);

		SourceLookup sourceLookup = new SourceLookup(cache, lookups);
		sourceLookup.lookUp(target);
		assertEquals(
				List.of("mods/mod.jar"), sourceLookup.unlistedJars(target),
				"a file whose SHA-512 disagrees with Modrinth must count as unlisted");
	}

	@Test
	void zipDeltaRejectsRebuiltSha1TwinAndRequestsWholeDownload() throws Exception {
		// By Merkle-Damgard, prefix A and prefix B keep the same SHA-1 when followed by an identical ZIP body.
		byte[] zipTail = validZipBytes();
		byte[] zipA = Sha1CollisionFixture.withSuffix(Sha1CollisionFixture.A, zipTail);
		byte[] zipB = Sha1CollisionFixture.withSuffix(Sha1CollisionFixture.B, zipTail);
		String sharedSha1 = HashUtils.sha1(zipA);
		assertEquals(sharedSha1, HashUtils.sha1(zipB));
		assertNotEquals(HashUtils.sha512(zipA), HashUtils.sha512(zipB));

		Path base = tempDir.resolve("base.zip");
		Path output = tempDir.resolve("rebuilt.zip");
		Files.write(base, zipA);

		long reused = ZipDelta.build(base, output, zipB.length, sharedSha1, HashUtils.sha512(zipB), ranges -> {
			try (var channel = Files.newByteChannel(output, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
				for (long[] range : ranges) {
					channel.position(range[0]);
					channel.write(ByteBuffer.wrap(zipA, (int) range[0], (int) (range[1] - range[0])));
				}
			}
		});
		assertEquals(
				-1L, reused, "delta rebuild matching SHA-1 with the twin SHA-512 must fall back to whole download");
	}

	@Test
	void serverReplacingPublishedFileWithItsTwinIsRefused() throws Exception {
		Path serverRoot = tempDir.resolve("server");
		Path dataRoot = tempDir.resolve("server-data");
		Path objects = dataRoot.resolve("objects");
		Path staging = Files.createDirectories(serverRoot.resolve("staging"));
		DataRootResolver.Location location = new DataRootResolver.Location(
				dataRoot, HashUtils.sha1("server-twin"), dataRoot);
		Identity identity = Identity.of(dataRoot);
		GenerationStore store = new GenerationStore(serverRoot, objects, location, null);
		StableSourceSnapshotter snapshotter = new StableSourceSnapshotter();

		Path modFile = tempDir.resolve("host-modpack/mods/mod.jar");
		Files.createDirectories(modFile.getParent());
		Files.write(modFile, Sha1CollisionFixture.A);
		CandidateSource source = new CandidateSource(
				"main", "mods/mod.jar", CandidateSource.SourceKind.GROUP_DIRECTORY, modFile, null);
		StableSourceSnapshotter.Snapshot first = snapshotter
				.snapshot(source, false, staging, identity.files, null, objects, true);

		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = ModpackId.generate();
		fields.modpackName = "Server Twin Pack";
		ModpackGroupFields group = new ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = Map.of(
				"mods/mod.jar",
				new GroupFileFields(
						String.valueOf(first.file().size()), first.file().editable(), first.file().sha1(),
						first.file().murmur()));
		fields.groups = Map.of("main", group);
		ModpackCandidate candidate = new ModpackCandidate(
				GroupManifestValidator.validate(fields), new TreeMap<>(Map.of(first.object().sha1(), first.object())),
				List.of());
		store.publish(candidate, "initial", identity.files);

		// Replace the source file on disk with the real SHAttered twin of the same SHA-1 and size.
		Files.write(modFile, Sha1CollisionFixture.B);
		CandidateBuildException refused = assertThrows(
				CandidateBuildException.class,
				() -> snapshotter.snapshot(source, false, staging, identity.files, null, objects, true));
		assertInstanceOf(Sha1CollisionException.class, refused.getCause());

		// Also verify ServerObjectStore refuses direct promotion of the twin over A.
		Path stagedB = staging.resolve("twin-b.jar");
		Files.write(stagedB, Sha1CollisionFixture.B);
		ServerObjectStore objectStore = new ServerObjectStore(objects, staging, () -> identity.sha512);
		assertThrows(
				Sha1CollisionException.class,
				() -> objectStore.promoteAll(
						new TreeMap<>(
								Map.of(
										Sha1CollisionFixture.SHA1,
										new StagedObject(
												Sha1CollisionFixture.SHA1, Sha1CollisionFixture.B.length, stagedB,
												Sha1CollisionFixture.SHA512_B))),
						identity.files));

		// Stored object and served head remain A.
		assertArrayEquals(
				Sha1CollisionFixture.A,
				Files.readAllBytes(DataRootResolver.objectFile(objects, Sha1CollisionFixture.SHA1)));
		GenerationJsons.HeadDocumentFields served = ConfigTools.read(
				store.hosting().get(GenerationHosting.HEAD_DOCUMENT_KEY), GenerationJsons.HeadDocumentFields.class)
				.orElseThrow();
		assertEquals(Sha1CollisionFixture.SHA512_A, served.sha512.get(Sha1CollisionFixture.SHA1));
	}

	/** Exact v5.0.0-rc.12 HeadDocumentFields shape (no sha512, no requires). */
	static class Rc12HeadDocumentFields {
		public String contentToken = "";
		public String policySha1 = "";
		public String createdAt = "";
		public long journalHead;
		public String waitingMusicSha1 = "";
		public GenerationJsons.OwnershipLedgerFields ownershipLedger = new GenerationJsons.OwnershipLedgerFields();
		public ModpackJsons.CompleteModpackContentFields policy = new ModpackJsons.CompleteModpackContentFields();
	}

	@Test
	void rc12HeadReaderParsesExtendedHeadAndPassesPolicyHashCheck() throws Exception {
		byte[] bytes = "rc12-compat-mod".getBytes(StandardCharsets.UTF_8);
		String sha1 = HashUtils.sha1(bytes);
		String sha512 = HashUtils.sha512(bytes);
		ModpackJsons.CompleteModpackContentFields policy = new ModpackJsons.CompleteModpackContentFields();
		policy.modpackId = ModpackId.generate();
		policy.modpackName = "Compat Pack";
		ModpackGroupFields group = new ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = Map.of("config/a.txt", new GroupFileFields(String.valueOf(bytes.length), false, sha1, null));
		policy.groups = Map.of("main", group);

		GenerationJsons.HeadDocumentFields head = TestPacks.head(GroupManifestValidator.validate(policy));
		head.sha512 = Map.of(sha1, sha512);
		head.requires = List.of("future-feature");

		Path file = tempDir.resolve(StoragePaths.SERVER_PROJECTION_FILE.getFileName());
		Files.writeString(file, ConfigTools.COMPACT.toJson(head), StandardCharsets.UTF_8);

		// Deserialized through rc.12's exact field set using Gson 2.8.9.
		Rc12HeadDocumentFields parsed = ConfigTools.GSON
				.fromJson(Files.readString(file, StandardCharsets.UTF_8), Rc12HeadDocumentFields.class);
		assertEquals(head.contentToken, parsed.contentToken);
		assertEquals(head.journalHead, parsed.journalHead);
		assertEquals(head.policySha1, parsed.policySha1);
		assertEquals(
				parsed.policySha1,
				HashUtils.sha1(ConfigTools.GSON.toJson(parsed.policy).getBytes(StandardCharsets.UTF_8)),
				"rc.12 policySha1 check must still pass when sha512 and requires sit outside policy");
	}

	private static byte[] validZipBytes() throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			zip.setLevel(Deflater.NO_COMPRESSION);
			zip.putNextEntry(new ZipEntry("shared.bin"));
			byte[] payload = new byte[64 * 1024];
			for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 31 + 7);
			zip.write(payload);
			zip.closeEntry();
		}
		byte[] zipBytes = out.toByteArray();
		// Shift local header offset in the central directory and central directory offset in EOCD past the 320-byte prefix.
		int shift = Sha1CollisionFixture.A.length;
		for (int i = 0; i <= zipBytes.length - 4; i++) {
			if (zipBytes[i] == 0x50 && zipBytes[i + 1] == 0x4b && zipBytes[i + 2] == 0x01 && zipBytes[i + 3] == 0x02) {
				addIntLe(zipBytes, i + 42, shift);
			} else
				if (zipBytes[i] == 0x50 && zipBytes[i + 1] == 0x4b && zipBytes[i + 2] == 0x05
						&& zipBytes[i + 3] == 0x06) {
							addIntLe(zipBytes, i + 16, shift);
						}
		}
		return zipBytes;
	}

	private static void addIntLe(byte[] data, int offset, int delta) {
		int value = (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8) | ((data[offset + 2] & 0xFF) << 16)
				| ((data[offset + 3] & 0xFF) << 24);
		value += delta;
		data[offset] = (byte) value;
		data[offset + 1] = (byte) (value >>> 8);
		data[offset + 2] = (byte) (value >>> 16);
		data[offset + 3] = (byte) (value >>> 24);
	}

	private static PackTransport servingBytes(byte[] bytes, AtomicInteger hits) {
		return new PackTransport() {
			@Override
			public CompletableFuture<Path> downloadObject(
					byte[] sha1Hex,
					Path destination,
					long fileSize,
					IntConsumer progress) {
				hits.incrementAndGet();
				try {
					Files.write(PartialResume.dataFile(destination), bytes);
					PartialResume.commit(destination, 0, bytes.length);
					if (progress != null) progress.accept(bytes.length);
					return CompletableFuture.completedFuture(destination);
				} catch (IOException e) {
					return CompletableFuture.failedFuture(e);
				}
			}

			@Override
			public CompletableFuture<Path> downloadSmallObject(
					byte[] sha1Hex,
					Path destination,
					long maxBytes,
					OutputStream tap) {
				return CompletableFuture.failedFuture(new IOException("unused"));
			}

			@Override
			public CompletableFuture<DocumentFetch> downloadDocument(
					byte[] key,
					Path destination,
					DocumentConditional conditional,
					IntConsumer progress) {
				return CompletableFuture.failedFuture(new IOException("unused"));
			}

			@Override
			public CompletableFuture<DocumentFetch> downloadDocument(
					byte[] key,
					Path destination,
					DocumentConditional conditional,
					OutputStream tap) {
				return CompletableFuture.failedFuture(new IOException("unused"));
			}

			@Override
			public void abortTransfers() {}

			@Override
			public String windowSummary() {
				return "stub";
			}

			@Override
			public void close() {}
		};
	}
}
