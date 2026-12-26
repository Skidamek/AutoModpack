package pl.skidam.automodpack_core.modpack;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.host.Hosting;
import pl.skidam.automodpack_core.host.ModpackCandidateScanner;
import pl.skidam.automodpack_core.host.ModpackExecutor;
import pl.skidam.automodpack_core.host.OperationLocks;
import pl.skidam.automodpack_core.host.PackAbsences;
import pl.skidam.automodpack_core.host.PackOutcomes;
import pl.skidam.automodpack_core.host.TestExecutors;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.CategoryFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.GroupFileFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.ModpackGroupFields;
import pl.skidam.automodpack_core.modpack.candidate.CandidateBuildException;
import pl.skidam.automodpack_core.modpack.candidate.ExcludedCandidate;
import pl.skidam.automodpack_core.modpack.candidate.SourceChangedException;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.platforms.ModrinthAPI;
import pl.skidam.automodpack_core.platforms.PlatformSideVerdicts;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Preview, publish, revert, notes, hosting swaps, and pack absence through the modpack executor. */

class ModpackExecutorTest extends ServerGenerationFixtures {

	@Test
	void previewGuardPatchNotesAndRevertKeepCommitBoundaries() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Path source = groups.resolve("main/config/example.txt");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "one", StandardCharsets.UTF_8);
			Path notes = groups.resolve("patch-notes.md");
			ModpackExecutor executor = TestExecutors.at(server, groups, generationRoot);
			try {
				assertEquals(
						"A state guard is unavailable before the root generation is published",
						assertInstanceOf(PackOutcomes.Rejected.class, executor.publishIfContent("0".repeat(40), null))
								.detail());
				PackOutcomes.PreviewReady ready = assertInstanceOf(PackOutcomes.PreviewReady.class, executor.preview());
				assertTrue(
						Files.notExists(
								generationRoot.resolve(StoragePaths.SERVER_JOURNAL_FILE.getFileName().toString())));
				assertTrue(
						Files.notExists(
								generationRoot.resolve(StoragePaths.SERVER_PROJECTION_FILE.getFileName().toString())));
				assertTrue(
						Files.notExists(
								generationRoot.resolve(StoragePaths.SERVER_STAGING_DIR.getFileName().toString())));
				assertTrue(executor.currentDocument().isEmpty());
				assertEquals("", Files.readString(notes, StandardCharsets.UTF_8));
				PackOutcomes.Published publishedRoot = assertInstanceOf(
						PackOutcomes.Published.class, executor.publish());
				assertTrue(publishedRoot.state().parent().isEmpty());
				String rootToken = publishedRoot.current().contentToken();
				assertEquals(rootToken, ready.state().contentToken());
				var rootDocument = executor.currentDocument().orElseThrow();
				assertEquals(
						rootDocument, assertInstanceOf(PackOutcomes.NoChanges.class, executor.publish()).current());
				assertTrue(
						Files.exists(
								generationRoot.resolve(StoragePaths.SERVER_JOURNAL_FILE.getFileName().toString())));
				assertTrue(
						Files.exists(
								generationRoot.resolve(StoragePaths.SERVER_PROJECTION_FILE.getFileName().toString())));
				Files.writeString(notes, "pending", StandardCharsets.UTF_8);
				Path killedPublish = generationRoot.resolve(StoragePaths.SERVER_STAGING_DIR.getFileName().toString())
						.resolve("snapshot-1.jar");
				Files.createDirectories(killedPublish.getParent());
				Files.writeString(killedPublish, "half a jar");
				assertInstanceOf(PackOutcomes.NoChanges.class, executor.publish());
				assertTrue(Files.notExists(killedPublish), "a killed publish leaves nothing behind for good");
				Files.writeString(source, "two", StandardCharsets.UTF_8);
				PackOutcomes.Rejected mismatch = assertInstanceOf(
						PackOutcomes.Rejected.class, executor.publishIfContent(ready.state().guardToken(), null));
				assertEquals("Fresh candidate content does not match the requested guard", mismatch.detail());
				assertNull(mismatch.cause());
				PackOutcomes.CandidateState next = assertInstanceOf(PackOutcomes.PreviewReady.class, executor.preview())
						.state();
				String nextToken = next.contentToken();
				// An editable edit after the preview keeps every file byte, so only the guard token can catch it.
				ServerConfigStore.installed().modpack.editable = Set.of("config/**");
				assertEquals(
						nextToken,
						assertInstanceOf(PackOutcomes.PreviewReady.class, executor.preview()).state().contentToken());
				assertInstanceOf(PackOutcomes.Rejected.class, executor.publishIfContent(next.guardToken(), null));
				ServerConfigStore.installed().modpack.editable = Set.of();
				PackOutcomes.Published changed = assertInstanceOf(
						PackOutcomes.Published.class, executor.publishIfContent(next.guardToken(), null));
				assertEquals(nextToken, changed.state().contentToken());
				assertEquals(rootToken, changed.state().parent().orElseThrow().contentToken());
				assertEquals(nextToken, executor.currentDocument().orElseThrow().contentToken());
				assertEquals("", Files.readString(notes, StandardCharsets.UTF_8));
				PackOutcomes.Reverted reverted = assertInstanceOf(
						PackOutcomes.Reverted.class, executor.revert(1, "back to first"));
				assertEquals(rootToken, reverted.current().contentToken());
				assertEquals(1, reverted.targetSeq());
				assertEquals(3, executor.technicalHistory(10).size());
				assertEquals(rootToken, executor.currentDocument().orElseThrow().contentToken());
				assertEquals(3, executor.storageReport().journalEntries());
			} finally {
				executor.stop();
			}
		}
	}

	@Test
	void previewTokenMatchesPublishWhenPlatformExclusionDropsAFile() throws Exception {
		ServerConfigJsons.ServerConfigFieldsV3 config = config();
		config.modpack.groups.get("main").autoExcludeServerSideMods = ServerSideModExclusion.PLATFORMS;
		try (Runtime runtime = new Runtime(config)) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Path source = groups.resolve("main/config/example.txt");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "one", StandardCharsets.UTF_8);
			Path dropped = groups.resolve("main/mods/server-only.jar");
			Files.createDirectories(dropped.getParent());
			writeFabricModJar(dropped);
			PlatformSideVerdicts verdicts = modrinthAnswering("dedicated_server_only", dropped);
			ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			ModpackExecutor executor = new ModpackExecutor(
					server, groups, generationRoot,
					TestExecutors.deps(
							new GenerationStore(generationRoot, tempDir.resolve("objects")),
							new ModpackCandidateScanner(verdicts)::scan, creation));
			try {
				assertInstanceOf(PackOutcomes.Published.class, executor.publish());
				Files.writeString(source, "two", StandardCharsets.UTF_8);
				PackOutcomes.PreviewReady ready = assertInstanceOf(PackOutcomes.PreviewReady.class, executor.preview());
				assertTrue(
						ready.state()
								.summary()
								.excluded()
								.stream()
								.anyMatch(
										candidate -> candidate.reason() == ExcludedCandidate.Reason.SERVER_SIDE_MOD
												&& candidate.source().logicalPath().equals("mods/server-only.jar")));
				PackOutcomes.Published published = assertInstanceOf(
						PackOutcomes.Published.class, executor.publishIfContent(ready.state().guardToken(), null));
				assertEquals(ready.state().guardToken(), published.state().guardToken());
				assertEquals(ready.state().contentToken(), published.state().contentToken());
				assertFalse(
						published.current()
								.manifest()
								.groups()
								.get("main")
								.files()
								.containsKey("mods/server-only.jar"));
			} finally {
				executor.stop();
			}
		}
	}

	@Test
	void replaceNotesAmendsTheHeadAndEmptyNotesRefuse() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path groups = tempDir.resolve("host-modpack");
			Files.createDirectories(groups.resolve("main/config"));
			Files.writeString(groups.resolve("main/config/example.txt"), "one", StandardCharsets.UTF_8);
			Path notes = groups.resolve("patch-notes.md");
			ModpackExecutor executor = TestExecutors
					.at(tempDir.resolve("server"), groups, tempDir.resolve("host-generations"));
			try {
				assertEquals(
						"No modpack has been published yet. Run /automodpack generate, or leave generate-modpack-on-start enabled to publish one at startup.",
						assertInstanceOf(PackOutcomes.Rejected.class, executor.replaceNotes("too early")).detail());
				PackOutcomes.Published published = assertInstanceOf(PackOutcomes.Published.class, executor.publish());
				assertEquals("", executor.technicalHistory(10).get(0).notes());
				Files.writeString(notes, "   \n", StandardCharsets.UTF_8);
				assertEquals(
						"Patch notes are empty",
						assertInstanceOf(PackOutcomes.Rejected.class, executor.replaceNotes(null)).detail());
				assertEquals("", executor.technicalHistory(10).get(0).notes());
				Files.writeString(notes, "pending for next gen", StandardCharsets.UTF_8);
				assertInstanceOf(PackOutcomes.NoChanges.class, executor.publish());
				PackOutcomes.NotesReplaced replaced = assertInstanceOf(
						PackOutcomes.NotesReplaced.class, executor.replaceNotes(null));
				assertEquals(published.current().contentToken(), replaced.current().contentToken());
				assertEquals("pending for next gen", replaced.entry().notes());
				assertEquals("", Files.readString(notes, StandardCharsets.UTF_8));
				PackOutcomes.NotesReplaced again = assertInstanceOf(
						PackOutcomes.NotesReplaced.class, executor.replaceNotes("inline caption"));
				assertEquals("inline caption", again.entry().notes());
				assertEquals(1, executor.technicalHistory(10).size());
			} finally {
				executor.stop();
			}
		}
	}

	@Test
	void previewAndPublishAdmissionDoesNotQueue() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path groups = tempDir.resolve("host-modpack");
			Files.createDirectories(groups.resolve("main/config"));
			Files.writeString(groups.resolve("main/config/example.txt"), "content", StandardCharsets.UTF_8);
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
			ModpackExecutor executor = new ModpackExecutor(
					tempDir.resolve("server"), groups, tempDir.resolve("host-generations"),
					TestExecutors.deps(
							new GenerationStore(tempDir.resolve("host-generations"), tempDir.resolve("objects")), scan,
							creation));
			ExecutorService operations = Executors.newSingleThreadExecutor();
			try {
				Future<PackOutcomes.PublishResult> first = operations.submit(() -> executor.publish());
				assertTrue(entered.await(5, TimeUnit.SECONDS));
				assertEquals(
						OperationLocks.BUSY,
						assertInstanceOf(PackOutcomes.Rejected.class, executor.preview()).detail());
				release.countDown();
				assertInstanceOf(PackOutcomes.Published.class, first.get());
			} finally {
				release.countDown();
				operations.shutdownNow();
				executor.stop();
			}
		}
	}

	@Test
	void publishScansAgainWhenAnotherModRewritesAFileMidScan() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path groups = tempDir.resolve("host-modpack");
			Path source = groups.resolve("main/config/example.txt");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "content", StandardCharsets.UTF_8);
			AtomicInteger scans = new AtomicInteger();
			ModpackCandidateScanner scanner = new ModpackCandidateScanner();
			ModpackExecutor.CandidateScan scan = request -> {
				if (scans.incrementAndGet() == 1) throw new SourceChangedException(source);
				return scanner.scan(request);
			};
			ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			ModpackExecutor executor = new ModpackExecutor(
					tempDir.resolve("server"), groups, tempDir.resolve("host-generations"),
					TestExecutors.deps(
							new GenerationStore(tempDir.resolve("host-generations"), tempDir.resolve("objects")), scan,
							creation));
			try {
				assertInstanceOf(PackOutcomes.Published.class, executor.publish());
				assertEquals(2, scans.get());
			} finally {
				executor.stop();
			}
		}
	}

	@Test
	void repeatedPreviewsReuseInjectedDataLayoutWithoutResolvingServerRoot() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path groups = tempDir.resolve("host-modpack");
			Path dataRoot = tempDir.resolve("selected-data");
			Files.createDirectories(groups.resolve("main/config"));
			Files.writeString(groups.resolve("main/config/example.txt"), "content", StandardCharsets.UTF_8);
			ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			ModpackExecutor executor = new ModpackExecutor(
					tempDir.resolve("server"), groups, tempDir.resolve("host-generations"),
					TestExecutors.deps(
							new GenerationStore(tempDir.resolve("host-generations"), dataRoot.resolve("objects")),
							new ModpackCandidateScanner()::scan, creation));
			try {
				assertInstanceOf(PackOutcomes.PreviewReady.class, executor.preview());
				assertInstanceOf(PackOutcomes.PreviewReady.class, executor.preview());
				assertTrue(Files.isRegularFile(dataRoot.resolve("file-cache.bin")));
				assertFalse(Files.exists(dataRoot.resolve("file-cache")));
			} finally {
				executor.stop();
			}
		}
	}

	@Test
	void restartWithoutChangesKeepsModpackHostingPreparedAndSwapFailuresAreReportedAfterCommit() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Path source = groups.resolve("main/config/example.txt");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "content", StandardCharsets.UTF_8);
			ModpackExecutor first = TestExecutors.at(server, groups, generationRoot);
			try {
				Hosting.installServer(new NettyServer(server));
				assertInstanceOf(PackOutcomes.Published.class, first.publish());
				assertTrue(Hosting.server().getPath(GenerationHosting.HEAD_DOCUMENT_KEY).isPresent());
				Hosting.installServer(new NettyServer(server));
				ModpackExecutor restarted = TestExecutors.at(server, groups, generationRoot);
				try {
					assertInstanceOf(PackOutcomes.NoChanges.class, restarted.publish());
					assertTrue(Hosting.server().getPath(GenerationHosting.HEAD_DOCUMENT_KEY).isPresent());
				} finally {
					restarted.stop();
				}
			} finally {
				first.stop();
			}
			ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			Path failureRoot = tempDir.resolve("failure-generations");
			ModpackExecutor failing = new ModpackExecutor(
					server, groups, failureRoot,
					TestExecutors.deps(
							new GenerationStore(failureRoot, tempDir.resolve("fail-objects")),
							new ModpackCandidateScanner()::scan, creation, hosting -> {
								throw new IllegalStateException("swap boom");
							}, () -> ServerConfigStore.current(), PlatformSourceLookup.none()));
			try {
				PackOutcomes.Published published = assertInstanceOf(PackOutcomes.Published.class, failing.publish());
				assertEquals("swap boom", published.hostingSwapFailure().getMessage());
				assertEquals(
						published.current().contentToken(), failing.currentDocument().orElseThrow().contentToken());
				Files.writeString(source, "changed", StandardCharsets.UTF_8);
				assertEquals(
						"swap boom",
						assertInstanceOf(PackOutcomes.Published.class, failing.publish()).hostingSwapFailure()
								.getMessage());
				assertEquals(
						"swap boom",
						assertInstanceOf(PackOutcomes.NoChanges.class, failing.publish()).hostingSwapFailure()
								.getMessage());
				assertEquals(
						"swap boom",
						assertInstanceOf(PackOutcomes.Reverted.class, failing.revert(1, null)).hostingSwapFailure()
								.getMessage());
			} finally {
				failing.stop();
			}
		}
	}

	@Test
	void cleanHostingSwapAndGuardFailuresKeepTheirPlainShapes() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Path source = groups.resolve("main/config/example.txt");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "content", StandardCharsets.UTF_8);
			ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			List<GenerationHosting> bound = new ArrayList<>();
			ModpackExecutor clean = new ModpackExecutor(
					server, groups, generationRoot,
					TestExecutors.deps(
							new GenerationStore(generationRoot, tempDir.resolve("objects-clean")),
							new ModpackCandidateScanner()::scan, creation, bound::add,
							() -> ServerConfigStore.current(), PlatformSourceLookup.none()));
			ModpackExecutor guarded = new ModpackExecutor(
					tempDir.resolve("server-guarded"), tempDir.resolve("guarded-groups"),
					tempDir.resolve("guarded-generations"),
					TestExecutors.deps(
							new GenerationStore(
									tempDir.resolve("guarded-generations"), tempDir.resolve("guarded-objects")),
							request -> {
								throw new CandidateBuildException("Candidate scan failed");
							}, creation));
			try {
				PackOutcomes.Published published = assertInstanceOf(PackOutcomes.Published.class, clean.publish());
				assertNull(published.hostingSwapFailure());
				assertEquals(1, bound.size());
				assertEquals(
						"Guard token must be a canonical 40-character lowercase SHA-1",
						assertInstanceOf(PackOutcomes.Rejected.class, clean.publishIfContent("nope", null)).detail());
				assertEquals(
						"Candidate scan failed",
						assertInstanceOf(PackOutcomes.Rejected.class, guarded.publish()).detail());
			} finally {
				clean.stop();
				guarded.stop();
			}
		}
	}

	@Test
	void aServerWithNothingToPublishBootsIntoAnAbsence() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Files.createDirectories(server);
			ModpackExecutor executor = TestExecutors.at(server, groups, generationRoot);
			try {
				PackOutcomes.PublishResult.NothingToPublish empty = assertInstanceOf(
						PackOutcomes.PublishResult.NothingToPublish.class, executor.publish());
				assertEquals(PackAbsence.Kind.NOTHING_FOUND, empty.absence().kind());
				assertEquals(empty.absence(), executor.packAbsence());
				assertTrue(executor.currentDocument().isEmpty());
				assertTrue(
						Files.notExists(
								generationRoot.resolve(StoragePaths.SERVER_JOURNAL_FILE.getFileName().toString())));
				PackOutcomes.LoadResult.NothingPublished never = assertInstanceOf(
						PackOutcomes.LoadResult.NothingPublished.class, executor.loadLast());
				assertEquals(PackAbsence.Kind.NEVER_PUBLISHED, never.absence().kind());
				PackOutcomes.PreviewReady previewed = assertInstanceOf(
						PackOutcomes.PreviewReady.class, executor.preview());
				assertEquals(0, previewed.state().summary().files());
				assertEquals(PackAbsence.Kind.NOTHING_FOUND, previewed.absence().orElseThrow().kind());
				ServerConfigStore.install(config(GroupSelectionMode.OPTIONAL));
				Files.createDirectories(groups.resolve("main/config"));
				Files.writeString(groups.resolve("main/config/example.txt"), "one", StandardCharsets.UTF_8);
				PackOutcomes.PublishResult.NothingToPublish unselected = assertInstanceOf(
						PackOutcomes.PublishResult.NothingToPublish.class, executor.publish());
				assertEquals(PackAbsence.Kind.NOTHING_SELECTED, unselected.absence().kind());
				assertTrue(executor.currentDocument().isEmpty());
				ServerConfigStore.install(config(GroupSelectionMode.RECOMMENDED));
				assertInstanceOf(PackOutcomes.Published.class, executor.publish());
				assertNull(executor.packAbsence());
				assertTrue(executor.currentDocument().isPresent());
				Files.writeString(groups.resolve("main/config/example.txt"), "two", StandardCharsets.UTF_8);
				assertInstanceOf(PackOutcomes.Published.class, executor.publish());
				ServerConfigStore.install(config(GroupSelectionMode.OPTIONAL));
				assertEquals(
						PackAbsence.Kind.NOTHING_SELECTED,
						assertInstanceOf(PackOutcomes.PublishResult.NothingToPublish.class, executor.publish())
								.absence()
								.kind());
				assertNotNull(executor.packAbsence());
				assertInstanceOf(PackOutcomes.Reverted.class, executor.revert(1, null));
				assertNull(executor.packAbsence());
				assertTrue(executor.currentDocument().isPresent());
			} finally {
				executor.stop();
			}
		}
	}

	@Test
	void theAbsenceVerdictIsAPropertyOfTheManifest() {
		assertEquals(
				PackAbsence.Kind.NOTHING_FOUND,
				PackAbsences.absenceOf(manifestOf(Map.of("main", GroupSelectionMode.REQUIRED), Map.of())).kind());
		PackAbsence unselected = PackAbsences.absenceOf(
				manifestOf(
						Map.of(
								"main", GroupSelectionMode.REQUIRED, "extra", GroupSelectionMode.OPTIONAL,
								"unused-auto", GroupSelectionMode.AUTOMATIC),
						Map.of(
								"main", Map.of(), "extra", Map.of("config/extra.txt", "extra"), "unused-auto",
								Map.of("config/auto.txt", "auto"))));
		assertEquals(PackAbsence.Kind.NOTHING_SELECTED, unselected.kind());
		assertNull(
				PackAbsences.absenceOf(
						manifestOf(
								Map.of("main", GroupSelectionMode.RECOMMENDED),
								Map.of("main", Map.of("config/a.txt", "a")))));
		ModpackJsons.CompleteModpackContentFields exclusiveFields = new ModpackJsons.CompleteModpackContentFields();
		exclusiveFields.modpackId = "abc1234";
		var shaders = new CategoryFields();
		shaders.pick = CategoryPickMode.EXACTLY_ONE;
		exclusiveFields.categories = Map.of("shaders", shaders);
		var shaderA = new ModpackGroupFields();
		shaderA.category = "shaders";
		shaderA.selection = GroupSelectionMode.OPTIONAL;
		shaderA.files = Map.of("shaderpacks/a.zip", new GroupFileFields("1", false, sha1("s"), null));
		exclusiveFields.groups = Map.of("shader-a", shaderA);
		assertNull(PackAbsences.absenceOf(GroupManifestValidator.validate(exclusiveFields)));
	}

	private static void writeFabricModJar(Path path) throws IOException {
		try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path))) {
			jar.putNextEntry(new JarEntry("fabric.mod.json"));
			jar.write(
					"{\"schemaVersion\":1,\"id\":\"serveronly\",\"version\":\"1.0.0\"}"
							.getBytes(StandardCharsets.UTF_8));
			jar.closeEntry();
		}
	}

	private PlatformSideVerdicts modrinthAnswering(String environment, Path... jars) throws IOException {
		Map<String, ModrinthAPI> listed = new HashMap<>();
		for (Path jar : jars) {
			String sha1 = HashUtils.normalizeSha1(HashUtils.getHash(jar));
			listed.put(
					sha1, new ModrinthAPI("mod", "https://cdn.example/a.jar", "1.0.0", "a.jar", 1L, sha1, environment));
		}
		return new PlatformSideVerdicts(
				Identity.of(tempDir.resolve("platform-cache")).platforms,
				hashes -> hashes.stream().map(listed::get).filter(Objects::nonNull).toList());
	}
}
