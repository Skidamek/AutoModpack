package pl.skidam.automodpack_core.protocol;

import static pl.skidam.automodpack_core.protocol.NetUtils.NETWORK_TIMEOUT;
import static pl.skidam.automodpack_core.protocol.NetUtils.PIPELINE_MAX_REQUESTS;
import static pl.skidam.automodpack_core.protocol.NetUtils.PIPELINE_WINDOW_BYTES;
import static pl.skidam.automodpack_core.protocol.NetUtils.READ_BUFFER_BYTES;
import static pl.skidam.automodpack_core.protocol.NetUtils.WIRE_CHUNK_BYTES;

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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.IntConsumer;

import javax.net.ssl.SSLSocket;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.protocol.PackTransport.DocumentConditional;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * One pooled TLS connection speaking minimal HTTP/1.1 against the modpack contract: {@code GET /<document>} and
 * {@code GET /objects/<sha1>}. A bounded window of unsettled request bytes sits in flight - booked as the pool hands
 * out slots, flushed onto the wire by the lane's own writer task - and one reader per connection consumes the
 * responses strictly in order; a failure anywhere fails every pending request, because alignment is lost and every
 * request is an idempotent GET whose retry belongs to the download manager. Bodies arrive Content-Length framed, chunked (our server streams negotiated bodies that way), or
 * close framed; content codings decode through the {@link WireCodec} registry. The parser survives foreign static
 * hosts on this fixed response subset and fails loudly on anything else.
 */
class Connection implements AutoCloseable {
	private static final Logger LOGGER = LogManager.getLogger(Connection.class);

	private static final byte[] CRLF = {'\r', '\n'};
	private static final String ACCEPT_ENCODING = "Accept-Encoding: " + WireCodec.offeredEncodings() + "\r\n";
	// Our own server never redirects; the cap exists for foreign static hosts, so only a misconfigured redirect loop touches it.
	private static final int MAX_REDIRECTS = 3;
	// Response header lines are tiny; a line past this or a block of this many lines is a hostile or broken peer.
	private static final int MAX_HEADER_LINES = 128;
	/**
	 * The document verdict for one conditional response; the body hash decides, never the status alone. The raw {@code etag} rides along so document fetches can cache the host's own validator, and a throttled answer's
	 * {@code retryAfterSeconds} drives the retry delay.
	 */
	private record ResponseHead(int status, Long contentLength, String contentRange, String contentEncoding, String location, String etag, Long retryAfterSeconds, boolean connectionClose, boolean chunked,
			boolean http10) {}

	private final SSLSocket socket;
	private final Socket transport;
	private final Executor executor;
	private final BufferedInputStream in;
	private final BufferedOutputStream out;
	// The request head around the path, encoded once per connection: the request line, Host, User-Agent, and the Bearer secret when held.
	private final byte[] requestLinePrefix;
	private final byte[] requestLineSuffix;
	private final Runnable onSlotFreed;
	// Guards the pending and write queues, so queue order always matches socket order. It is never held across a
	// response read or a request write: request heads are written by the lane's one writer task outside every lock,
	// so a peer that stops reading parks at most that one task - never the pool, never another lane - and recovery is
	// the lane's own 60 s read deadline firing failPending, whose socket close unblocks the parked write.
	private final Object gate = new Object();
	private final ArrayDeque<Pending<?>> pending = new ArrayDeque<>();
	// Heads booked but not yet on the wire, FIFO in pending order; drained by the lane's one writer task outside every lock.
	private final ArrayDeque<Pending<?>> writeQueue = new ArrayDeque<>();
	// Bytes of requests written and not yet settled; guarded by gate. The window admits small takes deep and big
	// takes shallow, so the pipeline is sized in bytes - the wire's own currency - instead of a fixed request count.
	private long unsettledBytes;
	private boolean readerRunning;
	// True while the lane's one writer task is queued or draining; guarded by gate, so a kick never doubles the task.
	private boolean writerRunning;
	private volatile boolean unhealthy;
	private final String traceId = Integer.toHexString(System.identityHashCode(this));

	String traceId() {
		return traceId;
	}

	private static String shortPath(String path) {
		int slash = path.lastIndexOf('/');
		return slash >= 0 && path.length() - slash > 24 ? path.substring(path.length() - 24) : path;
	}

