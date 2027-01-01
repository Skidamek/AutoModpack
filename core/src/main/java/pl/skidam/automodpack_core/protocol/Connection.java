package pl.skidam.automodpack_core.protocol;

import static pl.skidam.automodpack_core.protocol.NetUtils.PIPELINE_MAX_REQUESTS;
import static pl.skidam.automodpack_core.protocol.NetUtils.PIPELINE_WINDOW_BYTES;
import static pl.skidam.automodpack_core.protocol.NetUtils.READ_BUFFER_BYTES;
import static pl.skidam.automodpack_core.protocol.NetUtils.WIRE_CHUNK_BYTES;
import static pl.skidam.automodpack_core.protocol.NetUtils.closeQuietly;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

import javax.net.ssl.SSLSocket;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.net.EndpointPaths;
import pl.skidam.automodpack_core.protocol.PackTransport.DocumentConditional;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * One pooled HTTP/1.1 lane: a bounded unsettled-byte window, one writer and one in-order reader. A lane ends once, and
 * its end is the fault of at most the one request being answered: whatever is pipelined behind an answer is handed back
 * {@link UnansweredException unanswered}. Only a lane that never answered, ran into our own timeout or was closed by us
 * fails everything on it, so each hand-back follows a real answer and a dead host still runs out of attempts.
 */
class Connection implements AutoCloseable {
	private static final Logger LOGGER = LogManager.getLogger(Connection.class);

	private static final byte[] CRLF = {'\r', '\n'};
	// RFC 9110 §10.1.4: every request offers TE, because a transfer coding is undone by the next hop and so compresses
	// ranges too. TE is a connection option the sender must name in Connection. keep-alive is HTTP/1.1's default, but
	// GitHub's front reads a Connection header without it as close.
	private static final String TE_OFFER = "TE: " + WireCodec.offeredEncodings() + "\r\nConnection: keep-alive, TE\r\n";
	// A whole body may also be coded in content, which is all a static host or a front that drops TE can do.
	private static final String WHOLE_OFFER = TE_OFFER + "Accept-Encoding: " + WireCodec.acceptEncoding(false) + "\r\n";
	private static final String RANGE_OFFER = TE_OFFER + "Accept-Encoding: " + WireCodec.acceptEncoding(true) + "\r\n";
	// Our own server never redirects; the cap exists for foreign static hosts, so only a misconfigured redirect loop touches it.
	private static final int MAX_REDIRECTS = 3;
	// Response header lines are tiny; a line past this or a block of this many lines is a hostile or broken peer.
	private static final int MAX_HEADER_LINES = 128;
	/** One response head; the body hash decides document changes, the etag is cached, and Retry-After drives throttled retries. */
	private record ResponseHead(
			int status,
			Long contentLength,
			String contentRange,
			String contentEncoding,
			String location,
			String etag,
			long retryAfterMillis,
			boolean connectionClose,
			boolean chunked,
			WireCodec transferCoding) {
		/** The same framing with its body left coded, for a reader that only has to get past it. */
		ResponseHead undecoded() {
			return new ResponseHead(
					status, contentLength, contentRange, null, location, etag, retryAfterMillis, connectionClose,
					chunked, null);
		}
	}

	private final SSLSocket socket;
	private final Socket transport;
	private final Executor executor;
	private final BufferedInputStream in;
	private final BufferedOutputStream out;
	private final HostTraits host;
	/** The authority every request of this lane names, without the default port. */
	private final String hostHeader;
	/** Normalized base path prefix for objects and documents ("" or "/..."). */
	private final String basePath;
	/** Normalized optional documents subfolder under basePath ("" or "/..."). */
	private final String documentsPath;
	private final byte[] requestLineSuffix;
	// The download secret's header, written only while the lane reads BOUND; null when the session carries no secret.
	private final byte[] authorization;
	private final Supplier<LaneTrust> laneTrust;
	private final Runnable onSlotFreed;
	// Guards the queues so order matches socket order; never held across a read or write, so a stopped peer parks only the writer.
	private final Object gate = new Object();
	private final ArrayDeque<Pending<?>> pending = new ArrayDeque<>();
	// Heads booked but not yet on the wire, FIFO in pending order; drained by the lane's one writer outside every lock.
	private final ArrayDeque<Pending<?>> writeQueue = new ArrayDeque<>();
	private long unsettledBytes;
	private boolean readerRunning;
	private boolean writerRunning;
	private volatile boolean unhealthy;
	// The last answer of this lane is being read: no new request may join, but the lane is not dead until the body ends, so the pool must not reap it mid-read.
	private volatile boolean retiring;
	/** Settled answers; only the reader touches it. */
	private int answers;
	/** The answer being read is this lane's last; only the reader touches it. */
	private boolean lastAnswer;
	private final String traceId = Integer.toHexString(System.identityHashCode(this));

	String traceId() {
		return traceId;
	}

	Connection(SSLSocket socket, Socket transport, Supplier<LaneTrust> laneTrust, String secret, String hostHeader,
			Executor executor, Runnable onSlotFreed, HostTraits host) throws IOException {
		this(socket, transport, laneTrust, secret, hostHeader, "", "", executor, onSlotFreed, host);
	}

