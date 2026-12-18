package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.protocol.DocumentFetch;
import pl.skidam.automodpack_core.protocol.HostTiles;
import pl.skidam.automodpack_core.protocol.LocalFileWriter;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Shared temporary-directory helpers, in-memory transports and the real HTTP server the download tests run against. */
class DownloadManagerFixtures {
	static final long MiB = 1024L * 1024L;
	static final long SECOND = 1_000_000_000L;

	@TempDir
	Path temporaryDirectory;

	int layouts;
	private int expected;

	// --- the platform path against the real server ---

	static HttpServer server;
	static final byte[] CRAWLING = new byte[8 * 1024 * 1024];
	static final Map<String, byte[]> CONTENTS = new HashMap<>();
	static final List<ServedRequest> RESUME_REQUESTS = new CopyOnWriteArrayList<>();
	static final List<String> HELD_REQUESTS = new CopyOnWriteArrayList<>();
	static final Map<String, CountDownLatch> HELD_LATCHES = new ConcurrentHashMap<>();
	static final List<String> PLATFORM_SERVED = new CopyOnWriteArrayList<>();
	static final AtomicInteger DEAD_ON_SECOND_REQUESTS = new AtomicInteger();

	record ServedRequest(String scenario, String range, String userAgent, String acceptEncoding) {}

