package pl.skidam.automodpack_core.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.netty.channel.ChannelFuture;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.BootstrapPin;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.storage.StoragePaths;

/** Host command wording and side effects: generation, host start refusal, bootstrap round trips, and group import. */
class HostCommandsTest {
	private static final String FINGERPRINT = "ab".repeat(32);
	private static final String SECRET = Secrets.generateSecret().secret();

	@TempDir
	Path gameDirectory;

	private final RecordingSink sink = new RecordingSink();
	private final HostPinServices pins = new HostPinServices() {
		@Override
		public String provisioningSecret(Path gameDirectory) {
			return SECRET;
		}

		@Override
		public String pinnedAddress(String address, String fingerprint) {
			return address + "#amp1=" + fingerprint;
		}

		@Override
		public String dnsRecord(String hostname, String fingerprint) {
			return "test-dns-record";
		}

		@Override
		public CompletableFuture<BootstrapPin.Decision> bootstrapPin(
				X509Certificate[] servedChain,
				String ownFingerprint,
				InetSocketAddress origin,
				InetSocketAddress endpoint,
				ModpackConnectionMode mode) {
			return CompletableFuture.completedFuture(
					servedChain == null
							? new BootstrapPin.Decision(null, "probed " + AddressHelpers.formatAddress(endpoint))
							: new BootstrapPin.Decision(FINGERPRINT, null));
		}
	};

	private NettyServer previousServer;
	private HostRole previousRole;
	private ServerConfigJsons.ServerConfigFieldsV3 previousConfig;
	private Environment previousEnvironment;
	private String previousDataRoot;

	private StubServer server;
	private ModpackExecutor executor;
	private Runnable roleSync = () -> {};