	Connection(SSLSocket socket, Socket transport, Supplier<LaneTrust> laneTrust, String secret, String hostHeader,
			String basePath, String documentsPath, Executor executor, Runnable onSlotFreed, HostTraits host)
			throws IOException {
		if (socket == null || socket.isClosed()) throw new IOException("Server connection is closed");
		if (transport != null && transport.isClosed()) throw new IOException("Server connection is closed");
		this.socket = socket;
		this.transport = transport;
		this.executor = executor;
		this.in = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
		this.out = new BufferedOutputStream(socket.getOutputStream(), 32 * 1024);
		this.onSlotFreed = onSlotFreed;
		this.host = host;
		this.laneTrust = laneTrust;
		this.basePath = EndpointPaths.normalize(basePath);
		this.documentsPath = EndpointPaths.normalize(documentsPath);
		this.authorization = secret == null ? null
				: ("Authorization: Bearer " + secret + "\r\n").getBytes(StandardCharsets.UTF_8);
		this.hostHeader = NetUtils.httpsAuthority(hostHeader);
		this.requestLineSuffix = (" HTTP/1.1\r\nHost: " + this.hostHeader + "\r\nUser-Agent: " + NetUtils.userAgent()
				+ "\r\n").getBytes(StandardCharsets.UTF_8);
	}

	/** The SHA-256 fingerprint of the leaf this lane's TLS peer presented. */
	String peerLeaf() throws IOException {
		try {
			return NetUtils.getFingerprint(peerLeaf(socket));
		} catch (CertificateEncodingException e) {
			throw new IOException("Cannot fingerprint the server certificate", e);
		}
	}

	static X509Certificate peerLeaf(SSLSocket socket) throws IOException {
		Certificate[] peers = socket.getSession().getPeerCertificates();
		if (peers.length == 0 || !(peers[0] instanceof X509Certificate leaf)) {
			throw new IOException("The server presented no X.509 certificate");
		}
		return leaf;
	}

	/** Single-request control windows may tighten or restore the lane's read timeout. */
	void setReadTimeoutMillis(int timeoutMillis) throws IOException {
		socket.setSoTimeout(timeoutMillis);
	}

	/** This lane's binding right now: a leaf the session binds later turns every lane on it BOUND. */
	LaneTrust trust() {
		return laneTrust.get();
	}

	/** False once the pool may reap this lane: a closed socket still has a reader that owes its requests their verdict. */
	boolean isActive() {
		if (unhealthy) return false;
		synchronized (gate) {
			return readerRunning || !socket.isClosed() && (transport == null || !transport.isClosed());
		}
	}

	boolean hasRoom(long debit) {
		synchronized (gate) {
			return !unhealthy && !retiring && unsettledBytes + debit <= PIPELINE_WINDOW_BYTES
					&& pending.size() < (host.answersOncePerLane() ? 1 : PIPELINE_MAX_REQUESTS);
		}
	}

	long unsettledBytes() {
		synchronized (gate) {
			return unsettledBytes;
		}
	}

	public CompletableFuture<Path> sendDownloadFile(byte[] fileHash, ObjectTake take) {
		return submit(
				new Pending<>(
						EndpointPaths.objectRequestPath(basePath, new String(fileHash, StandardCharsets.UTF_8)),
						take.destination(), take.chunks(), take.debit(), () -> objectHeaders(take),
						(request, head) -> deliverObject(request, take, head)));
	}

	/** One object take: the wanted bytes (negative end means EOF), where they go, limits, size and debit. A slice lands at its own offset. */
	record ObjectTake(
			Path destination,
			IntConsumer chunks,
			long offset,
			long endInclusive,
			OutputStream tap,
			long limitBytes,
			long expectedSize,
			long debit) {
		static ObjectTake rangedSlice(
				Path destination,
				IntConsumer chunks,
				long offset,
				long endInclusive,
				long expectedSize) {
			return new ObjectTake(
					destination, chunks, offset, endInclusive, null, -1L, expectedSize, debit(offset, endInclusive));
		}

		static ObjectTake openEnded(OutputStream tap, IntConsumer chunks, long offset, long expectedSize) {
			return new ObjectTake(null, chunks, offset, -1L, tap, -1L, expectedSize, WIRE_CHUNK_BYTES);
		}

		static ObjectTake wholeObject(Path destination, OutputStream tap, long limitBytes) {
			return new ObjectTake(destination, null, 0L, -1L, tap, limitBytes, -1L, WIRE_CHUNK_BYTES);
		}

		/** The last wanted byte, or -1 while the object's size is unknown. */
		long lastByte() {
			return endInclusive >= 0 || expectedSize < 0 ? endInclusive : expectedSize - 1;
		}

		/** Only a part of the object needs a Range; a whole one is a plain GET, which every host can answer compressed. */
		boolean ranged() {
			return offset > 0 || endInclusive >= 0 && endInclusive != expectedSize - 1;
		}

		/** A bounded slice charges its exact bytes; an open-ended take one chunk flat. */
		static long debit(long offset, long endInclusive) {
			return endInclusive >= 0 ? endInclusive - offset + 1 : WIRE_CHUNK_BYTES;
		}
	}