	@BeforeAll
	static void startServer() throws IOException {
		CONTENTS.put("empty.bin", new byte[0]);
		CONTENTS.put("one-byte.txt", new byte[]{'x'});
		CONTENTS.put("chunk-under.bin", deterministic("chunk-under", 4_194_303));
		CONTENTS.put("chunk-exact.bin", deterministic("chunk-exact", 4_194_304));
		CONTENTS.put("chunk-over.bin", deterministic("chunk-over", 4_194_305));
		CONTENTS.put("multi-chunk.bin", deterministic("multi-chunk", 12_582_912));
		CONTENTS.put("validates-ünïcode.jar", deterministic("unicode", 4096));
		CONTENTS.put("resume.bin", deterministic("resume", 1_048_576));
		CONTENTS.put("held.bin", deterministic("held", 8192));
		CONTENTS.put("blocked-head.bin", deterministic("blocked-head", 16_384));
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.setExecutor(Executors.newCachedThreadPool(runnable -> {
			Thread thread = new Thread(runnable, "download-test-http");
			thread.setDaemon(true);
			return thread;
		}));
		server.createContext("/good", exchange -> {
			byte[] body = CONTENTS.get(exchange.getRequestURI().getPath().substring("/good/".length()));
			if (body == null) exchange.sendResponseHeaders(404, -1);
			else {
				exchange.sendResponseHeaders(200, body.length == 0 ? -1 : body.length);
				if (body.length > 0) {
					try (OutputStream out = exchange.getResponseBody()) {
						out.write(body);
					}
				}
			}
			exchange.close();
		});
		server.createContext("/gzipped", exchange -> {
			byte[] body = CONTENTS.get(exchange.getRequestURI().getPath().substring("/gzipped/".length()));
			exchange.getResponseHeaders().set("Content-Encoding", "gzip");
			exchange.sendResponseHeaders(200, 0);
			try (GZIPOutputStream gzip = new GZIPOutputStream(exchange.getResponseBody())) {
				gzip.write(body);
			}
			exchange.close();
		});
		server.createContext("/resume-lab", DownloadManagerFixtures::serveResumeLab);
		server.createContext("/bad-partial", DownloadManagerFixtures::serveBadPartial);
		server.createContext("/ranges/", exchange -> serveRanges(exchange, true));
		server.createContext("/ranges-ignored/", exchange -> serveRanges(exchange, false));
		server.createContext("/held", exchange -> {
			String name = exchange.getRequestURI().getPath().substring("/held/".length());
			HELD_REQUESTS.add(name);
			CountDownLatch latch = HELD_LATCHES.get(name);
			if (latch != null) {
				try {
					latch.await();
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
				}
			}
			byte[] body = CONTENTS.get(name);
			exchange.sendResponseHeaders(200, body.length == 0 ? -1 : body.length);
			if (body.length > 0) {
				try (OutputStream out = exchange.getResponseBody()) {
					out.write(body);
				}
			}
			exchange.close();
		});
		server.createContext("/redirect", exchange -> {
			exchange.getResponseHeaders()
					.set("Location", "/good/" + exchange.getRequestURI().getPath().substring("/redirect/".length()));
			exchange.sendResponseHeaders(302, -1);
			exchange.close();
		});
		server.createContext("/slow", exchange -> {
			String[] parts = exchange.getRequestURI().getPath().substring("/slow/".length()).split("/");
			PLATFORM_SERVED.add(exchange.getRequestURI().getPath());
			try {
				double speed = Double.parseDouble(parts[0]);
				exchange.sendResponseHeaders(200, CRAWLING.length);
				long perChunk = Math.max(1, (long) (speed / 20));
				long pauseNanos = Math.round(perChunk / speed * 1_000_000_000L);
				try (OutputStream out = exchange.getResponseBody()) {
					for (int written = 0; written < CRAWLING.length; written += perChunk) {
						out.write(CRAWLING, written, (int) Math.min(perChunk, CRAWLING.length - written));
						out.flush();
						if (pauseNanos > 0) Thread.sleep(pauseNanos / 1_000_000L, (int) (pauseNanos % 1_000_000L));
					}
				}
			} catch (IOException | InterruptedException ignored) {
				Thread.currentThread().interrupt();
			}
			exchange.close();
		});
		server.createContext("/dead-on-second", exchange -> {
			exchange.sendResponseHeaders(DEAD_ON_SECOND_REQUESTS.incrementAndGet() == 1 ? 500 : 404, -1);
			exchange.close();
		});
		server.createContext("/short", exchange -> {
			byte[] full = "the-advertised-object-bytes".getBytes(StandardCharsets.UTF_8);
			byte[] prefix = new byte[full.length / 2];
			System.arraycopy(full, 0, prefix, 0, prefix.length);
			exchange.sendResponseHeaders(200, prefix.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(prefix);
			}
			exchange.close();
		});
		server.createContext("/endless", exchange -> {
			byte[] full = "the-advertised-object-bytes".getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(200, 0);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(full);
				while (true) out.write(new byte[8192]);
			} catch (IOException closedByTheClient) {
				// The client hung up, which is how this endless response ends.
			}
			exchange.close();
		});
		server.start();
	}

	@AfterAll
	static void stopServer() {
		server.stop(0);
	}

	@BeforeEach
	void clearWireRecords() {
		RESUME_REQUESTS.clear();
		HELD_REQUESTS.clear();
		HELD_LATCHES.clear();
		PLATFORM_SERVED.clear();
		DEAD_ON_SECOND_REQUESTS.set(0);
		RANGE_SERVED_BYTES.set(0);
		RANGE_REQUESTS.clear();
	}

	private static void serveResumeLab(HttpExchange exchange) throws IOException {
		byte[] body = CONTENTS.get("resume.bin");
		String range = exchange.getRequestHeaders().getFirst("Range");
		String scenario = exchange.getRequestURI().getPath().substring("/resume-lab/".length());
		RESUME_REQUESTS.add(
				new ServedRequest(
						scenario, range, exchange.getRequestHeaders().getFirst("User-Agent"),
						exchange.getRequestHeaders().getFirst("Accept-Encoding")));
		if (range == null) {
			int prefix = "resumable".equals(scenario) ? body.length * 8 / 10 : body.length * 4 / 10;
			exchange.sendResponseHeaders(200, body.length);
			OutputStream out = exchange.getResponseBody();
			out.write(body, 0, prefix);
			out.flush();
			exchange.close();
			return;
		}
		long start = Long.parseLong(range.replace("bytes=", "").replace("-", ""));
		switch (scenario) {
			case "resumable" -> {
				exchange.getResponseHeaders()
						.set("Content-Range", "bytes " + start + "-" + (body.length - 1) + "/" + body.length);
				exchange.sendResponseHeaders(206, body.length - start);
				exchange.getResponseBody().write(body, (int) start, body.length - (int) start);
			}
			case "range-ignored" -> {
				exchange.sendResponseHeaders(200, body.length);
				exchange.getResponseBody().write(body);
			}
			case "stale" -> exchange.sendResponseHeaders(416, -1);
			default -> throw new IOException("Unknown resume-lab scenario: " + scenario);
		}
		exchange.close();
	}

	/** Bytes the range routes sent, and the Range header of every request they answered. */
	static final AtomicLong RANGE_SERVED_BYTES = new AtomicLong();
	static final List<String> RANGE_REQUESTS = Collections.synchronizedList(new ArrayList<>());

	/** A static host: exact single ranges as RFC 9110 206 answers, or the whole object to every request when it ignores Range. */
	private static void serveRanges(HttpExchange exchange, boolean honorRange) throws IOException {
		String path = exchange.getRequestURI().getPath();
		byte[] body = CONTENTS.get(path.substring(path.indexOf('/', 1) + 1));
		String range = exchange.getRequestHeaders().getFirst("Range");
		RANGE_REQUESTS.add(range);
		if (range == null || !honorRange) {
			if (range != null) RANGE_SERVED_BYTES.addAndGet(body.length);
			exchange.sendResponseHeaders(200, body.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(body);
			} catch (IOException closedByTheClient) {
				// A counted download or a cancelled fallback may close after its needed bytes.
			}
			exchange.close();
			return;
		}
		String[] bounds = range.substring("bytes=".length()).split("-", -1);
		int start = Integer.parseInt(bounds[0]);
		int end = bounds[1].isEmpty() ? body.length - 1 : Integer.parseInt(bounds[1]);
		RANGE_SERVED_BYTES.addAndGet(end - start + 1);
		exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + body.length);
		exchange.sendResponseHeaders(206, end - start + 1);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(body, start, end - start + 1);
		}
		exchange.close();
	}

	/** A 206 to every ranged request, each scenario breaking exactly one RFC 9110 rule a range must keep. */
	private static void serveBadPartial(HttpExchange exchange) throws IOException {
		byte[] body = CONTENTS.get("resume.bin");
		String range = exchange.getRequestHeaders().getFirst("Range");
		long start = Long.parseLong(range.replace("bytes=", "").replace("-", ""));
		int length = body.length - (int) start;
		String scenario = exchange.getRequestURI().getPath().substring("/bad-partial/".length());
		switch (scenario) {
			case "coded" -> {
				exchange.getResponseHeaders().set("Content-Encoding", "gzip");
				exchange.getResponseHeaders()
						.set("Content-Range", "bytes " + start + "-" + (body.length - 1) + "/" + body.length);
			}
			case "other-object" -> exchange.getResponseHeaders()
					.set("Content-Range", "bytes " + start + "-" + (body.length - 1) + "/" + (body.length + 1));
			case "cut-short" -> {
				length--;
				exchange.getResponseHeaders()
						.set("Content-Range", "bytes " + start + "-" + (body.length - 2) + "/" + body.length);
			}
			default -> throw new IOException("Unknown bad-partial scenario: " + scenario);
		}
		exchange.sendResponseHeaders(206, length);
		exchange.getResponseBody().write(body, (int) start, length);
		exchange.close();
	}

	static byte[] deterministic(String seed, int size) {
		byte[] bytes = new byte[size];
		for (int index = 0; index < size; index++) bytes[index] = (byte) (seed.charAt(index % seed.length()) + index);
		return bytes;
	}

	DataRootResolver.Layout layout() throws IOException {
		return new DataRootResolver.Layout(temporaryDirectory.resolve("data-" + (layouts++)));
	}

	Path writeExpected(String name, byte[] content) throws IOException {
		Path file = temporaryDirectory.resolve("expected-" + (expected++) + "-" + name);
		Files.createDirectories(file.getParent());
		return Files.write(file, content);
	}

	static List<String> platformServedFiles() {
		return List.of(
				"empty.bin", "one-byte.txt", "chunk-under.bin", "chunk-exact.bin", "chunk-over.bin", "multi-chunk.bin",
				"validates-ünïcode.jar");
	}

	static QueuedDownload task(String name, long size, List<String> domains) {
		List<DownloadSource> sources = domains.stream()
				.map(domain -> new DownloadSource("https://" + domain + "/file", DownloadSource.Provider.MODRINTH))
				.toList();
		return new QueuedDownload("a".repeat(40), name, sources, null, null, size, 0, () -> {}, ignored -> {});
	}

	static QueuedDownload queueTask(String hash, long size, String fileName, List<DownloadSource> sources) {
		return new QueuedDownload(hash, fileName, sources, null, "mods", size, 0, () -> {}, category -> {});
	}

	// --- object admission and promotion ---

	static byte[] bytes(int size, long seed) {
		byte[] data = new byte[size];
		new Random(seed).nextBytes(data);
		return data;
	}

	static QueuedDownload objectTask(String sha1, long size) {
		return new QueuedDownload(sha1, sha1 + ".jar", List.of(), null, "mods", size, 0, () -> {}, category -> {});
	}

	static QueuedDownload objectTask(byte[] data) {
		return objectTask(HashUtils.sha1(data), data.length);
	}

	static QueuedDownload stage(ObjectBatch batch, byte[] data) throws Exception {
		QueuedDownload task = objectTask(data);
		Path partial = batch.preparePartial(task);
		try (OutputStream out = PartialResume.writer(partial, data.length, 0)) {
			out.write(data);
		}
		assertTrue(batch.promote(task, partial));
		return task;
	}

	static List<Path> staged(DataRootResolver.Layout layout) throws Exception {
		if (!Files.isDirectory(layout.stagingDirectory())) return List.of();
		try (Stream<Path> files = Files.walk(layout.stagingDirectory())) {
			return files.filter(Files::isRegularFile).toList();
		}
	}

	static Path stagePartial(ObjectBatch batch, QueuedDownload task, byte[] data) throws Exception {
		Path partial = batch.preparePartial(task);
		try (OutputStream out = PartialResume.writer(partial, data.length, 0)) {
			out.write(data);
		}
		assertTrue(PartialResume.complete(partial, data.length));
		return partial;
	}

	static List<Path> stagingLeftovers(DataRootResolver.Layout layout) throws Exception {
		if (!Files.isDirectory(layout.stagingDirectory())) return List.of();
		try (Stream<Path> files = Files.list(layout.stagingDirectory())) {
			return files.toList();
		}
	}

	static void assertPublished(DataRootResolver.Layout layout, String sha1, byte[] data, FileCache cache)
			throws Exception {
		Path object = layout.objectFile(sha1);
		assertArrayEquals(data, Files.readAllBytes(object));
		assertTrue(
				cache.matchesImmutable(object, data.length, sha1),
				"the store object carries a cache record for its advertised hash");
		assertEquals(
				List.of(), stagingLeftovers(layout),
				"promotion leaves neither the slice directory nor a private temporary behind");
	}

	// --- shared plumbing ---

	static long countTiles(Path directory, long fileSize) throws IOException {
		long tiles = 0;
		for (long start = 0; start < fileSize; start += NetUtils.WIRE_CHUNK_BYTES) {
			if (Files.isRegularFile(PartialResume.doneFile(directory, start))) tiles++;
		}
		return tiles;
	}

	/** Answers a bounded take from memory and records how much it was asked for. */
	static final class StubTransport implements HostTiles {
		private final byte[] served;
		private final AtomicLong requested;

		StubTransport(byte[] served, AtomicLong requested) {
			this.served = served;
			this.requested = requested;
		}

		@Override
		public CompletableFuture<Path> downloadRange(
				byte[] sha1Hex,
				Path file,
				long fileSize,
				long start,
				long endExclusive,
				IntConsumer progress) {
			return CompletableFuture.failedFuture(new IOException("no ranged host takes in this test"));
		}

		@Override
		public CompletableFuture<Path> downloadTile(
				byte[] sha1Hex,
				Path sliceDirectory,
				long fileSize,
				long tileStart,
				IntConsumer progress) {
			if (served == null) return CompletableFuture.failedFuture(new IOException("no host wire in this test"));
			long length = PartialResume.sliceLength(tileStart, fileSize);
			requested.set(length);
			try {
				Files.createDirectories(sliceDirectory);
				try (FileChannel channel = LocalFileWriter
						.channelAt(PartialResume.dataFile(sliceDirectory), tileStart)) {
					ByteBuffer buffer = ByteBuffer.wrap(served, 0, (int) length);
					while (buffer.hasRemaining()) channel.write(buffer);
				}
				PartialResume.commit(sliceDirectory, tileStart, fileSize);
				progress.accept((int) length);
				return CompletableFuture.completedFuture(sliceDirectory);
			} catch (IOException e) {
				return CompletableFuture.failedFuture(e);
			}
		}
	}

	/** A transport that only records what it was asked for, optionally serving one file's bytes as the host would. */
	static final class FakeTransport implements PackTransport {
		private final byte[] servedBytes;
		final List<String> fetches = Collections.synchronizedList(new ArrayList<>());
		final List<Long> resumeOffsets = Collections.synchronizedList(new ArrayList<>());

		FakeTransport(byte[] servedBytes) {
			this.servedBytes = servedBytes;
		}

		@Override
		public CompletableFuture<Path> downloadObject(
				byte[] key,
				Path destination,
				long fileSize,
				IntConsumer progress) {
			String fetched = new String(key, StandardCharsets.UTF_8);
			fetches.add(fetched);
			if (servedBytes == null) {
				return CompletableFuture.failedFuture(new IOException("no host wire in this test"));
			}
			try {
				Files.createDirectories(destination);
				long offset = PartialResume.nextByte(destination, fileSize);
				resumeOffsets.add(offset);
				if (offset >= servedBytes.length) return CompletableFuture.completedFuture(destination);
				try (OutputStream out = PartialResume.writer(destination, fileSize, offset)) {
					out.write(servedBytes, (int) offset, servedBytes.length - (int) offset);
				}
				progress.accept(servedBytes.length - (int) offset);
				return CompletableFuture.completedFuture(destination);
			} catch (IOException e) {
				return CompletableFuture.failedFuture(e);
			}
		}

		@Override
		public CompletableFuture<Path> downloadSmallObject(
				byte[] key,
				Path destination,
				long maxBytes,
				OutputStream tap) {
			return CompletableFuture.failedFuture(new IOException("small objects are not part of this test"));
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(
				byte[] key,
				Path destination,
				PackTransport.DocumentConditional conditional,
				IntConsumer progress) {
			return CompletableFuture.failedFuture(new IOException("documents are not part of this test"));
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(
				byte[] key,
				Path destination,
				PackTransport.DocumentConditional conditional,
				OutputStream tap) {
			return CompletableFuture.failedFuture(new IOException("documents are not part of this test"));
		}

		@Override
		public String windowSummary() {
			return "no window";
		}

		@Override
		public void abortTransfers() {}

		@Override
		public void close() {}
	}

	/** Serves objects and tiles out of memory and records both, so a host fetch cannot be guessed rather than observed. */
	static final class HostTransport implements PackTransport, HostTiles {
		final List<String> fetches = Collections.synchronizedList(new ArrayList<>());
		final AtomicInteger tiles = new AtomicInteger();

		@Override
		public CompletableFuture<Path> downloadObject(
				byte[] key,
				Path destination,
				long fileSize,
				IntConsumer progress) {
			fetches.add(new String(key, StandardCharsets.UTF_8));
			try {
				Files.createDirectories(destination);
				long offset = PartialResume.nextByte(destination, fileSize);
				long total = Math.min(fileSize, CRAWLING.length);
				if (offset >= total) return CompletableFuture.completedFuture(destination);
				try (OutputStream out = PartialResume.writer(destination, fileSize, offset)) {
					out.write(CRAWLING, (int) offset, (int) (total - offset));
				}
				progress.accept((int) (total - offset));
				return CompletableFuture.completedFuture(destination);
			} catch (IOException e) {
				return CompletableFuture.failedFuture(e);
			}
		}

		@Override
		public CompletableFuture<Path> downloadRange(
				byte[] sha1Hex,
				Path file,
				long fileSize,
				long start,
				long endExclusive,
				IntConsumer progress) {
			return CompletableFuture.failedFuture(new IOException("no ranged host takes in this test"));
		}

		@Override
		public CompletableFuture<Path> downloadTile(
				byte[] sha1Hex,
				Path sliceDirectory,
				long fileSize,
				long tileStart,
				IntConsumer progress) {
			fetches.add(new String(sha1Hex, StandardCharsets.UTF_8));
			tiles.incrementAndGet();
			long length = PartialResume.sliceLength(tileStart, fileSize);
			try {
				Files.createDirectories(sliceDirectory);
				long total = Math.min(fileSize, CRAWLING.length);
				if (tileStart >= total) return CompletableFuture.completedFuture(sliceDirectory);
				long present = Math.min(length, total - tileStart);
				try (FileChannel channel = LocalFileWriter
						.channelAt(PartialResume.dataFile(sliceDirectory), tileStart)) {
					ByteBuffer buffer = ByteBuffer.wrap(CRAWLING, (int) tileStart, (int) present);
					while (buffer.hasRemaining()) channel.write(buffer);
				}
				progress.accept((int) present);
				PartialResume.commit(sliceDirectory, tileStart, fileSize);
				return CompletableFuture.completedFuture(sliceDirectory);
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
			return downloadObject(sha1Hex, destination, maxBytes, ignored -> {});
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(
				byte[] key,
				Path destination,
				DocumentConditional conditional,
				IntConsumer chunkCallback) {
			throw new UnsupportedOperationException();
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(
				byte[] key,
				Path destination,
				DocumentConditional conditional,
				OutputStream tap) {
			throw new UnsupportedOperationException();
		}

		@Override
		public String windowSummary() {
			return "recording";
		}

		@Override
		public void abortTransfers() {}

		@Override
		public void close() {}
	}
}