	Connection(SSLSocket socket, Socket transport, String secret, String hostHeader, Executor executor, Runnable onSlotFreed) throws IOException {
		if (socket == null || socket.isClosed()) throw new IOException("Server connection is closed");
		if (transport != null && transport.isClosed()) throw new IOException("Server connection is closed");
		this.socket = socket;
		this.transport = transport;
		this.executor = executor;
		this.in = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
		this.out = new BufferedOutputStream(socket.getOutputStream(), 32 * 1024);
		this.onSlotFreed = onSlotFreed;
		this.requestLinePrefix = "GET ".getBytes(StandardCharsets.UTF_8);
		String authorization = secret == null ? "" : "Authorization: Bearer " + secret + "\r\n";
		this.requestLineSuffix = (" HTTP/1.1\r\nHost: " + hostHeader + "\r\nUser-Agent: " + NetUtils.userAgent() + "\r\n" + authorization).getBytes(StandardCharsets.UTF_8);
	}

	boolean isActive() {
		return !unhealthy && !socket.isClosed() && (transport == null || !transport.isClosed());
	}

	/** Room for one more request of this debit; the pool lock serializes who acts on it. */
	boolean hasRoom(long debit) {
		synchronized (gate) {
			return !unhealthy && unsettledBytes + debit <= PIPELINE_WINDOW_BYTES && pending.size() < PIPELINE_MAX_REQUESTS;
		}
	}

	/** Bytes currently pipelined on this lane; used by {@link LanePool} to decide when a new lane pays for its TLS handshake. */
	long unsettledBytes() {
		synchronized (gate) {
			return unsettledBytes;
		}
	}

	/** Object request by sha1; the take carries the take's whole shape on the wire. */
	public CompletableFuture<Path> sendDownloadFile(byte[] fileHash, ObjectTake take) {
		return submit(new ObjectRequest("/objects/" + new String(fileHash, StandardCharsets.UTF_8), take));
	}

	/**
	 * One object take's full shape on the wire. {@code destination} receives the body, {@code chunks} reports decoded
	 * byte counts per read, and {@code tap} mirrors those bytes as they decode (null for none). The range is
	 * [{@code offset}, {@code endInclusive}] ({@code endInclusive < 0} means EOF) and is answered append-only behind a
	 * validated start. {@code offerEncoding} is plain negotiation: true sends Accept-Encoding and may receive an encoded
	 * chunked body, false asks for identity and an ordinary Content-Length. {@code limitBytes} rejects an object whose
	 * declared length exceeds it before a body byte is read (negative means no limit). {@code expectedSize} is the
	 * object's total size when the caller knows it (negative for unknown): it lets a 200 that ignores the Range be
	 * judged by length - a declared length equal to the slice is acceptable, a longer one is the range-ignoring verdict,
	 * and a differing length on a full-object take is the length-mismatch verdict. {@code debit} is the bytes the take
	 * holds against the pipeline window until it settles, computed once here so every submit site is self-describing.
	 */
	record ObjectTake(Path destination, IntConsumer chunks, long offset, long endInclusive, OutputStream tap, boolean offerEncoding, long limitBytes, long expectedSize, long debit, long writeAt) {
		/** A ranged take appending behind a stored partial; encoding is offered so the body can ride compressed. */
		static ObjectTake rangedSlice(Path destination, IntConsumer chunks, long offset, long endInclusive, long expectedSize) {
			return rangedSlice(destination, chunks, offset, endInclusive, expectedSize, offset);
		}

		/** {@code writeAt} is the byte position in {@code destination}; {@code offset} is the object's Range start. */
		static ObjectTake rangedSlice(Path destination, IntConsumer chunks, long offset, long endInclusive, long expectedSize, long writeAt) {
			return new ObjectTake(destination, chunks, offset, endInclusive, null, true, -1L, expectedSize, debit(offset, endInclusive), writeAt);
		}

		/** One open-ended body whose bytes are cut into tiles by {@code tap}; {@code destination} is unused. */
		static ObjectTake openEnded(OutputStream tap, IntConsumer chunks, long offset, long expectedSize) {
			return new ObjectTake(null, chunks, offset, -1L, tap, true, -1L, expectedSize, WIRE_CHUNK_BYTES, 0);
		}

		/** A whole-object take from zero, identity only, abandoned past {@code limitBytes}; the tap sees the bytes as they decode. */
		static ObjectTake wholeObject(Path destination, OutputStream tap, long limitBytes) {
			return new ObjectTake(destination, null, 0L, -1L, tap, false, limitBytes, -1L, WIRE_CHUNK_BYTES, 0);
		}

		/**
		 * The window debit for a take: a bounded slice charges its exact byte count; an open-ended take (endInclusive
		 * < 0, the range-ignoring-host degrade) charges one chunk flat, since its size is unknown before the head.
		 */
		static long debit(long offset, long endInclusive) {
			return endInclusive >= 0 ? endInclusive - offset + 1 : WIRE_CHUNK_BYTES;
		}
	}