	/** A document request; a matching conditional answers 304, and a 200's body hash is the ground truth. */
	public CompletableFuture<DocumentFetch> sendDownloadDocument(
			byte[] key,
			Path destination,
			DocumentConditional conditional,
			IntConsumer chunkCallback,
			OutputStream tap) {
		return submit(
				new Pending<>(
						EndpointPaths
								.documentRequestPath(basePath, documentsPath, new String(key, StandardCharsets.UTF_8)),
						destination, chunkCallback, WIRE_CHUNK_BYTES, () -> documentHeaders(conditional),
						(request, head) -> deliverDocument(request, conditional, tap, head)));
	}

	/** Registers one request and queues its head for the writer; the pool only hands out room, so an over-submit is a tripwire, not a flow-control path. */
	private <T> CompletableFuture<T> submit(Pending<T> request) {
		boolean startWriter = false;
		boolean startReader = false;
		IOException rejection = null;
		synchronized (gate) {
			if (unhealthy || retiring) {
				// The lane ended between the pool's choice and this submit.
				rejection = new UnansweredException("The lane ended before the request was sent", null);
			} else if (unsettledBytes + request.debit > PIPELINE_WINDOW_BYTES) {
				rejection = new IOException(
						"Connection pipeline window exceeded its " + PIPELINE_WINDOW_BYTES + " byte budget");
			} else if (pending.size() >= PIPELINE_MAX_REQUESTS) {
				rejection = new IOException(
						"Connection pipeline exceeded its " + PIPELINE_MAX_REQUESTS + " request bound");
			} else {
				pending.addLast(request);
				writeQueue.addLast(request);
				unsettledBytes += request.debit;
				startWriter = !writerRunning;
				if (startWriter) writerRunning = true;
				startReader = !readerRunning;
				if (startReader) readerRunning = true;
			}
		}
		if (rejection != null) {
			request.future.completeExceptionally(rejection);
			return request.future;
		}
		// Both loops start outside the gate: a rejected execute fails every pending request, and completing a future
		// inline runs caller callbacks that may re-enter submit or the pool's slot callback.
		if (startWriter) {
			Throwable rejected = launchWriter();
			if (rejected != null) {
				// A head nobody writes is never answered, so the reader must not be handed this pipeline either.
				if (startReader) {
					synchronized (gate) {
						readerRunning = false;
					}
				}
				failPending(rejected);
				return request.future;
			}
		}
		if (startReader) {
			try {
				executor.execute(this::readLoop);
			} catch (RuntimeException | Error rejected) {
				synchronized (gate) {
					readerRunning = false;
				}
				failPending(rejected);
			}
		}
		return request.future;
	}

	/** Starts the one writer; null on success, the refusal otherwise, with the writer flag put back so a retry can start it. */
	private Throwable launchWriter() {
		try {
			executor.execute(this::writeLoop);
			return null;
		} catch (RuntimeException | Error rejected) {
			synchronized (gate) {
				writerRunning = false;
			}
			return rejected;
		}
	}

	private void writeLoop() {
		while (true) {
			Pending<?> request;
			boolean flushAfter;
			synchronized (gate) {
				request = writeQueue.pollFirst();
				if (request == null) {
					writerRunning = false;
					return;
				}
				flushAfter = writeQueue.isEmpty();
			}
			try {
				writeRequest(request, flushAfter);
			} catch (IOException ended) {
				// The peer stopped reading. The reader, which knows what was answered, finds the same end and judges it.
				retiring = true;
				synchronized (gate) {
					writerRunning = false;
				}
				closeQuietly(socket);
				return;
			} catch (Throwable failure) {
				synchronized (gate) {
					writerRunning = false;
				}
				if (!unhealthy) failPending(failure);
				return;
			}
		}
	}

	private void writeRequest(Pending<?> request, boolean flush) throws IOException {
		String extraHeaders = request.headers();
		out.write(("GET " + request.path).getBytes(StandardCharsets.UTF_8));
		out.write(requestLineSuffix);
		if (authorization != null) {
			// Decided per request head: only a BOUND lane's request may carry the secret.
			boolean bound = laneTrust.get() == LaneTrust.BOUND;
			request.secretWithheld = !bound;
			if (bound) out.write(authorization);
		}
		if (extraHeaders != null) out.write(extraHeaders.getBytes(StandardCharsets.UTF_8));
		out.write(CRLF);
		if (flush) out.flush();
	}

