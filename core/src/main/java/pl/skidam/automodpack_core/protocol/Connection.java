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

import pl.skidam.automodpack_core.protocol.PackTransport.DocumentConditional;
import pl.skidam.automodpack_core.utils.HashUtils;

/** One pooled HTTP/1.1 lane: a bounded unsettled-byte window, one writer, one in-order reader, and any failure fails all. */
class Connection implements AutoCloseable {
	private static final Logger LOGGER = LogManager.getLogger(Connection.class);

	private static final byte[] CRLF = {'\r', '\n'};
	private static final String ACCEPT_ENCODING = "Accept-Encoding: " + WireCodec.offeredEncodings() + "\r\n";
	// RFC 9110 §10.1.4: a range is of the identity bytes, so it compresses only as a hop-by-hop transfer coding, and
	// TE is a connection option the sender must name in Connection. Every coded request offers both: an answer coded
	// in content although TE was offered shows a hop dropped TE. Accept-Encoding also serves servers before 5.0.0
	// stable, which code a range itself; the object hash still judges every byte either way.
	private static final String CODINGS_OFFER = "TE: " + WireCodec.offeredEncodings() + "\r\nConnection: TE\r\n"
			+ ACCEPT_ENCODING;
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
			Long retryAfterSeconds,
			boolean connectionClose,
			boolean chunked,
			WireCodec transferCoding) {}

	private final SSLSocket socket;
	private final Socket transport;
	private final Executor executor;
	private final BufferedInputStream in;
	private final BufferedOutputStream out;
	private final byte[] requestLinePrefix;
	private final CodingLedger codings;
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
	// A close-framed body is being read: no new request may join this lane, but it is not dead until the body ends, so the pool must not reap it mid-read.
	private volatile boolean retiring;
	private final String traceId = Integer.toHexString(System.identityHashCode(this));

	String traceId() {
		return traceId;
	}

	Connection(SSLSocket socket, Socket transport, Supplier<LaneTrust> laneTrust, String secret, String hostHeader,
			Executor executor, Runnable onSlotFreed, CodingLedger codings) throws IOException {
		if (socket == null || socket.isClosed()) throw new IOException("Server connection is closed");
		if (transport != null && transport.isClosed()) throw new IOException("Server connection is closed");
		this.socket = socket;
		this.transport = transport;
		this.executor = executor;
		this.in = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
		this.out = new BufferedOutputStream(socket.getOutputStream(), 32 * 1024);
		this.onSlotFreed = onSlotFreed;
		this.codings = codings;
		this.requestLinePrefix = "GET ".getBytes(StandardCharsets.UTF_8);
		this.laneTrust = laneTrust;
		this.authorization = secret == null ? null
				: ("Authorization: Bearer " + secret + "\r\n").getBytes(StandardCharsets.UTF_8);
		this.requestLineSuffix = (" HTTP/1.1\r\nHost: " + hostHeader + "\r\nUser-Agent: " + NetUtils.userAgent()
				+ "\r\n").getBytes(StandardCharsets.UTF_8);
	}

	/** The SHA-256 fingerprint of the leaf this lane's TLS peer presented. */
	String peerLeaf() throws IOException {
		try {
			Certificate[] peers = socket.getSession().getPeerCertificates();
			if (peers.length == 0 || !(peers[0] instanceof X509Certificate leaf)) {
				throw new IOException("The server presented no X.509 certificate");
			}
			return NetUtils.getFingerprint(leaf);
		} catch (CertificateEncodingException e) {
			throw new IOException("Cannot fingerprint the server certificate", e);
		}
	}

	/** Single-request control windows may tighten or restore the lane's read timeout. */
	void setReadTimeoutMillis(int timeoutMillis) throws IOException {
		socket.setSoTimeout(timeoutMillis);
	}

	/** This lane's binding right now: a leaf the session binds later turns every lane on it BOUND. */
	LaneTrust trust() {
		return laneTrust.get();
	}

	boolean isActive() {
		return !unhealthy && !socket.isClosed() && (transport == null || !transport.isClosed());
	}

	boolean hasRoom(long debit) {
		synchronized (gate) {
			return !unhealthy && !retiring && unsettledBytes + debit <= PIPELINE_WINDOW_BYTES
					&& pending.size() < PIPELINE_MAX_REQUESTS;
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
						"/objects/" + new String(fileHash, StandardCharsets.UTF_8), take.destination(), take.chunks(),
						take.debit(), () -> objectHeaders(take),
						(request, head) -> deliverObject(request, take, head)));
	}

	/** One object take: range (negative end means EOF), destination and position, tap, offer, limits, size and debit. */
	record ObjectTake(
			Path destination,
			IntConsumer chunks,
			long offset,
			long endInclusive,
			OutputStream tap,
			boolean offerEncoding,
			long limitBytes,
			long expectedSize,
			long debit,
			long writeAt) {
		static ObjectTake rangedSlice(
				Path destination,
				IntConsumer chunks,
				long offset,
				long endInclusive,
				long expectedSize) {
			return rangedSlice(destination, chunks, offset, endInclusive, expectedSize, offset);
		}

		static ObjectTake rangedSlice(
				Path destination,
				IntConsumer chunks,
				long offset,
				long endInclusive,
				long expectedSize,
				long writeAt) {
			return new ObjectTake(
					destination, chunks, offset, endInclusive, null, true, -1L, expectedSize,
					debit(offset, endInclusive), writeAt);
		}

		static ObjectTake openEnded(OutputStream tap, IntConsumer chunks, long offset, long expectedSize) {
			return new ObjectTake(null, chunks, offset, -1L, tap, true, -1L, expectedSize, WIRE_CHUNK_BYTES, 0);
		}

		static ObjectTake wholeObject(Path destination, OutputStream tap, long limitBytes) {
			return new ObjectTake(destination, null, 0L, -1L, tap, false, limitBytes, -1L, WIRE_CHUNK_BYTES, 0);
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
						"/" + new String(key, StandardCharsets.UTF_8), destination, chunkCallback, WIRE_CHUNK_BYTES,
						() -> documentHeaders(conditional),
						(request, head) -> deliverDocument(request, conditional, tap, head)));
	}

	/** Registers one request and queues its head for the writer; the pool only hands out room, so an over-submit is a tripwire, not a flow-control path. */
	private <T> CompletableFuture<T> submit(Pending<T> request) {
		boolean startWriter = false;
		boolean startReader = false;
		String rejection = null;
		synchronized (gate) {
			if (unhealthy || retiring) {
				rejection = "Server connection is closed";
			} else if (unsettledBytes + request.debit > PIPELINE_WINDOW_BYTES) {
				rejection = "Connection pipeline window exceeded its " + PIPELINE_WINDOW_BYTES + " byte budget";
			} else if (pending.size() >= PIPELINE_MAX_REQUESTS) {
				rejection = "Connection pipeline exceeded its " + PIPELINE_MAX_REQUESTS + " request bound";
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
		if (rejection != null) return reject(request, rejection);
		// Both loops start outside the gate: a rejected execute fails every pending request, and completing a future
		// inline runs caller callbacks that may re-enter submit or the pool's slot callback.
		if (startWriter) {
			RuntimeException rejected = launchWriter();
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
			} catch (RuntimeException rejected) {
				synchronized (gate) {
					readerRunning = false;
				}
				failPending(rejected);
			}
		}
		return request.future;
	}

	private <T> CompletableFuture<T> reject(Pending<T> request, String message) {
		request.future.completeExceptionally(new IOException(message));
		return request.future;
	}

	/** Starts the one writer; null on success, the refusal otherwise, with the writer flag put back so a retry can start it. */
	private RuntimeException launchWriter() {
		try {
			executor.execute(this::writeLoop);
			return null;
		} catch (RuntimeException rejected) {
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
		out.write(requestLinePrefix);
		out.write(request.path.getBytes(StandardCharsets.UTF_8));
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
				failRequestAndPending(request, failure);
				return;
			}
			if (settled) {
				synchronized (gate) {
					Pending<?> completed = pending.pollFirst();
					if (completed == null) return;
					unsettledBytes -= completed.debit;
				}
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
		if (isRedirect(head)) {
			discardBody(head);
			if (unhealthy || head.connectionClose()) {
				// The re-issued GET would land on a socket the response just spent.
				unhealthy = true;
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
		if (head.connectionClose() && (head.status() == 204 || head.status() == 304)) unhealthy = true;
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
		if (!startWriter) return;
		try {
			executor.execute(this::writeLoop);
		} catch (RuntimeException rejected) {
			synchronized (gate) {
				writerRunning = false;
			}
			// The reader's own failure path fails this request and every sibling, outside the gate.
			throw new IOException("Could not start the connection writer for a redirect", rejected);
		}
	}

	/** Alignment is lost past a failed response: every pending request fails, and the download manager retries the idempotent GETs. */
	private void failPending(Throwable cause) {
		unhealthy = true;
		List<Pending<?>> failed;
		synchronized (gate) {
			// The books zero before failures are announced, so an inline re-issue sees an empty window.
			failed = new ArrayList<>(pending);
			pending.clear();
			writeQueue.clear();
			unsettledBytes = 0;
		}
		closeQuietly(socket);
		for (Pending<?> request : failed) request.future.completeExceptionally(cause);
		onSlotFreed.run();
	}

	/**
	 * A failed head keeps its own verdict, while its pipelined siblings only learn that the lane is lost: a stale-range
	 * or range-ignored verdict must never delete their unrelated partials.
	 */
	private void failRequestAndPending(Pending<?> failed, Throwable cause) {
		unhealthy = true;
		List<Pending<?>> siblings;
		synchronized (gate) {
			pending.remove(failed);
			siblings = new ArrayList<>(pending);
			pending.clear();
			writeQueue.clear();
			unsettledBytes = 0;
		}
		closeQuietly(socket);
		failed.future.completeExceptionally(cause);
		IOException laneLost = new IOException("Lane lost while sibling request failed", cause);
		for (Pending<?> request : siblings) request.future.completeExceptionally(laneLost);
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
		String end = take.endInclusive() >= 0 ? "-" + take.endInclusive() : "-";
		String range = take.endInclusive() >= 0 || take.offset() > 0 ? "Range: bytes=" + take.offset() + end + "\r\n"
				: "";
		return range + (take.offerEncoding() ? CODINGS_OFFER : "");
	}

	private void deliverObject(Pending<Path> request, ObjectTake take, ResponseHead head) throws IOException {
		if (take.limitBytes() >= 0 && head.contentLength() != null && head.contentLength() > take.limitBytes()) {
			discardBody(head);
			request.future.completeExceptionally(
					new IOException(
							"Object exceeds the " + take.limitBytes() + " byte limit for " + request.originPath));
			return;
		}
		if (head.status() != 200 && head.status() != 206) {
			discardBody(head);
			boolean rangeSent = take.offset() > 0 || take.endInclusive() >= 0;
			request.future.completeExceptionally(statusFailure(request, head, rangeSent));
			return;
		}
		long sliceBytes = take.endInclusive() >= 0 ? take.endInclusive() - take.offset() + 1 : -1;
		if (head.status() == 206) {
			// A 206 must resume exactly at the requested offset; a chunked encoded body has no length by design.
			if (head.contentLength() == null && !head.chunked()) {
				throw new IOException("HTTP 206 without Content-Length");
			}
			ContentRange range = PartialResume.requireResumeRange(head.status(), head.contentRange(), take.offset());
			if (take.expectedSize() >= 0 && range.complete() != take.expectedSize()) {
				discardBody(head);
				request.future.completeExceptionally(
						new ObjectSizeMismatchException(range.complete(), take.expectedSize(), request.originPath));
				return;
			}
			if (take.endInclusive() >= 0 && range.last() != take.endInclusive()) {
				throw new IOException(
						"HTTP 206 for " + request.originPath + " ends at byte " + range.last() + ", not the requested "
								+ take.endInclusive());
			}
		} else if (sliceBytes >= 0) {
			// A 200 ignoring Range: equal length is acceptable, shorter is broken, longer is the range-ignored
			// verdict and is drained.
			if (head.contentLength() == null) {
				// No declared length cannot be judged; draining would read the whole object, so the lane is spent.
				unhealthy = true;
				throw new RangeIgnoredException(request.originPath);
			}
			if (head.contentLength() < sliceBytes) {
				throw new IOException(
						"Declared Content-Length " + head.contentLength() + " is shorter than the " + sliceBytes
								+ " byte slice for " + request.originPath);
			}
			if (head.contentLength() > sliceBytes) {
				discardBody(head);
				request.future.completeExceptionally(new RangeIgnoredException(request.originPath));
				return;
			}
		} else
			if (head.contentRange() == null && take.expectedSize() >= 0 && head.contentLength() != null
					&& head.contentLength() != take.expectedSize()) {
						discardBody(head);
						request.future.completeExceptionally(
								new ObjectSizeMismatchException(
										head.contentLength(), take.expectedSize(), request.originPath));
						return;
					}
		if (head.status() == 200 && take.offset() > 0 && head.contentRange() != null) {
			PartialResume.requireResumeStart(head.status(), head.contentRange(), take.offset());
		}
		if (take.offerEncoding()) observeCoding(head);
		long bound = -1;
		if (take.limitBytes() < 0) {
			if (take.endInclusive() >= 0) {
				bound = take.endInclusive() - take.offset() + 1;
			} else if (take.expectedSize() >= 0) {
				bound = head.status() == 206 || head.contentRange() != null ? take.expectedSize() - take.offset()
						: take.expectedSize();
			}
		}
		boolean identity = (head.contentEncoding() == null || head.contentEncoding().isBlank())
				&& head.transferCoding() == null;
		if (head.status() == 206 && !take.offerEncoding() && !identity) {
			throw new IOException(
					"HTTP 206 for " + request.originPath + " is coded although only identity was accepted");
		}
		if (head.status() == 206 && sliceBytes >= 0 && identity && head.contentLength() != null
				&& head.contentLength() < sliceBytes) {
			unhealthy = true;
			throw new IOException(
					"Declared Content-Length " + head.contentLength() + " is shorter than the " + sliceBytes
							+ " byte slice for " + request.originPath);
		}
		if (bound >= 0 && identity && head.contentLength() != null && head.contentLength() > bound) {
			unhealthy = true;
			throw new IOException(
					"Declared Content-Length " + head.contentLength() + " runs past the " + bound
							+ " byte object answer for " + request.originPath);
		}
		if (consumeBody(
				head, request.destination, take.writeAt(), request.chunks, null, take.tap(), false, take.limitBytes(),
				bound, "object answer")) {
			request.future.completeExceptionally(
					new IOException(
							"Object exceeds the " + take.limitBytes() + " byte limit for " + request.originPath));
		} else {
			request.future.complete(request.destination);
		}
	}

	/** One answer to a request that offered TE and Accept-Encoding; an empty body is never coded and proves nothing. */
	private void observeCoding(ResponseHead head) throws IOException {
		if (head.contentLength() != null && head.contentLength() == 0) return;
		codings.answer(head.transferCoding() != null, WireCodec.responseCoding(head.contentEncoding()) != null);
	}

	private static long retryAfterMillis(ResponseHead head) {
		return head.retryAfterSeconds() == null ? -1
				: Math.min(Math.max(head.retryAfterSeconds(), 0), NetworkTimings.NETWORK_TIMEOUT.toSeconds()) * 1000L;
	}

	private static String documentHeaders(DocumentConditional conditional) {
		String ifNoneMatch = conditional == null ? null : conditional.ifNoneMatchValue();
		return ifNoneMatch == null ? CODINGS_OFFER : "If-None-Match: " + ifNoneMatch + "\r\n" + CODINGS_OFFER;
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
		if (head.status() == 200) observeCoding(head);
		if (head.status() == 200) {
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
		discardBody(head);
		request.future.completeExceptionally(statusFailure(request, head, false));
	}

	/** The status verdict; a 401 to a head the writer sent without the withheld secret names why instead of reading as a refused secret. */
	private static HttpStatusException statusFailure(Pending<?> request, ResponseHead head, boolean rangeSent) {
		if (head.status() == 401 && request.secretWithheld) return HttpStatusException.secretWithheld();
		return HttpStatusException.of(head.status(), rangeSent, retryAfterMillis(head));
	}

	private static boolean isRedirect(ResponseHead head) {
		return head.status() >= 300 && head.status() < 400 && head.status() != 304;
	}

	// The fake authority redirects resolve against; reserved TLD, never contacted, and not our lang namespace.
	private static final String PINNED_AUTHORITY = "pinned.invalid";

	/** The re-issued GET path: the Location resolved against the current request path, authority dropped - the connection is pinned to one TLS peer. */
	private static String redirectTarget(String requestPath, ResponseHead head) throws IOException {
		if (head.location() == null || head.location().isBlank()) {
			throw new IOException("Redirect without a Location header");
		}
		URI resolved = URI.create("https://" + PINNED_AUTHORITY + requestPath).resolve(URI.create(head.location()));
		if (resolved.getHost() != null && !PINNED_AUTHORITY.equals(resolved.getHost())) {
			throw new IOException(
					"Cross-host redirect to " + resolved.getHost() + " is unsupported on a pinned connection: "
							+ head.location());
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
		String contentLengthValue = head.headerValue("content-length");
		Long contentLength = contentLengthValue == null ? null : parseContentLength(contentLengthValue);
		String connection = head.headerValue("connection");
		String retryAfter = head.headerValue("retry-after");
		Long retryAfterSeconds = null;
		if (retryAfter != null) {
			try {
				retryAfterSeconds = Long.parseLong(retryAfter.trim());
			} catch (NumberFormatException unparseable) {
				retryAfterSeconds = null; // date-form and garbage parse as absent: the ladder's default delay covers them
			}
		}
		boolean http10 = head.http10();
		Framing framing = framing(head.headerValue("transfer-encoding"), http10);
		return new ResponseHead(
				head.status(), contentLength, head.headerValue("content-range"), head.headerValue("content-encoding"),
				head.headerValue("location"), head.headerValue("etag"), retryAfterSeconds,
				http10 || hasConnectionToken(connection, "close"), framing.chunked(), framing.coding());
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

	private static long parseContentLength(String value) throws IOException {
		try {
			long length = Long.parseLong(value);
			if (length < 0) throw new NumberFormatException();
			return length;
		} catch (NumberFormatException e) {
			throw new IOException("Unparseable Content-Length: " + value);
		}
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
		if (head.status() == 204 || head.status() == 304) {
			if (head.connectionClose()) unhealthy = true;
			return false;
		}
		InputStream framed;
		boolean closeFramed = false;
		if (head.chunked()) {
			framed = new ChunkedBody();
		} else if (head.contentLength() != null) {
			framed = new BoundedBody(head.contentLength());
		} else {
			if (head.status() != 200) {
				// A close-delimited non-200 has no framing to trust: nothing behind it can be read.
				unhealthy = true;
				return false;
			}
			framed = in;
			closeFramed = true;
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
			if (closeFramed) retiring = true;
			transfer(source, destination, writeOffset, chunkCallback, hash, head.contentLength(), tap, truncate);
			if (closeFramed) unhealthy = true;
			if (framed instanceof ChunkedBody chunked) chunked.drainToFrameEnd();
			if (framed instanceof BoundedBody bounded && bounded.remaining() > 0) {
				if (limited != null && limited.exceeded()) {
					// The limit is already the verdict; consume the rest so the next head starts aligned on a live lane.
					bounded.drainToEnd();
				} else {
					throw new IOException("Response body ended before the promised Content-Length");
				}
			}
			if (head.connectionClose()) unhealthy = true;
			return limited != null && limited.exceeded();
		} finally {
			// Closing the decoded stream returns pooled zstd decoders and frees gzip inflaters; the framed stream's close is a no-op.
			if (decoded != null) closeQuietly(decoded);
		}
	}

	// One reused read buffer per reader thread; five lanes pin 2.5 MiB instead of allocating half a MiB per response.
	private static final ThreadLocal<byte[]> READ_BUFFERS = ThreadLocal.withInitial(() -> new byte[READ_BUFFER_BYTES]);

	private void transfer(
			InputStream source,
			Path destination,
			long writeOffset,
			IntConsumer chunkCallback,
			MessageDigest hash,
			Long compressedLength,
			OutputStream tap,
			boolean truncate) throws IOException {
		byte[] buffer = READ_BUFFERS.get();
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

	private void discardBody(ResponseHead head) throws IOException {
		consumeBody(head, null, 0, null, null, null, false, -1L, -1L, null);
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
					unhealthy = true;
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
			byte[] buffer = READ_BUFFERS.get();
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
				long size = Long.parseLong(hex, 16);
				if (size < 0) throw new NumberFormatException();
				return size;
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
