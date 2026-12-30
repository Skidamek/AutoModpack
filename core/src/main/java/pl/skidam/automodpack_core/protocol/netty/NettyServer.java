package pl.skidam.automodpack_core.protocol.netty;

import static pl.skidam.automodpack_core.storage.StoragePaths.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import javax.net.ssl.SSLParameters;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.MultithreadEventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.handler.traffic.GlobalTrafficShapingHandler;
import io.netty.util.AttributeKey;

import pl.skidam.automodpack_core.auth.AuthorizationGate;
import pl.skidam.automodpack_core.auth.PlayerAccessSnapshot;
import pl.skidam.automodpack_core.auth.SecretsStore;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileLocks;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.ModpackContentTools;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.ContractRoutes;
import pl.skidam.automodpack_core.protocol.HostAdvertisement;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.NetworkTimings;
import pl.skidam.automodpack_core.protocol.WireJsons;
import pl.skidam.automodpack_core.signing.AdvertiseSignature;
import pl.skidam.automodpack_core.signing.HeadSignature;
import pl.skidam.automodpack_core.signing.HybridSigner;
import pl.skidam.automodpack_core.signing.SigningKeyStore;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Threads;

public class NettyServer {
	private static final Logger LOGGER = LogManager.getLogger(NettyServer.class);

	public static final AttributeKey<SocketAddress> REAL_REMOTE_ADDR = AttributeKey.valueOf("REAL_REMOTE_ADDR");
	private volatile GlobalTrafficShapingHandler trafficHandler;
	private ScheduledExecutorService trafficExecutor;
	private volatile GenerationHosting hosting = new GenerationHosting(Map.of());
	private volatile CachedDocuments documents = CachedDocuments.EMPTY;
	private volatile Advertisement advertisement;
	private MultithreadEventLoopGroup eventLoopGroup;
	private ExecutorService diskReads;
	private ChannelFuture serverChannel;
	private volatile boolean sharedMagicEnabled;
	private volatile boolean holepunchActive;
	private String certificateFingerprint;
	private SslContext sslCtx;
	private final Path certFile;
	private final Path privateKeyFile;
	private final SigningKeyStore signingKeys;
	private final AuthorizationGate authorizationGate;

	/** A host whose TLS pair and signing key live under {@code gameDirectory}'s credentials folder. */
	public NettyServer(Path gameDirectory) {
		this(gameDirectory, new AuthorizationGate());
	}

	NettyServer(Path gameDirectory, AuthorizationGate authorizationGate) {
		this.certFile = gameDirectory.resolve(SERVER_CERT_FILE);
		this.privateKeyFile = gameDirectory.resolve(SERVER_PRIVATE_KEY_FILE);
		this.signingKeys = new SigningKeyStore(gameDirectory.resolve(SIGNING_KEY_FILE));
		this.authorizationGate = authorizationGate;
	}

	AuthorizationGate authorizationGate() {
		return authorizationGate;
	}

	/** Publishes the game adapter's next immutable player access snapshot to this host's authorization gate. */
	public void publishPlayerAccess(PlayerAccessSnapshot snapshot) {
		authorizationGate.publish(snapshot);
	}

	/** The identity this host signs {@code /head.sig} and {@code /advertise.sig} with; the exporter shares it so a mirror carries the same identity. */
	public SigningKeyStore signingKeys() {
		return signingKeys;
	}

	/** The signing identity's fingerprint, loading or creating the key file on first use; throws when the file is unusable. */
	public String signingFingerprint() {
		return signingKeys.signer().fingerprint();
	}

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
		if (limit < 0) {
			LOGGER.warn(
					"Invalid configured bandwidth limit ({} Mbps). Setting effective limit to 0 (unlimited).",
					config.bandwidthLimit);
		} else if (limit > 0) {
			LOGGER.info("Setting bandwidth limit to {} Mbps.", config.bandwidthLimit);
		}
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

	public synchronized void replacePaths(GenerationHosting hosting) {
		// Both documents and the advertisement are built before the swap, so a request can never see a half-swapped
		// generation nor pay for a disk read or a compressor. A hosted document that cannot be read throws here while
		// the previous generation still serves, instead of degrading the new one to 404.
		CachedDocuments previous = this.documents;
		CachedDocuments cached = CachedDocuments.load(hosting, previous)
				.signed(signingKeys, certificateFingerprint, previous);
		Advertisement advertisement = Advertisement.of(HostAdvertisement.build(hosting), signingKeys);
		this.hosting = hosting;
		this.documents = cached;
		this.advertisement = advertisement;
	}