	private void readLoop() {
		while (true) {
			Pending<?> request;
			synchronized (gate) {
				// The head stays queued while its response is read: its debit is held until the response settles, so the window never undercounts.
				request = pending.peekFirst();
				if (request == null) {
					readerRunning = false;
					return;
				}
			}
			boolean settled;
			try {
				settled = respond(request);
			} catch (Throwable failure) {
				int waiting;
				synchronized (gate) {
					waiting = pending.size();
				}
				LOGGER.debug(
						"The modpack wire lane died: conn={} pending={} request={} failure={}", traceId, waiting,
						request.originPath, failure.toString());
				// Dead before any failure is announced, so an inline re-issue lands on a fresh lane.
				laneEnded(request, failure);
				return;
			}
			if (settled) {
				synchronized (gate) {
					Pending<?> completed = pending.pollFirst();
					if (completed == null) return;
					unsettledBytes -= completed.debit;
				}
				host.laneAnswered(++answers);
				// Only now, so the pool never reaps the lane under an answer it has not handed over yet.
				if (lastAnswer) unhealthy = true;
				// The debit releases before the pool callback, so the waiter it admits sees the freed room in this same stack.
				try {
					onSlotFreed.run();
				} catch (Throwable failure) {
					// A dead pool callback would strand the pipeline, so fail the lane loudly instead.
					failPending(new IOException("Slot-free callback failed", failure));
					return;
				}
			}
		}
	}

	private boolean respond(Pending<?> request) throws IOException {
		ResponseHead head = parseResponseHead();
		request.responding = true;
		if (head.connectionClose()) {
			if (answers == 0 && head.status() < 400) host.laneAnsweredOnce();
			releaseUnanswered(request);
		}
		if (isRedirect(head)) {
			discardBody(head);
			if (head.connectionClose()) {
				// The re-issued GET would land on a socket the response just spent.
				throw new IOException("Redirect ended the connection for " + request.originPath);
			}
			if (request.redirects >= MAX_REDIRECTS) {
				throw new IOException("More than " + MAX_REDIRECTS + " redirects for " + request.originPath);
			}
			request.redirects++;
			reissue(request, redirectTarget(request.path, head));
			return false;
		}
		request.deliver(head);
		return true;
	}

	/** A redirect re-issues at the queue's back, so responses keep arriving in queue order and the reader stays aligned. */
	private void reissue(Pending<?> request, String target) throws IOException {
		boolean startWriter;
		synchronized (gate) {
			pending.pollFirst();
			request.path = target;
			pending.addLast(request);
			writeQueue.addLast(request);
			startWriter = !writerRunning;
			if (startWriter) writerRunning = true;
		}
		Throwable rejected = startWriter ? launchWriter() : null;
		// The reader's own failure path fails this request and every sibling, outside the gate.
		if (rejected != null) throw new IOException("Could not start the connection writer for a redirect", rejected);
	}

	/** Alignment is lost past a failed response: every pending request fails, and the download manager retries the idempotent GETs. */
	private void failPending(Throwable cause) {
		failLane(null, cause, cause);
	}

	/** The head being read is the lane's last (RFC 9112 §9.6), so what waits behind it goes back to the pool before the body is read. */
	private void releaseUnanswered(Pending<?> last) {
		List<Pending<?>> unanswered;
		synchronized (gate) {
			retiring = true;
			lastAnswer = true;
			unanswered = new ArrayList<>(pending);
			unanswered.remove(last);
			pending.removeAll(unanswered);
			writeQueue.clear();
			unsettledBytes = last.debit;
		}
		IOException verdict = new UnansweredException("The host ended the lane after an earlier answer", null);
		for (Pending<?> request : unanswered) request.future.completeExceptionally(verdict);
	}

	/**
	 * The reader's verdict on a lane that broke at {@code head}. A request whose response began keeps its own failure,
	 * and the siblings never inherit it: a stale-range or unusable-range verdict must not delete their unrelated partials.
	 */
	private void laneEnded(Pending<?> head, Throwable cause) {
		boolean handBack = answers > 0 && cause instanceof IOException && !(cause instanceof SocketTimeoutException);
		if (handBack && answers == 1 && !head.responding) host.laneAnsweredOnce();
		IOException siblings = handBack ? new UnansweredException("The lane ended after an earlier answer", cause)
				: new IOException("Lane lost while sibling request failed", cause);
		failLane(head, handBack && !head.responding ? siblings : cause, siblings);
	}

	private void failLane(Pending<?> culprit, Throwable verdict, Throwable siblingVerdict) {
		unhealthy = true;
		List<Pending<?>> siblings;
		synchronized (gate) {
			// The books zero before failures are announced, so an inline re-issue sees an empty window.
			if (culprit != null) pending.remove(culprit);
			siblings = new ArrayList<>(pending);
			pending.clear();
			writeQueue.clear();
			unsettledBytes = 0;
		}
		closeQuietly(socket);
		if (culprit != null) culprit.future.completeExceptionally(verdict);
		for (Pending<?> request : siblings) request.future.completeExceptionally(siblingVerdict);
		onSlotFreed.run();
	}

	@FunctionalInterface
	private interface Deliver<T> {
		void deliver(Pending<T> request, ResponseHead head) throws IOException;
	}

	private final class Pending<T> {
		final CompletableFuture<T> future = new CompletableFuture<>();
		final String originPath;
		final Path destination;
		final IntConsumer chunks;
		final long debit;
		private final Supplier<String> headers;
		private final Deliver<T> deliver;
		String path;
		int redirects;
		/** The reader has this request's response head. */
		boolean responding;
		// Set by the writer: this head went out without the session's secret because the lane was UNBOUND.
		volatile boolean secretWithheld;