	/**
	 * Document request (reserved keys) under the conditional, null for unconditional: a matching validator answers 304, and the 200 body hash is the ground truth. A tap, when given, receives the served body bytes
	 * (decode-while-downloading) alongside the destination.
	 */
	public CompletableFuture<DocumentFetch> sendDownloadDocument(byte[] key, Path destination, DocumentConditional conditional, IntConsumer chunkCallback, OutputStream tap) {
		return submit(new DocumentRequest("/" + new String(key, StandardCharsets.UTF_8), destination, conditional, chunkCallback, tap));
	}

	/** Registers one request and queues its head for the writer; the pool only hands out room, so an over-submit is a tripwire, not a flow-control path. */
	private <T> CompletableFuture<T> submit(Pending<T> request) {
		synchronized (gate) {
			if (unhealthy) {
				WireTrace.log("SUBMIT_REJECT", "conn", traceId, "task", shortPath(request.originPath), "why", "unhealthy");
				request.future.completeExceptionally(new IOException("Server connection is closed"));
				return request.future;
			}
			if (unsettledBytes + request.debit > PIPELINE_WINDOW_BYTES) {
				WireTrace.log("SUBMIT_REJECT", "conn", traceId, "task", shortPath(request.originPath), "why", "window");
				request.future.completeExceptionally(new IOException("Connection pipeline window exceeded its " + PIPELINE_WINDOW_BYTES + " byte budget"));
				return request.future;
			}
			if (pending.size() >= PIPELINE_MAX_REQUESTS) {
				WireTrace.log("SUBMIT_REJECT", "conn", traceId, "task", shortPath(request.originPath), "why", "requests");
				request.future.completeExceptionally(new IOException("Connection pipeline exceeded its " + PIPELINE_MAX_REQUESTS + " request bound"));
				return request.future;
			}
			pending.addLast(request);
			writeQueue.addLast(request);
			unsettledBytes += request.debit;
			kickWriter();
			if (!readerRunning) {
				readerRunning = true;
				try {
					executor.execute(this::readLoop);
				} catch (RuntimeException rejected) {
					// The executor is gone: failPending fails every queued future, this one included.
					failPending(rejected);
				}
			}
		}
		return request.future;
	}

	/** Kicks the lane's one writer task; an executor that refuses the task is a lane death like any other. */
	private void kickWriter() {
		if (writerRunning) return;
		writerRunning = true;
		try {
			executor.execute(this::writeLoop);
		} catch (RuntimeException rejected) {
			writerRunning = false;
			failPending(rejected);
		}
	}

