package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.WireJsons;
import pl.skidam.automodpack_core.update.ClientStorage;

class LiveSyncSessionTest {
	private static final String PACK = "live001";
	private static final long AWAIT_SECONDS = 10;
	private static final PackSession.InPlay APPLIED = new PackSession.InPlay(true, false, ChangeSet.empty());
	private static final PackSession.InPlay NOT_APPLIED = new PackSession.InPlay(false, false, ChangeSet.empty());

	@TempDir
	Path temporaryDirectory;

	private Environment previousEnvironment;
	private ClientScenario client;
	private ClientStorage storage;

	@BeforeEach
	void setUp() throws Exception {
		previousEnvironment = TestEnvironment.swap("fabric", "1.21.1", "test", "0.16.0");
		if (LoaderServices.modpackLoaderOrNull() == null) {
			LoaderServices.installModpackLoader(TestEnvironment.noopLoader());
		}
		client = ClientScenario.open(temporaryDirectory.resolve("world"));
		storage = client.storage;
	}

	@AfterEach
	void tearDown() {
		TestEnvironment.restore(previousEnvironment);
	}

	@Test
	void matchingContentTokenShortCircuitsWithoutFetching() throws Exception {
		SelectedModpackTarget installed = install("v1");
		AtomicInteger fetches = new AtomicInteger();
		LiveSyncSession session = new LiveSyncSession(storage, client.loader, (conn, sec, val) -> {
			fetches.incrementAndGet();
			return CompletableFuture.failedFuture(new AssertionError("must not fetch"));
		}, (target, conn, transport) -> NOT_APPLIED);

		LiveSyncSession.Outcome outcome = session
				.checkAndMaybeApply(connection("origin.example"), secret(), installed.document().contentToken())
				.get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(LiveSyncSession.Result.UP_TO_DATE, outcome.result());
		assertEquals(0, fetches.get());
	}

	@Test
	void detachedPackSkipsLiveSyncWithoutFetching() throws Exception {
		install("v1");
		storage.setDetached(PACK, true);
		AtomicInteger fetches = new AtomicInteger();
		LiveSyncSession session = new LiveSyncSession(storage, client.loader, (conn, sec, val) -> {
			fetches.incrementAndGet();
			return CompletableFuture.failedFuture(new AssertionError("must not fetch"));
		}, (target, conn, transport) -> NOT_APPLIED);

		LiveSyncSession.Outcome outcome = session
				.checkAndMaybeApply(connection("origin.example"), secret(), "different-token")
				.get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(LiveSyncSession.Result.DETACHED, outcome.result());
		assertEquals(0, fetches.get());
	}

	@Test
	void newGenerationAppliesLiveWhenApplierSucceeds() throws Exception {
		install("v1");
		ConnectionJsons.ConnectionInfo conn = connection("origin.example");
		ConnectionStore.saveConnection(storage, PACK, conn);
		SelectedModpackTarget next = client.pack(PACK, Map.of("config/a.toml", "v2"));

		LiveSyncSession session = new LiveSyncSession(
				storage, client.loader, (c, sec, val) -> CompletableFuture.completedFuture(fetched(next, c, sec)),
				(target, c, transport) -> APPLIED);

		LiveSyncSession.Outcome outcome = session.checkAndMaybeApply(conn, secret(), next.document().contentToken())
				.get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(LiveSyncSession.Result.APPLIED, outcome.result());
		assertEquals(next.document().contentToken(), outcome.contentToken());
	}