		Pending(String path, Path destination, IntConsumer chunks, long debit, Supplier<String> headers,
				Deliver<T> deliver) {
			this.path = path;
			this.originPath = path;
			this.destination = destination;
			this.chunks = chunks;
			this.debit = debit;
			this.headers = headers;
			this.deliver = deliver;
		}

		String headers() {
			return headers.get();
		}

		void deliver(ResponseHead head) throws IOException {
			deliver.deliver(this, head);
		}
	}

	private static String objectHeaders(ObjectTake take) {
		if (!take.ranged()) return WHOLE_OFFER;
		String end = take.endInclusive() >= 0 ? Long.toString(take.endInclusive()) : "";
		return "Range: bytes=" + take.offset() + "-" + end + "\r\n" + RANGE_OFFER;
	}

	/** Settles one request with a verdict that leaves the lane aligned: its body is drained and the next head can follow. */
	private void refuse(Pending<?> request, ResponseHead head, IOException verdict) throws IOException {
		discardBody(head);
		request.future.completeExceptionally(verdict);
	}

	private void deliverObject(Pending<Path> request, ObjectTake take, ResponseHead head) throws IOException {
		String what = request.originPath;
		Long declared = head.contentLength();
		boolean partial = head.status() == 206;
		if (take.limitBytes() >= 0 && declared != null && declared > take.limitBytes()) {
			refuse(request, head, pastLimit(take, what));
			return;
		}
		if (head.status() != 200 && !partial) {
			refuse(request, head, statusFailure(request, head, take.ranged()));
			return;
		}
		if (partial) {
			// A chunked body has no length by design; any other 206 must declare one.
			if (declared == null && !head.chunked()) throw new IOException("HTTP 206 without Content-Length");
			try {
				ContentRange.requirePartial(
						head.contentRange(), head.contentEncoding(), head.chunked() ? null : declared, take.offset(),
						take.lastByte(), take.expectedSize(), what);
			} catch (ObjectSizeMismatchException | RangeUnusableException verdict) {
				if (verdict instanceof RangeUnusableException) host.rangeWasUnusable();
				refuse(request, head, verdict);
				return;
			}
		} else if (take.ranged()) {
			// The body is the whole object, so ending the lane is cheaper than reading past it.
			host.rangeWasUnusable();
			throw RangeUnusableException.ignored(what);
		} else if (wrongLength(take, head)) {
			refuse(request, head, new ObjectSizeMismatchException(declared, take.expectedSize(), what));
			return;
		}
		observeCoding(head);
		long bound = take.limitBytes() < 0 && take.lastByte() >= 0 ? take.lastByte() - take.offset() + 1 : -1;
		if (consumeBody(
				head, request.destination, take.offset(), request.chunks, null, take.tap(), false, take.limitBytes(),
				bound, "object answer")) {
			request.future.completeExceptionally(pastLimit(take, what));
		} else {
			request.future.complete(request.destination);
		}
	}

	/** A declared length counts wire bytes, so it judges the object's size only when the body is not coded. */
	private static boolean wrongLength(ObjectTake take, ResponseHead head) {
		boolean identity = WireCodec.isIdentity(head.contentEncoding()) && head.transferCoding() == null;
		return identity && take.expectedSize() >= 0 && head.contentLength() != null
				&& head.contentLength() != take.expectedSize();
	}

	private static IOException pastLimit(ObjectTake take, String what) {
		return new IOException("Object exceeds the " + take.limitBytes() + " byte limit for " + what);
	}

	/** One usable answer; an empty body is never coded and proves nothing. */
	private void observeCoding(ResponseHead head) throws IOException {
		if (head.contentLength() != null && head.contentLength() == 0) return;
		host.answered(head.transferCoding() != null, WireCodec.responseCoding(head.contentEncoding()) != null);
	}

	private static String documentHeaders(DocumentConditional conditional) {
		String ifNoneMatch = conditional == null ? null : conditional.ifNoneMatchValue();
		return ifNoneMatch == null ? WHOLE_OFFER : "If-None-Match: " + ifNoneMatch + "\r\n" + WHOLE_OFFER;
	}

	private void deliverDocument(
			Pending<DocumentFetch> request,
			DocumentConditional conditional,
			OutputStream tap,
			ResponseHead head) throws IOException {
		String sha1Hex = conditional == null ? null : conditional.sha1Hex();
		if (head.status() == 304) {
			if (conditional == null || conditional.ifNoneMatchValue() == null) {
				throw new IOException("HTTP 304 without a sent If-None-Match");
			}
			request.future.complete(new DocumentFetch(null, true, null));
			return;
		}
		if (head.status() == 200) {
			observeCoding(head);
			MessageDigest hash = sha1Hex == null ? null : HashUtils.newSha1Digest();
			// Receipt: a 300-mod, 1500-config pack's head is 904_125 bytes and journal 216_050 bytes, far below the
			// pool's 8 MiB decoded-body tripwire; an undecoded document has no caller-owned bound.
			consumeBody(
					head, request.destination, 0, request.chunks, hash, tap, true, -1L, HttpClientPool.MAX_BODY_BYTES,
					"document limit");
			boolean unchanged = hash != null && HexFormat.of().formatHex(hash.digest()).equals(sha1Hex);
			request.future.complete(new DocumentFetch(request.destination, unchanged, head.etag()));
			return;
		}
		refuse(request, head, statusFailure(request, head, false));
	}

