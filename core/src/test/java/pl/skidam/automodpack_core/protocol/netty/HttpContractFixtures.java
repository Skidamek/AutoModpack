package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import io.airlift.compress.zstd.ZstdInputStream;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;

import pl.skidam.automodpack_core.auth.AuthorizationGate;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.candidate.StagedObject;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Shared fixtures and wire helpers for the HTTP contract handler tests. */
abstract class HttpContractFixtures {
	@TempDir
	Path tempDir;

	ServerConfigJsons.ServerConfigFieldsV3 previousConfig;
	NettyServer server;
	final List<EmbeddedChannel> channels = new ArrayList<>();

	@BeforeEach
	void setUp() {
		previousConfig = ServerConfigStore.installed();
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
		ServerConfigStore.current().validateSecrets = false;
	}

	@AfterEach
	void tearDown() {
		for (EmbeddedChannel channel : channels) channel.finishAndReleaseAll();
		channels.clear();
		if (server != null) server.stop();
		ServerConfigStore.install(previousConfig);
	}

	ActivityTracker.Span span(ActivityTracker tracker, String actor, String routeKey) {
		ActivityTracker.Span span = tracker.start("10.0.0.1:40000");
		span.actor = actor;
		span.routeKey = routeKey;
		return span;
	}

	EmbeddedChannel channel() {
		EmbeddedChannel channel = new EmbeddedChannel(new HttpContractHandler(server, Runnable::run, false));
		channels.add(channel);
		return channel;
	}

	EmbeddedChannel advertiseOnlyChannel() {
		EmbeddedChannel channel = new EmbeddedChannel(new HttpContractHandler(server, Runnable::run, true));
		channels.add(channel);
		return channel;
	}

	/** A dedicated HTTP listener on an ephemeral loopback port, for tests that start the real server. */
	static void listenOnLoopback() {
		ServerConfigStore.current().modpackHost = true;
		ServerConfigStore.current().connectionMode = ModpackConnectionMode.HTTP;
		ServerConfigStore.current().bindAddress = "127.0.0.1";
		ServerConfigStore.current().bindPort = 0;
	}

	int port() throws Exception {
		var field = NettyServer.class.getDeclaredField("serverChannel");
		field.setAccessible(true);
		return ((InetSocketAddress) ((ChannelFuture) field.get(server)).channel().localAddress()).getPort();
	}

	static String request(String target, String... headers) {
		StringBuilder request = new StringBuilder("GET ").append(target).append(" HTTP/1.1\r\nHost: contract.test\r\n");
		for (String header : headers) request.append(header).append("\r\n");
		return request.append("\r\n").toString();
	}

	static HttpContractHandler.RequestHead parse(String request) {
		String[] lines = request.split("\r\n", -1);
		return HttpContractHandler.parseHead(lines, lines[0].split(" "));
	}

	static byte[] exchangeBytes(EmbeddedChannel channel, String request) {
		channel.writeInbound(Unpooled.wrappedBuffer(request.getBytes(StandardCharsets.UTF_8)));
		settle(channel);
		return drained(channel);
	}

	static byte[] drained(EmbeddedChannel channel) {
		ByteArrayOutputStream response = new ByteArrayOutputStream();
		Object message;
		while ((message = channel.readOutbound()) != null) {
			try {
				ByteBuf buffer = (ByteBuf) message;
				byte[] bytes = new byte[buffer.readableBytes()];
				buffer.readBytes(bytes);
				response.writeBytes(bytes);
			} finally {
				ReferenceCountUtil.release(message);
			}
		}
		return response.toByteArray();
	}

	static String drain(EmbeddedChannel channel) {
		StringBuilder response = new StringBuilder();
		Object message;
		while ((message = channel.readOutbound()) != null) {
			try {
				response.append(((ByteBuf) message).toString(StandardCharsets.UTF_8));
			} finally {
				ReferenceCountUtil.release(message);
			}
		}
		return response.toString();
	}

	static String exchange(EmbeddedChannel channel, String request) {
		channel.writeInbound(Unpooled.wrappedBuffer(request.getBytes(StandardCharsets.UTF_8)));
		settle(channel);
		return drain(channel);
	}

	static void settle(EmbeddedChannel channel) {
		int previous = -1;
		while (true) {
			channel.runPendingTasks();
			int size = channel.outboundMessages().size();
			if (size == previous) return;
			previous = size;
		}
	}

	static String headOf(byte[] response) {
		for (int i = 0; i < response.length - 3; i++) {
			if (response[i] == '\r' && response[i + 1] == '\n' && response[i + 2] == '\r' && response[i + 3] == '\n') {
				return new String(response, 0, i + 4, StandardCharsets.UTF_8);
			}
		}
		return new String(response, StandardCharsets.UTF_8);
	}

