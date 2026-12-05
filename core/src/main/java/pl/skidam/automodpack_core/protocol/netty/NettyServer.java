package pl.skidam.automodpack_core.protocol.netty;

import static pl.skidam.automodpack_core.storage.StoragePaths.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.handler.traffic.GlobalTrafficShapingHandler;
import io.netty.util.AttributeKey;

import pl.skidam.automodpack_core.AutoModpack;
import pl.skidam.automodpack_core.config.GenerationJsons;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.host.HostAdvertisement;
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.ServerHolepunchBridge;
import pl.skidam.automodpack_core.protocol.netty.handler.AmmhGateHandler;
import pl.skidam.automodpack_core.protocol.netty.handler.HttpContractHandler;
import pl.skidam.automodpack_core.protocol.netty.handler.ProxyProtocolHandler;
import pl.skidam.automodpack_core.utils.FileLocks;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ModpackContentTools;
import pl.skidam.automodpack_core.utils.Threads;

public class NettyServer {
	private static final Logger LOGGER = LogManager.getLogger(NettyServer.class);

	public static final AttributeKey<SocketAddress> REAL_REMOTE_ADDR = AttributeKey.valueOf("REAL_REMOTE_ADDR");
	private volatile GlobalTrafficShapingHandler trafficHandler;
	private ScheduledExecutorService trafficExecutor;
	private volatile GenerationHosting hosting = new GenerationHosting(Map.of());
	private volatile byte[] advertisePayload;
	private MultithreadEventLoopGroup eventLoopGroup;
	private ExecutorService diskReads;
	private ChannelFuture serverChannel;
	private volatile boolean sharedMagicEnabled;
	private volatile boolean holepunchActive;
	private String certificateFingerprint;
	private SslContext sslCtx;

	public GlobalTrafficShapingHandler trafficHandler() {
		GlobalTrafficShapingHandler handler = trafficHandler;
		if (handler == null) throw new IllegalStateException("Traffic shaper is not running");
		return handler;
	}

	public void startSharedTraffic() {
		closeTraffic();
		trafficExecutor = Executors.newSingleThreadScheduledExecutor(Threads.daemon("AutoModpack Traffic Shaper #%d"));
		trafficHandler = new GlobalTrafficShapingHandler(trafficExecutor, bandwidthLimit(), 0);
	}

	private void startEventLoopTraffic() {
		closeTraffic();
		trafficHandler = new GlobalTrafficShapingHandler(eventLoopGroup, bandwidthLimit(), 0);
	}

	private static long bandwidthLimit() {
		ServerConfigJsons.ServerConfigFieldsV3 config = ServerConfigStore.current();
		long limit = config.bandwidthLimit * 1024L * 1024L / 8L;
		if (limit < 0) LOGGER.warn("Invalid configured bandwidth limit ({} Mbps). Setting effective limit to 0 (unlimited).", config.bandwidthLimit);
		else if (limit > 0) LOGGER.info("Setting bandwidth limit to {} Mbps.", config.bandwidthLimit);
		return Math.max(0, limit);
	}

	private void closeTraffic() {
		if (trafficHandler != null) {
			trafficHandler.release();
			trafficHandler = null;
		}
		if (trafficExecutor != null) {
			trafficExecutor.shutdown();
			trafficExecutor = null;
		}
	}

	public String getCertificateFingerprint() {
		return certificateFingerprint;
	}

	public void replacePaths(GenerationHosting hosting) {
		this.hosting = hosting;
		replaceDocumentEtags(getPath(GenerationHosting.HEAD_DOCUMENT_KEY), getPath(GenerationHosting.JOURNAL_KEY));
		this.advertisePayload = HostAdvertisement.buildBytes(hosting, null);
	}

	public void updateAbsenceAdvertisement(PackAbsence absence) {
		this.advertisePayload = HostAdvertisement.buildBytes(null, absence);
	}

	public byte[] advertisePayload() {
		return advertisePayload;
	}

	private final Map<Path, Memo> documentEtags = new ConcurrentHashMap<>();
	private record Memo(long size, long mtimeMillis, String sha1) {}