	/**
	 * Drains the write queue, one request head per iteration: the head is taken under the gate and written with every
	 * lock released, so a peer that stops reading parks at most this one task - never the pool, never the reader. The
	 * write queue's FIFO order matches pending's by construction (every append site holds the gate), so wire order
	 * stays queue order.
	 */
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
				writeRequest(request.path, request.headers(), flushAfter);
			} catch (Throwable failure) {
				synchronized (gate) {
					writerRunning = false;
				}
				// A lane that already died (a reader death, a close, another writer exit) had its queue cleared and its
				// futures failed by that death's failPending - nothing left to announce. Otherwise this write's failure
				// is the lane death, and the same dead-before-announce ordering as the reader's path applies: the lane
				// is dead before any failure is announced, so an inline re-issue lands on a fresh lane instead of this
				// one, whose write just failed.
				if (!unhealthy) failPending(failure);
				return;
			}
		}
	}

	private void writeRequest(String path, String extraHeaders, boolean flush) throws IOException {
		out.write(requestLinePrefix);
		out.write(path.getBytes(StandardCharsets.UTF_8));
		out.write(requestLineSuffix);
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
				LOGGER.debug("The modpack wire lane died: conn={} pending={} request={} failure={}", traceId, waiting, request.originPath, failure.toString());
				WireTrace.log("READER_EXIT", "conn", traceId, "reason", "fail:" + failure);
				// The lane is marked dead before any failure is announced: a dependent that re-issues its request inline
				// must land on a fresh lane, never on this dying one. The peeked request is still first in pending,
				// so failPending's snapshot completes its future too.
				failPending(failure);
				return;
			}
			if (settled) {
				boolean polled;
				synchronized (gate) {
					// The debit releases before the pool's callback runs, so the waiter the freed room admits sees the
					// released bytes in this same call stack - a settle never idles a lane that still has work.
					// A lane death (a failed writer, a close) can empty the queue between the peek above and this
					// settle: its failPending already zeroed the books, freed the slot, and killed the lane, so the
					// reader exits with it instead of settling a request that is no longer queued.
					Pending<?> completed = pending.pollFirst();
					polled = completed != null;
					if (polled) unsettledBytes -= completed.debit;
				}
				if (!polled) return;
				try {
					onSlotFreed.run();
				} catch (Throwable failure) {
					// The slot is freed at the connection, but a dead pool callback would strand the rest of this
					// pipeline silently - the reader would die with slots still counted. Fail the lane loudly instead.
					WireTrace.log("READER_EXIT", "conn", traceId, "reason", "slot-free-callback:" + failure);
					failPending(new IOException("Slot-free callback failed", failure));
					return;
				}
			}
		}
	}

	/** Handles one response for the queue's head request; false means a redirect was re-issued and the slot stays taken. */
	private boolean respond(Pending<?> request) throws IOException {
		ResponseHead head = parseResponseHead();
		if (isRedirect(head)) {
			discardBody(head);
			if (request.redirects >= MAX_REDIRECTS) throw new IOException("More than " + MAX_REDIRECTS + " redirects for " + request.originPath);
			request.redirects++;
			reissue(request, redirectTarget(request.path, head));
			return false;
		}
		request.deliver(head);
		return true;
	}

	/**
	 * A redirect re-issue is appended at the back and queued for the writer: its head is written after every request
	 * submitted in the meantime, so the responses keep arriving in queue order and the reader stays aligned by
	 * construction.
	 */
	private void reissue(Pending<?> request, String target) {
		synchronized (gate) {
			pending.pollFirst();
			request.path = target;
			pending.addLast(request);
			writeQueue.addLast(request);
			kickWriter();
		}
	}

	/** Alignment is lost past a failed response: every pending request fails, and the download manager retries the idempotent GETs. */
	private void failPending(Throwable cause) {
		unhealthy = true;
		List<Pending<?>> failed;
		synchronized (gate) {
			failed = new ArrayList<>(pending);
			pending.clear();
			// The write queue clears with pending - an unwritten head is the same request whose debit the zeroing
			// releases - and the books zero before any failure is announced, so a dependent re-issuing inline sees
			// the window empty, never half-charged by requests that no longer exist.
			writeQueue.clear();
			unsettledBytes = 0;
		}
		WireTrace.log("FAIL_PENDING", "conn", traceId, "count", failed.size(), "cause", String.valueOf(cause));
		closeSocket();
		for (Pending<?> request : failed) request.future.completeExceptionally(cause);
		onSlotFreed.run();
	}
	private abstract class Pending<T> {
		final CompletableFuture<T> future = new CompletableFuture<>();
		final String originPath;
		final Path destination;
		final IntConsumer chunks;
		// The bytes this request holds against the pipeline window until it settles.
		final long debit;
		String path;
		int redirects;

		Pending(String path, Path destination, IntConsumer chunks, long debit) {
			this.path = path;
			this.originPath = path;
			this.destination = destination;
			this.chunks = chunks;
			this.debit = debit;
		}

		abstract String headers();

		abstract void deliver(ResponseHead head) throws IOException;
	}

	private final class ObjectRequest extends Pending<Path> {
		private final ObjectTake take;

		ObjectRequest(String path, ObjectTake take) {
			super(path, take.destination(), take.chunks(), take.debit());
			this.take = take;
		}

		@Override
		String headers() {
			String end = take.endInclusive() >= 0 ? "-" + take.endInclusive() : "-";
			String range = take.endInclusive() >= 0 || take.offset() > 0 ? "Range: bytes=" + take.offset() + end + "\r\n" : "";
			return range + (take.offerEncoding() ? ACCEPT_ENCODING : "");
		}

		/** True when the guardrail applies and the response declares more bytes than it allows; no limit or no declared length never trips. */
		private boolean overLimit(ResponseHead head) {
			return take.limitBytes() >= 0 && head.contentLength() != null && head.contentLength() > take.limitBytes();
		}

		/**
		 * The most body bytes this answer may carry when the take has no byte limit of its own: the slice it asked for,
		 * else what is left of an object of known size from where the answer starts; negative when neither is known.
		 */
		private long objectBound(ResponseHead head) {
			if (take.limitBytes() >= 0) return -1;
			if (take.endInclusive() >= 0) return take.endInclusive() - take.offset() + 1;
			if (take.expectedSize() < 0) return -1;
			return head.status() == 206 || head.contentRange() != null ? take.expectedSize() - take.offset() : take.expectedSize();
		}

		/**
		 * Consumes the body into the destination; a body that busts the take's byte limit fails this take alone and reports
		 * true. A body past the object it answers is a hostile or broken host: refused by its declared identity length
		 * before a byte lands, or failed the moment it streams past, and the lane goes with it rather than draining it.
		 */
		private boolean consumeAndComplete(ResponseHead head, long writeOffset) throws IOException {
			long bound = objectBound(head);
			boolean identity = head.contentEncoding() == null || head.contentEncoding().isBlank();
			if (bound >= 0 && identity && head.contentLength() != null && head.contentLength() > bound) {
				unhealthy = true;
				throw new IOException("Declared Content-Length " + head.contentLength() + " runs past the " + bound + " byte object answer for " + originPath);
			}
			if (!consumeBody(head, destination, writeOffset, chunks, null, take.tap(), false, take.limitBytes(), bound)) return false;
			future.completeExceptionally(new IOException("Object exceeds the " + take.limitBytes() + " byte limit for " + originPath));
			return true;
		}

		@Override
		void deliver(ResponseHead head) throws IOException {
			if (overLimit(head)) {
				// The declared length busts the guardrail: the body is discarded so the lane stays aligned, and only this request fails.
				discardBody(head);
				future.completeExceptionally(new IOException("Object exceeds the " + take.limitBytes() + " byte limit for " + originPath));
				return;
			}
			if (head.status() == 206) {
				// A 206 may only be appended behind the stored prefix when the server actually resumed at the requested offset; anything else fails fast instead of splicing together bytes that promotion would only
				// reject after the fact. An encoded body is framed chunked and has no length by design.
				if (head.contentLength() == null && !head.chunked()) throw new IOException("HTTP 206 without Content-Length");
				PartialResume.requireResumeStart(head.contentRange(), take.offset());
				if (consumeAndComplete(head, take.writeAt())) return;
				future.complete(destination);
				return;
			}
			if (head.status() == 200) {
				// A server that ignores Range answers 200 with the full body and no Content-Range. The head alone judges
				// it before a body byte is read: a declared length equal to the slice means the body carries exactly this
				// take's bytes - the whole file when the take is the whole file - so the 200 is acceptable as-is, a
				// shorter one is a broken server, and a longer one is the range-ignoring verdict whose body is drained so
				// the lane stays aligned. A bounded take without a declared length cannot be judged and fails as before.
				if (take.endInclusive() >= 0 && head.contentLength() != null) {
					long sliceBytes = take.endInclusive() - take.offset() + 1;
					if (head.contentLength() < sliceBytes) throw new IOException("Declared Content-Length " + head.contentLength() + " is shorter than the " + sliceBytes + " byte slice for " + originPath);
					if (head.contentLength() > sliceBytes) {
						discardBody(head);
						future.completeExceptionally(new RangeIgnoredException(originPath));
						return;
					}
					if (consumeAndComplete(head, take.writeAt())) return;
					future.complete(destination);
					return;
				}
				if (take.endInclusive() >= 0) {
					// No declared length: the body cannot be judged against the slice, and draining an unbounded body
					// to keep the lane would read the whole object just to discard it. Both framings spend the lane
					// and still answer the capability verdict - the manager's requeue redownloads the object in one
					// open-ended take - instead of a generic retryable error that grinds the take budget against a
					// permanent host condition.
					unhealthy = true;
					throw new RangeIgnoredException(originPath);
				}
				// On a full-object take a 200 without a Content-Range whose declared length differs from the expected size is the wrong object: the length comparison is the verdict, no hash needed after a full download.
				if (head.contentRange() == null && take.expectedSize() >= 0 && head.contentLength() != null && head.contentLength() != take.expectedSize()) {
					discardBody(head);
					future.completeExceptionally(new ObjectSizeMismatchException(head.contentLength(), take.expectedSize(), originPath));
					return;
				}
				boolean resumed = take.offset() > 0 && head.contentRange() != null;
				if (resumed) PartialResume.requireResumeStart(head.contentRange(), take.offset());
				if (consumeAndComplete(head, take.writeAt())) return;
				future.complete(destination);
				return;
			}
			if (head.status() == 503 || head.status() == 429) {
				// A throttled host answers inside its own frame: discard exactly that frame and fail only this take,
				// with the provider's Retry-After when given - the lane stays aligned and the retry ladder waits out
				// the throttle window instead of burning attempts (and the lane) against a busy bucket.
				discardBody(head);
				long retryAfterMillis = head.retryAfterSeconds() == null
						? -1
						: Math.min(Math.max(head.retryAfterSeconds(), 0), NETWORK_TIMEOUT.toSeconds()) * 1000L;
				future.completeExceptionally(new HostThrottleException(head.status(), retryAfterMillis));
				return;
			}
			discardBody(head);
			// A failed response is thrown, not completed quietly: the reader treats any failure on the connection as lost alignment and fails every pending request with it.
			throw statusFailure(head, take.offset() > 0 || take.endInclusive() >= 0);
		}
	}

	private final class DocumentRequest extends Pending<DocumentFetch> {
		private final DocumentConditional conditional;
		private final OutputStream tap;

		DocumentRequest(String path, Path destination, DocumentConditional conditional, IntConsumer chunks, OutputStream tap) {
			// Documents debit one chunk flat: their size is unknown before the head, so a large journal under-debits and
			// over-admits the requests behind it by a little - the window stays the bound, just a slightly loose one.
			super(path, destination, chunks, WIRE_CHUNK_BYTES);
			this.conditional = conditional;
			this.tap = tap;
		}

		@Override
		String headers() {
			String ifNoneMatch = conditional == null ? null : conditional.ifNoneMatchValue();
			return ifNoneMatch == null ? ACCEPT_ENCODING : "If-None-Match: " + ifNoneMatch + "\r\n" + ACCEPT_ENCODING;
		}

		@Override
		void deliver(ResponseHead head) throws IOException {
			String sha1Hex = conditional == null ? null : conditional.sha1Hex();
			if (head.status() == 304) {
				// The host matched a validator we sent - either the vouched sha1 or the host's own etag behind it, and
				// the host etag is only ever sent behind a vouch, so a 304 always means the vouched mirror is current.
				// No etag rides a 304: the caller keeps the cached one.
				if (ifNoneMatchSent()) throw new IOException("HTTP 304 without a sent If-None-Match");
				future.complete(new DocumentFetch(null, true, null));
				return;
			}
			if (head.status() == 200) {
				if (sha1Hex == null) {
					consumeBody(head, destination, 0, chunks, null, tap, true, -1L, -1L);
					future.complete(new DocumentFetch(destination, false, head.etag()));
					return;
				}
				// A conditional document's body hash is the ground truth, so a host that ignores the condition still reads as unchanged when the bytes match the expectation.
				MessageDigest hash = HashUtils.newSha1Digest();
				consumeBody(head, destination, 0, chunks, hash, tap, true, -1L, -1L);
				boolean unchanged = HexFormat.of().formatHex(hash.digest()).equals(sha1Hex);
				future.complete(new DocumentFetch(destination, unchanged, head.etag()));
				return;
			}
			// Same rule as the object path: a framed error status fails this request only.
			discardBody(head);
			future.completeExceptionally(statusFailure(head, false));
		}

		private boolean ifNoneMatchSent() {
			return conditional == null || conditional.ifNoneMatchValue() == null;
		}
	}

	private static boolean isRedirect(ResponseHead head) {
		// 304 is a 3xx that is never a redirect; it carries no Location and is answered as its own verdict.
		return head.status() >= 300 && head.status() < 400 && head.status() != 304;
	}

	// The fake authority redirects resolve against; reserved TLD, never contacted, and not our lang namespace.
	private static final String PINNED_AUTHORITY = "pinned.invalid";

	/** The re-issued GET path: the Location resolved against the current request path, authority dropped - the connection is pinned to one TLS peer. */
	private static String redirectTarget(String requestPath, ResponseHead head) throws IOException {
		if (head.location() == null || head.location().isBlank()) throw new IOException("Redirect without a Location header");
		URI resolved = URI.create("https://" + PINNED_AUTHORITY + requestPath).resolve(URI.create(head.location()));
		if (resolved.getHost() != null && !PINNED_AUTHORITY.equals(resolved.getHost()))
			throw new IOException("Cross-host redirect to " + resolved.getHost() + " is unsupported on a pinned connection: " + head.location());
		String target = resolved.getPath();
		if (target == null || target.isEmpty()) throw new IOException("Redirect Location without a path: " + head.location());
		// getPath decodes percent-escapes, so a Location carrying %0d%0a would otherwise be written raw into the request stream.
		if (target.indexOf('\r') >= 0 || target.indexOf('\n') >= 0 || target.indexOf(' ') >= 0)
			throw new IOException("Redirect Location carries a CR, LF, or space: " + head.location());
		return target;
	}

	private IOException statusFailure(ResponseHead head, boolean ranged) {
		return switch (head.status()) {
			case 401 -> new UnauthorizedException();
			case 404, 410 -> new MissingObjectException();
			case 416 -> ranged ? new StaleRangeException() : new IOException("HTTP 416 without a sent Range");
			default -> new IOException("HTTP " + head.status());
		};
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
		return new ResponseHead(head.status(), contentLength, head.headerValue("content-range"), head.headerValue("content-encoding"), head.headerValue("location"), head.headerValue("etag"), retryAfterSeconds,
				head.http10() || hasConnectionToken(connection, "close"), chunkedFraming(head.headerValue("transfer-encoding"), head.http10()), head.http10());
	}

	/** True only when the exact comma-separated token is present; a substring match would read a proxy's own "close"-containing tokens as a close. */
	private static boolean hasConnectionToken(String value, String wanted) {
		if (value == null) return false;
		for (String token : value.split(",")) {
			if (token.trim().toLowerCase(Locale.ROOT).equals(wanted)) return true;
		}
		return false;
	}

	/** A chunked token frames the body chunked, only identity tokens (or no header) frame nothing, any other token is a broken or hostile peer, and chunked on a 1.0 response is invalid. */
	private static boolean chunkedFraming(String transferEncoding, boolean http10) throws IOException {
		if (transferEncoding == null) return false;
		boolean chunked = false;
		for (String token : transferEncoding.split(",")) {
			String codings = token.trim().toLowerCase(Locale.ROOT);
			if (codings.isEmpty() || codings.equals("identity")) continue;
			if (!codings.equals("chunked")) throw new IOException("Unsupported Transfer-Encoding: " + transferEncoding);
			chunked = true;
		}
		if (chunked && http10) throw new IOException("HTTP/1.0 response with chunked framing");
		return chunked;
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
	 * Writes the body per the framing rules; a bodyless status consumes nothing. Called with a null destination to
	 * discard an error body. The framed source - Content-Length, chunked, or close - ends exactly where the next
	 * pipelined response head begins, so alignment is the frame's business, never the codec's: a decoder is free to
	 * stop at its own stream end (gzip peeks the wire via available(), which loses to a terminator still in flight),
	 * and the frame drain below consumes whatever framing bytes the decoder left behind. Truncate is only honest for a
	 * single-writer destination (documents): an object partial shares positioned writers across pipelined requests, so
	 * a truncate there would wipe bytes another writer already settled. A non-negative limit stops the copy once the
	 * decoded body passes it and still drains the frame, so the return value says whether the limit was the verdict. A
	 * non-negative {@code failPastBytes} fails the copy outright once the decoded body passes it, with no drain.
	 */
	private boolean consumeBody(ResponseHead head, Path destination, long writeOffset, IntConsumer chunkCallback, MessageDigest hash, OutputStream tap, boolean truncate, long limitBytes, long failPastBytes)
			throws IOException {
		if (head.status() == 204 || head.status() == 304) return false;
		InputStream framed;
		boolean closeFramed = false;
		if (head.chunked()) {
			framed = new ChunkedBody();
		} else if (head.contentLength() != null) {
			framed = new BoundedBody(head.contentLength());
		} else {
			if (head.status() != 200) return false;
			framed = in;
			closeFramed = true;
		}
		String encoding = head.contentEncoding() == null ? "" : head.contentEncoding().trim().toLowerCase(Locale.ROOT);
		WireCodec codec = WireCodec.negotiate(encoding);
		if (codec == null && !encoding.isEmpty()) throw new IOException("Unsupported Content-Encoding: " + head.contentEncoding());
		InputStream source = codec == null ? framed : codec.unwrap(framed);
		LimitedBody limited = limitBytes >= 0 ? new LimitedBody(source, limitBytes, false) : null;
		if (limited != null) source = limited;
		else if (failPastBytes >= 0) source = new LimitedBody(source, failPastBytes, true);
		if (closeFramed) unhealthy = true;
		transfer(source, destination, writeOffset, chunkCallback, hash, head.contentLength(), tap, truncate);
		if (framed instanceof ChunkedBody chunked) chunked.drainToFrameEnd();
		if (framed instanceof BoundedBody bounded && bounded.remaining() > 0) throw new IOException("Response body ended before the promised Content-Length");
		if (head.connectionClose()) unhealthy = true;
		return limited != null && limited.exceeded();
	}

	/**
	 * The body reads to the end of its framed source - exactly Content-Length bytes through the bounded wrapper, or EOF
	 * on a close-framed body - so a zstd body is decoded on the way in and the next pipelined response head still parses
	 * behind its exact byte count. Every write lands at its absolute file position: ranged bodies from several lanes can
	 * share one partial without coordinating, and promotion judges the assembled whole.
	 */
	// One reused read buffer per reader thread; a small Content-Length uses only the buffer's head. Five lanes pin
	// 2.5 MiB instead of allocating half a MiB of garbage per response.
	private static final ThreadLocal<byte[]> READ_BUFFERS = ThreadLocal.withInitial(() -> new byte[READ_BUFFER_BYTES]);

	private void transfer(InputStream source, Path destination, long writeOffset, IntConsumer chunkCallback, MessageDigest hash, Long compressedLength, OutputStream tap, boolean truncate) throws IOException {
		byte[] buffer = READ_BUFFERS.get();
		int bufferLength = READ_BUFFER_BYTES;
		if (compressedLength != null && compressedLength < bufferLength) bufferLength = compressedLength.intValue();
		try (OutputStream fos = destination == null ? null : truncate && writeOffset == 0 ? LocalFileWriter.open(destination) : LocalFileWriter.openAt(destination, writeOffset)) {
			int read;
			while ((read = source.read(buffer, 0, bufferLength)) >= 0) {
				if (fos != null) fos.write(buffer, 0, read);
				if (tap != null) tap.write(buffer, 0, read);
				if (hash != null) hash.update(buffer, 0, read);
				if (chunkCallback != null) chunkCallback.accept(read);
			}
		}
	}

	private void discardBody(ResponseHead head) throws IOException {
		consumeBody(head, null, 0, null, null, null, false, -1L, -1L);
	}

	/**
	 * Serves at most {@code limit} decoded bytes, then reports EOF once and remembers whether the body actually
	 * carried more: an honest body of exactly the limit reads as complete, a longer one reads as over the cap while
	 * the frame drain walks the remaining body bytes off the wire. With {@code failFast} a longer body throws instead.
	 */
	private final class LimitedBody extends InputStream {
		private final InputStream source;
		private final long limit;
		private final boolean failFast;
		private long remaining;
		private boolean exceeded;

		LimitedBody(InputStream source, long limit, boolean failFast) {
			this.source = source;
			this.limit = limit;
			this.failFast = failFast;
			this.remaining = limit;
		}

		boolean exceeded() {
			return exceeded;
		}

		@Override
		public int read() throws IOException {
			byte[] one = new byte[1];
			int read = read(one, 0, 1);
			return read < 0 ? -1 : one[0] & 0xFF;
		}

		@Override
		public int read(byte[] buffer, int offset, int length) throws IOException {
			if (remaining <= 0) {
				exceeded = source.read() >= 0;
				if (exceeded && failFast) {
					unhealthy = true;
					throw new IOException("Body ran past the " + limit + " byte object answer");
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

		@Override
		public int read() throws IOException {
			byte[] one = new byte[1];
			int read = read(one, 0, 1);
			return read < 0 ? -1 : one[0] & 0xFF;
		}

		@Override
		public int read(byte[] buffer, int offset, int length) throws IOException {
			if (remaining <= 0) return -1;
			int read = in.read(buffer, offset, (int) Math.min(length, remaining));
			if (read > 0) remaining -= read;
			return read;
		}
	}

	/**
	 * De-frames a chunked body straight off the socket: each chunk is a hex size line, its bytes, and a CRLF; a zero
	 * size ends the body behind its trailer block. The framing is exact, so the next pipelined response head still
	 * parses behind it; a stretched line or a truncated chunk is a hostile or broken peer and fails the connection.
	 */
	private final class ChunkedBody extends InputStream {
		private long chunkRemaining;
		private boolean done;

		@Override
		public int read() throws IOException {
			byte[] one = new byte[1];
			int read = read(one, 0, 1);
			return read < 0 ? -1 : one[0] & 0xFF;
		}

		@Override
		public int read(byte[] buffer, int offset, int length) throws IOException {
			if (done) return -1;
			if (chunkRemaining == 0) {
				long size = parseChunkSize(HttpHead.readLine(in));
				if (size == 0) {
					consumeTrailers();
					done = true;
					return -1;
				}
				chunkRemaining = size;
			}
			int read = in.read(buffer, offset, (int) Math.min(length, chunkRemaining));
			if (read < 0) throw new IOException("Connection ended inside a chunked body");
			chunkRemaining -= read;
			if (chunkRemaining == 0) expectCrlf();
			return read;
		}

		/**
		 * Consumes the rest of the body's frame after the decoder has hit EOF: chunk bytes it never asked for, the
		 * terminator, and the trailers. The terminator arriving after the last coding byte must still land here, so the
		 * next response head starts exactly behind this body.
		 */
		void drainToFrameEnd() throws IOException {
			while (!done) {
				if (chunkRemaining == 0) {
					long size = parseChunkSize(HttpHead.readLine(in));
					if (size == 0) {
						consumeTrailers();
						done = true;
						return;
					}
					chunkRemaining = size;
				}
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
			if (in.read() != '\r' || in.read() != '\n') throw new IOException("Chunked body is missing a chunk terminator");
		}

		/** The size line's CRLF is already consumed, so the first trailer line (empty when there are none) reads next. */
		private void consumeTrailers() throws IOException {
			int lines = 0;
			while (!HttpHead.readLine(in).isEmpty()) {
				if (++lines > MAX_HEADER_LINES) throw new IOException("Chunked trailer block exceeded " + MAX_HEADER_LINES + " lines");
			}
		}
	}

	@Override
	public void close() {
		failPending(new IOException("Server connection is closed"));
	}

	private void closeSocket() {
		try {
			socket.close();
		} catch (Exception ignored) {
		}
	}
}
