package pl.skidam.automodpack_core.protocol.netty;

import static pl.skidam.automodpack_core.protocol.NetUtils.STREAM_WRITE_BYTES;
import static pl.skidam.automodpack_core.protocol.NetUtils.TRANSFER_WRITE_STALL_TIMEOUT;
import static pl.skidam.automodpack_core.protocol.NetUtils.closeQuietly;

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
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.airlift.compress.zstd.ZstdCompressor;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.concurrent.Future;

import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.auth.SecretsStore;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.protocol.ContractRoutes;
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
	private static final long FUSE_TICK_SECONDS = 15;
	// A keep-alive lane can outlive a ban or whitelist change; re-running the server-thread player check every 30 s bounds that window without a hop per request.
	private static final long PLAYER_RECHECK_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);
	private static final byte[] CRLF = {'\r', '\n'};
	private static final byte[] FINAL_CHUNK = {'0', '\r', '\n', '\r', '\n'};

	// Reformatted only when the wall-clock second moves; a response at worst carries a date one second old.
	private static final DateTimeFormatter HTTP_DATE_FORMAT = DateTimeFormatter
			.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.ROOT)
			.withZone(ZoneOffset.UTC);
	private static volatile long httpDateSecond = -1;
	private static volatile String httpDateValue = "";

	private static final String BEARER_PREFIX = "Bearer ";

	private static final String STATUS_200 = "200 OK";
	private static final String STATUS_206 = "206 Partial Content";
	private static final String STATUS_304 = "304 Not Modified";
	private static final String STATUS_400 = "400 Bad Request";
	private static final String STATUS_401 = "401 Unauthorized";
	private static final String STATUS_404 = "404 Not Found";
	private static final String STATUS_405 = "405 Method Not Allowed";
	private static final String STATUS_416 = "416 Range Not Satisfiable";
	private static final String STATUS_503 = "503 Service Unavailable";
	// A lagging server tick thread is transient; the contract's client maps 503 with Retry-After to a throttled retry.
	private static final String AUTH_RETRY_AFTER_SECONDS = "2";

	private static final String CONTENT_TYPE = "application/octet-stream";

	private final NettyServer server;
	private final Executor diskReads;
	private final long fuseTickSeconds;
	private final long stallSeconds;
	private final boolean advertiseOnly;
	private final ActivityTracker tracker;
	private ByteBuf cumulation;
	private ActivityTracker.Span inFlightSpan;
	private StreamedBody activeStream;
	private String playerCheckedSecret;
	private long playerCheckedAtNanos;
	private boolean authPending;
	private long authSequence;

	public HttpContractHandler(NettyServer server, Executor diskReads, boolean advertiseOnly) {
		this(server, diskReads, FUSE_TICK_SECONDS, TRANSFER_WRITE_STALL_TIMEOUT.toSeconds(), advertiseOnly);
	}

	HttpContractHandler(NettyServer server, Executor diskReads, long fuseTickSeconds, long stallSeconds,
			boolean advertiseOnly) {
		this.server = server;
		this.diskReads = diskReads;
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
			// Refused before the write, so the bytes we are about to reject are never buffered.
			if (!accumulate(input)) {
				rejectUnparseable(ctx, MAX_HELD_REQUEST_BYTES);
				return;
			}
			if (activeStream == null && !authPending) serveLoop(ctx);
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
		// Writability is the stream scheduler's tick.
		if (activeStream != null) activeStream.pump();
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
		// A queued or running player check owns nothing after this: its continuation is ignored by sequence.
		authPending = false;
		authSequence++;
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
		while (ctx.channel().isActive() && activeStream == null && !authPending && cumulation != null) {
			int headerEnd = headerEnd(cumulation);
			// The cap binds the block whether or not a terminator arrived: junk followed by a terminator must find no
			// richer welcome than an unterminated trickle.
			if (headerEnd < 0 || headerEnd > MAX_HEADER_BLOCK_BYTES) {
				if (headerEnd > MAX_HEADER_BLOCK_BYTES || cumulation.readableBytes() > MAX_HEADER_BLOCK_BYTES) {
					rejectUnparseable(ctx, MAX_HEADER_BLOCK_BYTES);
				}
				return;
			}
			if (!handleRequest(ctx, headerEnd)) return;
		}
	}

	private void rejectUnparseable(ChannelHandlerContext ctx, int capBytes) {
		LOGGER.warn(
				"HTTP request header block exceeded {} bytes (streaming={}, pending={}B); closing the connection",
				capBytes, activeStream != null, cumulation == null ? 0 : cumulation.readableBytes());
		ctx.close();
	}

	private boolean rejectGarbage(ChannelHandlerContext ctx, ActivityTracker.Span span) {
		LOGGER.warn("Unparseable HTTP request; closing the connection");
		tracker.complete(span, 400, 0);
		ctx.close();
		return false;
	}

	private boolean handleRequest(ChannelHandlerContext ctx, int headerEnd) {
		ActivityTracker.Span span = tracker.start(String.valueOf(addressOf(ctx.channel())));
		String request = cumulation.readCharSequence(headerEnd, StandardCharsets.UTF_8).toString();
		cumulation.skipBytes(4);

		String[] lines = request.split("\r\n", -1);
		String[] requestLine = lines[0].split(" ");
		// A malformed request line never earns a response: the block is not HTTP, so the connection just closes.
		if (requestLine.length != 3 || (!requestLine[2].equals("HTTP/1.1") && !requestLine[2].equals("HTTP/1.0"))) {
			return rejectGarbage(ctx, span);
		}
		RequestHead head = parseHead(lines, requestLine);
		if (head == null) return finishBodyless(ctx, span, STATUS_400, 0, null, null, false);

		if (!head.method().equals("GET") && !head.method().equals("HEAD")) {
			return finishBodyless(ctx, span, STATUS_405, 0, null, null, head.keepAlive());
		}

		// The contract paths carry no encoding, so a percent-encoded target cannot name a route.
		if (head.target().indexOf('%') >= 0) return finishBodyless(ctx, span, STATUS_400, 0, null, null, false);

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

		if (advertiseOnly) return finishBodyless(ctx, span, STATUS_404, 0, null, null, head.keepAlive());

		if (ServerConfigStore.current().validateSecrets) {
			AuthState auth = authorize(ctx, head, key, span);
			if (auth != AuthState.ALLOWED) return false;
		}

		return serveRequest(ctx, head, key, span);
	}

	/** The advertisement and its signature: small, unauthenticated, uncompressed, and 404 until the host advertises. */
	private boolean serveAdvertised(
			ChannelHandlerContext ctx,
			RequestHead head,
			ActivityTracker.Span span,
			byte[] payload) {
		if (payload == null) return finishBodyless(ctx, span, STATUS_404, 0, null, null, head.keepAlive());
		if (head.method().equals("HEAD")) {
			return finishHead(ctx, span, STATUS_200, (long) payload.length, null, null, null, head.keepAlive());
		}
		tracker.complete(span, 200, payload.length);
		ByteBuf headBuf = responseHead(STATUS_200, (long) payload.length, null, null, null, false, !head.keepAlive());
		ByteBuf bodyBuf = Unpooled.wrappedBuffer(payload);
		CompositeByteBuf composite = ctx.alloc().compositeBuffer(2).addComponents(true, headBuf, bodyBuf);
		if (head.keepAlive()) {
			ctx.writeAndFlush(composite);
			return true;
		}
		ctx.writeAndFlush(composite).addListener(ChannelFutureListener.CLOSE);
		return false;
	}

	/** The two request paths after routing: the reserved documents from the generation snapshot, objects streamed from disk. */
	private boolean serveRequest(ChannelHandlerContext ctx, RequestHead head, String key, ActivityTracker.Span span) {
		if (GenerationHosting.HEAD_DOCUMENT_KEY.equals(key) || GenerationHosting.JOURNAL_KEY.equals(key)) {
			return serveDocument(ctx, head, key, span);
		}

		// Hosting validated every key at publication; the streamed open re-checks the size on the reader pool.
		Optional<GenerationHosting.HostedObject> hosted = key == null ? Optional.<GenerationHosting.HostedObject>empty()
				: server.hosted(key);
		if (hosted.isEmpty()) return finishBodyless(ctx, span, STATUS_404, 0, null, null, head.keepAlive());

		Path file = hosted.get().file();
		long total = hosted.get().size();
		String etag = key;

		if (head.ifNoneMatch() != null && ifNoneMatchMatches(head.ifNoneMatch(), etag)) {
			// The 304 head states the length a 200 would have sent (RFC 9110); nothing is served.
			return finishBodyless(ctx, span, STATUS_304, total, etag, null, head.keepAlive());
		}

		ByteRange byteRange = head.range() == null ? null : parseRange(head.range(), total);
		if (byteRange != null && !byteRange.satisfiable) {
			return finishBodyless(ctx, span, STATUS_416, 0, etag, "bytes */" + total, head.keepAlive());
		}

		long offset = byteRange == null ? 0 : byteRange.start;
		long length = byteRange == null ? total : byteRange.endInclusive - byteRange.start + 1;
		String status = byteRange == null ? STATUS_200 : STATUS_206;
		String contentRange = byteRange == null ? null
				: "bytes " + byteRange.start + "-" + byteRange.endInclusive + "/" + total;

		if (length == 0) return finishBodyless(ctx, span, status, 0, etag, contentRange, head.keepAlive());

		// Plain negotiation: a known offer encodes the body; no header, an unknown or q-zeroed offer, or HTTP/1.0 means
		// identity. The resume contract stays in Content-Range. Receipt: zstd -3 over 183 real jars (188 MiB) gives
		// 1.16x (gzip 1.13x), worth ~14% of served bytes, while zstd slices (~360 MB/s per reader on pure-Java 17)
		// outrun a gigabit drain.
		WireCodec codec = head.http11() && head.acceptEncoding() != null ? WireCodec.negotiate(head.acceptEncoding())
				: null;
		if (head.method().equals("HEAD")) {
			return finishHead(
					ctx, span, status, codec == null ? length : null, etag, contentRange,
					codec == null ? null : codec.wireName(), head.keepAlive());
		}

		inFlightSpan = span;
		activeStream = new StreamedBody(
				ctx, file, codec, offset, length, total, head.keepAlive(), span, status, etag, contentRange);
		activeStream.start();
		return false;
	}

	/** The reserved documents are already in memory in every coding, so this route never opens a file or compresses per request. */
	private boolean serveDocument(ChannelHandlerContext ctx, RequestHead head, String key, ActivityTracker.Span span) {
		CachedDocument document = server.document(key);
		if (document == null) return finishBodyless(ctx, span, STATUS_404, 0, null, null, head.keepAlive());

		long total = document.length();
		// The validator rides only a conditional answer, exactly as the object route does: an unconditional 200 stays lean.
		String etag = head.ifNoneMatch() == null ? null : document.etag();
		if (head.ifNoneMatch() != null && ifNoneMatchMatches(head.ifNoneMatch(), document.etag())) {
			return finishBodyless(ctx, span, STATUS_304, total, etag, null, head.keepAlive());
		}

		ByteRange byteRange = head.range() == null ? null : parseRange(head.range(), total);
		if (byteRange != null && !byteRange.satisfiable) {
			return finishBodyless(ctx, span, STATUS_416, 0, etag, "bytes */" + total, head.keepAlive());
		}

		long offset = byteRange == null ? 0 : byteRange.start;
		long length = byteRange == null ? total : byteRange.endInclusive - byteRange.start + 1;
		String status = byteRange == null ? STATUS_200 : STATUS_206;
		String contentRange = byteRange == null ? null
				: "bytes " + byteRange.start + "-" + byteRange.endInclusive + "/" + total;

		if (length == 0) return finishBodyless(ctx, span, status, 0, etag, contentRange, head.keepAlive());

		// A range selects raw bytes, and only full documents are cached coded; a partial body is served identity so a
		// document request never runs a compressor.
		WireCodec codec = byteRange == null && head.http11() && head.acceptEncoding() != null
				? WireCodec.negotiate(head.acceptEncoding())
				: null;
		if (head.method().equals("HEAD")) {
			return finishHead(
					ctx, span, status, codec == null ? length : null, etag, contentRange,
					codec == null ? null : codec.wireName(), head.keepAlive());
		}

		ByteBuf body;
		if (codec == null) {
			body = Unpooled.wrappedBuffer(document.raw(), (int) offset, (int) length);
		} else {
			byte[] encoded = document.encoded(codec);
			body = chunkFrame(ctx, encoded, encoded.length, true);
		}
		tracker.complete(span, statusNumber(status), body.readableBytes());
		ByteBuf headBuf = responseHead(
				status, codec == null ? length : null, etag, contentRange, codec == null ? null : codec.wireName(),
				codec != null, !head.keepAlive());
		CompositeByteBuf response = ctx.alloc().compositeBuffer(2).addComponents(true, headBuf, body);
		ChannelFuture written = ctx.writeAndFlush(response);
		if (head.keepAlive()) return true;
		written.addListener(ChannelFutureListener.CLOSE);
		return false;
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

	private static void readFully(FileChannel channel, byte[] target, int length, long position) throws IOException {
		ByteBuffer buffer = ByteBuffer.wrap(target, 0, length);
		while (buffer.hasRemaining()) {
			if (channel.read(buffer, position + buffer.position()) < 0) {
				throw new IOException("File ended before the response was fully streamed");
			}
		}
	}

	record RequestHead(
			String method,
			String target,
			boolean http11,
			boolean keepAlive,
			String ifNoneMatch,
			String range,
			String authorization,
			String acceptEncoding) {}

	/** Null means RFC 9112 rejects the block with 400. A declared body would become the next head and desync a proxy. */
	static RequestHead parseHead(String[] lines, String[] requestLine) {
		boolean http11 = requestLine[2].equals("HTTP/1.1");
		boolean keepAlive = http11;
		boolean hostSeen = false;
		String ifNoneMatch = null;
		String range = null;
		String authorization = null;
		String acceptEncoding = null;
		for (int i = 1; i < lines.length; i++) {
			String line = lines[i];
			char first = line.isEmpty() ? 0 : line.charAt(0);
			if (first == ' ' || first == '\t') return null; // obs-fold continuation
			int colon = line.indexOf(':');
			if (colon <= 0) continue;
			String name = line.substring(0, colon);
			char nameEnd = name.charAt(name.length() - 1);
			if (nameEnd == ' ' || nameEnd == '\t') return null; // whitespace between field name and colon
			name = name.toLowerCase(Locale.ROOT);
			String value = line.substring(colon + 1).trim();
			if (name.equals("content-length") || name.equals("transfer-encoding")) return null; // the contract carries no request body
			if (name.equals("if-none-match")) {
				ifNoneMatch = value;
			} else if (name.equals("range")) {
				range = value;
			} else if (name.equals("authorization")) {
				authorization = value;
			} else if (name.equals("accept-encoding")) {
				acceptEncoding = value;
			} else if (name.equals("host")) {
				// RFC 9112 3.2: a server must reject a request carrying more than one Host header.
				if (hostSeen) return null;
				hostSeen = true;
			} else if (name.equals("connection")) {
				for (String token : value.toLowerCase(Locale.ROOT).split(",")) {
					String option = token.trim();
					if (option.equals("close")) {
						keepAlive = false;
					} else if (option.equals("keep-alive")) {
						keepAlive = true;
					}
				}
			}
		}

		// RFC 9112: an HTTP/1.1 request without a Host header is invalid; HTTP/1.0 predates the requirement.
		if (http11 && !hostSeen) return null;
		return new RequestHead(
				requestLine[0], requestLine[1], http11, keepAlive, ifNoneMatch, range, authorization, acceptEncoding);
	}

	private boolean finishBodyless(
			ChannelHandlerContext ctx,
			ActivityTracker.Span span,
			String status,
			long contentLength,
			String etag,
			String contentRange,
			boolean keepAlive) {
		return finishBodyless(ctx, span, status, contentLength, etag, contentRange, keepAlive, null);
	}

	private boolean finishBodyless(
			ChannelHandlerContext ctx,
			ActivityTracker.Span span,
			String status,
			long contentLength,
			String etag,
			String contentRange,
			boolean keepAlive,
			String retryAfter) {
		// A bodyless response sends no body: Content-Length still states what a 200 would have sent (RFC 9110), but no
		// bytes were served, so the tracker records 0.
		tracker.complete(span, statusNumber(status), 0);
		ChannelFuture written = ctx.writeAndFlush(
				responseHead(status, contentLength, etag, contentRange, null, false, !keepAlive, retryAfter));
		if (!keepAlive) written.addListener(ChannelFutureListener.CLOSE);
		return keepAlive;
	}

	/** HEAD sends the same head a GET would and no body, so it also records no served bytes. */
	private boolean finishHead(
			ChannelHandlerContext ctx,
			ActivityTracker.Span span,
			String status,
			Long contentLength,
			String etag,
			String contentRange,
			String contentEncoding,
			boolean keepAlive) {
		tracker.complete(span, statusNumber(status), 0);
		boolean chunked = contentEncoding != null;
		ChannelFuture written = ctx.writeAndFlush(
				responseHead(status, contentLength, etag, contentRange, contentEncoding, chunked, !keepAlive));
		if (!keepAlive) written.addListener(ChannelFutureListener.CLOSE);
		return keepAlive;
	}

	private static int statusNumber(String status) {
		return Integer.parseInt(status.substring(0, 3));
	}

	/** RFC 7232 weak comparison: any listed validator (or {@code *}) matches; the quotes and an optional {@code W/} are never part of the opaque value. */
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
		private final WireCodec codec; // null streams identity with an exact Content-Length
		private final String etag;
		private final String contentRange;
		private final long offset;
		private final long length;
		private final long expectedTotal; // the stat the head promised; the open must agree or the stream fails
		private final boolean keepAlive;
		private final ActivityTracker.Span span;
		private final String status;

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
		private boolean eof; // the file has no bytes left
		private boolean done; // finished or failed; every later callback is ignored
		private ScheduledFuture<?> fuse;

		StreamedBody(ChannelHandlerContext ctx, Path path, WireCodec codec, long offset, long length,
				long expectedTotal, boolean keepAlive, ActivityTracker.Span span, String status, String etag,
				String contentRange) {
			this.ctx = ctx;
			this.path = path;
			this.codec = codec;
			this.etag = etag;
			this.contentRange = contentRange;
			this.offset = offset;
			this.length = length;
			this.expectedTotal = expectedTotal;
			this.fileRemaining = length;
			this.keepAlive = keepAlive;
			this.span = span;
			this.status = status;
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
				submit(() -> fail(swapped, statusNumber(STATUS_404)));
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
					finishBodyless(ctx, span, openFailureStatus, 0, null, null, keepAlive);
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
			boolean chunked = codec != null;
			ctx.writeAndFlush(
					responseHead(
							status, chunked ? null : length, etag, contentRange, chunked ? codec.wireName() : null,
							chunked, !keepAlive))
					.addListener(future -> {
						if (future.isSuccess()) pump();
						else fail(causeOf(future));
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
				channel.position(offset);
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
			if (done || eof || reading || draining >= 2 || !ctx.channel().isWritable()) return;
			reading = true;
			long position = offset + (length - fileRemaining);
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
			if (done || channel == null) {
				// The response died before this task ran, so no chunk will follow: the encoder is the only state left.
				closeEncoder();
				return;
			}
			ByteBuf out = null;
			try {
				long consumed;
				boolean last;
				long wireBytes;
				if (codec == null) {
					int chunk = (int) Math.min((long) STREAM_WRITE_BYTES, remaining);
					out = ctx.alloc().heapBuffer(chunk, chunk);
					ByteBuffer target = out.nioBuffer(0, chunk);
					int read = 0;
					while (target.hasRemaining()) {
						int n = channel.read(target);
						if (n < 0) break;
						read += n;
					}
					if (read != chunk) throw new IOException("File ended before the response was fully streamed");
					out.writerIndex(read);
					consumed = chunk;
					last = remaining == chunk;
					wireBytes = chunk;
				} else if (codec == WireCodec.ZSTD) {
					int chunk = (int) Math.min((long) STREAM_WRITE_BYTES, remaining);
					byte[] input = SLICE_INPUT_BUFFERS.get();
					readFully(channel, input, chunk, position);
					byte[] frame = SLICE_FRAME_BUFFERS.get();
					int frameLength = ZSTD_SLICES.compress(input, 0, chunk, frame, 0, frame.length);
					consumed = chunk;
					last = remaining == chunk;
					flushed += frameLength;
					tracker.progress(span, flushed);
					out = chunkFrame(ctx, frame, frameLength, last);
					wireBytes = out.readableBytes();
				} else {
					if (compressor == null) {
						// One continuous gzip stream per response: size small files tightly so 2 KiB configs do not allocate 512 KiB.
						int initialCapacity = (int) Math.max(4096, Math.min(remaining + 1024, STREAM_WRITE_BYTES));
						frames = new ExposedByteArrayOutputStream(initialCapacity);
						compressor = codec.wrap(frames);
					}
					consumed = 0;
					last = false;
					byte[] inputChunk = SLICE_INPUT_BUFFERS.get();
					do {
						int chunk = (int) Math.min((long) COMPRESS_INPUT_CHUNK, remaining - consumed);
						ByteBuffer input = ByteBuffer.wrap(inputChunk, 0, chunk);
						int read = channel.read(input, position + consumed);
						if (read < 0) throw new IOException("File ended before the response was fully streamed");
						compressor.write(inputChunk, 0, read);
						consumed += read;
						if (consumed == remaining) {
							last = true;
							compressor.close(); // flushes the encoder's tail into the frame buffer
						}
						tracker.progress(span, flushed + frames.size());
					} while (!last && frames.size() < STREAM_WRITE_BYTES);
					int frameLength = frames.size();
					flushed += frameLength;
					out = chunkFrame(ctx, frames.buffer(), frameLength, last);
					wireBytes = out.readableBytes();
					frames.reset();
				}
				ByteBuf finalOut = out;
				long finalConsumed = consumed;
				boolean finalLast = last;
				long finalWire = wireBytes;
				ctx.executor().execute(() -> deliver(finalOut, finalConsumed, finalLast, finalWire));
			} catch (Throwable readFailure) {
				if (out != null) out.release();
				closeEncoder(); // a failed read never reaches its last chunk, so its zlib Deflater would wait for the GC
				try {
					ctx.executor().execute(() -> fail(readFailure));
				} catch (RejectedExecutionException rejected) {
					// The loop is gone, so there is no one left to report to; the buffer and encoder are already free.
				}
			}
		}

		/** Writes one delivered chunk; its completion is both the fuse's progress and the depth window's refill. */
		private void deliver(ByteBuf out, long consumed, boolean last, long wireBytes) {
			if (done) {
				out.release();
				closeEncoder(); // the response died while this read ran, so no later read will close the encoder
				return;
			}
			fileRemaining -= consumed;
			if (last) eof = true;
			reading = false;
			draining++;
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
			fail(failure, statusNumber(status));
		}

		private void fail(Throwable failure, int completedStatus) {
			if (done) return;
			if (benignDisconnect(failure)) {
				LOGGER.debug(
						"The streamed response to {} ended mid-body ({} bytes sent): {}", span.routeKey, sent,
						failure.toString());
			} else {
				LOGGER.error("The streamed response to {} died mid-body ({} bytes sent)", span.routeKey, sent, failure);
			}
			complete(failure, completedStatus);
		}

		private void complete(Throwable failure) {
			complete(failure, statusNumber(status));
		}

		private void complete(Throwable failure, int completedStatus) {
			stop();
			tracker.complete(span, completedStatus, sent);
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

	/** The one response head: exact length for identity, chunked framing for an encoded body that has none yet. */
	private static ByteBuf responseHead(
			String status,
			Long contentLength,
			String etag,
			String contentRange,
			String contentEncoding,
			boolean chunked,
			boolean connectionClose) {
		return responseHead(status, contentLength, etag, contentRange, contentEncoding, chunked, connectionClose, null);
	}

	private static ByteBuf responseHead(
			String status,
			Long contentLength,
			String etag,
			String contentRange,
			String contentEncoding,
			boolean chunked,
			boolean connectionClose,
			String retryAfter) {
		StringBuilder head = new StringBuilder(192);
		head.append("HTTP/1.1 ").append(status).append("\r\n");
		head.append("Date: ").append(httpDate()).append("\r\n");
		if (STATUS_405.equals(status)) head.append("Allow: GET\r\n");
		if (retryAfter != null) head.append("Retry-After: ").append(retryAfter).append("\r\n");
		if (connectionClose) head.append("Connection: close\r\n");
		if (!chunked) head.append("Content-Length: ").append(contentLength).append("\r\n");
		head.append("Content-Type: ").append(CONTENT_TYPE).append("\r\n");
		if (etag != null) head.append("ETag: \"").append(etag).append("\"\r\n");
		if (contentRange != null) head.append("Content-Range: ").append(contentRange).append("\r\n");
		if (contentEncoding != null) {
			head.append("Content-Encoding: ")
					.append(contentEncoding)
					.append("\r\n")
					.append("Vary: Accept-Encoding\r\n");
		}
		if (chunked) head.append("Transfer-Encoding: chunked\r\n");
		head.append("\r\n");
		return Unpooled.wrappedBuffer(head.toString().getBytes(StandardCharsets.UTF_8));
	}

	private static String httpDate() {
		long second = System.currentTimeMillis() / 1000;
		String cached = httpDateValue;
		if (second == httpDateSecond) return cached;
		String fresh = HTTP_DATE_FORMAT.format(Instant.ofEpochSecond(second));
		httpDateValue = fresh;
		httpDateSecond = second;
		return fresh;
	}

	private enum AuthState {
		ALLOWED, REJECTED, PENDING
	}

	/** One player check's verdict, keeping a transient unavailability apart from a denial. */
	private enum PlayerCheck {
		ALLOWED, DENIED, UNAVAILABLE
	}

	/**
	 * The bearer secret rides every request, so revocation and expiry apply to the next one. The in-memory snapshot
	 * answers existence and expiry on the loop; the whitelist and ban check needs the server thread, so a fresh answer
	 * runs off the loop and every later request waits for it in order. A lane reuses the accepted answer for at most
	 * 30 s, so a ban or whitelist removal lands on the next request after that window.
	 */
	private AuthState authorize(ChannelHandlerContext ctx, RequestHead head, String key, ActivityTracker.Span span) {
		SocketAddress address = addressOf(ctx.channel());
		String authorization = head.authorization();
		if (authorization == null || !authorization.startsWith(BEARER_PREFIX)
				|| authorization.length() == BEARER_PREFIX.length()) {
			resetPlayerCheck();
			LOGGER.warn("Rejecting a modpack download request from {} without a bearer secret", address);
			rejectUnauthorized(ctx, span);
			return AuthState.REJECTED;
		}
		String secret = authorization.substring(BEARER_PREFIX.length());
		long now = System.nanoTime();
		boolean playerChecked = secret.equals(playerCheckedSecret)
				&& now - playerCheckedAtNanos < PLAYER_RECHECK_INTERVAL_NANOS;
		// Existence and expiry are the in-memory snapshot's verdict; the player check is the only part that can block.
		if (!Secrets.isSecretValidForAuthorizedPlayer(secret, address)) {
			resetPlayerCheck();
			rejectUnauthorized(ctx, span);
			return AuthState.REJECTED;
		}
		if (playerChecked) {
			span.actor = actorOf(secret);
			return AuthState.ALLOWED;
		}
		return beginPlayerCheck(ctx, head, key, secret, address, span);
	}

	private AuthState beginPlayerCheck(
			ChannelHandlerContext ctx,
			RequestHead head,
			String key,
			String secret,
			SocketAddress address,
			ActivityTracker.Span span) {
		authPending = true;
		inFlightSpan = span;
		long sequence = ++authSequence;
		try {
			diskReads.execute(() -> checkPlayer(ctx, sequence, head, key, secret, address, span));
			return AuthState.PENDING;
		} catch (RuntimeException rejected) {
			// The executor cannot run the check, so the request is denied rather than served unchecked.
			authPending = false;
			inFlightSpan = null;
			resetPlayerCheck();
			LOGGER.warn(
					"Rejecting a modpack download request because the authorization executor is unavailable", rejected);
			rejectUnauthorized(ctx, span);
			return AuthState.REJECTED;
		}
	}

	private void checkPlayer(
			ChannelHandlerContext ctx,
			long sequence,
			RequestHead head,
			String key,
			String secret,
			SocketAddress address,
			ActivityTracker.Span span) {
		PlayerCheck verdict;
		try {
			verdict = Secrets.isSecretValid(secret, address) ? PlayerCheck.ALLOWED : PlayerCheck.DENIED;
		} catch (Secrets.AuthorizationUnavailableException unavailable) {
			verdict = PlayerCheck.UNAVAILABLE;
			LOGGER.warn(
					"The player authorization check is temporarily unavailable; answering 503 so the client retries",
					unavailable);
		} catch (Throwable failure) {
			verdict = PlayerCheck.DENIED;
			LOGGER.error("The player authorization check failed; rejecting the request", failure);
		}
		PlayerCheck answer = verdict;
		try {
			ctx.executor().execute(() -> finishPlayerCheck(ctx, sequence, head, key, secret, answer, span));
		} catch (RejectedExecutionException gone) {
			// The channel's loop is gone, so the channel already owns the span's end.
		}
	}

	private void finishPlayerCheck(
			ChannelHandlerContext ctx,
			long sequence,
			RequestHead head,
			String key,
			String secret,
			PlayerCheck verdict,
			ActivityTracker.Span span) {
		if (!authPending || sequence != authSequence) return;
		authPending = false;
		inFlightSpan = null;
		if (!ctx.channel().isActive()) {
			tracker.complete(span, ActivityTracker.STATUS_DROPPED, 0);
			return;
		}
		if (verdict == PlayerCheck.UNAVAILABLE) {
			resetPlayerCheck();
			rejectUnavailable(ctx, span);
			return;
		}
		if (verdict == PlayerCheck.DENIED) {
			resetPlayerCheck();
			rejectUnauthorized(ctx, span);
			return;
		}
		playerCheckedSecret = secret;
		playerCheckedAtNanos = System.nanoTime();
		span.actor = actorOf(secret);
		if (serveRequest(ctx, head, key, span)) serveLoop(ctx);
	}

	private void resetPlayerCheck() {
		playerCheckedSecret = null;
		playerCheckedAtNanos = 0;
	}

	private static String actorOf(String secret) {
		var issued = SecretsStore.getHostSecret(secret);
		return issued == null ? null : issued.name();
	}

	private static SocketAddress addressOf(Channel channel) {
		SocketAddress real = channel.attr(NettyServer.REAL_REMOTE_ADDR).get();
		return real != null ? real : channel.remoteAddress();
	}

	private void rejectUnauthorized(ChannelHandlerContext ctx, ActivityTracker.Span span) {
		finishBodyless(ctx, span, STATUS_401, 0, null, null, false);
	}

	/** A lagging server tick thread is transient: 503 with a short Retry-After keeps a still-authorized player retrying. */
	private void rejectUnavailable(ChannelHandlerContext ctx, ActivityTracker.Span span) {
		finishBodyless(ctx, span, STATUS_503, 0, null, null, false, AUTH_RETRY_AFTER_SECONDS);
	}

	/** Single-range only: multi-part, suffix and malformed specs serve full; a start past the file is a 416. */
	private static ByteRange parseRange(String header, long total) {
		if (!header.startsWith("bytes=")) return null;
		String spec = header.substring("bytes=".length()).trim();
		int dash = spec.indexOf('-');
		if (spec.indexOf(',') >= 0 || dash <= 0) return null;
		long start;
		long end = total - 1;
		try {
			start = Long.parseLong(spec.substring(0, dash).trim());
			String last = spec.substring(dash + 1).trim();
			if (!last.isEmpty()) end = Long.parseLong(last);
		} catch (NumberFormatException e) {
			return null;
		}
		if (start < 0) return null;
		if (start >= total) return new ByteRange(0, 0, false);
		return end < start ? null : new ByteRange(start, Math.min(end, total - 1), true);
	}

	private record ByteRange(long start, long endInclusive, boolean satisfiable) {}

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