	/** Serves the advertisement of a host with no pack; it is signed like any other, so this loads or creates the key. */
	public synchronized void clearAdvertisement() {
		this.advertisement = Advertisement.of(HostAdvertisement.build(null), signingKeys);
	}

	public byte[] advertisePayload() {
		Advertisement current = advertisement;
		return current == null ? null : current.bytes();
	}

	/** The signature over exactly {@link #advertisePayload()}'s bytes, from the same snapshot; null when nothing is advertised. */
	public byte[] advertiseSignaturePayload() {
		Advertisement current = advertisement;
		return current == null ? null : current.signature();
	}

	// Shared: callers must not mutate it.
	public WireJsons.AdvertiseFields advertisement() {
		Advertisement current = advertisement;
		return current == null ? null : current.fields();
	}

	/**
	 * The advertisement and its signature, swapped together so one request can never pair bytes with another
	 * snapshot's signature. It names no TLS leaf, so a TLS reload leaves it untouched.
	 */
	private record Advertisement(WireJsons.AdvertiseFields fields, byte[] bytes, byte[] signature) {
		static Advertisement of(WireJsons.AdvertiseFields fields, SigningKeyStore keys) {
			byte[] bytes = fields.toJson().getBytes(StandardCharsets.UTF_8);
			try {
				return new Advertisement(fields, bytes, AdvertiseSignature.sign(keys.signer(), bytes));
			} catch (GeneralSecurityException e) {
				throw new IllegalStateException("Cannot sign the advertisement", e);
			}
		}
	}

	/** The reserved document as cached for this hosting snapshot; null when the generation does not serve it. */
	CachedDocument document(String key) {
		return documents.get(key);
	}

	/** The cached document's validator for conditional fetches; null when the generation does not serve it. */
	public String documentEtag(String key) {
		CachedDocument document = document(key);
		return document == null ? null : document.etag();
	}

	/** The pair and its signature, swapped together so one request can never mix generations or leaves. */
	private record CachedDocuments(
			CachedDocument head,
			CachedDocument journal,
			CachedDocument headSignature,
			String tlsLeafSha256) {
		static final CachedDocuments EMPTY = new CachedDocuments(null, null, null, null);

		static CachedDocuments load(GenerationHosting hosting, CachedDocuments previous) {
			return new CachedDocuments(
					read(hosting, GenerationHosting.HEAD_DOCUMENT_KEY, previous.head),
					read(hosting, GenerationHosting.JOURNAL_KEY, previous.journal), null, null);
		}

		/**
		 * Signs the pair for listeners presenting {@code tlsLeafSha256} (null when this host terminates no TLS). Every
		 * listener of one host shares its one TLS context, so one signature serves them all. A host serving only part
		 * of the pair has nothing to bind and serves no signature.
		 */
		CachedDocuments signed(SigningKeyStore keys, String tlsLeafSha256, CachedDocuments previous) {
			if (head == null || journal == null) return new CachedDocuments(head, journal, null, tlsLeafSha256);
			if (previous.head == head && previous.journal == journal && previous.headSignature != null
					&& Objects.equals(previous.tlsLeafSha256, tlsLeafSha256)) {
				return new CachedDocuments(head, journal, previous.headSignature, tlsLeafSha256);
			}
			HybridSigner signer = keys.signer();
			try {
				byte[] signature = HeadSignature
						.sign(signer, head.raw(), journal.raw(), tlsLeafSha256 == null ? "" : tlsLeafSha256);
				return new CachedDocuments(head, journal, CachedDocument.of(signature), tlsLeafSha256);
			} catch (GeneralSecurityException | IOException e) {
				throw new IllegalStateException("Cannot sign the hosted head and journal", e);
			}
		}

		/**
		 * A generation that hosts the document must serve it. A read or compression failure fails the swap before the
		 * previous generation is replaced, so a broken publish is loud instead of leaving an up host that answers 404.
		 * An unchanged source fingerprint reuses the cached form without re-reading or recompressing it.
		 */
		private static CachedDocument read(GenerationHosting hosting, String key, CachedDocument previous) {
			Optional<GenerationHosting.HostedObject> object = hosting.hosted(key);
			if (object.isEmpty()) return null;
			Path file = object.get().file();
			if (previous != null && previous.matchesSource(file)) return previous;
			try {
				return CachedDocument.read(file);
			} catch (IOException | RuntimeException failed) {
				throw new IllegalStateException("Cannot cache the hosted " + key + " document " + file, failed);
			}
		}

		CachedDocument get(String key) {
			if (GenerationHosting.HEAD_DOCUMENT_KEY.equals(key)) return head;
			if (GenerationHosting.JOURNAL_KEY.equals(key)) return journal;
			if (ContractRoutes.HEAD_SIGNATURE_KEY.equals(key)) return headSignature;
			return null;
		}
	}

