package pl.skidam.automodpack_core.modpack;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.host.HttpExporter;
import pl.skidam.automodpack_core.host.ModpackCandidateScanner;
import pl.skidam.automodpack_core.host.ModpackExecutor;
import pl.skidam.automodpack_core.host.PackOutcomes;
import pl.skidam.automodpack_core.host.TestExecutors;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.platforms.CurseForgeAPI;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.platforms.ModrinthAPI;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.protocol.ContractRoutes;
import pl.skidam.automodpack_core.signing.HeadSignature;
import pl.skidam.automodpack_core.signing.SigningKeyStore;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;

/** HTTP mirror exports and the platform-served object contract. */

class HttpExporterTest extends ServerGenerationFixtures {

	@Test
	void exportHttpWritesTheUrlContractTreeAndReExportsStaleDocuments() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Path source = groups.resolve("main/config/example.txt");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "exported-object", StandardCharsets.UTF_8);
			ServerConfigStore.current().exportHttpDirectory = tempDir.resolve("auto-export").toString();
			ModpackExecutor executor = TestExecutors.at(server, groups, generationRoot);
			try {
				assertEquals("", new ServerConfigJsons.ServerConfigFieldsV3().exportHttpDirectory);
				assertInstanceOf(PackOutcomes.Published.class, executor.publish());
				Path autoExport = tempDir.resolve("auto-export");
				assertTrue(Files.exists(autoExport.resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
				assertTrue(Files.exists(autoExport.resolve(GenerationHosting.JOURNAL_KEY)));
				Path exportRoot = tempDir.resolve("manual-export");
				HttpExporter.Result.Exported exported = assertInstanceOf(
						HttpExporter.Result.Exported.class, executor.exportHttp(exportRoot, false));
				GenerationStore store = new GenerationStore(
						generationRoot, DataRootResolver.resolve(server).layout().objectsDirectory());
				var hosting = store.hosting().asMap();
				assertEquals(hosting.size() + 1, exported.exportedCount(), "every hosted file plus head.sig");
				assertEquals(0, exported.omittedCount());
				assertEquals(hosting.size() - 2, exported.unresolvableCount());
				for (Map.Entry<String, Path> entry : hosting.entrySet()) {
					Path exportedPath = entry.getKey().equals(GenerationHosting.HEAD_DOCUMENT_KEY)
							|| entry.getKey().equals(GenerationHosting.JOURNAL_KEY) ? exportRoot.resolve(entry.getKey())
									: exportRoot.resolve("objects").resolve(entry.getKey().toLowerCase(Locale.ROOT));
					assertArrayEquals(
							Files.readAllBytes(entry.getValue()), Files.readAllBytes(exportedPath), entry.getKey());
				}
				assertEquals(exported, executor.exportHttp(exportRoot, false));
				assertEquals(exported, executor.exportHttp(Path.of("relative-export"), false));
				assertTrue(
						Files.exists(server.resolve("relative-export").resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
				long newestObject = 0;
				try (var stream = Files.list(exportRoot.resolve("objects"))) {
					for (Path object : stream.toList()) {
						newestObject = Math.max(newestObject, Files.getLastModifiedTime(object).toMillis());
					}
				}
				long journal = Files.getLastModifiedTime(exportRoot.resolve(GenerationHosting.JOURNAL_KEY)).toMillis();
				long head = Files.getLastModifiedTime(exportRoot.resolve(GenerationHosting.HEAD_DOCUMENT_KEY))
						.toMillis();
				assertTrue(newestObject <= journal, "every object must land before the journal");
				long signature = Files.getLastModifiedTime(exportRoot.resolve(ContractRoutes.HEAD_SIGNATURE_KEY))
						.toMillis();
				assertTrue(journal <= signature && signature <= head, "the signature lands between journal and head");
				HeadSignature exportedSignature = HeadSignature
						.parse(Files.readAllBytes(exportRoot.resolve(ContractRoutes.HEAD_SIGNATURE_KEY)));
				assertEquals("", exportedSignature.tlsLeafSha256(), "a mirror's TLS is never this host's");
				assertEquals(
						HeadSignature
								.sha256Hex(Files.readAllBytes(exportRoot.resolve(GenerationHosting.HEAD_DOCUMENT_KEY))),
						exportedSignature.headSha256());
				assertEquals(
						HeadSignature.sha256Hex(Files.readAllBytes(exportRoot.resolve(GenerationHosting.JOURNAL_KEY))),
						exportedSignature.journalSha256());
				assertEquals(
						new SigningKeyStore(server.resolve(StoragePaths.SIGNING_KEY_FILE)).signer().fingerprint(),
						exportedSignature.fingerprint(), "the export signs with the server's signing-key");
				assertTrue(Files.exists(autoExport.resolve(ContractRoutes.HEAD_SIGNATURE_KEY)));
				assertFalse(
						Files.exists(exportRoot.resolve(ContractRoutes.ADVERTISE_SIGNATURE_KEY)),
						"the advertisement is never exported, so neither is its signature");
				assertFalse(Files.exists(autoExport.resolve(ContractRoutes.ADVERTISE_SIGNATURE_KEY)));
				Path exportedHead = exportRoot.resolve(GenerationHosting.HEAD_DOCUMENT_KEY);
				byte[] headBytes = Files.readAllBytes(exportedHead);
				Files.writeString(exportedHead, "x".repeat(headBytes.length), StandardCharsets.UTF_8);
				assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(exportRoot, false));
				assertArrayEquals(headBytes, Files.readAllBytes(exportedHead), "documents never ride the size-skip");
			} finally {
				executor.stop();
			}
		}
	}

	@Test
	void exportHttpPrunesPlatformServedObjectsAndRefusesPrivatePacks() throws Exception {
		ServerConfigJsons.ServerConfigFieldsV3 fixture = config();
		try (Runtime runtime = new Runtime(fixture)) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Files.createDirectories(groups.resolve("main/resourcepacks"));
			Files.writeString(
					groups.resolve("main/resourcepacks/platform-served.zip"), "platform-served",
					StandardCharsets.UTF_8);
			Files.writeString(groups.resolve("main/resourcepacks/host-only.zip"), "host-only", StandardCharsets.UTF_8);
			Map<String, Long> platformServed = new HashMap<>();
			ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			ModpackExecutor executor = new ModpackExecutor(
					server, groups, generationRoot,
					TestExecutors.deps(
							new GenerationStore(generationRoot, tempDir.resolve("objects")),
							new ModpackCandidateScanner()::scan, creation, hosting -> {}, () -> fixture, queries -> {
								Map<String, Long> hits = new HashMap<>();
								for (PlatformSourceLookup.Query query : queries) {
									if (platformServed.containsKey(query.sha1())) {
										hits.put(query.sha1(), platformServed.get(query.sha1()));
									}
								}
								return hits;
							}));
			try {
				assertInstanceOf(PackOutcomes.Published.class, executor.publish());
				Map<String, Path> objects = new HashMap<>();
				for (Map.Entry<String, Path> entry : new GenerationStore(generationRoot, tempDir.resolve("objects"))
						.hosting()
						.asMap()
						.entrySet()) {
					if (!entry.getKey().equals(GenerationHosting.HEAD_DOCUMENT_KEY)
							&& !entry.getKey().equals(GenerationHosting.JOURNAL_KEY)) {
						objects.put(HashUtils.normalizeSha1(entry.getKey()), entry.getValue());
					}
				}
				assertEquals(3, objects.size());
				String platformSha = HashUtils.sha1("platform-served".getBytes(StandardCharsets.UTF_8));
				String hostOnlySha = HashUtils.sha1("host-only".getBytes(StandardCharsets.UTF_8));
				platformServed.put(platformSha, Files.size(objects.get(platformSha)));
				Path mirror = tempDir.resolve("mirror");
				HttpExporter.Result.Exported exported = assertInstanceOf(
						HttpExporter.Result.Exported.class, executor.exportHttp(mirror, false));
				assertEquals(5, exported.exportedCount());
				assertEquals(1, exported.omittedCount());
				assertEquals(2, exported.unresolvableCount());
				assertTrue(Files.notExists(mirror.resolve("objects").resolve(platformSha)));
				assertArrayEquals(
						Files.readAllBytes(objects.get(hostOnlySha)),
						Files.readAllBytes(mirror.resolve("objects").resolve(hostOnlySha)));
				assertEquals(
						"Exported 5 files to " + mirror
								+ " (1 objects omitted: served by Modrinth/CurseForge; 2 unresolvable \u2192 included)",
						exported.receipt(mirror.toString()));
				assertEquals(exported, executor.exportHttp(mirror, false));
				platformServed.put(platformSha, Files.size(objects.get(platformSha)) + 1);
				HttpExporter.Result.Exported mismatched = assertInstanceOf(
						HttpExporter.Result.Exported.class,
						executor.exportHttp(tempDir.resolve("mirror-mismatch"), false));
				assertEquals(6, mismatched.exportedCount());
				assertEquals(0, mismatched.omittedCount());
				assertEquals(3, mismatched.unresolvableCount());
				platformServed.clear();
				HttpExporter.Result.Exported unresolvable = assertInstanceOf(
						HttpExporter.Result.Exported.class,
						executor.exportHttp(tempDir.resolve("mirror-unresolvable"), false));
				assertEquals(6, unresolvable.exportedCount());
				platformServed.put(platformSha, Files.size(objects.get(platformSha)));
				HttpExporter.Result.Exported flagAll = assertInstanceOf(
						HttpExporter.Result.Exported.class,
						executor.exportHttp(tempDir.resolve("mirror-flag-all"), true));
				assertEquals(6, flagAll.exportedCount());
				assertEquals(0, flagAll.omittedCount());
				assertEquals(0, flagAll.unresolvableCount());
				fixture.exportHttpIncludeAll = true;
				assertEquals(
						flagAll,
						assertInstanceOf(
								HttpExporter.Result.Exported.class,
								executor.exportHttp(tempDir.resolve("mirror-config-all"), false)));
			} finally {
				executor.stop();
				creation.shutdownNow();
			}
			ServerConfigJsons.ServerConfigFieldsV3 privateConfig = config();
			privateConfig.validateSecrets = true;
			privateConfig.exportHttpDirectory = tempDir.resolve("auto-export-private").toString();
			ServerConfigStore.install(privateConfig);
			ThreadPoolExecutor privateCreation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			ModpackExecutor privateExecutor = new ModpackExecutor(
					server, groups, tempDir.resolve("private-generations"),
					TestExecutors.deps(
							new GenerationStore(
									tempDir.resolve("private-generations"), tempDir.resolve("private-objects")),
							new ModpackCandidateScanner()::scan, privateCreation, hosting -> {}, () -> privateConfig,
							PlatformSourceLookup.none()));
			try {
				assertInstanceOf(PackOutcomes.Published.class, privateExecutor.publish());
				assertTrue(
						Files.notExists(
								tempDir.resolve("auto-export-private").resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
				HttpExporter.Result.Refused refused = assertInstanceOf(
						HttpExporter.Result.Refused.class,
						privateExecutor.exportHttp(tempDir.resolve("private-mirror"), false));
				assertEquals(
						"The pack validates download secrets, which a public mirror cannot enforce",
						refused.refusal().detail());
				assertTrue(Files.notExists(tempDir.resolve("private-mirror")));
			} finally {
				privateExecutor.stop();
				privateCreation.shutdownNow();
			}
		}
	}

	@Test
	void platformLookupAlwaysAsksPlatformsAndUsesManifestMurmurWithoutReadingObjects() throws Exception {
		String modrinthSha = HashUtils.sha1("cached-modrinth".getBytes(StandardCharsets.UTF_8));
		String curseForgeSha = HashUtils.sha1("cached-curseforge".getBytes(StandardCharsets.UTF_8));
		String uncachedSha = HashUtils.sha1("uncached".getBytes(StandardCharsets.UTF_8));
		long modrinthSize = "cached-modrinth".length();
		long curseForgeSize = "cached-curseforge".length();
		try (PlatformCache cache = new PlatformCache(tempDir.resolve("platform-cache.bin"))) {
			cache.putModrinth(
					modrinthSha, new ModrinthAPI(
							"project", "https://cdn.example/a.jar", "1.0.0", "a.jar", modrinthSize, modrinthSha),
					null);
			cache.putCurseForge(
					curseForgeSha,
					new CurseForgeAPI(
							"https://cdn.example/b.jar", "1.0.0", "b.jar", String.valueOf(curseForgeSize),
							curseForgeSha, 7, 0, 0, "https://www.curseforge.com/minecraft/mc-mods/b"));
			AtomicInteger modrinthCalls = new AtomicInteger();
			AtomicInteger curseForgeCalls = new AtomicInteger();
			Map<String, String> curseForgeAsked = new HashMap<>();
			FetchManager.Lookups absent = new FetchManager.Lookups(sha1s -> {
				modrinthCalls.incrementAndGet();
				return List.of();
			}, ids -> Map.of(), hashes -> {
				curseForgeCalls.incrementAndGet();
				curseForgeAsked.putAll(hashes);
				return List.of();
			});
			PlatformSourceLookup lookup = PlatformSourceLookup.resolving(cache, absent);
			Path missingObject = tempDir.resolve("no-such-cas-object");
			Map<String, Long> served = lookup.platformSizes(
					List.of(
							new PlatformSourceLookup.Query(modrinthSha, modrinthSize, missingObject, "12345"),
							new PlatformSourceLookup.Query(curseForgeSha, curseForgeSize, missingObject, "67890")));
			assertTrue(served.isEmpty(), "cached positive hits must not omit objects the platforms answer absent");
			assertEquals(1, modrinthCalls.get());
			assertEquals(1, curseForgeCalls.get());
			assertEquals(
					Map.of(modrinthSha, "12345", curseForgeSha, "67890"), curseForgeAsked,
					"manifest murmurs answer CurseForge without reading the missing objects");
		}
		FetchManager.Lookups unreachable = new FetchManager.Lookups(sha1s -> {
			throw new IllegalStateException("modrinth down");
		}, ids -> Map.of(), hashes -> null);
		PlatformSourceLookup failing = PlatformSourceLookup.resolving(null, unreachable);
		Map<String, Long> result = failing.platformSizes(
				List.of(new PlatformSourceLookup.Query(uncachedSha, 8, tempDir.resolve("missing-object"), "24680")));
		assertTrue(result.isEmpty(), "platform failures fail open instead of failing the export");
	}

	@Test
	void cachedPlatformHitDoesNotKeepAnUnlistedObjectOutOfTheMirror() throws Exception {
		ServerConfigJsons.ServerConfigFieldsV3 fixture = config();
		try (Runtime runtime = new Runtime(fixture)) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Path objects = tempDir.resolve("objects");
			Path source = groups.resolve("main/resourcepacks/unlisted.zip");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "was-listed", StandardCharsets.UTF_8);
			String objectSha = sha1("was-listed");
			Path cacheFile = tempDir.resolve("platform-cache.bin");
			try (PlatformCache cache = new PlatformCache(cacheFile)) {
				cache.putModrinth(
						objectSha,
						new ModrinthAPI(
								"project", "https://cdn.example/x.zip", "1.0.0", "x.zip", "was-listed".length(),
								objectSha),
						null);
				cache.putCurseForge(
						objectSha,
						new CurseForgeAPI(
								"https://cdn.example/x.zip", "1.0.0", "x.zip", String.valueOf("was-listed".length()),
								objectSha, 7, 0, 0, "https://www.curseforge.com/minecraft/mc-mods/x"));
			}
			AtomicInteger modrinthCalls = new AtomicInteger();
			AtomicInteger curseForgeCalls = new AtomicInteger();
			try (PlatformCache cache = new PlatformCache(cacheFile)) {
				PlatformSourceLookup lookup = PlatformSourceLookup.resolving(cache, new FetchManager.Lookups(hashes -> {
					modrinthCalls.incrementAndGet();
					return List.of();
				}, ids -> Map.of(), hashes -> {
					curseForgeCalls.incrementAndGet();
					return List.of();
				}));
				ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
				ModpackExecutor executor = new ModpackExecutor(
						server, groups, generationRoot,
						TestExecutors.deps(
								new GenerationStore(generationRoot, objects), new ModpackCandidateScanner()::scan,
								creation, hosting -> {}, () -> fixture, lookup));
				try {
					assertInstanceOf(PackOutcomes.Published.class, executor.publish());
					Path mirror = tempDir.resolve("mirror");
					HttpExporter.Result.Exported exported = assertInstanceOf(
							HttpExporter.Result.Exported.class, executor.exportHttp(mirror, false));
					assertEquals(1, modrinthCalls.get());
					assertEquals(1, curseForgeCalls.get());
					assertEquals(0, exported.omittedCount());
					assertTrue(
							Files.isRegularFile(mirror.resolve("objects").resolve(objectSha)),
							"a cached positive hit must not keep a now-unlisted object out of the mirror");
				} finally {
					executor.stop();
					creation.shutdownNow();
				}
			}
		}
	}

	@Test
	void exportHttpPassesManifestMurmurAndSkipsConfigsPolicyAndWaitingMusic() throws Exception {
		ServerConfigJsons.ServerConfigFieldsV3 fixture = config();
		try (Runtime runtime = new Runtime(fixture)) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Files.createDirectories(groups.resolve("main/config"));
			Files.createDirectories(groups.resolve("main/resourcepacks"));
			Files.writeString(groups.resolve("main/config/example.txt"), "platform-served", StandardCharsets.UTF_8);
			Path pack = groups.resolve("main/resourcepacks/pack.zip");
			Files.writeString(pack, "resource-pack-bytes", StandardCharsets.UTF_8);
			String packMurmur = HashUtils.getCurseforgeMurmurHash(pack);
			ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			String objectSha = HashUtils.sha1("platform-served".getBytes(StandardCharsets.UTF_8));
			String packSha = HashUtils.sha1("resource-pack-bytes".getBytes(StandardCharsets.UTF_8));
			List<PlatformSourceLookup.Query> asked = new ArrayList<>();
			ModpackExecutor executor = new ModpackExecutor(
					server, groups, generationRoot,
					TestExecutors.deps(
							new GenerationStore(generationRoot, tempDir.resolve("objects")),
							new ModpackCandidateScanner()::scan, creation, hosting -> {}, () -> fixture, queries -> {
								asked.addAll(queries);
								return queries.stream()
										.collect(
												Collectors.toMap(
														PlatformSourceLookup.Query::sha1,
														PlatformSourceLookup.Query::size));
							}));
			try {
				assertInstanceOf(PackOutcomes.Published.class, executor.publish());
				Path exportRoot = tempDir.resolve("new-export-target");
				HttpExporter.Result.Exported exported = assertInstanceOf(
						HttpExporter.Result.Exported.class, executor.exportHttp(exportRoot, false));
				assertEquals(1, asked.size(), "only the resource pack is a platform candidate");
				assertEquals(packSha, asked.get(0).sha1());
				assertEquals(packMurmur, asked.get(0).murmur(), "the staging murmur rides along from the manifest");
				assertEquals(1, exported.omittedCount());
				assertTrue(Files.exists(exportRoot.resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
				assertTrue(Files.exists(exportRoot.resolve(GenerationHosting.JOURNAL_KEY)));
				assertTrue(
						Files.exists(exportRoot.resolve("objects").resolve(objectSha)),
						"a config the client never asks platforms for stays in the mirror");
				assertFalse(Files.exists(exportRoot.resolve("objects").resolve(packSha)));
			} finally {
				executor.stop();
				creation.shutdownNow();
			}
		}
	}

	@Test
	void exportHttpSupportsVersionedDocumentsSubfolder() throws Exception {
		ServerConfigJsons.ServerConfigFieldsV3 fixture = config();
		Path mirror = tempDir.resolve("versioned-mirror");
		try (Runtime runtime = new Runtime(fixture)) {
			Path server = tempDir.resolve("server-v");
			Path groups = tempDir.resolve("host-modpack-v");
			Path generationRoot = tempDir.resolve("host-generations-v");
			Path source = groups.resolve("main/config/example.txt");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "version-one", StandardCharsets.UTF_8);
			ModpackExecutor executor = TestExecutors.at(server, groups, generationRoot);
			try {
				assertInstanceOf(PackOutcomes.Published.class, executor.publish());
				HttpExporter.Result.Exported v1 = assertInstanceOf(
						HttpExporter.Result.Exported.class, executor.exportHttp(mirror, "/v/1.4.0-11", false));
				assertEquals("/v/1.4.0-11", v1.documentsPath());
				assertTrue(v1.receipt(mirror.toString()).contains("(documents in /v/1.4.0-11)"));
				String sha1V1 = sha1("version-one");
				assertTrue(Files.exists(mirror.resolve("objects").resolve(sha1V1)));
				assertTrue(Files.exists(mirror.resolve("v/1.4.0-11").resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
				assertTrue(Files.exists(mirror.resolve("v/1.4.0-11").resolve(GenerationHosting.JOURNAL_KEY)));
				assertTrue(Files.exists(mirror.resolve("v/1.4.0-11").resolve(ContractRoutes.HEAD_SIGNATURE_KEY)));
				assertFalse(Files.exists(mirror.resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));

				Files.writeString(source, "version-two", StandardCharsets.UTF_8);
				assertInstanceOf(PackOutcomes.Published.class, executor.publish());
				HttpExporter.Result.Exported v2 = assertInstanceOf(
						HttpExporter.Result.Exported.class, executor.exportHttp(mirror, "v/1.4.0-12/", false));
				assertEquals("/v/1.4.0-12", v2.documentsPath());
				String sha1V2 = sha1("version-two");
				assertTrue(Files.exists(mirror.resolve("objects").resolve(sha1V1)), "v1 object stays shared");
				assertTrue(Files.exists(mirror.resolve("objects").resolve(sha1V2)), "v2 object added to shared pool");
				assertTrue(Files.exists(mirror.resolve("v/1.4.0-11").resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
				assertTrue(Files.exists(mirror.resolve("v/1.4.0-12").resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
				assertTrue(Files.exists(mirror.resolve("v/1.4.0-12").resolve(GenerationHosting.JOURNAL_KEY)));
				assertTrue(Files.exists(mirror.resolve("v/1.4.0-12").resolve(ContractRoutes.HEAD_SIGNATURE_KEY)));

				assertInstanceOf(HttpExporter.Result.Refused.class, executor.exportHttp(mirror, "../escape", false));
				assertInstanceOf(HttpExporter.Result.Refused.class, executor.exportHttp(mirror, "/v/1.", false));
				assertInstanceOf(HttpExporter.Result.Refused.class, executor.exportHttp(mirror, "/v/nul", false));
				assertInstanceOf(HttpExporter.Result.Refused.class, executor.exportHttp(mirror, "/v/con.1", false));
			} finally {
				executor.stop();
			}
		}
	}
}