	/** The served document's sha1 for conditional fetches; null when it cannot be read, mirroring {@code HashUtils.getHash}. */
	public String documentEtag(Path file) {
		try {
			long size = Files.size(file);
			long mtimeMillis = Files.getLastModifiedTime(file).toMillis();
			Memo memo = documentEtags.get(file);
			if (memo != null && memo.size() == size && memo.mtimeMillis() == mtimeMillis) return memo.sha1();
			String sha1 = HashUtils.getHash(file);
			if (sha1 == null) return null;
			if (Files.size(file) == size && Files.getLastModifiedTime(file).toMillis() == mtimeMillis) documentEtags.put(file, new Memo(size, mtimeMillis, sha1));
			return sha1;
		} catch (IOException e) {
			return null;
		}
	}

	private void replaceDocumentEtags(Optional<Path> head, Optional<Path> journal) {
		documentEtags.clear();
		head.ifPresent(this::documentEtag);
		journal.ifPresent(this::documentEtag);
	}

	public Optional<Path> getPath(String requestKey) {
		return hosted(requestKey).map(GenerationHosting.HostedObject::file)
				.filter(path -> !Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS));
	}

	/** The request-serving lookup: validated and sized at the hosting swap, so the event loop touches no filesystem. */
	public Optional<GenerationHosting.HostedObject> hosted(String requestKey) {
		if (requestKey == null) return Optional.empty();
		String key = requestKey.equals(GenerationHosting.HEAD_DOCUMENT_KEY) || requestKey.equals(GenerationHosting.JOURNAL_KEY)
				? requestKey
				: HashUtils.isSha1(requestKey) ? HashUtils.normalizeSha1(requestKey) : null;
		return key == null ? Optional.empty() : hosting.hosted(key);
	}

	private final ActivityTracker activityTracker = new ActivityTracker();

	public ActivityTracker activityTracker() {
		return activityTracker;
	}

	/** The activity command's read model, with object hashes resolved against the current generation's pack paths. */
	public ActivityTracker.Snapshot activitySnapshot() {
		Map<String, String> names = new HashMap<>();
		getPath(GenerationHosting.HEAD_DOCUMENT_KEY).ifPresent(head -> {
			GenerationJsons.HeadDocumentFields document = ModpackContentTools.readHeadDocument(head);
			if (document != null && document.policy.groups != null)
				document.policy.groups.forEach((group, fields) -> fields.files.forEach((path, file) -> names.put(file.sha1, path)));
		});
		long throughput = trafficHandler == null ? -1 : trafficHandler.trafficCounter().lastWriteThroughput();
		if (throughput >= 0) activityTracker.writeThroughput(throughput);
		return activityTracker.snapshot(names);
	}

	/** Who serves the endpoint the login handshake advertises; anything reasoning about it asks here. */
	public enum EndpointOwner {
		BUILT_IN, EXTERNAL
	}

	public EndpointOwner endpointOwner() {
		ServerConfigJsons.ServerConfigFieldsV3 config = ServerConfigStore.current();
		if (!config.modpackHost) return EndpointOwner.EXTERNAL;
		return config.connectionMode == ModpackConnectionMode.HTTP && config.bindPort == -1 ? EndpointOwner.EXTERNAL : EndpointOwner.BUILT_IN;
	}

	public synchronized Optional<ChannelFuture> start() {
		if (isRunning()) {
			LOGGER.warn("Modpack hosting is already running");
			return Optional.ofNullable(serverChannel);
		}

		ServerConfigJsons.ServerConfigFieldsV3 config = ServerConfigStore.current();
		if (!config.modpackHost) {
			LOGGER.warn("Built-in modpack hosting is disabled in config");
			return Optional.empty();
		}

		// An externally served endpoint has no listener to prepare; HOLEPUNCH and MAGIC carry the route themselves.
		if (endpointOwner() == EndpointOwner.EXTERNAL) {
			return Optional.empty();
		}

		if (getPath(GenerationHosting.HEAD_DOCUMENT_KEY).isEmpty()) {
			LOGGER.warn("No current generation record is prepared. Can't start modpack hosting.");
			return Optional.empty();
		}
		// The first client after a restart must not pay the document hashes on the event loop either.
		replaceDocumentEtags(getPath(GenerationHosting.HEAD_DOCUMENT_KEY), getPath(GenerationHosting.JOURNAL_KEY));

		ModpackConnectionMode connectionMode = config.connectionMode;
		if (config.disableInternalTLS)
			LOGGER.info("Internal TLS termination is disabled; the listener serves plaintext and expects TLS to be terminated in front of it");

		try {
			startReaders();

			prepareTls();

			Optional<ChannelFuture> started;
			if (connectionMode == ModpackConnectionMode.HOLEPUNCH) {
				startSharedTraffic();
				holepunchActive = ServerHolepunchBridge.register(this, false);
				started = Optional.empty();
			} else if (connectionMode == ModpackConnectionMode.MAGIC && config.bindPort == -1) {
				startSharedTraffic();
				sharedMagicEnabled = true;
				if (sslCtx != null) ServerHolepunchBridge.register(this, true);
				started = Optional.empty();
			} else {
				started = startDedicated(connectionMode);
				if (sslCtx != null) ServerHolepunchBridge.register(this, true);
			}
			logAdvertisedEndpoint(connectionMode);
			logHostFingerprint();
			return started;
		} catch (Exception e) {
			LOGGER.error("Failed to start modpack hosting", e);
			stop();
			return Optional.empty();
		}
	}

	private Optional<ChannelFuture> startDedicated(ModpackConnectionMode connectionMode) {
		ServerConfigJsons.ServerConfigFieldsV3 config = ServerConfigStore.current();
		String address = config.bindAddress;
		int port = config.bindPort;
		InetSocketAddress bindAddress;
		if (address == null || address.isBlank()) {
			bindAddress = new InetSocketAddress(port);
		} else {
			bindAddress = new InetSocketAddress(address, port);
		}

		LOGGER.info("Starting modpack host server on {}", bindAddress);

		Class<? extends ServerChannel> socketChannelClass;
		if (Epoll.isAvailable()) {
			socketChannelClass = EpollServerSocketChannel.class;
			eventLoopGroup = new EpollEventLoopGroup(Threads.daemon("AutoModpack Epoll Server IO #%d"));
		} else {
			socketChannelClass = NioServerSocketChannel.class;
			eventLoopGroup = new NioEventLoopGroup(Threads.daemon("AutoModpack Server IO #%d"));
		}

		startEventLoopTraffic();

		serverChannel = new ServerBootstrap().channel(socketChannelClass).childOption(ChannelOption.TCP_NODELAY, true)
				.childHandler(new ChannelInitializer<SocketChannel>() {
					@Override
					protected void initChannel(SocketChannel ch) {
						// A PROXY header claims a source address that feeds secret validation, so only an opted-in listener consumes it.
						if (ServerConfigStore.current().acceptProxyProtocol) ch.pipeline().addLast("proxy-protocol", new ProxyProtocolHandler());
						// Silent connections are reaped far past the keep-alive window; a streamed body completes writes inside it.
						ch.pipeline().addLast(IdleStateHandler.class.getSimpleName(), new IdleStateHandler(0, 0, NetUtils.HTTP_IDLE_REAP_SECONDS));
						ch.pipeline().addLast("traffic-shaper", NettyServer.this.trafficHandler());
						if (connectionMode == ModpackConnectionMode.MAGIC) {
							ch.pipeline().addLast(AutoModpack.ID + "-magic-gate", new AmmhGateHandler(NettyServer.this, false));
							return;
						}
						installContractHandlers(ch.pipeline());
					}
				}).group(eventLoopGroup).localAddress(bindAddress).bind().syncUninterruptibly();
		return Optional.of(serverChannel);
	}

	/** What clients will dial, so a report shows the advertised route without reproducing the login. */
	private void logAdvertisedEndpoint(ModpackConnectionMode mode) {
		ServerConfigJsons.ServerConfigFieldsV3 config = ServerConfigStore.current();
		String host = config.advertisedEndpointHost == null || config.advertisedEndpointHost.isBlank() ? "<joined host>" : config.advertisedEndpointHost;
		String port = config.advertisedEndpointPort == -1 ? "<joined port>" : Integer.toString(config.advertisedEndpointPort);
		LOGGER.info("Modpack endpoint advertised to clients: {}:{} (mode {})", host, port, mode);
		if (mode != ModpackConnectionMode.HOLEPUNCH && config.bindPort != -1 && config.advertisedEndpointPort == -1) {
			LOGGER.warn("bind-port is {} but advertised-endpoint-port is -1: clients will use the port they joined on. Set advertised-endpoint-port if the modpack port is not the join port.",
					config.bindPort);
		}
	}

	private void logHostFingerprint() {
		if (certificateFingerprint != null) LOGGER.info("AutoModpack host certificate fingerprint: {}", certificateFingerprint);
	}

	/** TLS (when internal termination is on) and the URL contract, appended after whatever wire-side stack is present. */
	public void installContractHandlers(ChannelPipeline pipeline) {
		installContractHandlers(pipeline, false);
	}

	/** Same as {@link #installContractHandlers(ChannelPipeline)}, optionally restricting the channel to GET /advertise only. */
	public void installContractHandlers(ChannelPipeline pipeline, boolean advertiseOnly) {
		// The watermark bounds queued chunks and overlaps compression with the wire, for every hosting shape.
		pipeline.channel().config().setWriteBufferWaterMark(new WriteBufferWaterMark(NetUtils.WRITE_BUFFER_LOW_WATER, NetUtils.WRITE_BUFFER_HIGH_WATER));
		if (sslCtx != null) pipeline.addLast("tls", sslCtx.newHandler(pipeline.channel().alloc()));
		else LOGGER.debug("TLS termination handled externally: {}", pipeline.channel().remoteAddress());
		pipeline.addLast(AutoModpack.ID, new HttpContractHandler(this, diskReads, advertiseOnly));
	}

	private void prepareTls() throws Exception {
		sslCtx = null;
		certificateFingerprint = null;

		if (ServerConfigStore.current().disableInternalTLS) {
			LOGGER.warn("Internal TLS termination is disabled. Clients still use TLS; traffic must be decrypted before it reaches AutoModpack.");
			return;
		}

		Path certFile = SERVER_CERT_FILE;
		Path privateKeyFile = SERVER_PRIVATE_KEY_FILE;
		ensureTlsMaterial(certFile, privateKeyFile);

		X509Certificate cert = NetUtils.loadCertificate(certFile);
		if (cert == null) throw new IllegalStateException("Server certificate couldn't be loaded");

		sslCtx = SslContextBuilder.forServer(certFile.toFile(), privateKeyFile.toFile()).sslProvider(SslProvider.JDK).protocols(NetUtils.TLS_PROTOCOL)
				.ciphers(NetUtils.TLS_CIPHERS).sessionTimeout(1800).build();
		certificateFingerprint = NetUtils.getFingerprint(cert);
	}

	/** The folder may be shared, so the pair is generated once under one lock and never replaced: a new certificate breaks every pin. */
	private void ensureTlsMaterial(Path certFile, Path privateKeyFile) throws IOException {
		FileLocks.withLock(certFile.resolveSibling("tls.lock"), () -> {
			NetUtils.ensureSelfSignedTlsPair(certFile, privateKeyFile);
			warnIfPrivateKeyIsTooOpen(privateKeyFile);
			return null;
		});
	}

	/** New keys are owner-only; an existing world-readable key is left as-is and called out. */
	private static void warnIfPrivateKeyIsTooOpen(Path privateKeyFile) {
		Set<PosixFilePermission> permissions;
		try {
			permissions = Files.getPosixFilePermissions(privateKeyFile);
		} catch (UnsupportedOperationException | IOException e) {
			return;
		}
		if (permissions.stream().anyMatch(permission -> permission.name().startsWith("GROUP_") || permission.name().startsWith("OTHERS_")))
			LOGGER.warn("{} is readable by group or others; chmod 600 so only the server user can read the private key", privateKeyFile);
	}

	public boolean isSharedMagicEnabled() {
		return sharedMagicEnabled;
	}

	public synchronized boolean stop() {
		boolean stopped = true;
		sharedMagicEnabled = false;
		holepunchActive = false;
		ServerHolepunchBridge.close();

		try {
			if (serverChannel != null) serverChannel.channel().close().sync();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			LOGGER.error("Interrupted while closing server channel", e);
			stopped = false;
		} finally {
			serverChannel = null;
		}

		closeTraffic();

		try {
			if (eventLoopGroup != null) eventLoopGroup.shutdownGracefully().sync();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			LOGGER.error("Interrupted while stopping server event loop", e);
			stopped = false;
		} finally {
			eventLoopGroup = null;
		}

		if (diskReads != null) diskReads.shutdownNow();
		diskReads = null;

		sslCtx = null;
		certificateFingerprint = null;
		return stopped;
	}

	public boolean isRunning() {
		return sharedMagicEnabled || holepunchActive || serverChannel != null && serverChannel.channel().isOpen();
	}

	/** Starts the file-reader pool; every hosting shape streams bodies, so this must run before any listener or swap goes live. */
	public void startReaders() {
		// Four sequential readers saturate any disk; the count never grows with the client count.
		diskReads = Executors.newFixedThreadPool(4, r -> {
			Thread t = new Thread(r, "automodpack-disk-reader");
			t.setDaemon(true);
			return t;
		});
	}
}
