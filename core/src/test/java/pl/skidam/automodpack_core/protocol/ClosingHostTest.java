package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import pl.skidam.automodpack_core.utils.HashUtils;

/** A host may end a connection after any answer (RFC 9112 9.3.2, 9.6); what it never answered is asked again and has failed nothing. */
class ClosingHostTest {
	private static final int OBJECTS = 40;

	@ParameterizedTest
	@CsvSource({"1,true", "1,false", "2,true", "2,false", "7,true", "7,false"})
	void everyObjectArrivesAndNoneIsChargedForTheClose(int answers, boolean announced, @TempDir Path directory)
			throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.answersPerConnection = answers;
			peer.announcesClose = announced;
			try (DownloadClient client = peer.client(null)) {
				downloadAll(peer, client, directory);
				assertEquals(0, client.takeRetries.get(), client.windowSummary());
			}
		}
	}

	@ParameterizedTest
	@CsvSource({"1,true", "1,false", "3,true", "3,false"})
	void documentsHaveNoRetryOfTheirOwnAndStillArrive(int answers, boolean announced, @TempDir Path directory)
			throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.answersPerConnection = answers;
			peer.announcesClose = announced;
			try (DownloadClient client = peer.client(null)) {
				List<CompletableFuture<DocumentFetch>> fetches = new ArrayList<>();
				for (int i = 0; i < OBJECTS; i++) {
					peer.store().put("doc" + i, ("document " + i).getBytes(StandardCharsets.UTF_8));
				}
				for (int i = 0; i < OBJECTS; i++) {
					fetches.add(
							client.downloadDocument(
									("doc" + i).getBytes(StandardCharsets.UTF_8), directory.resolve("doc" + i), null,
									(IntConsumer) null));
				}
				for (int i = 0; i < OBJECTS; i++) {
					fetches.get(i).get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
					assertEquals("document " + i, Files.readString(directory.resolve("doc" + i)));
				}
			}
		}
	}

	@ParameterizedTest
	@CsvSource({"1,true", "1,false", "3,true"})
	void theTilesOfALargeObjectOutliveTheirLanes(int answers, boolean announced, @TempDir Path directory)
			throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.answersPerConnection = answers;
			peer.announcesClose = announced;
			byte[] object = new byte[NetUtils.WIRE_CHUNK_BYTES * 9 + 17];
			new Random(608).nextBytes(object);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			try (DownloadClient client = peer.client(null)) {
				Path slices = client
						.downloadObject(
								sha1.getBytes(StandardCharsets.UTF_8), directory.resolve(sha1), object.length, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertArrayEquals(object, TlsPeer.assembledBytes(slices, object.length));
				assertEquals(0, client.takeRetries.get(), client.windowSummary());
			}
		}
	}

	@Test
	void aHostThatClosesWithoutKeepAliveServesAWholePackOverOneConnection(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.closesWithoutKeepAlive = true;
			try (DownloadClient client = peer.client(null)) {
				downloadAll(peer, client, directory);
				assertEquals(1, peer.connections.get(), client.windowSummary());
			}
		}
	}

	@Test
	void aHostThatOnlyEverClosesRunsOutOfAttempts(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.answersPerConnection = 0;
			String sha1 = TlsPeer.storeObjects(peer, 1).get(0);
			try (DownloadClient client = peer.client(null)) {
				CompletableFuture<Path> download = client.downloadObject(
						sha1.getBytes(StandardCharsets.UTF_8), directory.resolve(sha1), peer.store().get(sha1).length,
						null);
				TlsPeer.rootCause(download);
				assertEquals(2, client.takeRetries.get(), "a connection that answered nothing costs an attempt");
			}
		}
	}

	private static void downloadAll(TlsPeer peer, DownloadClient client, Path directory) throws Exception {
		List<String> hashes = TlsPeer.storeObjects(peer, OBJECTS);
		List<CompletableFuture<Path>> downloads = new ArrayList<>();
		for (String sha1 : hashes) {
			downloads.add(
					client.downloadObject(
							sha1.getBytes(StandardCharsets.UTF_8), directory.resolve(sha1),
							peer.store().get(sha1).length, null));
		}
		for (int i = 0; i < OBJECTS; i++) {
			Path slices = downloads.get(i).get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
			byte[] expected = peer.store().get(hashes.get(i));
			assertArrayEquals(expected, TlsPeer.assembledBytes(slices, expected.length));
		}
	}
}
