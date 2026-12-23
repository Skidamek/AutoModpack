package pl.skidam.automodpack_core.host;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import io.netty.channel.ChannelFuture;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.protocol.DnsPinResolver;
import pl.skidam.automodpack_core.protocol.ServerAddressPin;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.storage.StoragePaths;

/** One dedicated server's host in a temporary folder, with a listener that only flips a flag. */
abstract class HostHarness {
	static final String SECRET = Secrets.generateSecret().secret();

	@TempDir
	Path gameDirectory;

	final RecordingSink sink = new RecordingSink();
	private final HostPinServices pins = new HostPinServices() {
		@Override
		public String provisioningSecret(Path gameDirectory) {
			return SECRET;
		}

		@Override
		public String pinnedAddress(String address, String signingFingerprint) {
			return ServerAddressPin.formatSigning(address, signingFingerprint);
		}

		@Override
		public String dnsRecord(String hostname, String signingFingerprint) {
			return DnsPinResolver.formatSigningRecord(hostname, signingFingerprint);
		}
	};

	private NettyServer previousServer;
	private HostRole previousRole;
	private ServerConfigJsons.ServerConfigFieldsV3 previousConfig;
	private Environment previousEnvironment;
	private String previousDataRoot;

	StubServer server;
	ModpackExecutor executor;
	Runnable roleSync = () -> {};
	HostCommands.OnlineNotifier notifier = (token, force) -> {};

	@BeforeEach
	final void setUp() throws Exception {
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
		server = new StubServer(gameDirectory);
		Hosting.installServer(server);
		Hosting.installExecutor(executor);
	}

	@AfterEach
	final void tearDown() {
		if (executor != null) executor.stop();
		Hosting.clear();
		Hosting.installServer(previousServer);
		Hosting.installRole(previousRole);
		ServerConfigStore.install(previousConfig);
		TestEnvironment.restore(previousEnvironment);
		if (previousDataRoot == null) System.clearProperty(StoragePaths.DATA_ROOT_PROPERTY);
		else System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, previousDataRoot);
	}

	HostCommands commands() {
		return new HostCommands(gameDirectory, sink, roleSync, value -> value, pins, Runnable::run, notifier);
	}

	void installGeneratedRole() throws IOException {
		Hosting.installRole(HostRole.open(EnvironmentType.SERVER, gameDirectory, executor));
	}

	/** Records each semantic message and what it would render as, without touching the game thread. */
	static final class RecordingSink implements ReplySink {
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

	/** A host with no listener: start/stop flip one flag. */
	static final class StubServer extends NettyServer {
		private EndpointOwner owner = EndpointOwner.BUILT_IN;
		private boolean running;

		StubServer(Path gameDirectory) {
			super(gameDirectory);
		}

		@Override
		public EndpointOwner endpointOwner() {
			return owner;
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
