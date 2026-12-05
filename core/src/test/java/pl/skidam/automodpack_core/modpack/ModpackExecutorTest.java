package pl.skidam.automodpack_core.modpack;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.Hosting;
import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.loader.LoaderManagerService.ModPlatform;
import pl.skidam.automodpack_core.modpack.candidate.CandidateBuildException;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidateScanner;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.group.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;

class ModpackExecutorTest {
	@TempDir
	Path tempDir;

	@Test
	void previewGuardAndPatchNotePublicationPreserveCommitBoundaries() throws Exception {
		Path server = tempDir.resolve("server");
		Path groups = tempDir.resolve("host-modpack");
		Path generationRoot = tempDir.resolve("host-generations");
		Path source = groups.resolve("main/config/example.txt");
		Files.createDirectories(source.getParent());
		Files.writeString(source, "one", StandardCharsets.UTF_8);
		Path notes = groups.resolve("patch-notes.md");

		RuntimeSnapshot snapshot = new RuntimeSnapshot();
		ServerConfigStore.install(config());
		TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
		String previous = System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, tempDir.resolve("data").toAbsolutePath().normalize().toString());
		ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot);
		try {
			assertEquals("A state guard is unavailable before the root generation is published",
					assertInstanceOf(ModpackExecutor.PublishResult.Rejected.class, executor.publishIfContent("0".repeat(40), null)).detail());
			ModpackExecutor.PreviewResult preview = executor.preview();
			ModpackExecutor.PreviewReady ready = assertInstanceOf(ModpackExecutor.PreviewReady.class, preview);
			assertTrue(Files.notExists(generationRoot.resolve(StoragePaths.SERVER_JOURNAL_FILE.getFileName().toString())));
			assertTrue(Files.notExists(generationRoot.resolve(StoragePaths.SERVER_PROJECTION_FILE.getFileName().toString())));
			assertTrue(Files.notExists(generationRoot.resolve(StoragePaths.SERVER_STAGING_DIR.getFileName().toString())));
			assertTrue(executor.currentDocument().isEmpty());
			assertTrue(Files.exists(notes));
			assertEquals("", Files.readString(notes, StandardCharsets.UTF_8));

			ModpackExecutor.PublishResult root = executor.publish();
			ModpackExecutor.Published publishedRoot = assertInstanceOf(ModpackExecutor.Published.class, root);
			assertTrue(publishedRoot.state().parent().isEmpty());
			String rootToken = publishedRoot.current().contentToken();
			assertEquals(rootToken, ready.state().contentToken());
			var rootDocument = executor.currentDocument().orElseThrow();
			assertEquals(rootDocument, assertInstanceOf(ModpackExecutor.NoChanges.class, executor.publish()).current());
			assertTrue(Files.exists(generationRoot.resolve(StoragePaths.SERVER_JOURNAL_FILE.getFileName().toString())));
			assertTrue(Files.exists(generationRoot.resolve(StoragePaths.SERVER_PROJECTION_FILE.getFileName().toString())));

			Files.writeString(notes, "pending", StandardCharsets.UTF_8);
			assertInstanceOf(ModpackExecutor.NoChanges.class, executor.publish());
			assertTrue(Files.exists(notes));

			Files.writeString(source, "two", StandardCharsets.UTF_8);
			ModpackExecutor.PublishResult.Rejected mismatch = assertInstanceOf(ModpackExecutor.PublishResult.Rejected.class, executor.publishIfContent(rootToken, null));
			assertEquals("Fresh candidate content does not match the requested guard", mismatch.detail());
			assertNull(mismatch.cause());
			assertTrue(Files.exists(notes));

			String nextToken = assertInstanceOf(ModpackExecutor.PreviewReady.class, executor.preview()).state().contentToken();
			ModpackExecutor.Published changed = assertInstanceOf(ModpackExecutor.Published.class, executor.publishIfContent(nextToken, null));
			assertEquals(nextToken, changed.state().contentToken());
			assertEquals(rootToken, changed.state().parent().orElseThrow().contentToken());
			assertEquals(nextToken, executor.currentDocument().orElseThrow().contentToken());
			assertTrue(Files.exists(notes));
			assertEquals("", Files.readString(notes, StandardCharsets.UTF_8));

			ModpackExecutor.Reverted reverted = assertInstanceOf(ModpackExecutor.Reverted.class, executor.revert(1, "back to first"));
			assertEquals(rootToken, reverted.current().contentToken());
			assertEquals(1, reverted.targetSeq());
			assertEquals(3, executor.technicalHistory(10).size());
			assertEquals(rootToken, executor.currentDocument().orElseThrow().contentToken());
			assertEquals(3, executor.storageReport().journalEntries());
		} finally {
			executor.stop();
			snapshot.restore();
			if (previous == null) System.clearProperty(StoragePaths.DATA_ROOT_PROPERTY);
			else System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, previous);
		}
	}

	@Test
	void replaceNotesAmendsTheHeadAndEmptyNotesRefuse() throws Exception {
		Path server = tempDir.resolve("server");
		Path groups = tempDir.resolve("host-modpack");
		Path generationRoot = tempDir.resolve("host-generations");
		Files.createDirectories(groups.resolve("main/config"));
		Files.writeString(groups.resolve("main/config/example.txt"), "one", StandardCharsets.UTF_8);
		Path notes = groups.resolve("patch-notes.md");

		RuntimeSnapshot snapshot = new RuntimeSnapshot();
		ServerConfigStore.install(config());
		TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
		String previous = System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, tempDir.resolve("data").toAbsolutePath().normalize().toString());
		ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot);
		try {
			assertEquals("No modpack has been published yet. Run /automodpack generate, or leave generate-modpack-on-start enabled to publish one at startup.",
					assertInstanceOf(ModpackExecutor.ReplaceNotesResult.Rejected.class, executor.replaceNotes("too early")).detail());

			ModpackExecutor.Published published = assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
			assertEquals("", executor.technicalHistory(10).get(0).notes());

			Files.writeString(notes, "   \n", StandardCharsets.UTF_8);
			assertEquals("Patch notes are empty", assertInstanceOf(ModpackExecutor.ReplaceNotesResult.Rejected.class, executor.replaceNotes(null)).detail());
			assertEquals("   \n", Files.readString(notes, StandardCharsets.UTF_8));
			assertEquals("", executor.technicalHistory(10).get(0).notes());

			Files.writeString(notes, "pending for next gen", StandardCharsets.UTF_8);
			assertInstanceOf(ModpackExecutor.NoChanges.class, executor.publish());
			assertEquals("pending for next gen", Files.readString(notes, StandardCharsets.UTF_8));

			ModpackExecutor.NotesReplaced replaced = assertInstanceOf(ModpackExecutor.NotesReplaced.class, executor.replaceNotes(null));
			assertEquals(published.current().contentToken(), replaced.current().contentToken());
			assertEquals("pending for next gen", replaced.entry().notes());
			assertEquals("", Files.readString(notes, StandardCharsets.UTF_8));
			assertEquals("pending for next gen", executor.technicalHistory(10).get(0).notes());

			ModpackExecutor.NotesReplaced again = assertInstanceOf(ModpackExecutor.NotesReplaced.class, executor.replaceNotes("inline caption"));
			assertEquals("inline caption", again.entry().notes());
			assertEquals(published.current().contentToken(), executor.currentDocument().orElseThrow().contentToken());
			assertEquals(1, executor.technicalHistory(10).size());
		} finally {
			executor.stop();
			snapshot.restore();
			if (previous == null) System.clearProperty(StoragePaths.DATA_ROOT_PROPERTY);
			else System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, previous);
		}
	}

	@Test
	void previewAndPublishAdmissionDoesNotQueue() throws Exception {
		Path groups = tempDir.resolve("host-modpack");
		Files.createDirectories(groups.resolve("main/config"));
		Files.writeString(groups.resolve("main/config/example.txt"), "content", StandardCharsets.UTF_8);
		RuntimeSnapshot snapshot = new RuntimeSnapshot();
		ServerConfigStore.install(config());
		TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ModpackCandidateScanner scanner = new ModpackCandidateScanner();
		ModpackExecutor.CandidateScan scan = request -> {
			entered.countDown();
			try {
				release.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new CandidateBuildException("Interrupted", e);
			}
			return scanner.scan(request);
		};
		ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
		ModpackExecutor executor = new ModpackExecutor(tempDir.resolve("server"), groups, tempDir.resolve("host-generations"),
				new ModpackExecutor.Deps(new GenerationStore(tempDir.resolve("host-generations"), tempDir.resolve("objects")), scan, creation));
		var operationExecutor = Executors.newSingleThreadExecutor();
		try {
			Future<ModpackExecutor.PublishResult> first = operationExecutor.submit(() -> executor.publish());
			assertTrue(entered.await(5, TimeUnit.SECONDS));
			assertEquals(OperationLocks.BUSY, assertInstanceOf(ModpackExecutor.PreviewResult.Rejected.class, executor.preview()).detail());
			release.countDown();
			assertInstanceOf(ModpackExecutor.Published.class, first.get());
		} finally {
			release.countDown();
			operationExecutor.shutdownNow();
			executor.stop();
			snapshot.restore();
		}
	}

	@Test
	void repeatedPreviewsReuseInjectedDataLayoutWithoutResolvingServerRoot() throws Exception {
		Path server = tempDir.resolve("server");
		Path groups = tempDir.resolve("host-modpack");
		Path generationRoot = tempDir.resolve("host-generations");
		Path dataRoot = tempDir.resolve("selected-data");
		Files.createDirectories(groups.resolve("main/config"));
		Files.writeString(groups.resolve("main/config/example.txt"), "content", StandardCharsets.UTF_8);

		RuntimeSnapshot snapshot = new RuntimeSnapshot();
		ServerConfigStore.install(config());
		TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
		ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
		ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot,
				new ModpackExecutor.Deps(new GenerationStore(generationRoot, dataRoot.resolve("objects")), new ModpackCandidateScanner()::scan, creation));
		try {
			assertInstanceOf(ModpackExecutor.PreviewReady.class, executor.preview());
			assertInstanceOf(ModpackExecutor.PreviewReady.class, executor.preview());
			assertTrue(Files.isRegularFile(dataRoot.resolve("file-cache.bin")));
			assertFalse(Files.exists(dataRoot.resolve("file-cache")));
		} finally {
			executor.stop();
			snapshot.restore();
		}
	}

	@Test
	void restartWithoutChangesKeepsModpackHostingPrepared() throws Exception {
		Path server = tempDir.resolve("server");
		Path groups = tempDir.resolve("host-modpack");
		Path generationRoot = tempDir.resolve("host-generations");
		Path source = groups.resolve("main/config/example.txt");
		Files.createDirectories(source.getParent());
		Files.writeString(source, "one", StandardCharsets.UTF_8);

		RuntimeSnapshot snapshot = new RuntimeSnapshot();
		ServerConfigStore.install(config());
		TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
		String previous = System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, tempDir.resolve("data").toAbsolutePath().normalize().toString());
		ModpackExecutor first = new ModpackExecutor(server, groups, generationRoot);
		try {
			Hosting.installServer(new NettyServer());
			assertInstanceOf(ModpackExecutor.Published.class, first.publish());
			assertTrue(Hosting.server().getPath(GenerationHosting.HEAD_DOCUMENT_KEY).isPresent());

			// A server restart builds a fresh host and executor over the same on-disk journal.
			Hosting.installServer(new NettyServer());
			ModpackExecutor restarted = new ModpackExecutor(server, groups, generationRoot);
			try {
				assertInstanceOf(ModpackExecutor.NoChanges.class, restarted.publish());
				assertTrue(Hosting.server().getPath(GenerationHosting.HEAD_DOCUMENT_KEY).isPresent());
			} finally {
				restarted.stop();
			}
		} finally {
			first.stop();
			snapshot.restore();
			if (previous == null) System.clearProperty(StoragePaths.DATA_ROOT_PROPERTY);
			else System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, previous);
		}
	}

	@Test
	void hostingSwapFailureAfterCommitIsReportedOnTheCommittedOutcome() throws Exception {
		Path server = tempDir.resolve("server");
		Path groups = tempDir.resolve("host-modpack");
		Path generationRoot = tempDir.resolve("host-generations");
		Path source = groups.resolve("main/config/example.txt");
		Files.createDirectories(source.getParent());
		Files.writeString(source, "content", StandardCharsets.UTF_8);

		RuntimeSnapshot snapshot = new RuntimeSnapshot();
		ServerConfigStore.install(config());
		TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
		ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
		ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot,
				new ModpackExecutor.Deps(new GenerationStore(generationRoot, tempDir.resolve("objects")), new ModpackCandidateScanner()::scan, creation, hosting -> {
					throw new IllegalStateException("swap boom");
				}, () -> ServerConfigStore.current(), PlatformSourceLookup.none()));
		try {
			ModpackExecutor.Published published = assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
			assertEquals("swap boom", published.hostingFailure().orElseThrow().getMessage());
			// The commit is durable even though the host was never rebinded.
			assertEquals(published.current().contentToken(), executor.currentDocument().orElseThrow().contentToken());

			Files.writeString(source, "changed", StandardCharsets.UTF_8);
			ModpackExecutor.Published changed = assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
			assertEquals("swap boom", changed.hostingFailure().orElseThrow().getMessage());
			assertEquals("swap boom", assertInstanceOf(ModpackExecutor.NoChanges.class, executor.publish()).hostingFailure().orElseThrow().getMessage());

			ModpackExecutor.Reverted reverted = assertInstanceOf(ModpackExecutor.Reverted.class, executor.revert(1, null));
			assertEquals("swap boom", reverted.hostingFailure().orElseThrow().getMessage());
		} finally {
			executor.stop();
			snapshot.restore();
		}
	}

	@Test
	void cleanHostingSwapAndGuardFailuresKeepTheirPlainShapes() throws Exception {
		Path server = tempDir.resolve("server");
		Path groups = tempDir.resolve("host-modpack");
		Path generationRoot = tempDir.resolve("host-generations");
		Path source = groups.resolve("main/config/example.txt");
		Files.createDirectories(source.getParent());
		Files.writeString(source, "content", StandardCharsets.UTF_8);

		RuntimeSnapshot snapshot = new RuntimeSnapshot();
		ServerConfigStore.install(config());
		TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
		ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
		List<GenerationHosting> bound = new ArrayList<>();
		ModpackExecutor clean = new ModpackExecutor(server, groups, generationRoot,
				new ModpackExecutor.Deps(new GenerationStore(generationRoot, tempDir.resolve("objects-clean")), new ModpackCandidateScanner()::scan, creation, bound::add,
						() -> ServerConfigStore.current(), PlatformSourceLookup.none()));
		ModpackExecutor guarded = new ModpackExecutor(tempDir.resolve("server-guarded"), tempDir.resolve("guarded-groups"), tempDir.resolve("guarded-generations"),
				new ModpackExecutor.Deps(new GenerationStore(tempDir.resolve("guarded-generations"), tempDir.resolve("guarded-objects")),
						request -> {
							throw new CandidateBuildException("Candidate scan failed");
						}, creation));
		try {
			ModpackExecutor.Published published = assertInstanceOf(ModpackExecutor.Published.class, clean.publish());
			assertTrue(published.hostingFailure().isEmpty());
			assertEquals(1, bound.size());

			assertEquals("Guard token must be a canonical 40-character lowercase SHA-1",
					assertInstanceOf(ModpackExecutor.PublishResult.Rejected.class, clean.publishIfContent("nope", null)).detail());

			ModpackExecutor.PublishResult.Rejected scanFailure = assertInstanceOf(ModpackExecutor.PublishResult.Rejected.class, guarded.publish());
			assertEquals("Candidate scan failed", scanFailure.detail());
		} finally {
			clean.stop();
			guarded.stop();
			snapshot.restore();
		}
	}

	@Test
	void exportHttpWritesTheUrlContractTreeForStaticHosting() throws Exception {
		Path server = tempDir.resolve("server");
		Path groups = tempDir.resolve("host-modpack");
		Path generationRoot = tempDir.resolve("host-generations");
		Path source = groups.resolve("main/config/example.txt");
		Files.createDirectories(source.getParent());
		Files.writeString(source, "exported-object", StandardCharsets.UTF_8);

		RuntimeSnapshot snapshot = new RuntimeSnapshot();
		ServerConfigStore.install(config());
		ServerConfigStore.current().exportHttpDirectory = tempDir.resolve("auto-export").toString();
		TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
		String previous = System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, tempDir.resolve("data").toAbsolutePath().normalize().toString());
		ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot);
		try {
			assertEquals("", new ServerConfigJsons.ServerConfigFieldsV3().exportHttpDirectory);
			assertInstanceOf(ModpackExecutor.Published.class, executor.publish());

			// The publish-time hook exported the contract tree without any listener running.
			Path autoExport = tempDir.resolve("auto-export");
			assertTrue(Files.exists(autoExport.resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
			assertTrue(Files.exists(autoExport.resolve(GenerationHosting.JOURNAL_KEY)));

			Path exportRoot = tempDir.resolve("manual-export");
			HttpExporter.Result.Exported exported = assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(exportRoot, false));
			GenerationStore store = new GenerationStore(generationRoot, DataRootResolver.resolve(server).layout().objectsDirectory());
			var hosting = store.hosting().asMap();
			assertEquals(hosting.size(), exported.exportedCount());
			assertEquals(0, exported.omittedCount());
			assertEquals(hosting.size() - 2, exported.unresolvableCount());
			for (Map.Entry<String, Path> entry : hosting.entrySet()) {
				Path exportedPath = entry.getKey().equals(GenerationHosting.HEAD_DOCUMENT_KEY) || entry.getKey().equals(GenerationHosting.JOURNAL_KEY)
						? exportRoot.resolve(entry.getKey())
						: exportRoot.resolve("objects").resolve(entry.getKey().toLowerCase(Locale.ROOT));
				assertArrayEquals(Files.readAllBytes(entry.getValue()), Files.readAllBytes(exportedPath), entry.getKey());
			}

			// Deterministic and idempotent, with a relative target resolved against the server root.
			assertEquals(exported, executor.exportHttp(exportRoot, false));
			assertEquals(exported, executor.exportHttp(Path.of("relative-export"), false));
			assertTrue(Files.exists(server.resolve("relative-export").resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));

			// A synced tree serves keys in write order, so every object lands before the journal and the journal
			// before the head: the head is the commit pointer and nothing may observe the new head beside the old
			// journal. Copies carry their copy time, so the mtimes read as the write order (ties allowed).
			long newestObject = 0;
			try (var stream = Files.list(exportRoot.resolve("objects"))) {
				for (Path object : stream.toList()) {
					newestObject = Math.max(newestObject, Files.getLastModifiedTime(object).toMillis());
				}
			}
			long journal = Files.getLastModifiedTime(exportRoot.resolve(GenerationHosting.JOURNAL_KEY)).toMillis();
			long head = Files.getLastModifiedTime(exportRoot.resolve(GenerationHosting.HEAD_DOCUMENT_KEY)).toMillis();
			assertTrue(newestObject <= journal, "every object must land before the journal");
			assertTrue(journal <= head, "the journal must land before the head");
		} finally {
			executor.stop();
			snapshot.restore();
			if (previous == null) System.clearProperty(StoragePaths.DATA_ROOT_PROPERTY);
			else System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, previous);
		}
	}

	/** Documents never ride the export's size-skip: a stale same-size head at the destination is re-exported from the store. */
	@Test
	void aSameSizeStaleDocumentIsStillReExported() throws Exception {
		Path server = tempDir.resolve("server");
		Path groups = tempDir.resolve("host-modpack");
		Path generationRoot = tempDir.resolve("host-generations");
		Path source = groups.resolve("main/config/example.txt");
		Files.createDirectories(source.getParent());
		Files.writeString(source, "exported-object", StandardCharsets.UTF_8);

		RuntimeSnapshot snapshot = new RuntimeSnapshot();
		ServerConfigStore.install(config());
		TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
		String previous = System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, tempDir.resolve("data").toAbsolutePath().normalize().toString());
		ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot);
		try {
			assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
			Path exportRoot = tempDir.resolve("export");
			assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(exportRoot, false));
			Path exportedHead = exportRoot.resolve(GenerationHosting.HEAD_DOCUMENT_KEY);
			byte[] head = Files.readAllBytes(exportedHead);

			// The mirror drifts (a stale mirror, disk rot, an operator's edit): same size, different bytes.
			Files.writeString(exportedHead, "x".repeat(head.length), StandardCharsets.UTF_8);
			assertFalse(Arrays.equals(head, Files.readAllBytes(exportedHead)));

			// Documents are the one file whose freshness the mirror exists to serve: the next export restores them
			// from the store even though the stale copy's size matches.
			assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(exportRoot, false));
			assertArrayEquals(head, Files.readAllBytes(exportedHead));
		} finally {
			executor.stop();
			snapshot.restore();
			if (previous == null) System.clearProperty(StoragePaths.DATA_ROOT_PROPERTY);
			else System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, previous);
		}
	}

	@Test
	void exportHttpCreatesTheTargetWhenEveryObjectIsPlatformServed() throws Exception {
		Path server = tempDir.resolve("server");
		Path groups = tempDir.resolve("host-modpack");
		Path generationRoot = tempDir.resolve("host-generations");
		Files.createDirectories(groups.resolve("main/config"));
		Files.writeString(groups.resolve("main/config/example.txt"), "platform-served", StandardCharsets.UTF_8);

		RuntimeSnapshot snapshot = new RuntimeSnapshot();
		ServerConfigJsons.ServerConfigFieldsV3 fixture = config();
		ServerConfigStore.install(fixture);
		TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
		ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
		String objectSha = HashUtils.sha1("platform-served".getBytes(StandardCharsets.UTF_8));
		ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot,
				new ModpackExecutor.Deps(new GenerationStore(generationRoot, tempDir.resolve("objects")), new ModpackCandidateScanner()::scan, creation, hosting -> {}, () -> fixture,
						queries -> queries.stream().collect(Collectors.toMap(PlatformSourceLookup.Query::sha1, query -> query.size()))));
		try {
			assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
			Path exportRoot = tempDir.resolve("new-export-target");
			HttpExporter.Result.Exported exported = assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(exportRoot, false));
			assertEquals(2, exported.omittedCount());
			assertTrue(Files.isDirectory(exportRoot));
			assertTrue(Files.exists(exportRoot.resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
			assertTrue(Files.exists(exportRoot.resolve(GenerationHosting.JOURNAL_KEY)));
			assertFalse(Files.exists(exportRoot.resolve("objects").resolve(objectSha)));
		} finally {
			executor.stop();
			creation.shutdownNow();
			snapshot.restore();
		}
	}

	@Test
	void exportHttpPrunesPlatformServedObjectsAndReportsTheReceipt() throws Exception {
		Path server = tempDir.resolve("server");
		Path groups = tempDir.resolve("host-modpack");
		Path generationRoot = tempDir.resolve("host-generations");
		Files.createDirectories(groups.resolve("main/config"));
		Files.writeString(groups.resolve("main/config/platform-served.txt"), "platform-served", StandardCharsets.UTF_8);
		Files.writeString(groups.resolve("main/config/host-only.txt"), "host-only", StandardCharsets.UTF_8);

		RuntimeSnapshot snapshot = new RuntimeSnapshot();
		ServerConfigJsons.ServerConfigFieldsV3 fixture = config();
		ServerConfigStore.install(fixture);
		TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
		Map<String, Long> platformServed = new HashMap<>();
		ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
		ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot,
				new ModpackExecutor.Deps(new GenerationStore(generationRoot, tempDir.resolve("objects")), new ModpackCandidateScanner()::scan, creation, hosting -> {}, () -> fixture,
						queries -> {
							Map<String, Long> hits = new HashMap<>();
							for (PlatformSourceLookup.Query query : queries) if (platformServed.containsKey(query.sha1())) hits.put(query.sha1(), platformServed.get(query.sha1()));
							return hits;
						}));
		try {
			assertInstanceOf(ModpackExecutor.Published.class, executor.publish());

			Map<String, Path> objects = new HashMap<>();
			for (Map.Entry<String, Path> entry : new GenerationStore(generationRoot, tempDir.resolve("objects")).hosting().asMap().entrySet())
				if (!entry.getKey().equals(GenerationHosting.HEAD_DOCUMENT_KEY) && !entry.getKey().equals(GenerationHosting.JOURNAL_KEY))
					objects.put(HashUtils.normalizeSha1(entry.getKey()), entry.getValue());
			assertEquals(3, objects.size());
			String platformSha = HashUtils.sha1("platform-served".getBytes(StandardCharsets.UTF_8));
			String hostOnlySha = HashUtils.sha1("host-only".getBytes(StandardCharsets.UTF_8));
			assertTrue(objects.keySet().containsAll(Set.of(platformSha, hostOnlySha)));

			// A platform hit with a matching size prunes the object from the tree.
			platformServed.put(platformSha, Files.size(objects.get(platformSha)));
			Path mirror = tempDir.resolve("mirror");
			HttpExporter.Result.Exported exported = assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(mirror, false));
			assertEquals(4, exported.exportedCount());
			assertEquals(1, exported.omittedCount());
			assertEquals(2, exported.unresolvableCount());
			assertTrue(Files.exists(mirror.resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
			assertTrue(Files.exists(mirror.resolve(GenerationHosting.JOURNAL_KEY)));
			assertTrue(Files.notExists(mirror.resolve("objects").resolve(platformSha)));
			assertArrayEquals(Files.readAllBytes(objects.get(hostOnlySha)), Files.readAllBytes(mirror.resolve("objects").resolve(hostOnlySha)));
			assertEquals("Exported 4 files to " + mirror + " (1 objects omitted: served by Modrinth/CurseForge; 2 unresolvable → included)", exported.receipt(mirror.toString()));

			// Deterministic and idempotent.
			assertEquals(exported, executor.exportHttp(mirror, false));

			// A hit whose reported size differs is a collision: the object stays in the tree as unresolvable.
			platformServed.put(platformSha, Files.size(objects.get(platformSha)) + 1);
			HttpExporter.Result.Exported mismatched = assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(tempDir.resolve("mirror-mismatch"), false));
			assertEquals(5, mismatched.exportedCount());
			assertEquals(0, mismatched.omittedCount());
			assertEquals(3, mismatched.unresolvableCount());
			assertTrue(Files.exists(tempDir.resolve("mirror-mismatch").resolve("objects").resolve(platformSha)));

			// No platform resolves anything: every object is included as unresolvable.
			platformServed.clear();
			HttpExporter.Result.Exported unresolvable = assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(tempDir.resolve("mirror-unresolvable"), false));
			assertEquals(5, unresolvable.exportedCount());
			assertEquals(0, unresolvable.omittedCount());
			assertEquals(3, unresolvable.unresolvableCount());

			// The command's --all flag exports everything the platforms would serve.
			platformServed.put(platformSha, Files.size(objects.get(platformSha)));
			HttpExporter.Result.Exported flagAll = assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(tempDir.resolve("mirror-flag-all"), true));
			assertEquals(5, flagAll.exportedCount());
			assertEquals(0, flagAll.omittedCount());
			assertEquals(0, flagAll.unresolvableCount());
			assertTrue(Files.exists(tempDir.resolve("mirror-flag-all").resolve("objects").resolve(platformSha)));

			// The config flag keeps the same backstop without the command flag.
			fixture.exportHttpIncludeAll = true;
			HttpExporter.Result.Exported configAll = assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(tempDir.resolve("mirror-config-all"), false));
			assertEquals(flagAll, configAll);
			assertTrue(Files.exists(tempDir.resolve("mirror-config-all").resolve("objects").resolve(platformSha)));
		} finally {
			executor.stop();
			creation.shutdownNow();
			snapshot.restore();
		}
	}

	@Test
	void exportHttpRefusesPrivatePacks() throws Exception {
		Path server = tempDir.resolve("server");
		Path groups = tempDir.resolve("host-modpack");
		Path generationRoot = tempDir.resolve("host-generations");
		Files.createDirectories(groups.resolve("main/config"));
		Files.writeString(groups.resolve("main/config/example.txt"), "content", StandardCharsets.UTF_8);

		RuntimeSnapshot snapshot = new RuntimeSnapshot();
		ServerConfigJsons.ServerConfigFieldsV3 fixture = config();
		fixture.validateSecrets = true;
		fixture.exportHttpDirectory = tempDir.resolve("auto-export").toString();
		ServerConfigStore.install(fixture);
		TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
		ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
		ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot,
				new ModpackExecutor.Deps(new GenerationStore(generationRoot, tempDir.resolve("objects")), new ModpackCandidateScanner()::scan, creation, hosting -> {},
						() -> fixture, PlatformSourceLookup.none()));
		try {
			assertInstanceOf(ModpackExecutor.Published.class, executor.publish());

			// The publish-time hook refuses instead of exporting a private pack's contract.
			assertTrue(Files.notExists(tempDir.resolve("auto-export").resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));

			HttpExporter.Result.Refused refused = assertInstanceOf(HttpExporter.Result.Refused.class, executor.exportHttp(tempDir.resolve("mirror"), false));
			assertEquals("The pack validates download secrets, which a public mirror cannot enforce", refused.refusal().detail());
			assertTrue(Files.notExists(tempDir.resolve("mirror")));
		} finally {
			executor.stop();
			creation.shutdownNow();
			snapshot.restore();
		}
	}

	@Test
	void aServerWithNothingToPublishBootsIntoAnAbsence() throws Exception {
		Path server = tempDir.resolve("server");
		Path groups = tempDir.resolve("host-modpack");
		Path generationRoot = tempDir.resolve("host-generations");
		Files.createDirectories(server);

		RuntimeSnapshot snapshot = new RuntimeSnapshot();
		TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
		String previous = System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, tempDir.resolve("data").toAbsolutePath().normalize().toString());
		ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot);
		try {
			ServerConfigStore.install(config());
			ModpackExecutor.PublishResult.NothingToPublish empty = assertInstanceOf(ModpackExecutor.PublishResult.NothingToPublish.class, executor.publish());
			assertEquals(PackAbsence.Kind.NOTHING_FOUND, empty.absence().kind());
			assertEquals(empty.absence(), executor.packAbsence());
			assertTrue(executor.currentDocument().isEmpty());
			assertTrue(Files.notExists(generationRoot.resolve(StoragePaths.SERVER_JOURNAL_FILE.getFileName().toString())));

			// The same empty store reached without asking for a publication is the same absence, not a load failure.
			ModpackExecutor.LoadResult.NothingPublished never = assertInstanceOf(ModpackExecutor.LoadResult.NothingPublished.class, executor.loadLast());
			assertEquals(PackAbsence.Kind.NEVER_PUBLISHED, never.absence().kind());

			// A preview is a truthful account of the scan, and it says alongside itself that publishing is refused.
			ModpackExecutor.PreviewReady previewed = assertInstanceOf(ModpackExecutor.PreviewReady.class, executor.preview());
			assertEquals(0, previewed.state().summary().files());
			assertEquals(PackAbsence.Kind.NOTHING_FOUND, previewed.absence().orElseThrow().kind());

			// Files that no group would hand out are refused too, and named as the group configuration they are.
			ServerConfigStore.install(config(GroupSelectionMode.OPTIONAL));
			Files.createDirectories(groups.resolve("main/config"));
			Files.writeString(groups.resolve("main/config/example.txt"), "one", StandardCharsets.UTF_8);
			ModpackExecutor.PublishResult.NothingToPublish unselected = assertInstanceOf(ModpackExecutor.PublishResult.NothingToPublish.class, executor.publish());
			assertEquals(PackAbsence.Kind.NOTHING_SELECTED, unselected.absence().kind());
			assertTrue(executor.currentDocument().isEmpty());

			// A group selected by default is enough; only a required one is not the sole way out.
			ServerConfigStore.install(config(GroupSelectionMode.RECOMMENDED));
			assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
			assertNull(executor.packAbsence());
			assertTrue(executor.currentDocument().isPresent());

			// The absence cannot outlive a bound host: a later refused scan keeps the journal, and reverting to an
			// earlier generation re-advertises it the same way a publish does.
			Files.writeString(groups.resolve("main/config/example.txt"), "two", StandardCharsets.UTF_8);
			assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
			ServerConfigStore.install(config(GroupSelectionMode.OPTIONAL));
			ModpackExecutor.PublishResult.NothingToPublish refusedAgain = assertInstanceOf(ModpackExecutor.PublishResult.NothingToPublish.class, executor.publish());
			assertEquals(PackAbsence.Kind.NOTHING_SELECTED, refusedAgain.absence().kind());
			assertNotNull(executor.packAbsence());
			ModpackExecutor.RevertResult reverted = executor.revert(1, null);
			assertInstanceOf(ModpackExecutor.Reverted.class, reverted);
			assertNull(executor.packAbsence());
			assertTrue(executor.currentDocument().isPresent());
		} finally {
			executor.stop();
			snapshot.restore();
			if (previous == null) System.clearProperty(StoragePaths.DATA_ROOT_PROPERTY);
			else System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, previous);
		}
	}

	@Test
	void theAbsenceVerdictIsAPropertyOfTheManifest() {
		// An all-empty manifest refuses regardless of flags: there is nothing any selection could hand out.
		assertEquals(PackAbsence.Kind.NOTHING_FOUND, ModpackExecutor.absenceOf(manifestOf(Map.of("main", GroupSelectionMode.REQUIRED), Map.of())).kind());

		// The flags alone satisfy nobody: a selected-but-empty group next to files nobody receives is refused too.
		PackAbsence unselected = ModpackExecutor.absenceOf(manifestOf(Map.of("main", GroupSelectionMode.REQUIRED, "extra", GroupSelectionMode.OPTIONAL, "unused-auto", GroupSelectionMode.AUTOMATIC),
				Map.of("main", Map.of(), "extra", Map.of("config/extra.txt", "extra"), "unused-auto", Map.of("config/auto.txt", "auto"))));
		assertEquals(PackAbsence.Kind.NOTHING_SELECTED, unselected.kind());

		// A group that carries files and would be received is all the pack needs.
		assertNull(ModpackExecutor.absenceOf(manifestOf(Map.of("main", GroupSelectionMode.RECOMMENDED), Map.of("main", Map.of("config/a.txt", "a")))));

		// An EXACTLY_ONE category auto-picks its first option even when marked OPTIONAL, satisfying default selection.
		ModpackJsons.CompleteModpackContentFields exclusiveFields = new ModpackJsons.CompleteModpackContentFields();
		exclusiveFields.modpackId = "abc1234";
		var shaders = new ModpackJsons.CompleteModpackContentFields.CategoryFields();
		shaders.pick = CategoryPickMode.EXACTLY_ONE;
		exclusiveFields.categories = Map.of("shaders", shaders);
		var shaderA = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		shaderA.category = "shaders";
		shaderA.selection = GroupSelectionMode.OPTIONAL;
		String sha = HashUtils.sha1("s".getBytes(StandardCharsets.UTF_8));
		shaderA.files = Map.of("shaderpacks/a.zip", new ModpackJsons.CompleteModpackContentFields.GroupFileFields("1", false, sha, null));
		exclusiveFields.groups = Map.of("shader-a", shaderA);
		assertNull(ModpackExecutor.absenceOf(GroupManifestValidator.validate(exclusiveFields)));
	}

	@Test
	void importFoldersAddsNonEmptyValidFoldersIntoServerToml() throws Exception {
		Path serverToml = tempDir.resolve("server.toml");
		ServerConfigJsons.ServerConfigFieldsV3 initial = TomlConfigs.readOrCreate(serverToml, ServerConfigJsons.ServerConfigFieldsV3.class, ServerConfigJsons.ServerConfigFieldsV3::new);
		Path groupRoot = tempDir.resolve("host-modpack");
		Files.createDirectories(groupRoot.resolve("main"));
		Files.createDirectories(groupRoot.resolve("shaders"));
		Files.writeString(groupRoot.resolve("shaders/pack.txt"), "s", StandardCharsets.UTF_8);
		Files.createDirectories(groupRoot.resolve("empty-dir"));
		Files.createDirectories(groupRoot.resolve("Invalid.Name"));
		Files.writeString(groupRoot.resolve("Invalid.Name/x.txt"), "x", StandardCharsets.UTF_8);

		GroupInspector.ImportResult result = GroupInspector.importFolders(serverToml, groupRoot, initial.modpack, null);

		assertEquals(List.of("shaders"), result.imported());
		assertEquals(List.of("empty-dir (empty folder)"), result.skipped());
		assertTrue(result.warnings().stream().anyMatch(w -> w.contains("Invalid.Name")), result.warnings().toString());
		ServerConfigJsons.ServerConfigFieldsV3 reread = TomlConfigs.read(serverToml, ServerConfigJsons.ServerConfigFieldsV3.class).orElseThrow();
		assertTrue(reread.modpack.groups.containsKey("shaders"));
		assertEquals(GroupSelectionMode.OPTIONAL, reread.modpack.groups.get("shaders").selection);
	}

	@Test
	void inspectorFlagsMissingFolderAndEmptyPublishedGroupWithServerTomlHint() throws Exception {
		ServerConfigJsons.ServerConfigFieldsV3 cfg = new ServerConfigJsons.ServerConfigFieldsV3();
		ServerConfigJsons.GroupDeclaration main = new ServerConfigJsons.GroupDeclaration();
		main.selection = GroupSelectionMode.REQUIRED;
		ServerConfigJsons.GroupDeclaration shaders = new ServerConfigJsons.GroupDeclaration();
		shaders.selection = GroupSelectionMode.OPTIONAL;
		ServerConfigJsons.GroupDeclaration empty = new ServerConfigJsons.GroupDeclaration();
		empty.selection = GroupSelectionMode.OPTIONAL;
		cfg.modpack.groups = new LinkedHashMap<>();
		cfg.modpack.groups.put("main", main);
		cfg.modpack.groups.put("shaders", shaders);
		cfg.modpack.groups.put("empty", empty);

		Path groupRoot = tempDir.resolve("host-modpack-inspect");
		Files.createDirectories(groupRoot.resolve("main"));
		Files.createDirectories(groupRoot.resolve("empty"));
		// shaders directory intentionally missing (deleted on disk while still declared in server.toml)

		GroupManifest published = manifestOf(Map.of("main", GroupSelectionMode.REQUIRED, "shaders", GroupSelectionMode.OPTIONAL, "empty", GroupSelectionMode.OPTIONAL),
				Map.of("main", Map.of("config/a.txt", "a")));

		List<String> overview = GroupInspector.overview(cfg.modpack, published, groupRoot);
		assertTrue(overview.stream().anyMatch(l -> l.contains("shaders") && l.contains("[missing folder]")), overview.toString());
		assertTrue(overview.stream().anyMatch(l -> l.contains("empty") && l.contains("[empty]")), overview.toString());
		assertTrue(overview.stream().anyMatch(l -> l.contains("server.toml")), overview.toString());

		List<String> shadersDetail = GroupInspector.detail(cfg.modpack, "shaders", published, groupRoot).orElseThrow();
		assertTrue(shadersDetail.stream().anyMatch(l -> l.contains("host-modpack/shaders/ does not exist") && l.contains("[groups.shaders]")), shadersDetail.toString());
		List<String> emptyDetail = GroupInspector.detail(cfg.modpack, "empty", published, groupRoot).orElseThrow();
		assertTrue(emptyDetail.stream().anyMatch(l -> l.contains("no published files") && l.contains("[groups.empty]")), emptyDetail.toString());
	}

	private static ServerConfigJsons.ServerConfigFieldsV3 config() {
		return config(GroupSelectionMode.REQUIRED);
	}

	private static ServerConfigJsons.ServerConfigFieldsV3 config(GroupSelectionMode selection) {
		ServerConfigJsons.ServerConfigFieldsV3 config = new ServerConfigJsons.ServerConfigFieldsV3();
		ServerConfigJsons.GroupDeclaration main = new ServerConfigJsons.GroupDeclaration();
		main.selection = selection;
		main.fromServer = Set.of();
		main.autoExcludeServerSideMods = ServerSideModExclusion.DISABLED;
		config.modpack.autoExcludeServerSideMods = ServerSideModExclusion.DISABLED;
		config.modpack.exclude = Set.of();
		config.modpack.editable = Set.of();
		config.modpack.groups = Map.of("main", main);
		config.validateSecrets = false;
		return config;
	}

	private static GroupManifest manifestOf(Map<String, GroupSelectionMode> groups, Map<String, Map<String, String>> filesByGroup) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> groupFields = new HashMap<>();
		for (var entry : groups.entrySet()) {
			ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
			group.selection = entry.getValue();
			Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new HashMap<>();
			for (var file : filesByGroup.getOrDefault(entry.getKey(), Map.of()).entrySet()) {
				String sha1 = HashUtils.sha1(file.getValue().getBytes(StandardCharsets.UTF_8));
				files.put(file.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(file.getValue().length()), false, sha1, null));
			}
			group.files = files;
			groupFields.put(entry.getKey(), group);
		}
		fields.groups = groupFields;
		return GroupManifestValidator.validate(fields);
	}

	private static final class RuntimeSnapshot {
		private final ServerConfigJsons.ServerConfigFieldsV3 serverConfig = ServerConfigStore.installed();
		private final Environment environment = Environment.installed();
		private final NettyServer hostServer = Hosting.serverOrNull();

		void restore() {
			ServerConfigStore.install(serverConfig);
			TestEnvironment.restore(environment);
			Hosting.installServer(hostServer);
		}
	}
}