	/** The status verdict; a 401 to a head the writer sent without the withheld secret names why instead of reading as a refused secret. */
	private static HttpStatusException statusFailure(Pending<?> request, ResponseHead head, boolean rangeSent) {
		if (head.status() == 401 && request.secretWithheld) return HttpStatusException.secretWithheld();
		return HttpStatusException.of(head.status(), rangeSent, head.retryAfterMillis());
	}

	private static boolean isRedirect(ResponseHead head) {
		return switch (head.status()) {
			case 301, 302, 303, 307, 308 -> true;
			default -> false;
		};
	}

	/** The re-issued GET path: the Location resolved against the current request, which must stay on this lane's one TLS peer. */
	private String redirectTarget(String requestPath, ResponseHead head) throws IOException {
		if (head.location() == null || head.location().isBlank()) {
			throw new IOException("Redirect without a Location header");
		}
		URI resolved = URI.create("https://" + hostHeader + requestPath).resolve(URI.create(head.location()));
		if (!"https".equalsIgnoreCase(resolved.getScheme()) || resolved.getRawAuthority() == null
				|| !NetUtils.httpsAuthority(resolved.getRawAuthority()).equalsIgnoreCase(hostHeader)) {
			throw new IOException(
					"Cross-host redirect to " + resolved.getScheme() + "://" + resolved.getRawAuthority()
							+ " is unsupported on a pinned connection: " + head.location());
		}
		// The raw path and query ride through untouched: a presigned CDN URL carries its signature and expiry there, and
		// getPath would decode %20 into a space (and then this request would be refused as malformed).
		String path = resolved.getRawPath();
		if (path == null || path.isEmpty()) {
			throw new IOException("Redirect Location without a path: " + head.location());
		}
		String query = resolved.getRawQuery();
		String target = query == null ? path : path + "?" + query;
		// A resolved URI never carries a raw CR, LF, or space, and a percent-encoded CR or LF is refused too so a
		// decoding proxy can never be handed an injected header line. An encoded space is a legal path character.
		String decoded = resolved.getPath();
		boolean injected = target.indexOf('\r') >= 0 || target.indexOf('\n') >= 0 || target.indexOf(' ') >= 0;
		if (!injected && decoded != null) injected = decoded.indexOf('\r') >= 0 || decoded.indexOf('\n') >= 0;
		if (injected) throw new IOException("Redirect Location carries a CR, LF, or space: " + head.location());
		return target;
	}

	private ResponseHead parseResponseHead() throws IOException {
		HttpHead head = HttpHead.read(in);
		String connection = head.listValue("connection");
		long retryAfterMillis = NetworkTimings.parseRetryAfterMillis(head.headerValue("retry-after"));
		boolean http10 = head.http10();
		Framing framing = framing(head.listValue("transfer-encoding"), http10);
		// RFC 9112 §6.3: a Transfer-Encoding overrides any Content-Length.
		String lengths = framing.chunked() ? null : head.listValue("content-length");
		// §6.3: a body framed by neither ends with the connection, which makes it the last answer like an announced close.
		boolean bodiless = head.status() == 204 || head.status() == 304;
		boolean closeDelimited = !framing.chunked() && lengths == null && !bodiless;
		return new ResponseHead(
				head.status(), lengths == null ? null : parseContentLength(lengths), head.headerValue("content-range"),
				head.listValue("content-encoding"), head.headerValue("location"), head.headerValue("etag"),
				retryAfterMillis, http10 || closeDelimited || hasConnectionToken(connection, "close"),
				framing.chunked(), framing.coding());
	}

	/** True only when the exact comma-separated token is present; a substring match would read a proxy's own "close"-containing tokens as a close. */
	private static boolean hasConnectionToken(String value, String wanted) {
		if (value == null) return false;
		for (String token : value.split(",")) {
			if (token.trim().toLowerCase(Locale.ROOT).equals(wanted)) return true;
		}
		return false;
	}

	/** How a Transfer-Encoding frames a body: chunked or not, and the one coding applied under the chunks, or null. */
	private record Framing(boolean chunked, WireCodec coding) {}

	/**
	 * Only identity tokens (or no header) frame nothing; chunked must come last, and chunked on a 1.0 response is
	 * invalid. One offered coding may precede the final chunked (RFC 9112 §6.1); any other token or chain is a broken
	 * or hostile peer.
	 */
	private static Framing framing(String transferEncoding, boolean http10) throws IOException {
		if (transferEncoding == null) return new Framing(false, null);
		boolean chunked = false;
		WireCodec coding = null;
		for (String token : transferEncoding.split(",")) {
			String name = token.trim().toLowerCase(Locale.ROOT);
			if (name.isEmpty() || name.equals("identity")) continue;
			WireCodec named = WireCodec.named(name);
			if (chunked || (named == null && !name.equals("chunked")) || (named != null && coding != null)) {
				throw new IOException("Unsupported Transfer-Encoding: " + transferEncoding);
			}
			if (named == null) {
				chunked = true;
			} else {
				coding = named;
			}
		}
		if (coding != null && !chunked) throw new IOException("Unsupported Transfer-Encoding: " + transferEncoding);
		if (chunked && http10) throw new IOException("HTTP/1.0 response with chunked framing");
		return new Framing(chunked, coding);
	}