	public Optional<Path> getPath(String requestKey) {
		return hosted(requestKey).map(GenerationHosting.HostedObject::file)
				.filter(path -> !Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS));
	}

	/** The request-serving lookup: validated and sized at the hosting swap, so the event loop touches no filesystem. */
	public Optional<GenerationHosting.HostedObject> hosted(String requestKey) {
		if (requestKey == null) return Optional.empty();
		if (requestKey.equals(GenerationHosting.HEAD_DOCUMENT_KEY)
				|| requestKey.equals(GenerationHosting.JOURNAL_KEY)) {
			return hosting.hosted(requestKey);
		}
		if (HashUtils.isSha1(requestKey)) return hosting.hosted(HashUtils.normalizeSha1(requestKey));
		return Optional.empty();
	}

	private final ActivityTracker activityTracker = new ActivityTracker();

	public ActivityTracker activityTracker() {
		return activityTracker;
	}

	/** The activity command's read model, with object hashes resolved against the current generation's pack paths. */
	public ActivityTracker.Snapshot activitySnapshot() {
		long throughput = trafficHandler == null ? -1 : trafficHandler.trafficCounter().lastWriteThroughput();
		if (throughput >= 0) activityTracker.writeThroughput(throughput);
		return activityTracker.snapshot(packPaths());
	}

	/** The hosted pack's paths by object hash, read once per head document: an open Server screen asks every second. */
	private Map<String, String> packPaths() {
		CachedDocument head = document(GenerationHosting.HEAD_DOCUMENT_KEY);
		PackPaths known = packPaths;
		if (known != null && known.head() == head) return known.byHash();
		Map<String, String> names = new HashMap<>();
		getPath(GenerationHosting.HEAD_DOCUMENT_KEY).ifPresent(file -> {
			GenerationJsons.HeadDocumentFields document = ModpackContentTools.readHeadDocument(file);
			if (document != null && document.policy.groups != null) {
				document.policy.groups
						.forEach((group, fields) -> fields.files.forEach((path, entry) -> names.put(entry.sha1, path)));
			}
		});
		packPaths = new PackPaths(head, names);
		return names;
	}

	private record PackPaths(CachedDocument head, Map<String, String> byHash) {}

	private volatile PackPaths packPaths;

	/** Who serves the endpoint the login handshake advertises; anything reasoning about it asks here. */
	public enum EndpointOwner {
		BUILT_IN, EXTERNAL
	}

	public EndpointOwner endpointOwner() {
		ServerConfigJsons.ServerConfigFieldsV3 config = ServerConfigStore.current();
		if (!config.modpackHost) return EndpointOwner.EXTERNAL;
		return config.connectionMode == ModpackConnectionMode.HTTP && config.bindPort == -1 ? EndpointOwner.EXTERNAL
				: EndpointOwner.BUILT_IN;
	}

	public synchronized Optional<ChannelFuture> start() {
		if (isRunning()) {
			LOGGER.warn("Modpack hosting is already running");
			return Optional.ofNullable(serverChannel);
		}

		// An external endpoint's game-port advertisement outlives a config change, and would block the next registration.
		if (ServerHolepunchBridge.isRegistered()) stop();

		ServerConfigJsons.ServerConfigFieldsV3 config = ServerConfigStore.current();
		if (!config.modpackHost) {
			LOGGER.warn("Built-in modpack hosting is disabled in config");
			return Optional.empty();
		}

		if (document(GenerationHosting.HEAD_DOCUMENT_KEY) == null) {
			LOGGER.warn("No current generation record is prepared. Can't start modpack hosting.");
			return Optional.empty();
		}
		if (endpointOwner() == EndpointOwner.EXTERNAL) {
			advertiseOnGamePort();
			logAdvertisedEndpoint(config);
			return Optional.empty();
		}
		// The event loop validates secrets against an in-memory snapshot; this keeps it current off the event loop.
		SecretsStore.start();

		ModpackConnectionMode connectionMode = config.connectionMode;
		if (config.disableInternalTLS) {
			LOGGER.info(
					"Internal TLS termination is disabled; the listener serves plaintext and expects TLS to be terminated in front of it");
		}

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
			if (certificateFingerprint != null) {
				LOGGER.info("AutoModpack host certificate fingerprint: {}", certificateFingerprint);
			}
			return started;
		} catch (Exception e) {
			LOGGER.error("Failed to start modpack hosting", e);
			stop();
			return Optional.empty();
		}
	}

	/**
	 * A static host serves the pack but cannot say what this server runs, so the server answers that itself on the
	 * Minecraft port. It serves no pack here and does not count as {@link #isRunning}. Never reached with
	 * {@code modpack-host = false}, where another AutoModpack host may own the pack and sign it with its own key.
	 */
	private void advertiseOnGamePort() {
		if (ServerConfigStore.current().disableInternalTLS) return;
		try {
			startReaders();
			prepareTls();
			startSharedTraffic();
			ServerHolepunchBridge.register(this, true);
		} catch (Exception e) {
			LOGGER.error("Failed to advertise this server's versions on the Minecraft port", e);
			stop();
		}
	}

	private Optional<ChannelFuture> startDedicated(ModpackConnectionMode connectionMode) {
		ServerConfigJsons.ServerConfigFieldsV3 config = ServerConfigStore.current();
		String address = config.bindAddress;
		int port = config.bindPort;
		InetSocketAddress bindAddress = address == null || address.isBlank() ? new InetSocketAddress(port)
				: new InetSocketAddress(address, port);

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

		serverChannel = new ServerBootstrap().channel(socketChannelClass)
				.childOption(ChannelOption.TCP_NODELAY, true)
				.childHandler(new ChannelInitializer<SocketChannel>() {
					@Override
					protected void initChannel(SocketChannel ch) {
						// A PROXY header claims a source address that feeds secret validation, so only an opted-in listener consumes it.
						if (ServerConfigStore.current().acceptProxyProtocol) {
							ch.pipeline().addLast("proxy-protocol", new ProxyProtocolHandler());
						}
						// Silent connections are reaped far past the keep-alive window; a streamed body completes writes inside it.
						ch.pipeline()
								.addLast(
										IdleStateHandler.class.getSimpleName(),
										new IdleStateHandler(0, 0, NetworkTimings.HTTP_IDLE_REAP_SECONDS));
						ch.pipeline().addLast("traffic-shaper", NettyServer.this.trafficHandler());
						if (connectionMode == ModpackConnectionMode.MAGIC) {
							ch.pipeline()
									.addLast(
											Environment.MOD_ID + "-magic-gate",
											new AmmhGateHandler(NettyServer.this, false));
							return;
						}
						installContractHandlers(ch.pipeline(), false);
					}
				})
				.group(eventLoopGroup)
				.localAddress(bindAddress)
				.bind()
				.syncUninterruptibly();
		return Optional.of(serverChannel);
	}

	/** What clients will dial, so a report shows the advertised route without reproducing the login. */
	private void logAdvertisedEndpoint(ModpackConnectionMode mode) {
		logAdvertisedEndpoint(ServerConfigStore.current(), mode);
	}

	/** Logs the route this server currently advertises to joining players. */
	public static void logAdvertisedEndpoint(ServerConfigJsons.ServerConfigFieldsV3 config) {
		if (config != null) logAdvertisedEndpoint(config, config.connectionMode);
	}

	private static void logAdvertisedEndpoint(
			ServerConfigJsons.ServerConfigFieldsV3 config,
			ModpackConnectionMode mode) {
		String host = config.advertisedEndpointHost == null || config.advertisedEndpointHost.isBlank() ? "<joined host>"
				: config.advertisedEndpointHost;
		String port = config.advertisedEndpointPort == -1 ? "<joined port>"
				: Integer.toString(config.advertisedEndpointPort);
		String basePath = config.advertisedEndpointPath == null ? "" : config.advertisedEndpointPath.trim();
		String docsPath = config.advertisedDocumentsPath == null ? "" : config.advertisedDocumentsPath.trim();
		if (mode == ModpackConnectionMode.HTTP && (!basePath.isEmpty() || !docsPath.isEmpty())) {
			String docsNote = docsPath.isEmpty() ? "" : ", documents " + basePath + docsPath;
			LOGGER.info(
					"Modpack endpoint advertised to clients: {}:{}{} (mode {}{})", host, port, basePath, mode,
					docsNote);
			if (!docsPath.isEmpty() && config.modpackHost && config.bindPort != -1) {
				LOGGER.warn(
						"advertised-documents-path is set while the built-in HTTP listener is enabled on bind-port {}: AutoModpack's built-in listener serves only from root, so requests to {} will 404 unless an external host or rewriting proxy serves it.",
						config.bindPort, basePath + docsPath);
			}
		} else {
			LOGGER.info("Modpack endpoint advertised to clients: {}:{} (mode {})", host, port, mode);
			if (mode != ModpackConnectionMode.HTTP && (!basePath.isEmpty() || !docsPath.isEmpty())) {
				LOGGER.warn(
						"advertised-path and advertised-documents-path apply only in HTTP mode and are ignored in {} mode.",
						mode);
			}
		}
		if (mode != ModpackConnectionMode.HOLEPUNCH && config.bindPort != -1 && config.advertisedEndpointPort == -1) {
			LOGGER.warn(
					"bind-port is {} but advertised-endpoint-port is -1: clients will use the port they joined on. Set advertised-endpoint-port if the modpack port is not the join port.",
					config.bindPort);
		}
	}

	/** TLS (when internal termination is on) and the URL contract, appended after whatever wire-side stack is present. */
	public void installContractHandlers(ChannelPipeline pipeline, boolean advertiseOnly) {
		// The watermark bounds queued chunks and overlaps compression with the wire, for every hosting shape.
		pipeline.channel()
				.config()
				.setWriteBufferWaterMark(
						new WriteBufferWaterMark(NetUtils.WRITE_BUFFER_LOW_WATER, NetUtils.WRITE_BUFFER_HIGH_WATER));
		if (sslCtx != null) {
			SslHandler tls = sslCtx.newHandler(pipeline.channel().alloc());
			SSLParameters parameters = tls.engine().getSSLParameters();
			NetUtils.preferTlsGroups(parameters);
			tls.engine().setSSLParameters(parameters);
			pipeline.addLast("tls", tls);
		} else LOGGER.debug("TLS termination handled externally: {}", pipeline.channel().remoteAddress());
		pipeline.addLast(Environment.MOD_ID, new HttpContractHandler(this, diskReads, advertiseOnly));
	}

	private void prepareTls() throws Exception {
		sslCtx = null;
		certificateFingerprint = null;

		if (ServerConfigStore.current().disableInternalTLS) {
			LOGGER.warn(
					"Internal TLS termination is disabled. Clients still use TLS; traffic must be decrypted before it reaches AutoModpack.");
			documents = documents.signed(signingKeys, null, documents);
			return;
		}

		// The folder may be shared, so the pair is generated once under one lock and never replaced: a new certificate breaks every pin.
		FileLocks.withLock(certFile.resolveSibling("tls.lock"), () -> {
			NetUtils.ensureSelfSignedTlsPair(certFile, privateKeyFile);
			warnIfPrivateKeyIsTooOpen(privateKeyFile);
			return null;
		});

		X509Certificate[] chain = NetUtils.loadCertificateChain(certFile);
		if (chain.length == 0) throw new IllegalStateException("Server certificate couldn't be loaded");

		sslCtx = SslContextBuilder.forServer(certFile.toFile(), privateKeyFile.toFile())
				.sslProvider(SslProvider.JDK)
				.protocols(NetUtils.TLS_PROTOCOL)
				.ciphers(NetUtils.TLS_CIPHERS)
				.sessionTimeout(NetworkTimings.TLS_SESSION_TIMEOUT_SECONDS)
				.build();
		certificateFingerprint = NetUtils.getFingerprint(chain[0]);
		// The signature names the leaf every listener now presents, so a new certificate is re-signed before it serves.
		documents = documents.signed(signingKeys, certificateFingerprint, documents);
	}

	/** New keys are owner-only; an existing world-readable key is left as-is and called out. */
	private static void warnIfPrivateKeyIsTooOpen(Path privateKeyFile) {
		Set<PosixFilePermission> permissions;
		try {
			permissions = Files.getPosixFilePermissions(privateKeyFile);
		} catch (UnsupportedOperationException | IOException e) {
			return;
		}
		if (permissions.stream()
				.anyMatch(
						permission -> permission.name().startsWith("GROUP_")
								|| permission.name().startsWith("OTHERS_"))) {
			LOGGER.warn(
					"{} is readable by group or others; chmod 600 so only the server user can read the private key",
					privateKeyFile);
		}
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

		SecretsStore.stop();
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
		diskReads = Executors.newFixedThreadPool(4, Threads.daemon("AutoModpack Disk Reader #%d"));
	}
}