	static byte[] bodyOf(byte[] response) {
		for (int i = 0; i < response.length - 3; i++) {
			if (response[i] == '\r' && response[i + 1] == '\n' && response[i + 2] == '\r' && response[i + 3] == '\n') {
				return Arrays.copyOfRange(response, i + 4, response.length);
			}
		}
		return new byte[0];
	}

	static String bodyOf(String response) {
		int head = response.indexOf("\r\n\r\n");
		return head < 0 ? "" : response.substring(head + 4);
	}

	static String statusOf(String response) {
		return response.substring(0, response.indexOf("\r\n"));
	}

	static byte[] deframe(byte[] response) {
		int body = 0;
		for (int index = 0; index + 4 <= response.length; index++) {
			if (response[index] == '\r' && response[index + 1] == '\n' && response[index + 2] == '\r'
					&& response[index + 3] == '\n') {
				body = index + 4;
				break;
			}
		}
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		int offset = body;
		while (true) {
			int lineEnd = offset;
			while (response[lineEnd] != '\r') lineEnd++;
			int size = Integer.parseInt(new String(response, offset, lineEnd - offset, StandardCharsets.US_ASCII), 16);
			offset = lineEnd + 2;
			if (size == 0) return out.toByteArray();
			out.write(response, offset, size);
			offset += size + 2;
		}
	}

