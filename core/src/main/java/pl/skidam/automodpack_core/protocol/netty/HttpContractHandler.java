package pl.skidam.automodpack_core.protocol.netty;

import static pl.skidam.automodpack_core.protocol.NetUtils.STREAM_WRITE_BYTES;
import static pl.skidam.automodpack_core.protocol.NetUtils.closeQuietly;
import static pl.skidam.automodpack_core.protocol.NetworkTimings.TRANSFER_WRITE_STALL_TIMEOUT;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.airlift.compress.zstd.ZstdCompressor;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.concurrent.Future;

import pl.skidam.automodpack_core.auth.AccessVerdict;
import pl.skidam.automodpack_core.auth.AuthorizationGate;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.protocol.ContractRoutes;
import pl.skidam.automodpack_core.protocol.NetworkTimings;
import pl.skidam.automodpack_core.protocol.WireCodec;

/**
 * Serves the URL contract with hand-rolled HTTP/1.1: one in-flight response, keep-alive by default, held heads under
 * 512 KiB, and the first request block under the hostile-junk 8 KiB cap.
 */
public class HttpContractHandler extends ChannelInboundHandlerAdapter {
	private static final Logger LOGGER = LogManager.getLogger(HttpContractHandler.class);

	// Tripwire past any real header block: only the unterminated tail is bounded, and only a broken client touches it.
	private static final int MAX_HEADER_BLOCK_BYTES = 8 * 1024;

	// The cap on heads held while a body streams: the client's whole 2048-request pipeline at ~250 bytes each fits.
	private static final int MAX_HELD_REQUEST_BYTES = 512 * 1024;

	// One input chunk plus one output frame is a gzip response's resident encoding state.
	private static final int COMPRESS_INPUT_CHUNK = 256 * 1024;
	// zstd sends each write's slice as one independent frame; RFC 8878 decoders read frames back to back (aircompressor
	// 2.0.3, 2.0.3-1 and 2.0.3-2 all decode 97 sliced jars). The stream encoder held back ~4 MiB of input, so a 4 MiB
	// take left as one write that outlived the stall fuse on slow uplinks. Receipt over those 96 MiB, warm, one thread:
	// ratio 1.0695x to 1.0657x, 360 vs 332 MB/s on pure-Java 17, ~1.1 GB/s through the fork's native libzstd on Java
	// 22+, whose first call prints a restricted-method warning unless the JVM runs with
	// --enable-native-access=ALL-UNNAMED.
	private static final ZstdCompressor ZSTD_SLICES = new ZstdCompressor();
	private static final ThreadLocal<byte[]> SLICE_INPUT_BUFFERS = ThreadLocal
			.withInitial(() -> new byte[STREAM_WRITE_BYTES]);
	private static final ThreadLocal<byte[]> SLICE_FRAME_BUFFERS = ThreadLocal
			.withInitial(() -> new byte[ZSTD_SLICES.maxCompressedLength(STREAM_WRITE_BYTES)]);
	private static final byte[] CRLF = {'\r', '\n'};
	private static final byte[] FINAL_CHUNK = {'0', '\r', '\n', '\r', '\n'};

