package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.platforms.CurseForgeAPI;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.screen.ManualDownloadView;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Verifies CurseForge manual-download URL derivation and Downloads-folder SHA-1 CAS ingestion. */
class ManualDownloadSessionTest {

	@TempDir
	Path root;

	@Test
	void fetchManagerBuildsCurseForgeDownloadUrlOnlyForOptOutFiles() throws Exception {
		String optOutSha1 = "a".repeat(40);
		String directSha1 = "b".repeat(40);
		FetchManager.Lookups lookups = new FetchManager.Lookups(
				sha1s -> List.of(), ids -> Map.of(),
				murmurs -> List.of(
						new CurseForgeAPI(
								null, "1.0", "optout.jar", "10", optOutSha1, 42, 999, 6,
								"https://www.curseforge.com/minecraft/mc-mods/optout/"),
						new CurseForgeAPI(
								"https://edge.forgecdn.net/files/1/2/direct.jar", "1.0", "direct.jar", "10", directSha1,
								43, 1000, 6, "https://www.curseforge.com/minecraft/mc-mods/direct")));

		FetchManager manager = new FetchManager(
				List.of(
						new FetchManager.FetchData("mods/optout.jar", optOutSha1, "111", "mod"),
						new FetchManager.FetchData("mods/direct.jar", directSha1, "222", "mod")),
				null, lookups);
		manager.fetch();

		assertEquals(
				"https://www.curseforge.com/minecraft/mc-mods/optout/download/999",
				manager.manualDownloadUrlFor(optOutSha1));
		assertEquals("optout.jar", manager.curseForgeFileNameFor(optOutSha1));
		assertNull(manager.manualDownloadUrlFor(directSha1));
	}

	@Test
	void sessionVerifiesMatchingDownloadIgnoresPartialAndWrongHashFilesAndIngestsIntoCas() throws Exception {
		Path gameDir = root.resolve("game");
		Path downloadsDir = root.resolve("downloads");
		Files.createDirectories(gameDir);
		Files.createDirectories(downloadsDir);

		byte[] expectedBytes = "verified-curseforge-mod-bytes".getBytes(StandardCharsets.UTF_8);
		String sha1 = HashUtils.sha1(expectedBytes);
		ManualDownloadView.Item item = new ManualDownloadView.Item(
				"mods/optout.jar", "optout.jar", sha1, expectedBytes.length,
				"https://www.curseforge.com/minecraft/mc-mods/optout/download/999");

		ClientStorage storage = ClientStorage.open(gameDir);
		FileCache cache = storage.identity().files;
		List<String> openedUrls = new ArrayList<>();
		ManualDownloadSession session = new ManualDownloadSession(
				List.of(item), storage, cache, downloadsDir,
				url -> CompletableFuture.completedFuture(openedUrls.add(url)), p -> {});

		// Partial browser download with matching size must be ignored.
		Files.write(downloadsDir.resolve("optout.jar.crdownload"), expectedBytes);
		// Wrong bytes with matching size must be rejected by SHA-1.
		byte[] wrongBytes = "xxxxxxxx-curseforge-mod-bytes".getBytes(StandardCharsets.UTF_8);
		assertEquals(expectedBytes.length, wrongBytes.length);
		Files.write(downloadsDir.resolve("wrong.jar"), wrongBytes);

		session.scanNow();
		assertFalse(session.isResolved(sha1));
		assertEquals(0, session.resolvedCount());

		session.openAllUrls();
		assertEquals(List.of(item.downloadUrl()), openedUrls);

		// Once the real file lands in Downloads, scanNow verifies SHA-1 and copies it into CAS.
		Files.write(downloadsDir.resolve("optout.jar"), expectedBytes);
		session.scanNow();
		assertTrue(session.isResolved(sha1));
		assertEquals(1, session.resolvedCount());
		assertTrue(Files.isRegularFile(storage.objectFile(sha1)));
		assertTrue(session.awaitCompletion());
	}

	@Test
	void cancelEndsAwaitCompletionWithFalse() throws Exception {
		Path gameDir = root.resolve("game");
		Path downloadsDir = root.resolve("downloads");
		Files.createDirectories(gameDir);
		Files.createDirectories(downloadsDir);

		ManualDownloadView.Item item = new ManualDownloadView.Item(
				"mods/optout.jar", "optout.jar", "c".repeat(40), 123,
				"https://www.curseforge.com/minecraft/mc-mods/optout/download/999");
		ClientStorage storage = ClientStorage.open(gameDir);
		ManualDownloadSession session = new ManualDownloadSession(
				List.of(item), storage, storage.identity().files, downloadsDir,
				url -> CompletableFuture.completedFuture(true), p -> {});

		session.cancel();
		assertFalse(session.awaitCompletion());
	}