	/** Digits, or the same digits repeated by a hop that merged duplicates; differing ones leave the framing unknown. */
	private static long parseContentLength(String value) throws IOException {
		String[] lengths = value.split(",", -1);
		String first = lengths[0].trim();
		try {
			for (String length : lengths) {
				if (!length.trim().equals(first)) throw new NumberFormatException();
			}
			return unsigned(first, 10);
		} catch (NumberFormatException e) {
			throw new IOException("Unparseable Content-Length: " + value);
		}
	}

	/** A number on the wire is digits alone, where the JDK parsers also take a sign. */
	private static long unsigned(String digits, int radix) {
		if (digits.startsWith("+") || digits.startsWith("-")) throw new NumberFormatException();
		return Long.parseLong(digits, radix);
	}

	/**
	 * Writes the framed body; a decoder may stop early and the drain consumes the rest, so the next head starts exactly
	 * behind it. Truncate is only safe for a single writer: an object partial shares positioned writers across pipelined
	 * requests, so truncating it would wipe bytes another writer settled. The return value says whether the limit was the
	 * verdict.
	 */
	private boolean consumeBody(
			ResponseHead head,
			Path destination,
			long writeOffset,
			IntConsumer chunkCallback,
			MessageDigest hash,
			OutputStream tap,
			boolean truncate,
			long limitBytes,
			long failPastBytes,
			String failPastWhat) throws IOException {
		if (head.status() == 204 || head.status() == 304) return false;
		InputStream framed;
		if (head.chunked()) {
			framed = new ChunkedBody();
		} else if (head.contentLength() != null) {
			framed = new BoundedBody(head.contentLength());
		} else {
			// A close-delimited non-200 has no framing to trust: nothing of it is read.
			if (head.status() != 200) return false;
			framed = in;
		}
		WireCodec codec = WireCodec.responseCoding(head.contentEncoding());
		if (head.transferCoding() != null) {
			if (codec != null) throw new IOException("A body coded both in transfer and in content");
			codec = head.transferCoding();
		}
		InputStream decoded = null;
		try {
			InputStream source = framed;
			boolean emptyFramed = !head.chunked() && head.contentLength() != null && head.contentLength() == 0;
			if (codec != null && !emptyFramed) {
				decoded = codec.unwrap(framed);
				source = decoded;
			}
			LimitedBody limited = limitBytes >= 0 ? new LimitedBody(source, limitBytes, false, null) : null;
			if (limited != null) {
				source = limited;
			} else if (failPastBytes >= 0) {
				source = new LimitedBody(source, failPastBytes, true, failPastWhat);
			}
			transfer(source, destination, writeOffset, chunkCallback, hash, head.contentLength(), tap, truncate);
			if (framed instanceof ChunkedBody chunked) chunked.drainToFrameEnd();
			if (framed instanceof BoundedBody bounded && bounded.remaining() > 0) {
				if (limited != null && limited.exceeded()) {
					// The limit is already the verdict; consume the rest so the next head starts aligned on a live lane.
					bounded.drainToEnd();
				} else {
					throw new IOException("Response body ended before the promised Content-Length");
				}
			}
			return limited != null && limited.exceeded();
		} finally {
			// Closing the decoded stream returns pooled zstd decoders and frees gzip inflaters; the framed stream's close is a no-op.
			if (decoded != null) closeQuietly(decoded);
		}
	}

	private void transfer(
			InputStream source,
			Path destination,
			long writeOffset,
			IntConsumer chunkCallback,
			MessageDigest hash,
			Long compressedLength,
			OutputStream tap,
			boolean truncate) throws IOException {
		byte[] buffer = NetUtils.READ_BUFFERS.get();
		int bufferLength = READ_BUFFER_BYTES;
		// A declared length only sizes the read; zero (or a compressed length) must never shrink it to a zero-length read.
		if (compressedLength != null && compressedLength > 0 && compressedLength < bufferLength) {
			bufferLength = compressedLength.intValue();
		}
		try (OutputStream fos = openDestination(destination, writeOffset, truncate)) {
			int read;
			while ((read = source.read(buffer, 0, bufferLength)) >= 0) {
				if (fos != null) fos.write(buffer, 0, read);
				if (tap != null) tap.write(buffer, 0, read);
				if (hash != null) hash.update(buffer, 0, read);
				if (chunkCallback != null) chunkCallback.accept(read);
			}
		}
	}

	private static OutputStream openDestination(Path destination, long writeOffset, boolean truncate)
			throws IOException {
		if (destination == null) return null;
		if (truncate && writeOffset == 0) return LocalFileWriter.open(destination);
		return LocalFileWriter.openAt(destination, writeOffset);
	}