	static byte[] gunzip(byte[] gzipped) throws IOException {
		try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(gzipped))) {
			return gzip.readAllBytes();
		}
	}

	static byte[] zstdDecode(byte[] compressed) throws Exception {
		try (ZstdInputStream zstd = new ZstdInputStream(new ByteArrayInputStream(compressed))) {
			return zstd.readAllBytes();
		}
	}

	static int countOccurrences(byte[] wire, String needle) {
		int count = 0;
		for (int index = 0; index + needle.length() <= wire.length; index++) {
			if (wire[index] != needle.charAt(0)) continue;
			boolean matches = true;
			for (int offset = 1; offset < needle.length(); offset++) {
				if (wire[index + offset] != needle.charAt(offset)) {
					matches = false;
					break;
				}
			}
			if (matches) count++;
		}
		return count;
	}

	static byte[] readBytes(EmbeddedChannel channel) {
		ByteBuf forwarded = channel.readInbound();
		try {
			byte[] actual = new byte[forwarded.readableBytes()];
			forwarded.readBytes(actual);
			return actual;
		} finally {
			forwarded.release();
		}
	}

	static ByteBuf magicPacket(String hostname, String... tail) {
		byte[] hostnameBytes = hostname.getBytes(StandardCharsets.UTF_8);
		ByteBuf buffer = Unpooled.buffer(Integer.BYTES + Short.BYTES + hostnameBytes.length)
				.writeInt(NetUtils.MAGIC_AMMH)
				.writeShort(hostnameBytes.length)
				.writeBytes(hostnameBytes);
		for (String part : tail) buffer.writeBytes(part.getBytes(StandardCharsets.UTF_8));
		return buffer;
	}

	static final class CountingVanillaHandler extends ChannelDuplexHandler {
		final AtomicInteger received = new AtomicInteger();

		@Override
		public void channelRead(ChannelHandlerContext ctx, Object msg) {
			if (msg instanceof ByteBuf buffer) received.addAndGet(buffer.readableBytes());
			ReferenceCountUtil.release(msg);
		}
	}

	static final class HoldableChannel extends EmbeddedChannel {
		volatile boolean writable = true;
		private boolean holdNextWrite = true;

		HoldableChannel(ChannelHandler handler) {
			super(handler);
		}

		@Override
		public boolean isWritable() {
			return writable;
		}

		@Override
		protected void handleOutboundMessage(Object msg) {
			super.handleOutboundMessage(msg);
			if (holdNextWrite) {
				holdNextWrite = false;
				writable = false;
				pipeline().fireChannelWritabilityChanged();
			}
		}

		void resume() {
			writable = true;
			pipeline().fireChannelWritabilityChanged();
		}
	}

	HoldableChannel holdableChannel(NettyServer server, String target) {
		HoldableChannel channel = new HoldableChannel(new HttpContractHandler(server, Runnable::run, false));
		channels.add(channel);
		channel.writeInbound(Unpooled.wrappedBuffer(request(target).getBytes(StandardCharsets.UTF_8)));
		channel.runPendingTasks();
		assertEquals(
				1, channel.outboundMessages().size(), "only the response head may be out while the drain is stalled");
		assertTrue(
				((ByteBuf) channel.outboundMessages().peek()).toString(StandardCharsets.UTF_8)
						.startsWith("HTTP/1.1 200 OK\r\n"));
		return channel;
	}

	NettyServer serverWithObject(String hash, Path object, long size) {
		NettyServer objectServer = new NettyServer(tempDir) {
			@Override
			public Optional<GenerationHosting.HostedObject> hosted(String requestKey) {
				return requestKey.equals(hash) ? Optional.of(new GenerationHosting.HostedObject(object, size))
						: Optional.empty();
			}
		};
		return objectServer;
	}

	GenerationJsons.HeadDocumentFields head(String token, String modpackId, String name) {
		GenerationJsons.HeadDocumentFields head = new GenerationJsons.HeadDocumentFields();
		head.contentToken = token;
		head.policy = new ModpackJsons.CompleteModpackContentFields();
		head.policy.modpackId = modpackId;
		head.policy.modpackName = name;
		head.policy.mcVersion = "1.21.1";
		head.policy.loader = "fabric";
		head.policy.loaderVersion = "0.16.10";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields core = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		core.selection = GroupSelectionMode.REQUIRED;
		core.files = Map.of();
		head.policy.groups = Map.of("core", core);
		return head;
	}

	static GenerationHosting hosting(
			Path headFile,
			ModpackJsons.CompleteModpackContentFields policy,
			String contentToken) {
		GroupManifest manifest = GroupManifestValidator.validate(policy);
		return new GenerationHosting(
				Map.of(GenerationHosting.HEAD_DOCUMENT_KEY, headFile),
				new GenerationHosting.HostedCatalogue(manifest, contentToken));
	}

	record Fixture(String objectHash, String objectContent, Path headPath, Path journalPath) {}

	Fixture fixture() throws Exception {
		return fixture(null);
	}

	Fixture fixture(AuthorizationGate authorizationGate) throws Exception {
		GenerationStore store = new GenerationStore(tempDir.resolve("host-generations"), tempDir.resolve("objects"));
		byte[] bytes = "object-payload-that-compresses-well\n".repeat(512).getBytes(StandardCharsets.UTF_8);
		Path staging = tempDir.resolve("host-generations").resolve("staging");
		Files.createDirectories(staging);
		Path staged = Files.createTempFile(staging, "candidate-", ".staged");
		Files.write(staged, bytes);
		String hash = HashUtils.getHash(staged);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		var group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.description = "test";
		group.files = Map.of(
				"config/example.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
						String.valueOf(bytes.length), false, hash, null));
		fields.groups = Map.of("main", group);
		ModpackCandidate candidate = new ModpackCandidate(
				GroupManifestValidator.validate(fields),
				new TreeMap<>(Map.of(hash, new StagedObject(hash, bytes.length, staged))), List.of());
		GenerationStore.Publication publication = store.publish(candidate, "", null);
		server = authorizationGate == null ? new NettyServer(tempDir) : new NettyServer(tempDir, authorizationGate);
		server.replacePaths(publication.hostingPaths());
		return new Fixture(
				hash, new String(bytes, StandardCharsets.UTF_8),
				tempDir.resolve("host-generations").resolve("current-projection.json"),
				tempDir.resolve("host-generations").resolve("journal.jsonl"));
	}

	GenerationStore store() {
		return new GenerationStore(tempDir.resolve("host-generations"), tempDir.resolve("objects"));
	}

	NettyServer hosted(GenerationStore store, GenerationStore.Publication publication) {
		return hosted(store, publication, null);
	}

	NettyServer hosted(GenerationStore store, GenerationStore.Publication publication, AuthorizationGate gate) {
		NettyServer hosted = gate == null ? new NettyServer(tempDir) : new NettyServer(tempDir, gate);
		hosted.replacePaths(publication.hostingPaths());
		return hosted;
	}

	GenerationStore.Publication publish(GenerationStore store, String description) throws Exception {
		try (ModpackCandidate candidate = candidate(store, description)) {
			return store.publish(candidate, "", null);
		}
	}

	ModpackCandidate candidate(GenerationStore store, String description) throws Exception {
		byte[] bytes = ("object-" + description).getBytes(StandardCharsets.UTF_8);
		Path staging = tempDir.resolve("host-generations").resolve("staging");
		Files.createDirectories(staging);
		Path staged = Files.createTempFile(staging, "candidate-", ".staged");
		Files.write(staged, bytes);
		String hash = HashUtils.getHash(staged);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		var group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.description = description;
		group.files = Map.of(
				"config/example.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
						String.valueOf(bytes.length), false, hash, null));
		fields.groups = Map.of("main", group);
		return new ModpackCandidate(
				GroupManifestValidator.validate(fields),
				new TreeMap<>(Map.of(hash, new StagedObject(hash, bytes.length, staged))), List.of());
	}

	static String hash(GenerationStore.Publication publication) {
		return publication.manifest().groups().get("main").files().values().iterator().next().sha1();
	}
}