	// Reformatted only when the wall-clock second moves; a response at worst carries a date one second old.
	private static final DateTimeFormatter HTTP_DATE_FORMAT = DateTimeFormatter
			.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.ROOT)
			.withZone(ZoneOffset.UTC);
	private static volatile HttpDate httpDate = new HttpDate(-1, "");

	private static final String BEARER_PREFIX = "Bearer ";
	private static final Pattern HTTP_VERSION = Pattern.compile("HTTP/\\d\\.\\d");
	/** RFC 9110 §5.6.2: what a method or field name may hold. */
	private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
	/** Any control character a field value may not hold; a tab is legal (RFC 9110 §5.5). */
	private static final Pattern CONTROL = Pattern.compile("[\\x00-\\x08\\x0A-\\x1F\\x7F]");
	private static final Pattern NOT_A_HOST = Pattern.compile("[\\s/?#@]");
	private static final Pattern ABSOLUTE_TARGET = Pattern.compile("(?i)https?://[^/?#]*");
	/** Methods this server knows but serves on no route: 405, where an unknown one is 501 (RFC 9110 §9.1). */
	private static final Set<String> REFUSED_METHODS = Set
			.of("POST", "PUT", "DELETE", "PATCH", "CONNECT", "OPTIONS", "TRACE");
	/** The fields read here that a sender may split over several lines (RFC 9110 §5.3), and those it may send only once. */
	private static final Set<String> LIST_FIELDS = Set.of("connection", "if-none-match", "te", "accept-encoding");
	private static final Set<String> SINGLE_FIELDS = Set
			.of("host", "range", "if-range", "authorization", "content-length", "transfer-encoding");

	private static final String STATUS_200 = "200 OK";
	private static final String STATUS_206 = "206 Partial Content";
	private static final String STATUS_304 = "304 Not Modified";
	private static final String STATUS_400 = "400 Bad Request";
	private static final String STATUS_401 = "401 Unauthorized";
	private static final String STATUS_404 = "404 Not Found";
	private static final String STATUS_405 = "405 Method Not Allowed";
	private static final String STATUS_431 = "431 Request Header Fields Too Large";
	private static final String STATUS_501 = "501 Not Implemented";
	private static final String STATUS_505 = "505 HTTP Version Not Supported";
	private static final String STATUS_416 = "416 Range Not Satisfiable";
	private static final String STATUS_503 = "503 Service Unavailable";
	// A lagging server tick thread is transient; the contract's client maps 503 with Retry-After to a throttled retry.
	private static final String AUTH_RETRY_AFTER_SECONDS = Integer.toString(NetworkTimings.AUTH_RETRY_AFTER_SECONDS);

	private static final String CONTENT_TYPE = "application/octet-stream";

	private final NettyServer server;
	private final Executor diskReads;
	private final AuthorizationGate authorizationGate;
	private final long fuseTickSeconds;
	private final long stallSeconds;
	private final boolean advertiseOnly;
	private final ActivityTracker tracker;
	private ByteBuf cumulation;
	private ActivityTracker.Span inFlightSpan;
	private StreamedBody activeStream;
	/** The last response is written: whatever the peer still sends is never served (RFC 9112 §9.6). */
	private boolean closing;

	public HttpContractHandler(NettyServer server, Executor diskReads, boolean advertiseOnly) {
		this(server, diskReads, NetworkTimings.STALL_FUSE_TICK_SECONDS, TRANSFER_WRITE_STALL_TIMEOUT.toSeconds(),
				advertiseOnly);
	}

	HttpContractHandler(NettyServer server, Executor diskReads, long fuseTickSeconds, long stallSeconds,
			boolean advertiseOnly) {
		this.server = server;
		this.diskReads = diskReads;
		this.authorizationGate = server.authorizationGate();
		this.fuseTickSeconds = fuseTickSeconds;
		this.stallSeconds = stallSeconds;
		this.advertiseOnly = advertiseOnly;
		this.tracker = server.activityTracker();
	}

	@Override
	public void channelRead(ChannelHandlerContext ctx, Object msg) {
		if (!(msg instanceof ByteBuf input)) {
			ctx.fireChannelRead(msg);
			return;
		}

		try {
			if (closing) return;
			// Refused before the write, so the bytes we are about to reject are never buffered.
			if (!accumulate(input)) {
				rejectUnparseable(ctx, MAX_HELD_REQUEST_BYTES);
				return;
			}
			if (activeStream == null) serveLoop(ctx);
			else syncAutoRead(ctx);
		} finally {
			input.release();
		}
	}

	@Override
	public void channelReadComplete(ChannelHandlerContext ctx) {
		if (cumulation != null) cumulation.discardSomeReadBytes();
	}

	@Override
	public void channelWritabilityChanged(ChannelHandlerContext ctx) {
		// Writability is both the stream scheduler's tick and the request pipeline's gate.
		syncAutoRead(ctx);
		if (mayServe(ctx)) {
			if (activeStream != null) activeStream.pump();
			else serveLoop(ctx);
		}
		ctx.fireChannelWritabilityChanged();
	}

	@Override
	public void channelInactive(ChannelHandlerContext ctx) {
		LOGGER.debug(
				"HTTP contract connection closed: streaming={} pendingHeaders={}B", activeStream != null,
				cumulation == null ? 0 : cumulation.readableBytes());
		if (inFlightSpan != null) tracker.complete(inFlightSpan, ActivityTracker.STATUS_DROPPED, inFlightSpan.bytes());
		inFlightSpan = null;
		cleanup();
	}

	@Override
	public void handlerRemoved(ChannelHandlerContext ctx) {
		cleanup();
	}

	private void cleanup() {
		if (activeStream != null) activeStream.stop();
		if (cumulation != null) {
			cumulation.release();
			cumulation = null;
		}
	}

	@Override
	public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
		if (benignDisconnect(cause)) LOGGER.debug("HTTP contract connection closed: {}", cause.toString());
		else LOGGER.error("The HTTP contract connection failed; closing it", cause);
		ctx.close();
	}

	/** A client hang-up, reset, or TLS close_notify is the usual end of a lane, not a hosting failure. */
	private static boolean benignDisconnect(Throwable cause) {
		for (Throwable t = cause; t != null; t = t.getCause()) {
			if (t instanceof ClosedChannelException) return true;
			String message = t.getMessage();
			if (message == null) continue;
			String text = message.toLowerCase(Locale.ROOT);
			if (text.contains("connection reset") || text.contains("broken pipe") || text.contains("closed")
					|| text.contains("forcibly closed") || text.contains("connection timed out")
					|| text.contains("close_notify")) {
				return true;
			}
		}
		return false;
	}

	@Override
	public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
		// The all-idle reap; a live stream completes writes well inside this window.
		if (evt instanceof IdleStateEvent idle) {
			LOGGER.debug(
					"HTTP contract connection went idle ({}); closing it. streaming={}", idle.state(),
					activeStream != null);
			ctx.close();
			return;
		}
		super.userEventTriggered(ctx, evt);
	}

	/** Buffers one read, or answers false when it would overrun the held cap; the cap is checked before any growth. */
	private boolean accumulate(ByteBuf input) {
		int held = cumulation == null ? 0 : cumulation.readableBytes();
		int required = held + input.readableBytes();
		if (required > MAX_HELD_REQUEST_BYTES) return false;

		if (cumulation == null) {
			cumulation = Unpooled.buffer(Math.min(required + 64, MAX_HEADER_BLOCK_BYTES + 1));
		} else if (cumulation.writableBytes() < input.readableBytes()) {
			// Clamped so a doubling growth spurt never allocates past the cap it is about to enforce.
			ByteBuf grown = Unpooled.buffer(Math.min(Math.max(held * 2, required), MAX_HELD_REQUEST_BYTES));
			grown.writeBytes(cumulation);
			cumulation.release();
			cumulation = grown;
		}
		cumulation.writeBytes(input);
		return true;
	}

	private void serveLoop(ChannelHandlerContext ctx) {
		while (mayServe(ctx) && activeStream == null && !closing && cumulation != null) {
			skipEmptyLines(cumulation);
			int headerEnd = headerEnd(cumulation);
			// The cap binds the block whether or not a terminator arrived: junk followed by a terminator must find no
			// richer welcome than an unterminated trickle.
			if (headerEnd < 0 || headerEnd > MAX_HEADER_BLOCK_BYTES) {
				if (headerEnd > MAX_HEADER_BLOCK_BYTES || cumulation.readableBytes() > MAX_HEADER_BLOCK_BYTES) {
					rejectUnparseable(ctx, MAX_HEADER_BLOCK_BYTES);
				}
				break;
			}
			if (!handleRequest(ctx, headerEnd)) break;
		}
		syncAutoRead(ctx);
	}

	/** The one backpressure gate: parsing, serving, and socket reads all stop while the outbound queue is backed up. */
	private static boolean mayServe(ChannelHandlerContext ctx) {
		return ctx.channel().isActive() && ctx.channel().isWritable();
	}

	/** Applies the backpressure gate to socket reads; channelWritabilityChanged resumes both reads and serving. */
	private void syncAutoRead(ChannelHandlerContext ctx) {
		boolean read = mayServe(ctx);
		ChannelConfig config = ctx.channel().config();
		if (config.isAutoRead() != read) config.setAutoRead(read);
	}

	private void rejectUnparseable(ChannelHandlerContext ctx, int capBytes) {
		LOGGER.warn(
				"HTTP request header block exceeded {} bytes (streaming={}, pending={}B); closing the connection",
				capBytes, activeStream != null, cumulation == null ? 0 : cumulation.readableBytes());
		if (activeStream != null) {
			// A response is half sent, so no status can follow it.
			ctx.close();
			return;
		}
		finish(ctx, tracker.start(String.valueOf(addressOf(ctx.channel()))), Reply.of(STATUS_431), false);
	}

	private boolean handleRequest(ChannelHandlerContext ctx, int headerEnd) {
		ActivityTracker.Span span = tracker.start(String.valueOf(addressOf(ctx.channel())));
		String request = cumulation.readCharSequence(headerEnd, StandardCharsets.UTF_8).toString();
		cumulation.skipBytes(4);

		String[] lines = request.split("\r\n", -1);
		String[] requestLine = lines[0].split(" ");
		if (requestLine.length != 3 || !HTTP_VERSION.matcher(requestLine[2]).matches()
				|| !TOKEN.matcher(requestLine[0]).matches()) {
			LOGGER.warn("Unparseable HTTP request; closing the connection");
			return finish(ctx, span, Reply.of(STATUS_400), false);
		}
		if (!requestLine[2].startsWith("HTTP/1.")) return finish(ctx, span, Reply.of(STATUS_505), false);
		RequestHead head = parseHead(lines, requestLine);
		if (head == null) return finish(ctx, span, Reply.of(STATUS_400), false);

		if (!head.method().equals("GET") && !head.method().equals("HEAD")) {
			String refusal = REFUSED_METHODS.contains(head.method()) ? STATUS_405 : STATUS_501;
			return finish(ctx, span, Reply.of(refusal), head.keepAlive());
		}

		// The contract paths carry no encoding, so a percent-encoded target cannot name a route.
		if (head.target().indexOf('%') >= 0) return finish(ctx, span, Reply.of(STATUS_400), false);

		String key = ContractRoutes.key(head.target());
		span.routeKey = key;

		if (ContractRoutes.ADVERTISE_KEY.equals(key)) {
			return serveAdvertised(ctx, head, span, server.advertisePayload());
		}
		// Wherever the advertisement is served its signature is too, with or without a published pack.
		if (ContractRoutes.ADVERTISE_SIGNATURE_KEY.equals(key)) {
			return serveAdvertised(ctx, head, span, server.advertiseSignaturePayload());
		}

		// Signed and unauthenticated like the advertisement, so a client can check identity before it sends a secret.
		if (ContractRoutes.HEAD_SIGNATURE_KEY.equals(key)) return serveDocument(ctx, head, key, span);

		if (advertiseOnly) return finish(ctx, span, Reply.of(STATUS_404), head.keepAlive());

		SocketAddress address = addressOf(ctx.channel());
		String bearer = bearerOf(head.authorization());
		AccessVerdict verdict = authorizationGate.evaluate(bearer, address);
		if (verdict == AccessVerdict.UNAVAILABLE) {
			// A lagging server tick thread is transient: a short Retry-After keeps a still-authorized player retrying.
			return finish(ctx, span, new Reply(STATUS_503, 0, null, null, null, AUTH_RETRY_AFTER_SECONDS), false);
		}
		if (verdict == AccessVerdict.DENIED) {
			if (bearer == null) {
				LOGGER.warn("Rejecting a modpack download request from {} without a bearer secret", address);
			}
			return finish(ctx, span, Reply.of(STATUS_401), false);
		}
		if (bearer != null) span.actor = authorizationGate.actor(bearer);

		return serveRequest(ctx, head, key, span);
	}

	private static String bearerOf(String authorization) {
		// The scheme is case-insensitive (RFC 9110 §11.1).
		if (authorization == null || !authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())
				|| authorization.length() == BEARER_PREFIX.length()) {
			return null;
		}
		return authorization.substring(BEARER_PREFIX.length());
	}

	/** What a response head states. The length is unsaid for a coded body, which is chunked, and when negative. */
	private record Reply(
			String status,
			long length,
			String etag,
			String contentRange,
			BodyCoding coding,
			String retryAfter) {
		static Reply of(String status) {
			return new Reply(status, 0, null, null, null, null);
		}

		int statusNumber() {
			return Integer.parseInt(status.substring(0, 3));
		}
	}

	/** Sends the body bytes a reply was selected for, from {@code offset}; answers whether the next request may be served now. */
	@FunctionalInterface
	private interface BodySender {
		boolean send(Reply reply, long offset);
	}

	/** The advertisement and its signature: small, unauthenticated, uncompressed, and 404 until the host advertises. */
	private boolean serveAdvertised(
			ChannelHandlerContext ctx,
			RequestHead head,
			ActivityTracker.Span span,
			byte[] payload) {
		if (payload == null) return finish(ctx, span, Reply.of(STATUS_404), head.keepAlive());
		Reply reply = new Reply(STATUS_200, payload.length, null, null, null, null);
		if (head.method().equals("HEAD")) return finish(ctx, span, reply, head.keepAlive());
		return sendWhole(ctx, span, reply, Unpooled.wrappedBuffer(payload), head.keepAlive());
	}

	/**
	 * Resolves conditional validation, byte range selection, zero-length shortcuts, transfer/content coding, and
	 * {@code HEAD} responses for both disk-streamed objects and in-memory reserved documents; {@code body} only runs
	 * for a response that carries bytes.
	 */
	private boolean serveRepresentation(
			ChannelHandlerContext ctx,
			RequestHead head,
			ActivityTracker.Span span,
			long total,
			String validator,
			boolean allowRangedCoding,
			BodySender body) {
		boolean get = head.method().equals("GET");
		if (head.ifNoneMatch() != null && ifNoneMatchMatches(head.ifNoneMatch(), validator)) {
			// Its ETag is the one the 200 would carry. A length would have to be that 200's too, which a coded one never knew.
			String etag = entityTag(validator, total > 0 && head.http11() ? BodyCoding.offered(head, true) : null);
			return finish(ctx, span, new Reply(STATUS_304, -1, etag, null, null, null), head.keepAlive());
		}
		// RFC 9110 §14.2: Range is defined for GET alone and ignored on any other method.
		ByteRange range = get ? selectedRange(head, validator, total) : null;
		if (range != null && !range.satisfiable) {
			return finish(ctx, span, new Reply(STATUS_416, 0, null, "bytes */" + total, null, null), head.keepAlive());
		}
		long offset = range == null ? 0 : range.start;
		long length = range == null ? total : range.endInclusive - range.start + 1;
		// Plain negotiation: a known offer encodes the body; no header, an unknown or q-zeroed offer, or HTTP/1.0 means
		// identity. Receipt: zstd -3 over 183 real jars (188 MiB) gives 1.16x (gzip 1.13x), worth ~14% of served bytes,
		// while zstd slices (~360 MB/s per reader on pure-Java 17) outrun a gigabit drain. A range is always of the
		// identity bytes (RFC 9110 §14.4 counts Content-Range in the representation, coding included), so a ranged
		// answer compresses only as a hop-by-hop transfer coding its request asked for in TE (RFC 9110 §10.1.4).
		boolean codable = length > 0 && head.http11() && (range == null || allowRangedCoding);
		BodyCoding coding = codable ? BodyCoding.offered(head, range == null) : null;
		Reply reply = new Reply(
				range == null ? STATUS_200 : STATUS_206, length, entityTag(validator, coding),
				range == null ? null : "bytes " + range.start + "-" + range.endInclusive + "/" + total, coding, null);
		if (length == 0 || !get) return finish(ctx, span, reply, head.keepAlive());
		return body.send(reply, offset);
	}

	/**
	 * RFC 9110 §8.8.3.3: content-coded bytes are another representation, so they never share the strong tag of the plain
	 * ones. The weak tag still validates, and no range is ever continued on it. A transfer coding changes nothing.
	 */
	private static String entityTag(String validator, BodyCoding coding) {
		return (coding != null && !coding.transfer() ? "W/\"" : "\"") + validator + "\"";
	}

	/** The two request paths after routing: the reserved documents from the generation snapshot, objects streamed from disk. */
	private boolean serveRequest(ChannelHandlerContext ctx, RequestHead head, String key, ActivityTracker.Span span) {
		if (GenerationHosting.HEAD_DOCUMENT_KEY.equals(key) || GenerationHosting.JOURNAL_KEY.equals(key)) {
			return serveDocument(ctx, head, key, span);
		}
		// Hosting validated every key at publication; the streamed open re-checks the size on the reader pool.
		GenerationHosting.HostedObject hosted = server.hosted(key).orElse(null);
		if (hosted == null) return finish(ctx, span, Reply.of(STATUS_404), head.keepAlive());
		return serveRepresentation(ctx, head, span, hosted.size(), key, true, (reply, offset) -> {
			inFlightSpan = span;
			activeStream = new StreamedBody(ctx, hosted.file(), reply, offset, hosted.size(), head.keepAlive(), span);
			activeStream.start();
			return false;
		});
	}

	/** The reserved documents are already in memory in every coding, so this route never opens a file or compresses per request. */
	private boolean serveDocument(ChannelHandlerContext ctx, RequestHead head, String key, ActivityTracker.Span span) {
		CachedDocument document = server.document(key);
		if (document == null) return finish(ctx, span, Reply.of(STATUS_404), head.keepAlive());
		return serveRepresentation(ctx, head, span, document.length(), document.etag(), false, (reply, offset) -> {
			ByteBuf body;
			if (reply.coding() == null) {
				body = Unpooled.wrappedBuffer(document.raw(), (int) offset, (int) reply.length());
			} else {
				byte[] encoded = document.encoded(reply.coding().codec());
				body = chunkFrame(ctx, encoded, encoded.length, true);
			}
			return sendWhole(ctx, span, reply, body, head.keepAlive());
		});
	}

	/** Head and body in one write; the tracker counts the body as it goes on the wire. */
	private boolean sendWhole(
			ChannelHandlerContext ctx,
			ActivityTracker.Span span,
			Reply reply,
			ByteBuf body,
			boolean keepAlive) {
		tracker.complete(span, reply.statusNumber(), body.readableBytes());
		return write(
				ctx, ctx.alloc().compositeBuffer(2).addComponents(true, responseHead(reply, !keepAlive), body),
				keepAlive);
	}

	/**
	 * A head without a body: a HEAD's Content-Length still states what a GET would have sent (RFC 9110), but no bytes were
	 * served, so the tracker records 0.
	 */
	private boolean finish(ChannelHandlerContext ctx, ActivityTracker.Span span, Reply reply, boolean keepAlive) {
		tracker.complete(span, reply.statusNumber(), 0);
		return write(ctx, responseHead(reply, !keepAlive), keepAlive);
	}

	private boolean write(ChannelHandlerContext ctx, ByteBuf response, boolean keepAlive) {
		ChannelFuture written = ctx.writeAndFlush(response);
		if (!keepAlive) {
			closing = true;
			written.addListener(ChannelFutureListener.CLOSE);
		}
		return keepAlive;
	}

	/** One HTTP chunk carrying {@code length} encoded bytes, closed by the final chunk when it ends the body. */
	private static ByteBuf chunkFrame(ChannelHandlerContext ctx, byte[] encoded, int length, boolean last) {
		byte[] sizeLine = (Integer.toHexString(length) + "\r\n").getBytes(StandardCharsets.US_ASCII);
		ByteBuf frame = ctx.alloc().buffer(sizeLine.length + length + CRLF.length + (last ? FINAL_CHUNK.length : 0));
		frame.writeBytes(sizeLine);
		frame.writeBytes(encoded, 0, length);
		frame.writeBytes(CRLF);
		if (last) frame.writeBytes(FINAL_CHUNK);
		return frame;
	}

	private static void readFully(FileChannel channel, ByteBuffer target, long position) throws IOException {
		while (target.hasRemaining()) {
			int read = channel.read(target, position);
			if (read < 0) throw new IOException("File ended before the response was fully streamed");
			position += read;
		}
	}

	record RequestHead(
			String method,
			String target,
			boolean http11,
			boolean keepAlive,
			String ifNoneMatch,
			String range,
			String ifRange,
			String te,
			String authorization,
			String acceptEncoding) {}

	/**
	 * Null means RFC 9112 rejects the block with 400: a line that is no field, a field that may come once coming twice, a
	 * missing or impossible Host. A declared body is refused too, because it would become the next head and desync a proxy.
	 */
	static RequestHead parseHead(String[] lines, String[] requestLine) {
		boolean http11 = !requestLine[2].equals("HTTP/1.0");
		Map<String, String> fields = new HashMap<>();
		for (int i = 1; i < lines.length; i++) {
			String line = lines[i];
			if (line.isEmpty()) continue;
			int colon = line.indexOf(':');
			// The token rule also refuses a folded line and whitespace before the colon.
			if (colon < 0 || !TOKEN.matcher(line.substring(0, colon)).matches()
					|| CONTROL.matcher(line).find(colon + 1)) {
				return null;
			}
			String name = line.substring(0, colon).toLowerCase(Locale.ROOT);
			String value = line.substring(colon + 1).trim();
			if (LIST_FIELDS.contains(name)) {
				fields.merge(name, value, (first, next) -> first + ", " + next);
			} else if (SINGLE_FIELDS.contains(name) && fields.put(name, value) != null) {
				return null;
			}
		}
		if (fields.containsKey("transfer-encoding") || !fields.getOrDefault("content-length", "0").equals("0")) {
			return null;
		}
		String host = fields.get("host");
		// HTTP/1.0 predates the requirement.
		if (host == null ? http11 : NOT_A_HOST.matcher(host).find()) return null;
		List<String> options = Arrays.stream(fields.getOrDefault("connection", "").split(","))
				.map(option -> option.trim().toLowerCase(Locale.ROOT))
				.toList();
		return new RequestHead(
				requestLine[0], ABSOLUTE_TARGET.matcher(requestLine[1]).replaceFirst(""), http11,
				http11 && !options.contains("close"), fields.get("if-none-match"), fields.get("range"),
				fields.get("if-range"),
				// Without its connection option the TE is another hop's, forwarded by one that may not undo the coding.
				options.contains("te") ? fields.get("te") : null, fields.get("authorization"),
				fields.get("accept-encoding"));
	}

	/** RFC 9110 §8.8.3.2 weak comparison: any listed validator (or {@code *}) matches; the quotes and an optional {@code W/} are never part of the opaque value. */
	private static boolean ifNoneMatchMatches(String header, String opaque) {
		for (String part : header.split(",")) {
			String candidate = part.trim();
			if (candidate.equals("*")) return true;
			if (candidate.startsWith("W/")) candidate = candidate.substring(2).trim();
			if (candidate.length() >= 2 && candidate.startsWith("\"") && candidate.endsWith("\"")) {
				candidate = candidate.substring(1, candidate.length() - 1);
			}
			if (candidate.equals(opaque)) return true;
		}
		return false;
	}

	/**
	 * One streamed response: the loop never blocks, reads keep two buffers in flight, and the fuse closes a peer that
	 * completes no write for {@code stallSeconds}. Only the file channel, compressor and frame buffer leave the loop.
	 */
	private final class StreamedBody {
		private final ChannelHandlerContext ctx;
		private final Path path;
		private final Reply reply;
		private final WireCodec codec; // null streams identity with an exact Content-Length
		private final long offset;
		private final long expectedTotal; // the stat the head promised; the open must agree or the stream fails
		private final boolean keepAlive;
		private final ActivityTracker.Span span;
		private int recordedStatus; // what the activity log says of a stream that ends

		// Both cross threads: the open and the close run off the loop, and the loop aborts a stream a read task drives.
		private volatile FileChannel file; // opened off the loop before the head is promised
		private volatile OutputStream compressor; // gzip's stream: read tasks write it while reading, the loop closes it when idle
		private ExposedByteArrayOutputStream frames; // its sink, drained on every emitted frame; read tasks only
		private long flushed; // compressed wire bytes emitted so far; read tasks only
		private long fileRemaining; // loop mirror of the file bytes left
		private long sent; // completed wire bytes: the tracker's progress and the fuse's counter
		private long stallDeadlineNanos = Long.MAX_VALUE;
		private int draining; // buffers handed to the socket and not yet fully written
		private boolean reading; // a read task is queued or running
		private boolean installed; // the response head is written; pump stays inert before that
		private boolean eof; // the file has no bytes left
		private boolean done; // finished or failed; loop only, a read task sees the closed file instead
		private ScheduledFuture<?> fuse;

		StreamedBody(ChannelHandlerContext ctx, Path path, Reply reply, long offset, long expectedTotal,
				boolean keepAlive, ActivityTracker.Span span) {
			this.ctx = ctx;
			this.path = path;
			this.reply = reply;
			this.codec = reply.coding() == null ? null : reply.coding().codec();
			this.offset = offset;
			this.expectedTotal = expectedTotal;
			this.fileRemaining = reply.length();
			this.keepAlive = keepAlive;
			this.span = span;
			this.recordedStatus = reply.statusNumber();
		}

		/** Opens the file off the loop, then writes the head and streams; a missing object answers 404, any other open failure 503. */
		void start() {
			armFuse();
			try {
				diskReads.execute(this::open);
			} catch (RejectedExecutionException rejected) {
				// The read pool is gone, so no body can open: end the response here instead of leaving its span in flight.
				fail(rejected);
			}
		}

		private void open() {
			FileChannel opened;
			try {
				opened = openVerified();
			} catch (GenerationSwapped swapped) {
				// A publish swapped the file between the stat and the open; serving would mix generations, so die loudly and let the client retry into the new one.
				submit(() -> {
					recordedStatus = 404;
					fail(swapped);
				});
				return;
			} catch (Throwable openFailure) {
				if (!(openFailure instanceof NoSuchFileException)) {
					LOGGER.warn(
							"Cannot open a hosted file for streaming; answering 503 so the client retries",
							openFailure);
				}
				String openFailureStatus = openFailure instanceof NoSuchFileException ? STATUS_404 : STATUS_503;
				submit(() -> {
					if (done) return;
					stop();
					finish(ctx, span, Reply.of(openFailureStatus), keepAlive);
					activeStream = null;
					inFlightSpan = null;
					if (keepAlive && ctx.channel().isActive()) serveLoop(ctx);
				});
				return;
			}
			file = opened;
			try {
				ctx.executor().execute(() -> install(opened));
			} catch (RejectedExecutionException rejected) {
				// The loop is gone, so nothing can drive the stream; close the open instead of leaking it.
				closeQuietly(opened);
			}
		}

		private void submit(Runnable task) {
			try {
				ctx.executor().execute(task);
			} catch (RejectedExecutionException rejected) {
				// The loop is gone; the channel owns the span's end and there is nothing left to drive.
			}
		}

		private void install(FileChannel opened) {
			if (done || file != opened || !ctx.channel().isActive()) {
				// A disconnect raced the open: the channel went away before the stream was installed.
				closeQuietly(opened);
				return;
			}
			ctx.writeAndFlush(responseHead(reply, !keepAlive)).addListener(future -> {
				if (future.isSuccess()) {
					installed = true;
					pump();
				} else {
					fail(causeOf(future));
				}
			});
		}

		private FileChannel openVerified() throws IOException {
			FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
			try {
				// The swap is reported once by the loop's fail path, which records the 404 and completes the span.
				if (channel.size() != expectedTotal) {
					throw new GenerationSwapped(
							"The file changed size between the stat and the open: expected " + expectedTotal
									+ " bytes");
				}
				return channel;
			} catch (IOException e) {
				closeQuietly(channel);
				throw e;
			}
		}

		private void armFuse() {
			stallDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(stallSeconds);
			fuse = ctx.executor()
					.scheduleWithFixedDelay(this::checkFuse, fuseTickSeconds, fuseTickSeconds, TimeUnit.SECONDS);
		}

		private void pump() {
			if (!installed || done || eof || reading || draining >= 2 || !mayServe(ctx)) return;
			reading = true;
			long position = offset + (reply.length() - fileRemaining);
			long remaining = fileRemaining;
			try {
				diskReads.execute(() -> read(position, remaining));
			} catch (RejectedExecutionException rejected) {
				// The read pool is gone, so no chunk can follow: end the response here instead of leaving it half-done.
				reading = false;
				complete(rejected);
			}
		}

		private void read(long position, long remaining) {
			FileChannel channel = file;
			if (channel == null) {
				// The response died before this task ran, so no chunk will follow: the encoder is the only state left.
				closeEncoder();
				return;
			}
			ByteBuf out = null;
			try {
				int chunk = (int) Math.min((long) STREAM_WRITE_BYTES, remaining);
				long consumed = chunk;
				if (codec == null) {
					out = ctx.alloc().heapBuffer(chunk, chunk);
					readFully(channel, out.nioBuffer(0, chunk), position);
					out.writerIndex(chunk);
				} else if (codec == WireCodec.ZSTD) {
					byte[] input = SLICE_INPUT_BUFFERS.get();
					readFully(channel, ByteBuffer.wrap(input, 0, chunk), position);
					byte[] frame = SLICE_FRAME_BUFFERS.get();
					int frameLength = ZSTD_SLICES.compress(input, 0, chunk, frame, 0, frame.length);
					flushed += frameLength;
					tracker.progress(span, flushed);
					out = chunkFrame(ctx, frame, frameLength, chunk == remaining);
				} else {
					consumed = gzip(channel, position, remaining);
					flushed += frames.size();
					out = chunkFrame(ctx, frames.buffer(), frames.size(), consumed == remaining);
					frames.reset();
				}
				ByteBuf delivered = out;
				long taken = consumed;
				ctx.executor().execute(() -> deliver(delivered, taken, taken == remaining));
			} catch (Throwable readFailure) {
				if (out != null) out.release();
				closeEncoder(); // a failed read never reaches its last chunk, so its zlib Deflater would wait for the GC
				submit(() -> fail(readFailure));
			}
		}

		/** Feeds the response's one continuous gzip stream until a write's worth of coded bytes waits; answers the file bytes taken. */
		private long gzip(FileChannel channel, long position, long remaining) throws IOException {
			if (compressor == null) {
				// Size small files tightly so 2 KiB configs do not allocate 512 KiB.
				frames = new ExposedByteArrayOutputStream(
						(int) Math.max(4096, Math.min(remaining + 1024, STREAM_WRITE_BYTES)));
				compressor = codec.wrap(frames);
			}
			byte[] input = SLICE_INPUT_BUFFERS.get();
			long consumed = 0;
			do {
				int chunk = (int) Math.min((long) COMPRESS_INPUT_CHUNK, remaining - consumed);
				readFully(channel, ByteBuffer.wrap(input, 0, chunk), position + consumed);
				compressor.write(input, 0, chunk);
				consumed += chunk;
				if (consumed == remaining) compressor.close(); // flushes the encoder's tail into the frame buffer
				tracker.progress(span, flushed + frames.size());
			} while (consumed < remaining && frames.size() < STREAM_WRITE_BYTES);
			return consumed;
		}

		/** Writes one delivered chunk; its completion is both the fuse's progress and the depth window's refill. */
		private void deliver(ByteBuf out, long consumed, boolean last) {
			if (done) {
				out.release();
				closeEncoder(); // the response died while this read ran, so no later read will close the encoder
				return;
			}
			fileRemaining -= consumed;
			if (last) eof = true;
			reading = false;
			draining++;
			int wireBytes = out.readableBytes();
			ctx.writeAndFlush(out).addListener(future -> {
				sent += wireBytes;
				stallDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(stallSeconds);
				draining--;
				// Identity's one progress report, taken where sent is exact; negotiated reports from its read loop instead.
				if (codec == null) tracker.progress(span, sent);
				if (done) return;
				if (!future.isSuccess()) {
					fail(causeOf(future));
					return;
				}
				if (eof && draining == 0) complete(null);
				else pump();
			});
			pump();
		}

		private void checkFuse() {
			// Signed subtraction keeps an arm across the nanoTime wrap and still reads as elapsed time.
			if (!done && System.nanoTime() - stallDeadlineNanos >= 0) {
				fail(new IOException("Write stalled: the peer stopped draining the connection"));
			}
		}

		private void fail(Throwable failure) {
			if (done) return;
			if (benignDisconnect(failure)) {
				LOGGER.debug(
						"The streamed response to {} ended mid-body ({} bytes sent): {}", span.routeKey, sent,
						failure.toString());
			} else {
				LOGGER.error("The streamed response to {} died mid-body ({} bytes sent)", span.routeKey, sent, failure);
			}
			complete(failure);
		}

		private void complete(Throwable failure) {
			stop();
			tracker.complete(span, recordedStatus, sent);
			activeStream = null;
			// An idle keep-alive handler must not hold the finished span; the next request installs its own.
			inFlightSpan = null;
			if (failure == null && keepAlive && ctx.channel().isActive()) serveLoop(ctx);
			else ctx.channel().close();
		}

		/** Disconnect cleanup: everything the loop can no longer drive goes away with the channel. */
		private void stop() {
			done = true;
			if (fuse != null) fuse.cancel(false);
			closeQuietly(file);
			file = null;
			// A queued or running read owns the encoder and frees it once the abort reaches it; otherwise close it here,
			// because a live zlib Deflater must never outlive its response.
			if (!reading) closeEncoder();
		}

		/** Releases the codec's continuous stream; only the last chunk and the abort paths ever end it. */
		private void closeEncoder() {
			OutputStream encoder = compressor;
			compressor = null;
			closeQuietly(encoder);
		}
	}

	/**
	 * How a body is coded on the wire. A content coding changes the representation a client stores and caches; a
	 * transfer coding is undone by the next hop (RFC 9110 §10.1.4), which is the only way a range of identity bytes may
	 * travel compressed. Null is identity with an exact length.
	 */
	record BodyCoding(WireCodec codec, boolean transfer) {
		/**
		 * The coding a request asked for: a TE offer first, because a transfer coding leaves every hop the plain
		 * representation and tells the client whether its TE arrived; Accept-Encoding only for a whole body.
		 */
		static BodyCoding offered(RequestHead head, boolean whole) {
			WireCodec transfer = WireCodec.negotiate(head.te());
			if (transfer != null) return new BodyCoding(transfer, true);
			WireCodec content = whole ? WireCodec.negotiate(head.acceptEncoding()) : null;
			return content == null ? null : new BodyCoding(content, false);
		}
	}

	/** The one response head: exact length for identity, chunked framing for a coded body that has none yet. */
	private static ByteBuf responseHead(Reply reply, boolean connectionClose) {
		BodyCoding coding = reply.coding();
		StringBuilder head = new StringBuilder(192);
		head.append("HTTP/1.1 ").append(reply.status()).append("\r\n");
		head.append("Date: ").append(httpDate()).append("\r\n");
		if (STATUS_405.equals(reply.status())) head.append("Allow: GET, HEAD\r\n");
		if (STATUS_401.equals(reply.status())) head.append("WWW-Authenticate: Bearer\r\n");
		if (reply.retryAfter() != null) head.append("Retry-After: ").append(reply.retryAfter()).append("\r\n");
		if (connectionClose) head.append("Connection: close\r\n");
		if (coding == null && reply.length() >= 0) {
			head.append("Content-Length: ").append(reply.length()).append("\r\n");
		}
		head.append("Content-Type: ").append(CONTENT_TYPE).append("\r\n");
		// Every tagged answer is a negotiated one, plain ones included, so a cache must key it by the offer.
		if (reply.etag() != null) {
			head.append("ETag: ").append(reply.etag()).append("\r\nVary: Accept-Encoding\r\n");
		}
		if (reply.contentRange() != null) head.append("Content-Range: ").append(reply.contentRange()).append("\r\n");
		if (coding != null && coding.transfer()) {
			head.append("Transfer-Encoding: ").append(coding.codec().wireName()).append(", chunked\r\n");
		} else if (coding != null) {
			head.append("Content-Encoding: ")
					.append(coding.codec().wireName())
					.append("\r\nTransfer-Encoding: chunked\r\n");
		}
		head.append("\r\n");
		return Unpooled.wrappedBuffer(head.toString().getBytes(StandardCharsets.UTF_8));
	}

	private static String httpDate() {
		long second = System.currentTimeMillis() / 1000;
		HttpDate cached = httpDate;
		if (second == cached.second()) return cached.value();
		HttpDate fresh = new HttpDate(second, HTTP_DATE_FORMAT.format(Instant.ofEpochSecond(second)));
		httpDate = fresh;
		return fresh.value();
	}

	/** One formatted second, published whole so no event loop pairs a second with another second's text. */
	private record HttpDate(long second, String value) {}

	private static SocketAddress addressOf(Channel channel) {
		SocketAddress real = channel.attr(NettyServer.REAL_REMOTE_ADDR).get();
		return real != null ? real : channel.remoteAddress();
	}

	/**
	 * The range this request is served, or null for the whole representation. RFC 9110 §13.1.5: an If-Range that is not
	 * the current strong entity tag means the client's partial is of another version, so the range is ignored and the
	 * full body sent. A date never matches, because no Last-Modified is ever sent.
	 */
	private static ByteRange selectedRange(RequestHead head, String currentEtag, long total) {
		if (head.range() == null) return null;
		if (head.ifRange() != null && !head.ifRange().equals("\"" + currentEtag + "\"")) return null;
		return parseRange(head.range(), total);
	}

	/**
	 * RFC 9110 §14.1.2, one range: {@code first-last}, {@code first-} or the suffix {@code -length}. Multi-part and
	 * malformed specs serve full, which the RFC allows; a range that selects nothing of the file is a 416.
	 */
	static ByteRange parseRange(String header, long total) {
		int equals = header.indexOf('=');
		if (equals < 0 || !header.substring(0, equals).trim().equalsIgnoreCase("bytes")) return null;
		String spec = header.substring(equals + 1).trim();
		int dash = spec.indexOf('-');
		if (spec.indexOf(',') >= 0 || dash < 0) return null;
		String first = spec.substring(0, dash).trim();
		String last = spec.substring(dash + 1).trim();
		boolean suffix = first.isEmpty();
		if (suffix ? !digits(last) : !digits(first) || !(last.isEmpty() || digits(last))) return null;
		if (suffix) {
			long length = position(last);
			if (length == 0 || total == 0) return new ByteRange(0, 0, false);
			return new ByteRange(Math.max(0, total - length), total - 1, true);
		}
		long start = position(first);
		long end = last.isEmpty() ? Long.MAX_VALUE : position(last);
		if (end < start) return null;
		if (start >= total) return new ByteRange(0, 0, false);
		return new ByteRange(start, Math.min(end, total - 1), true);
	}

	/** A byte position; one with more digits than a long holds is only past every file, not malformed. */
	private static long position(String digits) {
		try {
			return Long.parseLong(digits);
		} catch (NumberFormatException pastLong) {
			return Long.MAX_VALUE;
		}
	}

	private static boolean digits(String value) {
		if (value.isEmpty()) return false;
		for (int i = 0; i < value.length(); i++) {
			if (value.charAt(i) < '0' || value.charAt(i) > '9') return false;
		}
		return true;
	}

	record ByteRange(long start, long endInclusive, boolean satisfiable) {}

	/** Exposes the backing array so compressed frames copy straight into a pooled ByteBuf without {@code toByteArray()}. */
	private static final class ExposedByteArrayOutputStream extends ByteArrayOutputStream {
		ExposedByteArrayOutputStream(int size) {
			super(size);
		}

		byte[] buffer() {
			return buf;
		}
	}

	private static final class GenerationSwapped extends IOException {
		GenerationSwapped(String message) {
			super(message);
		}
	}

	/** RFC 9112 §2.2: an empty line before a request line is ignored. */
	private static void skipEmptyLines(ByteBuf buffer) {
		while (buffer.readableBytes() >= 2 && buffer.getByte(buffer.readerIndex()) == '\r'
				&& buffer.getByte(buffer.readerIndex() + 1) == '\n') {
			buffer.skipBytes(2);
		}
	}

	private static int headerEnd(ByteBuf buffer) {
		int readable = buffer.readableBytes();
		if (readable < 4) return -1;
		int last = buffer.writerIndex() - 4;
		for (int index = buffer.readerIndex(); index <= last; index++) {
			if (buffer.getByte(index) != '\r') continue;
			if (buffer.getByte(index + 1) == '\n' && buffer.getByte(index + 2) == '\r'
					&& buffer.getByte(index + 3) == '\n') {
				return index - buffer.readerIndex();
			}
		}
		return -1;
	}

	private static Throwable causeOf(Future<?> future) {
		Throwable cause = future.cause();
		return cause != null ? cause : new IOException("Unknown");
	}

}