	/** Reads past the framed body without decoding it: a range of coded bytes is no decodable stream. */
	private void discardBody(ResponseHead head) throws IOException {
		consumeBody(head.undecoded(), null, 0, null, null, null, false, -1L, -1L, null);
	}

	private static int readOne(InputStream source) throws IOException {
		byte[] one = new byte[1];
		int read = source.read(one, 0, 1);
		return read < 0 ? -1 : one[0] & 0xFF;
	}

	/** Serves at most {@code limit} decoded bytes, then reports EOF once and remembers whether more arrived. */
	private final class LimitedBody extends InputStream {
		private final InputStream source;
		private final long limit;
		private final boolean failFast;
		private final String failPastWhat;
		private long remaining;
		private boolean exceeded;

		LimitedBody(InputStream source, long limit, boolean failFast, String failPastWhat) {
			this.source = source;
			this.limit = limit;
			this.failFast = failFast;
			this.failPastWhat = failPastWhat;
			this.remaining = limit;
		}

		boolean exceeded() {
			return exceeded;
		}

		@Override
		public int read() throws IOException {
			return readOne(this);
		}

		@Override
		public int read(byte[] buffer, int offset, int length) throws IOException {
			if (remaining <= 0) {
				exceeded = source.read() >= 0;
				if (exceeded && failFast) {
					throw new IOException("Body ran past the " + limit + " byte " + failPastWhat);
				}
				return -1;
			}
			int read = source.read(buffer, offset, (int) Math.min(length, remaining));
			if (read > 0) remaining -= read;
			return read;
		}
	}

	/** Reads at most {@code total} bytes from the socket, so a decoded body can never consume the next pipelined response's bytes. */
	private final class BoundedBody extends InputStream {
		private long remaining;

		BoundedBody(long total) {
			remaining = total;
		}

		long remaining() {
			return remaining;
		}

		/** Consumes the rest of the declared frame so the next pipelined head starts exactly behind it. */
		void drainToEnd() throws IOException {
			byte[] buffer = NetUtils.READ_BUFFERS.get();
			while (remaining > 0) {
				if (read(buffer, 0, buffer.length) < 0) {
					throw new IOException("Response body ended before the promised Content-Length");
				}
			}
		}

		@Override
		public int read() throws IOException {
			return readOne(this);
		}

		@Override
		public int read(byte[] buffer, int offset, int length) throws IOException {
			if (remaining <= 0) return -1;
			int read = in.read(buffer, offset, (int) Math.min(length, remaining));
			if (read > 0) remaining -= read;
			return read;
		}
	}

	/** De-frames a chunked body off the socket; a stretched line or truncated chunk fails the connection. */
	private final class ChunkedBody extends InputStream {
		private long chunkRemaining;
		private boolean done;

		@Override
		public int read() throws IOException {
			return readOne(this);
		}

		@Override
		public int read(byte[] buffer, int offset, int length) throws IOException {
			if (done) return -1;
			if (chunkRemaining == 0 && !nextChunk()) return -1;
			int read = in.read(buffer, offset, (int) Math.min(length, chunkRemaining));
			if (read < 0) throw new IOException("Connection ended inside a chunked body");
			chunkRemaining -= read;
			if (chunkRemaining == 0) expectCrlf();
			return read;
		}

		/** Advances to the next chunk; false once the terminal chunk and its trailers are consumed. */
		private boolean nextChunk() throws IOException {
			long size = parseChunkSize(HttpHead.readLine(in));
			if (size == 0) {
				consumeTrailers();
				done = true;
				return false;
			}
			chunkRemaining = size;
			return true;
		}

		/** Consumes the rest of the frame after the decoder hit EOF, so the next head starts exactly behind it. */
		void drainToFrameEnd() throws IOException {
			while (!done) {
				if (chunkRemaining == 0 && !nextChunk()) return;
				long skipped = in.skip(chunkRemaining);
				if (skipped <= 0) {
					if (in.read() < 0) throw new IOException("Connection ended inside a chunked body");
					skipped = 1;
				}
				chunkRemaining -= skipped;
				if (chunkRemaining == 0) expectCrlf();
			}
		}

		private long parseChunkSize(String line) throws IOException {
			String hex = line.indexOf(';') >= 0 ? line.substring(0, line.indexOf(';')).trim() : line.trim();
			try {
				return unsigned(hex, 16);
			} catch (NumberFormatException | StringIndexOutOfBoundsException e) {
				throw new IOException("Unparseable chunk size: " + line);
			}
		}

		private void expectCrlf() throws IOException {
			if (in.read() != '\r' || in.read() != '\n') {
				throw new IOException("Chunked body is missing a chunk terminator");
			}
		}

		/** The size line's CRLF is already consumed, so the first trailer line (empty when there are none) reads next. */
		private void consumeTrailers() throws IOException {
			int lines = 0;
			while (!HttpHead.readLine(in).isEmpty()) {
				if (++lines > MAX_HEADER_LINES) {
					throw new IOException("Chunked trailer block exceeded " + MAX_HEADER_LINES + " lines");
				}
			}
		}
	}

	@Override
	public void close() {
		failPending(new IOException("Server connection is closed"));
	}

}
