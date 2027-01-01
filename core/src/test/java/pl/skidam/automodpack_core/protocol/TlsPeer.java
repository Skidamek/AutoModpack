package pl.skidam.automodpack_core.protocol;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;
import java.util.zip.GZIPOutputStream;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import io.airlift.compress.zstd.ZstdOutputStream;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * One scriptable TLS host speaking the AutoModpack HTTP contract: the AMMH pre-TLS handshake, a TLS 1.3 accept loop,
 * pipelined reads with per-connection ordered responses, and the store/range/compress/close-frame modes the client
 * suites drive. A test may pass a handler to answer from its own state; the default handler is the contract store.
 */
final class TlsPeer implements AutoCloseable {
	static final int AWAIT_SECONDS = 20;

	/**
	 * The default peers share one RSA key: 2048 bit key generation dominates every test that only needs a TLS server.
	 * Each peer still mints its own self-signed certificate with a random serial, so fingerprints stay independent.
	 */
	private static final KeyPair DEFAULT_KEY_PAIR = defaultKeyPair();

	private static KeyPair defaultKeyPair() {
		try {
			return NetUtils.generateKeyPair();
		} catch (Exception e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	interface Handler {
		Response handle(Request request) throws Exception;
	}

	record Request(
			String path,
			String authorization,
			String ifNoneMatch,
			String range,
			String acceptEncoding,
			String te,
			String connection) {
		boolean object() {
			return path.startsWith("/objects/");
		}
	}

	record Response(
			String status,
			byte[] body,
			boolean chunked,
			boolean closeFramed,
			long delayMillis,
			String... headers) {
		static Response ok(byte[] body, String... headers) {
			return new Response("200 OK", body, false, false, 0, headers);
		}

		static Response status(String status, String... headers) {
			return new Response(status, new byte[0], false, false, 0, headers);
		}

		static Response closeFramed(byte[] body) {
			return new Response("200 OK", body, false, true, 0);
		}

		Response withStatus(String status) {
			return new Response(status, body, chunked, closeFramed, delayMillis, headers);
		}

		Response asChunked() {
			return new Response(status, body, true, closeFramed, delayMillis, headers);
		}

		Response closing() {
			String[] closing = Arrays.copyOf(headers, headers.length + 1);
			closing[headers.length] = "Connection: close";
			return new Response(status, body, chunked, closeFramed, delayMillis, closing);
		}

		Response delayed(long millis) {
			return new Response(status, body, chunked, closeFramed, millis, headers);
		}
	}

	private final ServerSocket server;
	private final SSLContext context;
	private final ExecutorService executor = Executors.newCachedThreadPool();
	private final Handler handler;
	final Map<String, byte[]> store = new ConcurrentHashMap<>();
	final Map<String, String> redirects = new ConcurrentHashMap<>();
	final List<String> requests = new CopyOnWriteArrayList<>();
	/** Every parsed request head in arrival order, Authorization included, so a test can prove which requests carried the secret. */
	final List<Request> requestLog = new CopyOnWriteArrayList<>();
	final List<String> ifNoneMatchLog = new CopyOnWriteArrayList<>();
	/** Every served object range as [start, end], so transfer tests can prove exact byte coverage. */
	final List<long[]> ranges = new CopyOnWriteArrayList<>();
	final AtomicInteger connections = new AtomicInteger();
	final AtomicInteger readRequests = new AtomicInteger();
	final CompletableFuture<String> firstAuthorization = new CompletableFuture<>();
	final AtomicBoolean sawAcceptEncoding = new AtomicBoolean();
	final AtomicBoolean lastResponseZstd = new AtomicBoolean();
	private final AtomicInteger throttleRemaining = new AtomicInteger();
	private final AtomicInteger throttleRetryAfterSeconds = new AtomicInteger(1);
	private final AtomicInteger dropNextObjectRequests = new AtomicInteger();
	private final List<SSLSocket> openConnections = new CopyOnWriteArrayList<>();
	private final List<SSLSocket> wedged = new ArrayList<>();
	private final Semaphore responsePermits = new Semaphore(0);
	private volatile boolean holdingResponses;
	private volatile boolean wedging;
	private volatile boolean closed;
	/** Counted down once the accept loop has exited, so close() releases the listening socket before returning. */
	private final CountDownLatch acceptStopped = new CountDownLatch(1);
	/** The plain socket currently in the pre-TLS handshake, closed by close() so a silent client cannot stall shutdown. */
	private volatile Socket handshaking;
	volatile String bearerSecret;
	private volatile long responseDelayMillis;
	private volatile CountDownLatch expectedPipeline;
	private volatile boolean pipelineArrived;

	volatile boolean cooperate = true;
	volatile boolean ignoreRanges;
	volatile boolean closeFramedObjects;
	volatile boolean closeFramedDocuments;
	volatile boolean requireAuth;
	volatile boolean lieAboutResumeStart;
	volatile boolean overlongPartials;
	volatile boolean compressDocuments;
	volatile boolean plainTls;
	volatile boolean gzipDocuments;
	volatile boolean chunkedDocuments;
	volatile boolean chunkedObjects;
	/** Requests offering TE: zstd answer it under chunked framing, the way the real server does. */
	volatile boolean honorTe;
	/** A whole object asked with Accept-Encoding: zstd answers content-coded, the way the real server does. */
	volatile boolean codedWholeObjects;
	/** The GitHub Pages class of static host: an accepted gzip coding applies first, and a Range is cut from its bytes. */
	volatile boolean gzipStaticHost;
	/** With {@link #gzipStaticHost}: ranges stay coded even for a request that accepts only identity. */
	volatile boolean gzipDespiteIdentity;
	volatile boolean delayFinalChunk;
	volatile boolean foreignEtags;
	volatile boolean answerEmpty;
	volatile String extraTransferEncoding;
	/** How many answers a connection gives before this host ends it cleanly, whatever is still pipelined behind them. */
	volatile int answersPerConnection = Integer.MAX_VALUE;
	/** Whether the last of them says {@code Connection: close}; a host may also just end the connection. */
	volatile boolean announcesClose;
	/** The GitHub Pages front: a request whose Connection header does not name keep-alive gets its answer and a close. */
	volatile boolean closesWithoutKeepAlive;

	TlsPeer() throws Exception {
		this(null, DEFAULT_KEY_PAIR, null);
	}

	TlsPeer(Handler handler) throws Exception {
		this(handler, DEFAULT_KEY_PAIR, null);
	}

	TlsPeer(KeyPair keyPair, X509Certificate certificate) throws Exception {
		this(null, keyPair, certificate);
	}

	TlsPeer(Handler handler, KeyPair keyPair, X509Certificate certificate) throws Exception {
		this.handler = handler;
		if (certificate == null) certificate = selfSigned(keyPair);
		context = serverContext(keyPair, certificate);
		server = new ServerSocket();
		// Must precede bind: accepted sockets inherit it, which is what makes a wedged peer's write park
		// deterministically instead of relying on a kernel default.
		server.setReceiveBufferSize(32 * 1024);
		server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 64);
		fingerprint = NetUtils.getFingerprint(certificate);
		executor.execute(this::acceptConnections);
	}

	private final String fingerprint;

	int port() {
		return server.getLocalPort();
	}

	String fingerprint() {
		return fingerprint;
	}

	Map<String, byte[]> store() {
		return store;
	}

	/** Unpinned: the handshake defers to the trust ladder, which is what the trust tests drive. */
	ConnectionJsons.ConnectionInfo connectionInfo() {
		return connectionInfo(null);
	}

	/** Pinned to this peer's leaf: the handshake trusts without asking, as a joined server does. */
	ConnectionJsons.ConnectionInfo pinnedConnectionInfo() {
		return connectionInfo(fingerprint);
	}

	private ConnectionJsons.ConnectionInfo connectionInfo(String expectedFingerprint) {
		return new ConnectionJsons.ConnectionInfo(
				InetSocketAddress.createUnresolved("127.0.0.1", 25565),
				new InetSocketAddress(InetAddress.getLoopbackAddress(), port()), ModpackConnectionMode.MAGIC,
				expectedFingerprint);
	}

	DownloadClient client(String secret) throws Exception {
		return DownloadClient
				.createAsync(pinnedConnectionInfo(), secret, ignored -> CompletableFuture.completedFuture(false))
				.get(AWAIT_SECONDS, TimeUnit.SECONDS);
	}

	/** Before its first response to a request read from here on, each connection waits for this many requests to arrive, proving the client had them all in flight. */
	void expectPipeline(int count) {
		expectedPipeline = new CountDownLatch(count);
	}

	boolean pipelineArrived() {
		return pipelineArrived;
	}

	void setResponseDelayMillis(long delay) {
		responseDelayMillis = delay;
	}

	/** Arms a burst throttle: the next n object requests answer 503 with the given Retry-After. */
	void throttleNextObjectRequests(int count, int retryAfterSeconds) {
		throttleRetryAfterSeconds.set(retryAfterSeconds);
		throttleRemaining.set(count);
	}

	/** Arms a one-shot drop: the next object request has its whole connection closed. */
	void dropNextObjectRequest() {
		dropNextObjectRequests.incrementAndGet();
	}

	void closeOpenConnections() throws IOException {
		for (SSLSocket socket : openConnections) socket.close();
	}

	void holdResponses() {
		holdingResponses = true;
	}

	void allowResponses(int count) {
		responsePermits.release(count);
	}

	void awaitRequests(int count) throws InterruptedException {
		awaitCount(readRequests, count, "requests");
	}

	void awaitAccepted(int count) throws InterruptedException {
		awaitCount(connections, count, "accepted connections");
	}

	private static void awaitCount(AtomicInteger counter, int count, String what) throws InterruptedException {
		long deadline = System.currentTimeMillis() + AWAIT_SECONDS * 1000L;
		while (counter.get() < count && System.currentTimeMillis() < deadline) Thread.sleep(10);
		if (counter.get() < count) {
			throw new AssertionError("expected " + count + " " + what + ", saw " + counter.get());
		}
	}

	/** Makes every connection past the first one a wedge: accepted and handshaken, never read. */
	void wedgeAfterFirstConnection() {
		wedging = true;
	}

	/** Releases the held responses; every later connection is answered immediately. */
	void openResponses() {
		holdingResponses = false;
		responsePermits.release(NetUtils.PIPELINE_MAX_REQUESTS);
	}

	/** Stops wedging new connections, then closes every wedged one: their parked writers die and failPending frees the takes. */
	void killWedges() {
		wedging = false;
		synchronized (wedged) {
			for (SSLSocket socket : wedged) closeQuietly(socket);
			wedged.clear();
		}
	}

	/** Accepts one MAGIC-mode connection: the AMMH pre-TLS handshake, then the TLS handshake on top of it. */
	private SSLSocket acceptMagic() throws IOException {
		Socket plain = server.accept();
		handshaking = plain;
		SSLSocket tls = null;
		try {
			if (closed) throw new IOException("TlsPeer closed");
			plain.setSoTimeout(NetworkTimings.NETWORK_TIMEOUT_MILLIS);
			if (!plainTls) {
				DataInputStream in = new DataInputStream(new BufferedInputStream(plain.getInputStream()));
				DataOutputStream out = new DataOutputStream(new BufferedOutputStream(plain.getOutputStream()));
				if (in.readInt() != NetUtils.MAGIC_AMMH) throw new IOException("Expected the AMMH magic");
				int hostnameLength = in.readUnsignedShort();
				in.readNBytes(hostnameLength);
				out.writeInt(NetUtils.MAGIC_AMOK);
				out.flush();
			}
			tls = (SSLSocket) context.getSocketFactory()
					.createSocket(plain, plain.getInetAddress().getHostAddress(), plain.getPort(), true);
			tls.setUseClientMode(false);
			tls.setEnabledProtocols(new String[]{"TLSv1.3"});
			tls.startHandshake();
			return tls;
		} catch (IOException | RuntimeException e) {
			if (tls != null) closeQuietly(tls);
			closeQuietly(plain);
			throw e;
		} finally {
			if (handshaking == plain) handshaking = null;
		}
	}

	private void acceptConnections() {
		try {
			while (!closed) {
				SSLSocket socket;
				try {
					socket = acceptMagic();
				} catch (IOException e) {
					return;
				}
				if (closed) {
					closeQuietly(socket);
					return;
				}
				openConnections.add(socket);
				int accepted = connections.incrementAndGet();
				if (wedging && accepted > 1) {
					// Accepted and handshaken, never read: the wedge, kept open until killWedges.
					synchronized (wedged) {
						wedged.add(socket);
					}
					continue;
				}
				try {
					executor.execute(() -> serve(socket));
				} catch (RejectedExecutionException rejected) {
					openConnections.remove(socket);
					closeQuietly(socket);
					return;
				}
			}
		} finally {
			acceptStopped.countDown();
		}
	}

	private void serve(SSLSocket socket) {
		// Responses serialize on one thread per connection, in read order; the read loop never waits on a
		// response, so pipelined requests are all read the moment they arrive.
		ExecutorService responder = Executors.newSingleThreadExecutor();
		try {
			socket.setEnabledProtocols(new String[]{"TLSv1.3"});
			socket.startHandshake();
			PushbackInputStream in = new PushbackInputStream(new BufferedInputStream(socket.getInputStream()));
			BufferedOutputStream out = new BufferedOutputStream(socket.getOutputStream());
			// The latch this connection already held for: an answer given before expectPipeline (a trust prompt's /head.sig) must not spend the next hold.
			AtomicReference<CountDownLatch> held = new AtomicReference<>();
			AtomicInteger answers = new AtomicInteger();
			while (!closed && !socket.isClosed()) {
				Request request;
				try {
					request = parseRequest(readHead(in));
				} catch (EOFException ended) {
					return;
				}
				if (request == null) return;
				readRequests.incrementAndGet();
				requests.add(request.path);
				requestLog.add(request);
				if (!firstAuthorization.isDone()) firstAuthorization.complete(request.authorization);
				if (request.acceptEncoding != null) sawAcceptEncoding.set(true);
				if (request.ifNoneMatch != null) ifNoneMatchLog.add(request.ifNoneMatch);
				CountDownLatch pipeline = expectedPipeline;
				if (pipeline != null) pipeline.countDown();
				// Close-framed answers spend the socket. Write and close on this thread so SSLSocket.close()
				// never races the next-request read; that race drops close_notify on Windows and the client's
				// requeue hangs waiting for EOF.
				boolean closeFramed = handler == null && (request.object() ? closeFramedObjects : closeFramedDocuments);
				if (closeFramed) {
					answer(socket, out, request, pipeline, held, false);
					// A pipelined follow-up may already be in the receive buffer. Closing with unread inbound
					// bytes is a Windows RST, which aborts the close-framed body the client is still reading.
					drainPipelinedRequests(socket, in);
					return;
				}
				// After its last answer this host only reads on, so its close is a FIN and never a reset that eats the answer.
				responder.execute(() -> {
					int answer = answers.incrementAndGet();
					boolean refusesReuse = closesWithoutKeepAlive && request.connection != null
							&& !request.connection.toLowerCase(Locale.ROOT).contains("keep-alive");
					int last = refusesReuse ? 1 : answersPerConnection;
					if (answer <= last) {
						answer(
								socket, out, request, pipeline, held,
								answer == last && (announcesClose || refusesReuse));
					}
					if (answer >= last) endAnswers(socket);
				});
			}
		} catch (Exception ignored) {
			// The client hung up, which ends this connection.
		} finally {
			openConnections.remove(socket);
			responder.shutdownNow();
			closeQuietly(socket);
		}
	}

	/** Consumes a follow-up request that arrived before this close-framed answer, so close() is a FIN rather than a Windows RST. */
	private void drainPipelinedRequests(SSLSocket socket, PushbackInputStream in) {
		int previous = 0;
		try {
			previous = socket.getSoTimeout();
			// A pipelined follow-up is already buffered, so this only bounds an idle connection.
			socket.setSoTimeout(200);
			while (true) {
				Request extra;
				try {
					extra = parseRequest(readHead(in));
				} catch (EOFException | SocketTimeoutException ended) {
					return;
				}
				if (extra == null) return;
				readRequests.incrementAndGet();
				requests.add(extra.path);
				if (extra.acceptEncoding != null) sawAcceptEncoding.set(true);
				if (extra.ifNoneMatch != null) ifNoneMatchLog.add(extra.ifNoneMatch);
			}
		} catch (IOException ignored) {
			// The client hung up, which ends this connection.
		} finally {
			try {
				socket.setSoTimeout(previous);
			} catch (IOException ignored) {
				// Teardown: the socket may already be closed.
			}
		}
	}

	private void answer(
			SSLSocket socket,
			BufferedOutputStream out,
			Request request,
			CountDownLatch pipeline,
			AtomicReference<CountDownLatch> held,
			boolean closing) {
		try {
			if (pipeline != null && held.getAndSet(pipeline) != pipeline) {
				pipeline.await(10, TimeUnit.SECONDS);
				pipelineArrived = pipeline.getCount() == 0;
			}
			if (responseDelayMillis > 0) Thread.sleep(responseDelayMillis);
			if (holdingResponses) responsePermits.acquire();
			if (request.object() && dropNextObjectRequests.getAndUpdate(count -> Math.max(0, count - 1)) > 0) {
				socket.close();
				return;
			}
			// The signed head and the advertisement are unauthenticated on a real host, whatever the secret policy.
			boolean open = request.path.equals("/head.sig") || request.path.equals("/advertise")
					|| request.path.equals("/advertise.sig");
			if (requireAuth && !open && !("Bearer " + bearerSecret).equals(request.authorization)) {
				respond(out, "401 Unauthorized", new byte[0], "Connection: close");
				socket.close();
				return;
			}
			Response response = handler == null ? contract(request) : handler.handle(request);
			if (response == null) response = Response.status("404 Not Found");
			write(out, closing ? response.closing() : response);
		} catch (Exception ignored) {
			// The client hung up, which ends this exchange.
		}
	}

	private static void endAnswers(SSLSocket socket) {
		try {
			if (!socket.isOutputShutdown()) socket.shutdownOutput();
		} catch (IOException ignored) {
			// The client hung up first.
		}
	}

	private static void write(BufferedOutputStream out, Response response) throws IOException {
		if (response.closeFramed()) {
			out.write(
					("HTTP/1.1 " + response.status() + "\r\nConnection: close\r\n\r\n")
							.getBytes(StandardCharsets.UTF_8));
			out.write(response.body());
			out.flush();
			return;
		}
		if (response.chunked()) {
			respondChunked(out, response.status(), response.body(), response.delayMillis(), response.headers());
			return;
		}
		respond(out, response.status(), response.body(), response.headers());
	}

	private Response contract(Request request) throws IOException {
		if (answerEmpty) return Response.ok(new byte[0]);
		String location = redirects.get(request.path());
		if (location != null) return Response.status("302 Found", "Location: " + location);
		String key = routeKey(request.path());
		byte[] content = key == null ? null : store.get(key);
		if (content == null) {
			// A close-framed host ends the connection after every answer, and announces it on a framed one.
			boolean closing = request.object() ? closeFramedObjects : closeFramedDocuments;
			return closing ? Response.status("404 Not Found", "Connection: close") : Response.status("404 Not Found");
		}
		if (request.object() && throttleRemaining.getAndDecrement() > 0) {
			return Response.status("503 Service Unavailable", "Retry-After: " + throttleRetryAfterSeconds.get());
		}
		// The barebones static host class without a Content-Length on documents: the body ends only with the
		// connection, conditionals included.
		if (closeFramedDocuments && !request.object()) return Response.closeFramed(content);
		if (!request.object() && foreignEtags) {
			// The S3 class of host: ETag is an MD5 token, and only a matching token in the validator list earns a
			// 304 - our sha1 is invisible to it, exactly like a real bucket.
			String etag = foreignEtag(content);
			if (request.ifNoneMatch != null
					&& Arrays.stream(request.ifNoneMatch.split(",")).map(String::trim).anyMatch(etag::equals)) {
				return Response.status("304 Not Modified", "ETag: " + etag);
			}
			return Response.ok(content, "ETag: " + etag);
		}
		if (!request.object() && request.ifNoneMatch != null && cooperate
				&& HashUtils.sha1(content).equals(request.ifNoneMatch.replace("\"", ""))) {
			return Response.status("304 Not Modified");
		}
		// The barebones static host class: every object request is answered 200 with the full body, no
		// Content-Range, Range ignored. With chunkedObjects it also answers chunked: the CDN shape.
		if (request.object() && ignoreRanges) {
			if (chunkedObjects) return Response.ok(content).asChunked();
			return Response.ok(content);
		}
		if (request.object() && closeFramedObjects) return Response.closeFramed(content);
		if (gzipStaticHost && request.object() && (gzipDespiteIdentity || request.acceptEncoding() == null
				|| request.acceptEncoding().contains("gzip"))) {
			byte[] coded = gzipCompress(content);
			long[] cut = parseRange(request.range, coded.length);
			if (cut == null) return Response.ok(coded, "Content-Encoding: gzip");
			return Response
					.ok(
							Arrays.copyOfRange(coded, (int) cut[0], (int) cut[1] + 1), "Content-Encoding: gzip",
							"Content-Range: bytes " + cut[0] + "-" + cut[1] + "/" + coded.length)
					.withStatus("206 Partial Content");
		}
		long[] range = parseRange(request.range, content.length);
		if (range != null && range[0] >= content.length) {
			return Response.status("416 Range Not Satisfiable", "Content-Range: bytes */" + content.length);
		}
		if (range != null) {
			ranges.add(range);
			byte[] slice = Arrays.copyOfRange(content, (int) range[0], (int) range[1] + 1);
			String contentRange = "Content-Range: bytes " + (lieAboutResumeStart ? range[0] + 5 : range[0]) + "-"
					+ range[1] + "/" + content.length;
			if (overlongPartials) {
				// A hostile host: the partial carries far more than the slice it claims, declared or chunked.
				byte[] overlong = Arrays.copyOf(slice, slice.length + 64 * 1024);
				return chunkedObjects
						? Response.ok(overlong, contentRange).asChunked().withStatus("206 Partial Content")
						: Response.ok(overlong, contentRange).withStatus("206 Partial Content");
			}
			if (honorTe && request.te() != null && request.te().contains("zstd")) {
				return Response.ok(zstdCompress(slice), contentRange, "Transfer-Encoding: zstd, chunked")
						.asChunked()
						.withStatus("206 Partial Content");
			}
			return Response.ok(slice, contentRange).withStatus("206 Partial Content");
		}
		if (codedWholeObjects && request.object() && request.acceptEncoding() != null
				&& request.acceptEncoding().contains("zstd")) {
			return Response.ok(zstdCompress(content), "Content-Encoding: zstd").asChunked();
		}
		lastResponseZstd.set(false);
		if (compressDocuments && !request.object() && request.acceptEncoding != null
				&& request.acceptEncoding.toLowerCase(Locale.ROOT).contains("zstd")) {
			lastResponseZstd.set(true);
			byte[] compressed = zstdCompress(content);
			if (honorTe && request.te() != null && request.te().contains("zstd")) {
				return Response.ok(compressed, "Transfer-Encoding: zstd, chunked").asChunked();
			}
			return chunkedDocuments ? Response.ok(compressed, "Content-Encoding: zstd").asChunked()
					: Response.ok(compressed, "Content-Encoding: zstd");
		}
		if (gzipDocuments && !request.object() && request.acceptEncoding != null) {
			return Response.ok(gzipCompress(content), "Content-Encoding: gzip")
					.asChunked()
					.delayed(delayFinalChunk ? 1500 : 0);
		}
		if (chunkedObjects && request.object()) return Response.ok(content).asChunked();
		return extraTransferEncoding == null ? Response.ok(content)
				: Response.ok(content, "Transfer-Encoding: " + extraTransferEncoding);
	}

	/** The same body in chunked framing, cut into odd-sized frames so the de-framer sees several; the terminator may be held back past the body's end. */
	private static void respondChunked(
			BufferedOutputStream out,
			String status,
			byte[] body,
			long finalChunkDelayMillis,
			String... headers) throws IOException {
		StringBuilder head = new StringBuilder(128);
		head.append("HTTP/1.1 ").append(status).append("\r\n");
		if (Arrays.stream(headers).noneMatch(header -> header.startsWith("Transfer-Encoding:"))) {
			head.append("Transfer-Encoding: chunked\r\n");
		}
		for (String header : headers) head.append(header).append("\r\n");
		head.append("\r\n");
		out.write(head.toString().getBytes(StandardCharsets.UTF_8));
		for (int offset = 0; offset < body.length; offset += 37) {
			byte[] frame = Arrays.copyOfRange(body, offset, Math.min(offset + 37, body.length));
			out.write((Integer.toHexString(frame.length) + "\r\n").getBytes(StandardCharsets.UTF_8));
			out.write(frame);
			out.write("\r\n".getBytes(StandardCharsets.UTF_8));
		}
		out.flush();
		if (finalChunkDelayMillis > 0) {
			try {
				Thread.sleep(finalChunkDelayMillis);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IOException("Interrupted while holding the final chunk", e);
			}
		}
		out.write("0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
		out.flush();
	}

	private static byte[] zstdCompress(byte[] content) throws IOException {
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		try (ZstdOutputStream zstd = new ZstdOutputStream(buffer)) {
			zstd.write(content);
		}
		return buffer.toByteArray();
	}

	private static byte[] gzipCompress(byte[] content) throws IOException {
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		try (GZIPOutputStream gzip = new GZIPOutputStream(buffer)) {
			gzip.write(content);
		}
		return buffer.toByteArray();
	}

	private static String routeKey(String path) {
		if (path.equals("/head") || path.equals("/journal")) return path.substring(1);
		if (path.startsWith("/objects/")) return path.substring("/objects/".length());
		return path.length() > 1 && path.indexOf('/', 1) < 0 ? path.substring(1) : null;
	}

	/** The real server's single-range subset: bytes=N- and bytes=N-M (end clamped to EOF); null otherwise. A start past EOF is kept so the caller answers 416. */
	static long[] parseRange(String range, int total) {
		if (range == null || !range.startsWith("bytes=")) return null;
		String spec = range.substring("bytes=".length()).trim();
		int dash = spec.indexOf('-');
		if (dash <= 0) return null;
		long start;
		long end;
		try {
			start = Long.parseLong(spec.substring(0, dash).trim());
			end = total - 1L;
			String last = spec.substring(dash + 1).trim();
			if (!last.isEmpty()) end = Math.min(end, Long.parseLong(last));
		} catch (NumberFormatException e) {
			return null;
		}
		if (start < 0) return null;
		if (start >= total) return new long[]{start, start};
		if (end < start) return null;
		return new long[]{start, end};
	}

	static void respond(BufferedOutputStream out, String status, byte[] body, String... headers) throws IOException {
		StringBuilder head = new StringBuilder(128);
		head.append("HTTP/1.1 ").append(status).append("\r\n");
		head.append("Content-Length: ").append(body.length).append("\r\n");
		for (String header : headers) head.append(header).append("\r\n");
		head.append("\r\n");
		out.write(head.toString().getBytes(StandardCharsets.UTF_8));
		out.write(body);
		out.flush();
	}

	/** The S3-style validator minted for one document's bytes: an MD5 token in quotes, never our sha1. */
	static String foreignEtag(byte[] content) {
		try {
			return '"' + HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(content)) + '"';
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static Request parseRequest(String head) {
		String[] lines = head.split("\r\n", -1);
		String[] requestLine = lines[0].split(" ");
		if (requestLine.length != 3 || !requestLine[0].equals("GET")) return null;
		String authorization = null;
		String ifNoneMatch = null;
		String range = null;
		String acceptEncoding = null;
		String te = null;
		String connection = null;
		for (int i = 1; i < lines.length - 1; i++) {
			int colon = lines[i].indexOf(':');
			if (colon <= 0) continue;
			String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
			String value = lines[i].substring(colon + 1).trim();
			if (name.equals("authorization")) {
				authorization = value;
			} else if (name.equals("if-none-match")) {
				ifNoneMatch = value;
			} else if (name.equals("range")) {
				range = value;
			} else if (name.equals("accept-encoding")) {
				acceptEncoding = value;
			} else if (name.equals("te")) {
				te = value;
			} else if (name.equals("connection")) {
				connection = value;
			}
		}
		return new Request(requestLine[1], authorization, ifNoneMatch, range, acceptEncoding, te, connection);
	}

	static String readHead(InputStream in) throws IOException {
		ByteArrayOutputStream head = new ByteArrayOutputStream(512);
		final byte[] terminator = {'\r', '\n', '\r', '\n'};
		int matched = 0;
		while (matched < 4) {
			int read = in.read();
			if (read < 0) throw new EOFException("Connection ended inside a request head");
			head.write(read);
			if (read == terminator[matched]) {
				matched++;
			} else {
				matched = read == terminator[0] ? 1 : 0;
			}
		}
		return head.toString(StandardCharsets.UTF_8);
	}

	private static SSLContext serverContext(KeyPair keyPair, X509Certificate certificate) throws Exception {
		char[] password = "test-password".toCharArray();
		KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
		keyStore.load(null);
		keyStore.setKeyEntry("server", keyPair.getPrivate(), password, new Certificate[]{certificate});
		KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
		keyManagers.init(keyStore, password);
		SSLContext context = SSLContext.getInstance("TLSv1.3");
		context.init(keyManagers.getKeyManagers(), null, new SecureRandom());
		return context;
	}

	private static X509Certificate selfSigned(KeyPair keyPair) throws Exception {
		X500Name subject = new X500Name("CN=AutoModpack TlsPeer");
		var builder = new JcaX509v3CertificateBuilder(
				subject, new BigInteger(64, new SecureRandom()), Date.from(Instant.now().minusSeconds(60)),
				Date.from(Instant.now().plusSeconds(3600)), subject, keyPair.getPublic());
		return new JcaX509CertificateConverter().getCertificate(
				builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.getPrivate())));
	}

	/** A raw client connection to this peer, so the ranged wire method is driven directly. */
	Connection rawConnection(String secret, Runnable onSlotFreed) throws Exception {
		return rawConnection(secret, onSlotFreed, DownloadClient.NET_EXECUTOR);
	}

	Connection rawConnection(String secret, Runnable onSlotFreed, Executor executor) throws Exception {
		String hostHeader = "127.0.0.1:" + port();
		Socket plain = new Socket(InetAddress.getLoopbackAddress(), port());
		plain.setSoTimeout(NetworkTimings.NETWORK_TIMEOUT_MILLIS);
		DataOutputStream out = new DataOutputStream(new BufferedOutputStream(plain.getOutputStream()));
		DataInputStream in = new DataInputStream(new BufferedInputStream(plain.getInputStream()));
		byte[] hostBytes = hostHeader.getBytes(StandardCharsets.UTF_8);
		out.writeInt(NetUtils.MAGIC_AMMH);
		out.writeShort(hostBytes.length);
		out.write(hostBytes);
		out.flush();
		if (in.readInt() != NetUtils.MAGIC_AMOK) throw new IOException("Invalid response from server");
		SSLSocket tls = (SSLSocket) trustAllContext().getSocketFactory().createSocket(plain, "127.0.0.1", port(), true);
		tls.setEnabledProtocols(new String[]{"TLSv1.3"});
		tls.startHandshake();
		tls.setSoTimeout(0);
		return new Connection(
				tls, plain, () -> LaneTrust.BOUND, secret, hostHeader, executor, onSlotFreed, new HostTraits("peer"));
	}

	private static SSLContext trustAllContext() throws Exception {
		SSLContext context = SSLContext.getInstance("TLSv1.3");
		context.init(null, new TrustManager[]{new X509TrustManager() {
			@Override
			public void checkClientTrusted(X509Certificate[] chain, String authType) {}

			@Override
			public void checkServerTrusted(X509Certificate[] chain, String authType) {}

			@Override
			public X509Certificate[] getAcceptedIssuers() {
				return new X509Certificate[0];
			}
		}}, null);
		return context;
	}

	static byte[] assembledBytes(Path directory, long size) throws Exception {
		Path assembled = Files.createTempFile(directory.getParent(), "assembled-", ".bin");
		try {
			PartialResume.assembleHashing(directory, assembled, size);
			return Files.readAllBytes(assembled);
		} finally {
			Files.deleteIfExists(assembled);
		}
	}

	static Throwable rootCause(CompletableFuture<?> future) {
		try {
			future.get(AWAIT_SECONDS, TimeUnit.SECONDS);
		} catch (ExecutionException e) {
			return rootCause((Throwable) e);
		} catch (Exception e) {
			return rootCause((Throwable) e);
		}
		throw new AssertionError("The future was expected to fail");
	}

	static Throwable rootCause(Throwable thrown) {
		Throwable cause = thrown;
		while (cause.getCause() != null) cause = cause.getCause();
		return cause;
	}

	static List<String> storeObjects(TlsPeer peer, int count) {
		List<String> hashes = new ArrayList<>();
		byte[] seed = new byte[16];
		SecureRandom random = new SecureRandom();
		for (int i = 0; i < count; i++) {
			random.nextBytes(seed);
			byte[] object = ("stored-object-" + new BigInteger(1, seed).toString(16)).getBytes(StandardCharsets.UTF_8);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			hashes.add(sha1);
		}
		return hashes;
	}

	static void downloadDocument(DownloadClient client, String key, Path destination) throws Exception {
		client.downloadDocument(key.getBytes(StandardCharsets.UTF_8), destination, null, (IntConsumer) null)
				.get(AWAIT_SECONDS, TimeUnit.SECONDS);
	}

	private static void closeQuietly(Socket socket) {
		try {
			socket.close();
		} catch (IOException ignored) {
			// Closing quietly is this method's contract.
		}
	}

	@Override
	public void close() throws Exception {
		closed = true;
		server.close();
		responsePermits.release(NetUtils.PIPELINE_MAX_REQUESTS);
		Socket pendingHandshake = handshaking;
		if (pendingHandshake != null) closeQuietly(pendingHandshake);
		sweepOpenSockets();
		executor.shutdownNow();
		try {
			if (!acceptStopped.await(AWAIT_SECONDS, TimeUnit.SECONDS)) {
				throw new IllegalStateException("TlsPeer accept loop did not stop after close");
			}
		} finally {
			pendingHandshake = handshaking;
			if (pendingHandshake != null) closeQuietly(pendingHandshake);
			sweepOpenSockets();
		}
	}

	private void sweepOpenSockets() {
		for (SSLSocket socket : openConnections) closeQuietly(socket);
		synchronized (wedged) {
			for (SSLSocket socket : wedged) closeQuietly(socket);
			wedged.clear();
		}
	}
}
