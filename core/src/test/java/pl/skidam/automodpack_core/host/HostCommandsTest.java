package pl.skidam.automodpack_core.host;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import javax.security.auth.x500.X500Principal;

import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;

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
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.BootstrapPin;
import pl.skidam.automodpack_core.protocol.DnsPinResolver;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.ServerAddressPin;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.storage.StoragePaths;

/** Host command wording and side effects: generation, host start refusal, pins and bootstrap round trips, and group import. */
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
		public String pinnedAddress(String address, String signingFingerprint) {
			return ServerAddressPin.formatSigning(address, signingFingerprint);
		}

		@Override
		public String legacyPinnedAddress(String address, String certificateFingerprint) {
			return ServerAddressPin.format(address, certificateFingerprint);
		}

		@Override
		public String dnsRecord(String hostname, String signingFingerprint) {
			return DnsPinResolver.formatSigningRecord(hostname, signingFingerprint);
		}

		@Override
		public String legacyDnsRecord(String hostname, String certificateFingerprint) {
			return DnsPinResolver.formatRecord(hostname, certificateFingerprint);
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
	private X509Certificate selfSigned;
	private ModpackExecutor executor;
	private Runnable roleSync = () -> {};
	private HostCommands.OnlineNotifier notifier = (token, force) -> {};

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
		selfSigned = NetUtils.selfSign(NetUtils.generateKeyPair());
		server = new StubServer(gameDirectory, new X509Certificate[]{selfSigned});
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

		assertEquals(1, commands().generate(null, HostCommands.Notice.ONLINE));

		assertTrue(sink.contains("Generating modpack..."), sink.text());
		assertTrue(sink.contains("PUBLISHED"), sink.text());
		assertTrue(sink.contains("Diff: +1"), sink.text());
		assertTrue(executor.currentDocument().isPresent());
	}

	@Test
	void exportPacksWritesThePublishedDefaultGroupsAndNamesWhatItLeftOut() throws Exception {
		installGeneratedRole();
		TestEnvironment.swap(
				EnvironmentType.SERVER, ModPlatform.FABRIC, "fabric", "1.21.1", "0.16.9", "test",
				TestEnvironment.outerJar());
		ServerConfigJsons.GroupDeclaration main = new ServerConfigJsons.GroupDeclaration();
		main.selection = GroupSelectionMode.REQUIRED;
		main.merge = Set.of("/config/partial.toml");
		ServerConfigJsons.GroupDeclaration extras = new ServerConfigJsons.GroupDeclaration();
		ServerConfigJsons.GroupDeclaration windows = new ServerConfigJsons.GroupDeclaration();
		windows.selection = GroupSelectionMode.REQUIRED;
		windows.compatiblePlatforms = Set.of("windows");
		ServerConfigJsons.ServerConfigFieldsV3 config = new ServerConfigJsons.ServerConfigFieldsV3();
		config.validateSecrets = false;
		config.modpack.groups = new TreeMap<>(Map.of("main", main, "extras", extras, "windows", windows));
		ServerConfigStore.install(config);
		for (String path : List.of(
				"main/config/plain.txt", "main/config/partial.toml", "extras/config/extra.txt",
				"windows/config/windows.txt")) {
			Path file = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve(path);
			Files.createDirectories(file.getParent());
			Files.writeString(file, "a = 1", StandardCharsets.UTF_8);
		}

		Path exports = gameDirectory.resolve(StoragePaths.EXPORTS_DIR);
		commands().exportPacks(false);
		assertTrue(sink.contains("No modpack generation is published"), sink.text());
		assertTrue(Files.notExists(exports));

		commands().generate(null, HostCommands.Notice.QUIET);
		String fileName = executor.currentDocument().orElseThrow().manifest().modpackId();
		sink.clear();
		assertEquals(1, commands().exportPacks(false));

		assertTrue(sink.contains("only AutoModpack can apply: config/partial.toml"), sink.text());
		assertTrue(sink.contains("by default: extras, windows"), sink.text());
		for (Map.Entry<String, String> index : Map.of(".mrpack", "modrinth.index.json", ".zip", "manifest.json")
				.entrySet()) {
			assertTrue(sink.contains(fileName + index.getKey()), sink.text());
			try (ZipFile zip = new ZipFile(exports.resolve(fileName + index.getKey()).toFile())) {
				assertEquals(
						Set.of(index.getValue(), "overrides/config/plain.txt"),
						zip.stream().map(ZipEntry::getName).collect(Collectors.toSet()));
			}
		}
	}

	@Test
	void onlinePlayersHearOfEachPublishAndForceRepeatsTheCurrentVersion() throws Exception {
		installGeneratedRole();
		Path content = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve("main/config/example.txt");
		Files.createDirectories(content.getParent());
		Files.writeString(content, "one", StandardCharsets.UTF_8);
		List<String> notices = new ArrayList<>();
		notifier = (token, force) -> notices.add((force ? "force " : "online ") + token);

		commands().generate(null, HostCommands.Notice.ONLINE);
		String token = executor.currentDocument().orElseThrow().contentToken();
		assertEquals(List.of("online " + token), notices);

		commands().generate(null, HostCommands.Notice.ONLINE);
		commands().generate(null, HostCommands.Notice.QUIET);
		assertEquals(List.of("online " + token), notices, "an unchanged pack is news to no one");

		commands().generate(null, HostCommands.Notice.FORCE);
		assertEquals(List.of("online " + token, "force " + token), notices);

		Files.writeString(content, "two", StandardCharsets.UTF_8);
		commands().generate(null, HostCommands.Notice.QUIET);
		assertEquals(2, notices.size(), "quiet publishes tell no one");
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
		assertEquals(server.signingFingerprint(), pin.signingFingerprint);
		assertNull(pin.endpoint);

		sink.clear();
		assertEquals(1, commands().bootstrapInstall("play.example.com:25565", null));
		assertTrue(
				sink.contains("These files include a download secret. Send them only to players you trust."),
				sink.text());
		ConnectionJsons.KnownHostsBootstrapFields install = ConfigTools
				.read(export, ConnectionJsons.KnownHostsBootstrapFields.class)
				.orElseThrow();
		assertEquals("play.example.com:25565", install.origin);
		assertEquals(FINGERPRINT, install.fingerprint);
		assertEquals("play.example.com:25565", install.endpoint);
		assertEquals(ModpackConnectionMode.HOLEPUNCH, install.connectionMode);
		assertEquals(SECRET, install.secret);
		assertEquals(server.signingFingerprint(), install.signingFingerprint);

		// TLS terminated in front of a plaintext listener is the front's certificate: probed at the endpoint, never this host's pin.
		ServerConfigStore.current().disableInternalTLS = true;
		sink.clear();
		assertEquals(1, commands().bootstrapInstall("play.example.com:25565", null));
		assertTrue(sink.contains("No certificate pin: probed play.example.com:25565"), sink.text());
		install = ConfigTools.read(export, ConnectionJsons.KnownHostsBootstrapFields.class).orElseThrow();
		assertNull(install.fingerprint);
		assertEquals(server.signingFingerprint(), install.signingFingerprint);
	}

	@Test
	void bootstrapWritesPacksThatHoldOnlyAutoModpackAndTheFileForEveryLauncher() throws Exception {
		installGeneratedRole();
		TestEnvironment.swap(
				EnvironmentType.SERVER, ModPlatform.NEOFORGE, "neoforge", "1.21.1", "21.1.77", "5.0.0",
				TestEnvironment.outerJar());
		Path exports = gameDirectory.resolve(StoragePaths.EXPORTS_DIR);
		Path bootstrap = gameDirectory.resolve(StoragePaths.BOOTSTRAP_EXPORT_FILE);

		assertEquals(1, commands().bootstrapPin("play.example.com:25565", null));
		assertStarterPacks(exports.resolve("play.example.com-pin"), bootstrap);

		Path content = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve("main/config/example.txt");
		Files.createDirectories(content.getParent());
		Files.writeString(content, "one", StandardCharsets.UTF_8);
		assertInstanceOf(ModpackExecutor.Published.class, executor.publish(null));
		assertEquals(1, commands().bootstrapInstall("play.example.com:25565", "My Server"));
		assertTrue(Files.readString(bootstrap).contains(SECRET));
		assertStarterPacks(exports.resolve("My Server-install"), bootstrap);
		assertTrue(sink.contains("My Server-install.zip"), sink.text());
		assertTrue(sink.contains("not found on Modrinth, so the .mrpack holds it"), sink.text());
		assertTrue(sink.contains("not found on CurseForge, so the .zip holds it"), sink.text());

		JsonObject manifest = json(exports.resolve("My Server-install.zip"), "manifest.json");
		assertEquals("minecraftModpack", manifest.get("manifestType").getAsString());
		assertEquals(1, manifest.get("manifestVersion").getAsInt());
		assertEquals("My Server", manifest.get("name").getAsString());
		assertEquals("overrides", manifest.get("overrides").getAsString());
		assertEquals("", manifest.get("version").getAsString());
		JsonObject minecraft = manifest.getAsJsonObject("minecraft");
		assertEquals("1.21.1", minecraft.get("version").getAsString());
		JsonObject loader = minecraft.getAsJsonArray("modLoaders").get(0).getAsJsonObject();
		assertEquals("neoforge-21.1.77", loader.get("id").getAsString());
		assertTrue(loader.get("primary").getAsBoolean());
		JsonObject index = json(exports.resolve("My Server-install.mrpack"), "modrinth.index.json");
		assertEquals("", index.get("versionId").getAsString());
		assertEquals("21.1.77", index.getAsJsonObject("dependencies").get("neoforge").getAsString());
	}

	private static void assertStarterPacks(Path pack, Path bootstrap) throws IOException {
		for (String index : List.of("modrinth.index.json", "manifest.json")) {
			boolean mrpack = index.startsWith("modrinth");
			Path archive = pack.resolveSibling(pack.getFileName() + (mrpack ? ".mrpack" : ".zip"));
			try (ZipFile zip = new ZipFile(archive.toFile())) {
				assertEquals(
						Set.of(
								index, "overrides/mods/automodpack-5.0.0.jar",
								"overrides/automodpack/automodpack-bootstrap.json"),
						zip.stream().map(ZipEntry::getName).collect(Collectors.toSet()));
				JsonObject expected = ConfigTools.GSON.fromJson(Files.readString(bootstrap), JsonObject.class);
				assertEquals(FINGERPRINT, expected.remove("fingerprint").getAsString());
				assertEquals(
						expected, json(archive, "overrides/automodpack/automodpack-bootstrap.json"),
						"the packs ship a version that needs only the Server fingerprint");
				assertArrayEquals(
						Files.readAllBytes(TestEnvironment.outerJar()),
						zip.getInputStream(zip.getEntry("overrides/mods/automodpack-5.0.0.jar")).readAllBytes());
			}
		}
	}

	private static JsonObject json(Path archive, String entry) throws IOException {
		try (ZipFile zip = new ZipFile(archive.toFile())) {
			return ConfigTools.GSON.fromJson(
					new String(zip.getInputStream(zip.getEntry(entry)).readAllBytes(), StandardCharsets.UTF_8),
					JsonObject.class);
		}
	}

	@Test
	void selfSignedHostNamesTheServerFingerprintPlusTheCertificateForOldClients() throws Exception {
		String signing = server.signingFingerprint();
		String certificate = NetUtils.getFingerprint(selfSigned);

		assertEquals(1, commands().fingerprint());
		assertEquals(1, commands().invite("Play.Example.com"));
		assertEquals(1, commands().fingerprintDns("play.example.com"));

		assertTrue(sink.contains("Server fingerprint - " + signing), sink.text());
		assertTrue(sink.contains("AutoModpack rc.8 and older - " + certificate), sink.text());
		assertTrue(
				sink.contains(
						"Share a pinned address so players verify without a prompt: /automodpack invite <address>"),
				sink.text());
		assertTrue(sink.contains("play.example.com:25565#amp2=" + signing), sink.text());
		assertTrue(sink.contains("play.example.com:25565#amp1=" + certificate), sink.text());
		assertTrue(
				sink.contains(
						"Pin bootstrap file (no secret, safe to share): /automodpack host bootstrap pin play.example.com:25565"),
				sink.text());
		assertTrue(
				sink.contains(
						"Install bootstrap file (holds a secret, trusted players only): /automodpack host bootstrap install play.example.com:25565"),
				sink.text());
		assertTrue(sink.contains("_automodpack.play.example.com. IN TXT \"v=amp2;fp=" + signing + "\""), sink.text());
		assertTrue(
				sink.contains("_automodpack.play.example.com. IN TXT \"v=amp1;fp=" + certificate + "\""), sink.text());
	}

	@Test
	void aboutListsFingerprintAndBootstrapUsage() {
		assertEquals(1, commands().about());

		assertTrue(sink.contains("/automodpack host fingerprint [dns <hostname>]"), sink.text());
		assertTrue(sink.contains("/automodpack host bootstrap pin|install <address> [name <name>]"), sink.text());
	}

	@Test
	void hostWithoutItsOwnSelfSignedCertificatePrintsNoCertificateLines() throws Exception {
		KeyPair caKeys = NetUtils.generateKeyPair();
		X509Certificate leaf = issue(caKeys, NetUtils.generateKeyPair());
		X509Certificate[] issued = {leaf, NetUtils.selfSign(caKeys)};
		String signing = server.signingFingerprint();
		Runnable caChain = () -> server.chain = issued;
		Runnable caLeafAlone = () -> server.chain = new X509Certificate[]{leaf};
		Runnable terminatedInFront = () -> ServerConfigStore.current().disableInternalTLS = true;
		Runnable externalHost = () -> server.owner = NettyServer.EndpointOwner.EXTERNAL;
		for (Runnable setup : List.of(caChain, caLeafAlone, terminatedInFront, externalHost)) {
			sink.clear();
			server.chain = new X509Certificate[]{selfSigned};
			server.owner = NettyServer.EndpointOwner.BUILT_IN;
			ServerConfigStore.current().disableInternalTLS = false;
			setup.run();

			assertEquals(1, commands().fingerprint());
			assertEquals(1, commands().invite("play.example.com"));
			assertEquals(1, commands().fingerprintDns("play.example.com"));

			assertTrue(sink.contains("Server fingerprint - " + signing), sink.text());
			assertTrue(sink.contains("play.example.com:25565#amp2=" + signing), sink.text());
			assertTrue(sink.contains("v=amp2;fp=" + signing), sink.text());
			assertFalse(sink.contains("rc.8"), sink.text());
			assertFalse(sink.contains("amp1"), sink.text());
		}
	}

	@Test
	void hostingOverviewReadsTheServerFingerprintWithoutCreatingAKey() throws Exception {
		Path key = gameDirectory.resolve(StoragePaths.SIGNING_KEY_FILE);
		TestEnvironment.swap(
				EnvironmentType.CLIENT, ModPlatform.FABRIC, "test", "test", "test", "test", TestEnvironment.outerJar());

		HostCommands.Overview before = HostCommands.readOverview(gameDirectory);
		assertNull(before.signingFingerprint());
		assertNull(before.pinSuffix());
		assertFalse(Files.exists(key));

		String signing = server.signingFingerprint();
		Hosting.clear();
		assertEquals("#amp2=" + signing, HostCommands.readOverview(gameDirectory).pinSuffix());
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
		return new HostCommands(gameDirectory, sink, roleSync, value -> value, pins, Runnable::run, notifier);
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

	/** A CA-issued leaf, the kind a host with a real certificate serves. */
	private static X509Certificate issue(KeyPair ca, KeyPair leaf) throws Exception {
		Date from = new Date();
		JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
				new X500Principal("CN=AutoModpack Self Signed Certificate"), BigInteger.TEN, from,
				new Date(from.getTime() + 3600_000), new X500Principal("CN=play.example.com"), leaf.getPublic());
		ContentSigner signer = new JcaContentSignerBuilder("SHA256withECDSA").build(ca.getPrivate());
		return new JcaX509CertificateConverter().getCertificate(builder.build(signer));
	}

	/** A host with no listener: start/stop flip one flag, and it serves a fixed chain from the built-in endpoint. */
	private static final class StubServer extends NettyServer {
		private X509Certificate[] chain;
		private EndpointOwner owner = EndpointOwner.BUILT_IN;
		private boolean running;

		StubServer(Path gameDirectory, X509Certificate[] chain) {
			super(gameDirectory);
			this.chain = chain;
		}

		@Override
		public String getCertificateFingerprint() {
			try {
				return NetUtils.getFingerprint(chain[0]);
			} catch (CertificateEncodingException e) {
				throw new IllegalStateException(e);
			}
		}

		@Override
		public X509Certificate[] certificateChain() {
			return chain.clone();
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