	@Test
	void newGenerationSurfacesUpdateAvailableWhenSilentApplyDeclines() throws Exception {
		install("v1");
		ConnectionJsons.ConnectionInfo conn = connection("origin.example");
		ConnectionStore.saveConnection(storage, PACK, conn);
		SelectedModpackTarget next = client.pack(PACK, Map.of("config/a.toml", "v2"));

		LiveSyncSession session = new LiveSyncSession(
				storage, client.loader, (c, sec, val) -> CompletableFuture.completedFuture(fetched(next, c, sec)),
				(target, c, transport) -> NOT_APPLIED);

		LiveSyncSession.Outcome outcome = session.checkAndMaybeApply(conn, secret(), next.document().contentToken())
				.get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(LiveSyncSession.Result.UPDATE_AVAILABLE, outcome.result());
		assertEquals(next.document().contentToken(), outcome.contentToken());
	}

	@Test
	void unapprovedOriginSurfacesUpdateAvailableWithoutSavingConnection() throws Exception {
		install("v1");
		ConnectionJsons.ConnectionInfo original = connection("original.example");
		ConnectionStore.saveConnection(storage, PACK, original);
		ConnectionJsons.ConnectionInfo moved = connection("moved.example");
		SelectedModpackTarget next = client.pack(PACK, Map.of("config/a.toml", "v2"));
		AtomicInteger applyCalls = new AtomicInteger();

		LiveSyncSession session = new LiveSyncSession(
				storage, client.loader, (c, sec, val) -> CompletableFuture.completedFuture(fetched(next, c, sec)),
				(target, c, transport) -> {
					applyCalls.incrementAndGet();
					return APPLIED;
				});

		LiveSyncSession.Outcome outcome = session.checkAndMaybeApply(moved, secret(), next.document().contentToken())
				.get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(LiveSyncSession.Result.UPDATE_AVAILABLE, outcome.result());
		assertEquals(0, applyCalls.get());
		assertEquals("original.example", ConnectionStore.getConnection(storage, PACK).origin.getHostString());
	}

	@Test
	void liveSyncFieldsRoundTripUnderGson289() {
		WireJsons.LiveSyncFields fields = new WireJsons.LiveSyncFields();
		fields.contentToken = "tok-123";
		fields.force = true;
		fields.reconfigure = true;
		fields.connect = new WireJsons.ConnectFields();
		fields.connect.required = true;
		fields.connect.route = new WireJsons.RouteFields(ModpackConnectionMode.MAGIC, "play.example.com", 30037);

		WireJsons.LiveSyncFields parsed = WireJsons.LiveSyncFields.fromJson(fields.toJson());
		assertEquals("tok-123", parsed.contentToken);
		assertTrue(parsed.force);
		assertTrue(parsed.reconfigure);
		assertTrue(parsed.connect.required);
		assertEquals(ModpackConnectionMode.MAGIC, parsed.connect.route.mode);
		assertFalse(parsed.connect.route.host.isBlank());
	}

	private SelectedModpackTarget install(String content) throws Exception {
		SelectedModpackTarget target = client.pack(PACK, Map.of("config/a.toml", content));
		client.apply(target);
		return target;
	}

	private static ModpackSync.Fetched fetched(
			SelectedModpackTarget target,
			ConnectionJsons.ConnectionInfo connection,
			Secrets.Secret secret) {
		PackDocument document = target.document();
		GenerationJsons.HeadDocumentFields fields = new GenerationJsons.HeadDocumentFields();
		fields.contentToken = document.contentToken();
		fields.policySha1 = document.policySha1();
		fields.createdAt = document.createdAt().toString();
		fields.ownershipLedger = document.ownershipLedger().toFields();
		fields.policy = document.manifest().toFields();
		return ModpackSync.Fetched.wire(fields, connection, secret, null, null);
	}

	private static ConnectionJsons.ConnectionInfo connection(String host) {
		return new ConnectionJsons.ConnectionInfo(
				InetSocketAddress.createUnresolved(host, 25565),
				new InetSocketAddress(InetAddress.getLoopbackAddress(), 25566), ModpackConnectionMode.MAGIC, null);
	}

	private static Secrets.Secret secret() {
		return new Secrets.Secret("test-secret", System.currentTimeMillis() / 1000 + 3600);
	}
}
