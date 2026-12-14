package pl.skidam.automodpack_core.modpack;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.host.HttpExporter;
import pl.skidam.automodpack_core.host.ModpackCandidateScanner;
import pl.skidam.automodpack_core.host.ModpackExecutor;
import pl.skidam.automodpack_core.host.TestExecutors;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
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
				assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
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
			Files.createDirectories(groups.resolve("main/config"));
			Files.writeString(
					groups.resolve("main/config/platform-served.txt"), "platform-served", StandardCharsets.UTF_8);
			Files.writeString(groups.resolve("main/config/host-only.txt"), "host-only", StandardCharsets.UTF_8);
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
				assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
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
				assertInstanceOf(ModpackExecutor.Published.class, privateExecutor.publish());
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
	void exportHttpCreatesTheTargetWhenEveryObjectIsPlatformServed() throws Exception {
		ServerConfigJsons.ServerConfigFieldsV3 fixture = config();
		try (Runtime runtime = new Runtime(fixture)) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Files.createDirectories(groups.resolve("main/config"));
			Files.writeString(groups.resolve("main/config/example.txt"), "platform-served", StandardCharsets.UTF_8);
			ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			String objectSha = HashUtils.sha1("platform-served".getBytes(StandardCharsets.UTF_8));
			ModpackExecutor executor = new ModpackExecutor(
					server, groups, generationRoot,
					TestExecutors.deps(
							new GenerationStore(generationRoot, tempDir.resolve("objects")),
							new ModpackCandidateScanner()::scan, creation, hosting -> {}, () -> fixture,
							queries -> queries.stream()
									.collect(
											Collectors.toMap(
													PlatformSourceLookup.Query::sha1,
													PlatformSourceLookup.Query::size))));
			try {
				assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
				Path exportRoot = tempDir.resolve("new-export-target");
				HttpExporter.Result.Exported exported = assertInstanceOf(
						HttpExporter.Result.Exported.class, executor.exportHttp(exportRoot, false));
				assertEquals(2, exported.omittedCount());
				assertTrue(Files.isDirectory(exportRoot));
				assertTrue(Files.exists(exportRoot.resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
				assertTrue(Files.exists(exportRoot.resolve(GenerationHosting.JOURNAL_KEY)));
				assertFalse(Files.exists(exportRoot.resolve("objects").resolve(objectSha)));
			} finally {
				executor.stop();
				creation.shutdownNow();
			}
		}
	}
}