	@BeforeEach
	void setUp() throws Exception {
		previousServer = Hosting.serverOrNull();
		previousRole = Hosting.roleOrNull();
		previousConfig = ServerConfigStore.installed();
		previousEnvironment = Environment.installed();
		previousDataRoot = System.getProperty(StoragePaths.DATA_ROOT_PROPERTY);

		System.setProperty(
				StoragePaths.DATA_ROOT_PROPERTY, gameDirectory.resolve("data").toAbsolutePath().normalize().toString());
		TestEnvironment.swap(
				EnvironmentType.SERVER, ModPlatform.FABRIC, "test", "test", "test", "test", TestEnvironment.outerJar());

		ServerConfigJsons.ServerConfigFieldsV3 config = new ServerConfigJsons.ServerConfigFieldsV3();
		config.validateSecrets = false;
		Files.createDirectories(gameDirectory.resolve(StoragePaths.AUTOMODPACK_DIR));
		TomlConfigs.save(
				gameDirectory.resolve(StoragePaths.SERVER_CONFIG_FILE), config,
				ServerConfigJsons.ServerConfigFieldsV3.class);
		ServerConfigStore.install(config);

		executor = TestExecutors.at(
				gameDirectory.resolve(StoragePaths.SERVER_DIR), gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR),
				gameDirectory.resolve("host-generations"));
		server = new StubServer(gameDirectory, FINGERPRINT);
		Hosting.installServer(server);
		Hosting.installExecutor(executor);
	}

	@AfterEach
	void tearDown() {
		if (executor != null) executor.stop();
		Hosting.clear();
		Hosting.installServer(previousServer);
		Hosting.installRole(previousRole);
		ServerConfigStore.install(previousConfig);
		TestEnvironment.restore(previousEnvironment);
		if (previousDataRoot == null) System.clearProperty(StoragePaths.DATA_ROOT_PROPERTY);
		else System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, previousDataRoot);
	}

	@Test
	void generatePublishesFromTheGameDirectory() throws Exception {
		installGeneratedRole();
		Path content = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve("main/config/example.txt");
		Files.createDirectories(content.getParent());
		Files.writeString(content, "one", StandardCharsets.UTF_8);

		assertEquals(1, commands().generate(null));

		assertTrue(sink.contains("Generating modpack..."), sink.text());
		assertTrue(sink.contains("PUBLISHED"), sink.text());
		assertTrue(sink.contains("Diff: +1"), sink.text());
		assertTrue(executor.currentDocument().isPresent());
	}

	@Test
	void hostStartRefusesWithoutAHostRoleAfterSyncing() {
		AtomicInteger syncs = new AtomicInteger();
		roleSync = syncs::incrementAndGet;

		assertEquals(1, commands().hostStart());

		assertEquals(1, syncs.get());
		assertTrue(sink.contains("FAILED: The modpack host is not running"), sink.text());
		assertFalse(server.isRunning());
	}

	@Test
	void hostStartUsesTheRoleReReadDuringSync() {
		roleSync = () -> {
			try {
				installGeneratedRole();
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		};

		assertEquals(1, commands().hostStart());

		assertTrue(sink.contains("Modpack hosting started!"), sink.text());
		assertTrue(server.isRunning());
	}

	@Test
	void bootstrapPinAndInstallRoundTripPinsOnlyTheServedCertificate() throws Exception {
		installGeneratedRole();
		Path content = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve("main/config/example.txt");
		Files.createDirectories(content.getParent());
		Files.writeString(content, "one", StandardCharsets.UTF_8);
		ModpackExecutor.PublishResult publish = executor.publish(null);
		assertInstanceOf(ModpackExecutor.Published.class, publish);
		Path export = gameDirectory.resolve(StoragePaths.BOOTSTRAP_EXPORT_FILE);

		assertEquals(1, commands().bootstrapPin("play.example.com:25565", null));
		assertTrue(sink.contains("Bootstrap file exported"), sink.text());
		ConnectionJsons.KnownHostsBootstrapFields pin = ConfigTools
				.read(export, ConnectionJsons.KnownHostsBootstrapFields.class)
				.orElseThrow();
		assertEquals("play.example.com:25565", pin.origin);
		assertEquals(FINGERPRINT, pin.fingerprint);
		assertNull(pin.endpoint);

		sink.clear();
		assertEquals(1, commands().bootstrapInstall("play.example.com:25565", null));
		assertTrue(sink.contains("The file includes a provisioning secret. Treat it as a credential."), sink.text());
		ConnectionJsons.KnownHostsBootstrapFields install = ConfigTools
				.read(export, ConnectionJsons.KnownHostsBootstrapFields.class)
				.orElseThrow();
		assertEquals("play.example.com:25565", install.origin);
		assertEquals(FINGERPRINT, install.fingerprint);
		assertEquals("play.example.com:25565", install.endpoint);
		assertEquals(ModpackConnectionMode.HOLEPUNCH, install.connectionMode);
		assertEquals(SECRET, install.secret);

		// TLS terminated in front of a plaintext listener is the front's certificate: probed at the endpoint, never this host's pin.
		ServerConfigStore.current().disableInternalTLS = true;
		sink.clear();
		assertEquals(1, commands().bootstrapInstall("play.example.com:25565", null));
		assertTrue(sink.contains("No certificate pin: probed play.example.com:25565"), sink.text());
		install = ConfigTools.read(export, ConnectionJsons.KnownHostsBootstrapFields.class).orElseThrow();
		assertNull(install.fingerprint);
	}

	@Test
	void groupsImportDeclaresFoldersUnderTheGameDirectory() throws Exception {
		Path groups = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR);
		Files.createDirectories(groups.resolve("shaders"));
		Files.writeString(groups.resolve("shaders/pack.txt"), "s", StandardCharsets.UTF_8);

		assertEquals(1, commands().groupsImport(null));

		assertTrue(sink.contains("Imported group(s) into server.toml: shaders"), sink.text());
		assertTrue(sink.contains("Run /automodpack generate to publish the updated group list."), sink.text());
		ServerConfigJsons.ServerConfigFieldsV3 reloaded = TomlConfigs.read(
				gameDirectory.resolve(StoragePaths.SERVER_CONFIG_FILE), ServerConfigJsons.ServerConfigFieldsV3.class)
				.orElseThrow();
		assertTrue(reloaded.modpack.groups.containsKey("shaders"));
		assertTrue(ServerConfigStore.current().modpack.groups.containsKey("shaders"));
	}

	private HostCommands commands() {
		return new HostCommands(gameDirectory, sink, roleSync, value -> value, pins, Runnable::run);
	}

	private void installGeneratedRole() throws IOException {
		Hosting.installRole(HostRole.open(EnvironmentType.SERVER, gameDirectory, executor));
	}

	/** Records each semantic message and what it would render as, without touching the game thread. */
	private static final class RecordingSink implements ReplySink {
		private final List<Entry> entries = new ArrayList<>();

		@Override
		public void send(List<Segment> message, boolean broadcast) {
			StringBuilder text = new StringBuilder();
			for (Segment segment : message) text.append(segment.text());
			entries.add(new Entry(text.toString(), List.copyOf(message), broadcast));
		}

		void clear() {
			entries.clear();
		}

		boolean contains(String needle) {
			return entries.stream().anyMatch(entry -> entry.text().contains(needle));
		}

		String text() {
			return entries.stream().map(Entry::text).reduce((left, right) -> left + "\n" + right).orElse("");
		}

		private record Entry(String text, List<Segment> segments, boolean broadcast) {}
	}

	/** A host with no listener: start/stop flip one flag, and the certificate and endpoint answers are fixed. */
	private static final class StubServer extends NettyServer {
		private final String fingerprint;
		private boolean running;

		StubServer(Path gameDirectory, String fingerprint) {
			super(gameDirectory);
			this.fingerprint = fingerprint;
		}

		@Override
		public String getCertificateFingerprint() {
			return fingerprint;
		}

		@Override
		public X509Certificate[] certificateChain() {
			return new X509Certificate[0];
		}

		@Override
		public EndpointOwner endpointOwner() {
			return EndpointOwner.BUILT_IN;
		}

		@Override
		public synchronized Optional<ChannelFuture> start() {
			running = true;
			return Optional.empty();
		}

		@Override
		public synchronized boolean stop() {
			running = false;
			return true;
		}

		@Override
		public boolean isRunning() {
			return running;
		}
	}
}