	@Test
	void aLinkThatDidNotOpenIsReportedUntilTheNextOneOpens() throws Exception {
		Files.createDirectories(root.resolve("game"));
		ClientStorage storage = ClientStorage.open(root.resolve("game"));
		AtomicBoolean opens = new AtomicBoolean();
		ManualDownloadView.Item item = new ManualDownloadView.Item(
				"mods/a.jar", "a.jar", "c".repeat(40), 1, "https://example.org");
		ManualDownloadSession session = new ManualDownloadSession(
				List.of(item), storage, storage.identity().files, root.resolve("missing"),
				url -> CompletableFuture.completedFuture(opens.get()), p -> {});

		assertFalse(session.linksFailed());
		session.openAllUrls();
		assertTrue(session.linksFailed());
		opens.set(true);
		session.openItemUrl(item);
		assertFalse(session.linksFailed());
	}

	@Test
	void anOpenerThatFailsLateSaysNothingAboutANewerClick() throws Exception {
		Files.createDirectories(root.resolve("game"));
		ClientStorage storage = ClientStorage.open(root.resolve("game"));
		List<CompletableFuture<Boolean>> openers = new ArrayList<>();
		ManualDownloadView.Item item = new ManualDownloadView.Item(
				"mods/a.jar", "a.jar", "c".repeat(40), 1, "https://example.org");
		ManualDownloadSession session = new ManualDownloadSession(
				List.of(item), storage, storage.identity().files, root.resolve("missing"), url -> {
					openers.add(new CompletableFuture<>());
					return openers.get(openers.size() - 1);
				}, p -> {});

		session.openItemUrl(item);
		session.openItemUrl(item);
		openers.get(1).complete(true);
		openers.get(0).complete(false);
		assertFalse(session.linksFailed());
	}

	@Test
	void aFileOfferedFromElsewhereCountsWhileTheWatchedFolderIsMissing() throws Exception {
		byte[] bytes = "offered-mod-bytes".getBytes(StandardCharsets.UTF_8);
		String sha1 = HashUtils.sha1(bytes);
		Files.createDirectories(root.resolve("game"));
		ClientStorage storage = ClientStorage.open(root.resolve("game"));
		ManualDownloadSession session = new ManualDownloadSession(
				List.of(new ManualDownloadView.Item("mods/a.jar", "a.jar", sha1, bytes.length, "https://example.org")),
				storage, storage.identity().files, root.resolve("missing"),
				url -> CompletableFuture.completedFuture(true), p -> {});

		session.offer(
				List.of(Files.writeString(root.resolve("other.jar"), "something else"), root.resolve("gone.jar")));
		session.scanNow();
		assertFalse(session.isResolved(sha1));

		session.offer(List.of(Files.write(root.resolve("a.jar"), bytes)));
		assertTrue(session.awaitCompletion());
		assertTrue(session.watchReadable());
	}

	@Test
	void theFolderOfADroppedFileIsWatchedForTheRest() throws Exception {
		Files.createDirectories(root.resolve("game"));
		Path elsewhere = Files.createDirectories(root.resolve("elsewhere"));
		ClientStorage storage = ClientStorage.open(root.resolve("game"));
		List<ManualDownloadView.Item> items = new ArrayList<>();
		for (String name : List.of("a.jar", "b.jar")) {
			byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
			items.add(
					new ManualDownloadView.Item(
							"mods/" + name, name, HashUtils.sha1(bytes), bytes.length, "https://example.org"));
		}
		ManualDownloadSession session = new ManualDownloadSession(
				items, storage, storage.identity().files, root.resolve("downloads"),
				url -> CompletableFuture.completedFuture(true), p -> {});

		session.offer(List.of(Files.writeString(elsewhere.resolve("a.jar"), "a.jar")));
		session.scanNow();
		assertEquals(1, session.resolvedCount());

		Files.writeString(elsewhere.resolve("b.jar"), "b.jar");
		assertTrue(session.awaitCompletion());
	}
}
