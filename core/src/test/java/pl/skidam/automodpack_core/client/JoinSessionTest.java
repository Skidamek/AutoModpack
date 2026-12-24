package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.CertificatePinMismatchException;
import pl.skidam.automodpack_core.protocol.CertificateTrustCancelledException;
import pl.skidam.automodpack_core.protocol.DocumentFetch;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.update.ClientStorage;

/** The join ladder's policy: prompts, persistence, wire outcomes, transport ownership, detachment and self-check silence. */
class JoinSessionTest {
	private static final String PACK = "join001";
	private static final String FILE = "config/base.toml";
	private static final long AWAIT_SECONDS = 10;

	@TempDir
	Path temporaryDirectory;

	private Environment previousEnvironment;
	private ClientScenario client;
	private ClientStorage storage;
	private ScriptedFetch fetcher;
	private RecordingUpdaters updaters;
	private RecordingPrompts prompts;
	private JoinSession session;

	@BeforeEach
	void setUp() throws Exception {
		previousEnvironment = TestEnvironment.swap("fabric", "1.20.1", "test", "0.16.0");
		if (LoaderServices.modpackLoaderOrNull() == null) {
			LoaderServices.installModpackLoader(TestEnvironment.noopLoader());
		}
		client = ClientScenario.open(temporaryDirectory.resolve("world"));
		storage = client.storage;
		fetcher = new ScriptedFetch();
		updaters = new RecordingUpdaters();
		prompts = new RecordingPrompts();
		session = new JoinSession(storage, client.loader, prompts, fetcher, updaters);
	}

	@AfterEach
	void tearDown() throws Exception {
		ClientScenario.awaitSessions();
		TestEnvironment.restore(previousEnvironment);
	}

	@Test
	void stayConnectedJoinUpdateContinuesWithoutDisconnecting() throws Exception {
		installed("v1");
		ConnectionJsons.ConnectionInfo conn = connection("origin.example", "endpoint.example");
		ConnectionStore.saveConnection(storage, PACK, conn);
		SelectedModpackTarget next = pack(client, Map.of(FILE, "v2"));
		fetcher.reply(fetched(next, conn, secret(), null));

		JoinSession stayConnected = new JoinSession(
				storage, client.loader, prompts, fetcher, (target, c, transport) -> new JoinSession.JoinUpdater() {
					@Override
					public PackSession.SilentOutcome processSilentUpdate() {
						return PackSession.SilentOutcome.NEEDS_REVIEW;
					}

					@Override
					public PackSession.UpdateOutcome processModpackUpdate(boolean showWaitingScreen) {
						return PackSession.UpdateOutcome.APPLIED;
					}

					@Override
					public CompletableFuture<JoinOutcome> processJoinUpdate(Runnable disconnectForRestart) {
						if (transport != null) transport.close();
						return CompletableFuture.completedFuture(JoinOutcome.CONTINUE);
					}

					@Override
					public void attachAndSync() {}

					@Override
					public void cancelFromPlayer() {}

					@Override
					public void close() {
						if (transport != null) transport.close();
					}
				});

		JoinOutcome outcome = stayConnected.reconcile(conn, secret(), true, null).get(AWAIT_SECONDS, TimeUnit.SECONDS);
		assertEquals(JoinOutcome.CONTINUE, outcome);
		assertEquals(0, prompts.disconnects, "a live-loaded or non-restart join update stays connected");
	}

	@Test
	void loginUpdateResponseWireByteCodesStayExact() {
		assertEquals((byte) 0, JoinOutcome.CONTINUE.code());
		assertEquals((byte) 1, JoinOutcome.UPDATE_REQUIRED.code());
		assertEquals((byte) 2, JoinOutcome.HOST_ERROR.code());
		assertEquals((byte) 3, JoinOutcome.CLIENT_REJECTED.code());
		assertEquals((byte) 4, JoinOutcome.CLIENT_DECLINED.code());
		assertEquals((byte) 5, JoinOutcome.JOIN_CANCELLED.code());
		assertEquals((byte) 6, JoinOutcome.CONTRACT_MISMATCH.code());
		assertEquals((byte) 7, JoinOutcome.LOADER_MISMATCH.code());
		assertEquals(JoinOutcome.HOST_ERROR, JoinOutcome.fromCode((byte) 42));
	}

	@Test
	void joinWithoutThePackPersistsNoConnectionRecordTrustEntryOrSecret() throws Exception {
		ConnectionJsons.ConnectionInfo connection = connection("origin.example", "endpoint.example");
		CompletableFuture<JoinOutcome> result = session.reconcile(connection, secret(), false, null);

		assertEquals(1, prompts.offers, "an unsynced origin asks the optional-pack question");
		assertEquals(0, fetcher.calls, "nothing is fetched before the answer");
		prompts.offerJoinWithout.run();
		prompts.offerCancel.run();

		assertEquals(JoinOutcome.CONTINUE, result.get(AWAIT_SECONDS, TimeUnit.SECONDS));
		assertEquals(0, prompts.disconnects, "a late cancel after the answer does nothing");
		assertEquals(0, prompts.multiplayers);
		assertFalse(Files.exists(storage.connectionFile(PACK)), "no connection record is written");
		assertFalse(Files.exists(storage.knownHostsFile()), "no certificate trust entry is written");
		assertTrue(updaters.created.isEmpty(), "no updater starts for a no-pack join");
	}

	@Test
	void acceptingTheOfferSyncsTheVersionBeforeThePack() throws Exception {
		ConnectionJsons.ConnectionInfo connection = connection("origin.example", "endpoint.example");
		AtomicBoolean versionSync = new AtomicBoolean();
		CompletableFuture<JoinOutcome> result = session.reconcile(connection, secret(), false, () -> {
			versionSync.set(true);
			return true;
		});

		await(() -> prompts.offers == 1);
		prompts.offerSync.run();

		assertEquals(JoinOutcome.UPDATE_REQUIRED, result.get(AWAIT_SECONDS, TimeUnit.SECONDS));
		assertTrue(versionSync.get(), "the accepted offer runs the version sync");
		assertEquals(0, fetcher.calls, "a version sync answers before any pack fetch");
	}

	@Test
	void acceptingTheOfferFetchesThePackWhenTheVersionSyncFindsNothing() throws Exception {
		SelectedModpackTarget target = installed("base");
		ConnectionJsons.ConnectionInfo connection = connection("origin.example", "endpoint.example");
		fetcher.reply(fetched(target, connection, secret(), new CountingTransport()));
		CompletableFuture<JoinOutcome> result = session.reconcile(connection, secret(), false, () -> false);

		await(() -> prompts.offers == 1);
		prompts.offerSync.run();

		assertEquals(JoinOutcome.CONTINUE, result.get(AWAIT_SECONDS, TimeUnit.SECONDS));
		assertEquals(1, fetcher.calls, "no version sync means the pack fetch runs as before");
	}

	@Test
	void onlyTheApprovedOriginsSetSkipsTheOriginPrompt() throws Exception {
		SelectedModpackTarget target = installed("base");
		ConnectionJsons.ConnectionInfo storedOrigin = connection("stored.example", "stored-endpoint.example");
		ConnectionStore.saveConnection(storage, PACK, storedOrigin);
		ConnectionJsons.ConnectionInfo newOrigin = connection("new.example", "new-endpoint.example");

		fetcher.reply(fetched(target, newOrigin, secret(), new CountingTransport()));
		CompletableFuture<JoinOutcome> first = session.reconcile(newOrigin, secret(), true, null);

		assertTrue(prompts.originLatch.await(AWAIT_SECONDS, TimeUnit.SECONDS));
		assertEquals(1, prompts.originChanges, "an origin outside the approved set asks the player");
		assertEquals(AddressHelpers.formatAddress(newOrigin.origin), prompts.newOrigin);
		prompts.originRefused.run();
		assertEquals(JoinOutcome.JOIN_CANCELLED, first.get(AWAIT_SECONDS, TimeUnit.SECONDS));
		// The answer completes before the channel closes, so the disconnect lands just after it.
		await(() -> prompts.disconnects == 1);

		ConnectionJsons.ConnectionInfo approved = connection("stored.example", "stored-endpoint.example");
		approved.approveOrigin(AddressHelpers.formatAddress(newOrigin.origin));
		ConnectionStore.saveConnection(storage, PACK, approved);
		prompts.reset();

		fetcher.reply(fetched(target, newOrigin, secret(), new CountingTransport()));
		JoinOutcome second = session.reconcile(newOrigin, secret(), true, null).get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(JoinOutcome.CONTINUE, second);
		assertEquals(0, prompts.originChanges, "the approved-origins set alone skips the prompt");
	}

	@Test
	void pinMismatchIsRejectedAndDismissedCertificateIsDeclined() throws Exception {
		ConnectionJsons.ConnectionInfo connection = connection("origin.example", "endpoint.example");

		fetcher.fail(new CertificatePinMismatchException("origin.example:25565", "expected", "presented"));
		JoinOutcome mismatch = session.reconcile(connection, secret(), true, null).get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(JoinOutcome.CLIENT_REJECTED, mismatch);
		assertEquals(1, prompts.failures);
		assertEquals(FailureDestination.MULTIPLAYER, prompts.lastFailure.returnDestination());
		assertEquals(1, prompts.disconnects);

		prompts.reset();
		fetcher.fail(new CertificateTrustCancelledException());
		JoinOutcome dismissed = session.reconcile(connection, secret(), true, null)
				.get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(JoinOutcome.CLIENT_DECLINED, dismissed);
		assertEquals(0, prompts.failures, "a dismissed certificate is not a second failure screen");
		assertEquals(1, prompts.disconnects);
	}

	@Test
	void transportIsClosedExactlyOnceOrOwnershipPassesToTheUpdater() throws Exception {
		SelectedModpackTarget current = installed("base");
		ConnectionJsons.ConnectionInfo connection = connection("origin.example", "endpoint.example");
		CountingTransport noWorkTransport = new CountingTransport();
		fetcher.reply(fetched(current, connection, secret(), noWorkTransport));

		JoinOutcome noWork = session.reconcile(connection, secret(), true, null).get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(JoinOutcome.CONTINUE, noWork);
		assertEquals(1, noWorkTransport.closes, "the flow closes an unused transport once");
		assertTrue(updaters.created.isEmpty());

		SelectedModpackTarget next = client.next(current, Map.of(FILE, "next"));
		CountingTransport updateTransport = new CountingTransport();
		fetcher.reply(fetched(next, connection, secret(), updateTransport));

		JoinOutcome update = session.reconcile(connection, secret(), true, null).get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(JoinOutcome.UPDATE_REQUIRED, update);
		assertEquals(1, updaters.created.size());
		RecordingUpdater updater = updaters.only();
		assertSame(updateTransport, updater.transport, "the updater owns the transport");
		assertEquals(0, updateTransport.closes, "the session does not close a transport it handed over");
		assertEquals(1, updater.updates);
	}

	@Test
	void anUpdaterThatFailsToConstructClosesTheTakenTransport() throws Exception {
		SelectedModpackTarget current = installed("base");
		ConnectionJsons.ConnectionInfo connection = connection("origin.example", "endpoint.example");
		updaters.throwOnCreate = true;
		CountingTransport transport = new CountingTransport();
		fetcher.reply(fetched(client.next(current, Map.of(FILE, "next")), connection, secret(), transport));

		JoinOutcome outcome = session.reconcile(connection, secret(), true, null).get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(JoinOutcome.UPDATE_REQUIRED, outcome);
		assertEquals(1, transport.closes, "the flow closes the transport when the updater cannot take it");
		assertEquals(1, prompts.failures);
	}

	@Test
	void aDetachedSyncWhoseUpdaterFailsToConstructClosesTheTransport() throws Exception {
		SelectedModpackTarget target = installed("base");
		storage.setDetached(PACK, true);
		ConnectionJsons.ConnectionInfo connection = connection("origin.example", "endpoint.example");
		updaters.throwOnCreate = true;
		CountingTransport transport = new CountingTransport();
		fetcher.reply(fetched(target, connection, secret(), transport));

		CompletableFuture<JoinOutcome> result = session.reconcile(connection, secret(), true, null);
		await(() -> prompts.detachedJoins == 1);
		prompts.detachedSync.run();

		assertEquals(JoinOutcome.UPDATE_REQUIRED, result.get(AWAIT_SECONDS, TimeUnit.SECONDS));
		assertEquals(1, transport.closes, "the flow closes the transport when the updater cannot take it");
		assertEquals(1, prompts.failures);
	}

	@Test
	void aSilentCommitThatNeedsReviewFallsBackToTheReviewedUpdate() throws Exception {
		SelectedModpackTarget target = installed("base");
		Path projection = storage.activeDirectory().resolve(FILE);
		ImmutableFiles.deleteIfExists(projection);
		Files.writeString(projection, "damaged", StandardCharsets.UTF_8);
		ConnectionJsons.ConnectionInfo connection = connection("origin.example", "endpoint.example");
		updaters.silentResult = PackSession.SilentOutcome.NEEDS_REVIEW;

		fetcher.reply(fetched(target, connection, secret(), new CountingTransport()));
		JoinOutcome outcome = session.reconcile(connection, secret(), true, null).get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(JoinOutcome.UPDATE_REQUIRED, outcome);
		assertEquals(1, updaters.only().silent);
		assertEquals(1, updaters.only().updates, "the same updater runs the reviewed update");
		assertEquals(0, updaters.only().closes, "the handed-back session stays open for the reviewed update");
	}

	@Test
	void silentCorrectionNeverBypassesUnverifiedJarGateOrTrust() throws Exception {
		SelectedModpackTarget target = installed("base");
		Path projection = storage.activeDirectory().resolve(FILE);
		ImmutableFiles.deleteIfExists(projection);
		Files.writeString(projection, "damaged", StandardCharsets.UTF_8);
		ConnectionJsons.ConnectionInfo connection = connection("origin.example", "endpoint.example");
		updaters.silentResult = PackSession.SilentOutcome.UPDATING;

		fetcher.reply(fetched(target, connection, secret(), new CountingTransport()));
		JoinOutcome refused = session.reconcile(connection, secret(), true, null).get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(JoinOutcome.UPDATE_REQUIRED, refused);
		assertEquals(1, updaters.only().silent, "silent correction always goes through the gated update path");
		assertEquals(0, updaters.only().updates, "a refused silent correction does not fall back to an ungated update");
		assertEquals(1, prompts.disconnects);

		prompts.reset();
		updaters.silentResult = PackSession.SilentOutcome.CONTINUE;
		fetcher.reply(fetched(target, connection, secret(), new CountingTransport()));
		JoinOutcome applied = session.reconcile(connection, secret(), true, null).get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(JoinOutcome.CONTINUE, applied);
		assertEquals(2, updaters.created.size());
		assertEquals(1, updaters.last().silent);
		assertEquals(0, updaters.last().updates);

		prompts.reset();
		int updatersBefore = updaters.created.size();
		fetcher.fail(new CertificatePinMismatchException("origin.example:25565", "expected", "presented"));
		JoinOutcome trustFailure = session.reconcile(connection, secret(), true, null)
				.get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(JoinOutcome.CLIENT_REJECTED, trustFailure);
		assertEquals(updatersBefore, updaters.created.size(), "a trust failure never reaches the updater");
	}

	@Test
	void aWaitingScreenFailureClosesTheUpdaterThatOwnsTheTransport() throws Exception {
		SelectedModpackTarget current = installed("base");
		SelectedModpackTarget next = client.next(current, Map.of(FILE, "next"));
		ConnectionJsons.ConnectionInfo connection = connection("origin.example", "endpoint.example");
		CountingTransport transport = new CountingTransport();
		fetcher.reply(fetched(next, connection, secret(), transport));
		prompts.throwOnWait = true;

		JoinOutcome outcome = session.reconcile(connection, secret(), true, null).get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(JoinOutcome.UPDATE_REQUIRED, outcome);
		assertEquals(1, updaters.only().closes, "the updater is closed when the connecting screen cannot be left");
		assertEquals(1, transport.closes, "closing the updater releases the taken transport");
	}

	@Test
	void detachedPromptShowsOnEveryDetachedJoin() throws Exception {
		SelectedModpackTarget target = installed("base");
		storage.setDetached(PACK, true);
		assertTrue(storage.isDetached(PACK), "the fixture marks the active pack detached");
		ConnectionJsons.ConnectionInfo connection = connection("origin.example", "endpoint.example");

		CountingTransport firstTransport = new CountingTransport();
		fetcher.reply(fetched(target, connection, secret(), firstTransport));
		CompletableFuture<JoinOutcome> first = session.reconcile(connection, secret(), true, null);

		await(() -> prompts.detachedJoins == 1);
		assertEquals(1, prompts.detachedJoins, "a detached join always warns");
		prompts.detachedContinue.run();
		prompts.detachedContinue.run();
		assertEquals(JoinOutcome.CONTINUE, first.get(AWAIT_SECONDS, TimeUnit.SECONDS));
		assertEquals(1, firstTransport.closes, "a second click does not close or answer again");

		CountingTransport secondTransport = new CountingTransport();
		fetcher.reply(fetched(target, connection, secret(), secondTransport));
		CompletableFuture<JoinOutcome> second = session.reconcile(connection, secret(), true, null);

		await(() -> prompts.detachedJoins == 2);
		assertEquals(2, prompts.detachedJoins, "the next detached join warns again");
		prompts.detachedContinue.run();
		assertEquals(JoinOutcome.CONTINUE, second.get(AWAIT_SECONDS, TimeUnit.SECONDS));
		assertEquals(1, secondTransport.closes);
	}

	@Test
	void approvedOriginContinuesTheLiveJoinOnSuccessAndFailure() throws Exception {
		SelectedModpackTarget target = installed("base");
		ConnectionJsons.ConnectionInfo storedOrigin = connection("stored.example", "stored-endpoint.example");
		ConnectionStore.saveConnection(storage, PACK, storedOrigin);
		ConnectionJsons.ConnectionInfo newOrigin = connection("new.example", "new-endpoint.example");

		CountingTransport successTransport = new CountingTransport();
		fetcher.reply(fetched(target, newOrigin, secret(), successTransport));
		CompletableFuture<JoinOutcome> success = session.reconcile(newOrigin, secret(), true, null);

		assertTrue(prompts.originLatch.await(AWAIT_SECONDS, TimeUnit.SECONDS));
		assertEquals(0, prompts.disconnects, "the join waits on the origin answer");
		prompts.originAllowed.run();

		assertEquals(JoinOutcome.CONTINUE, success.get(AWAIT_SECONDS, TimeUnit.SECONDS), "an approved origin joins");
		assertEquals(0, prompts.disconnects);
		assertEquals(0, prompts.multiplayers);
		assertEquals(0, prompts.failures);
		assertEquals(1, successTransport.closes);

		ClientScenario failingClient = ClientScenario.open(temporaryDirectory.resolve("failing-world"));
		SelectedModpackTarget failingTarget = pack(failingClient, Map.of(FILE, "base"));
		failingClient.apply(failingTarget);
		ConnectionJsons.ConnectionInfo failingStored = connection("stored.example", "stored-endpoint.example");
		ConnectionStore.saveConnection(failingClient.storage, PACK, failingStored);
		ConnectionJsons.ConnectionInfo failingOrigin = connection("new.example", "new-endpoint.example");
		ScriptedFetch failingFetcher = new ScriptedFetch();
		RecordingUpdaters failingUpdaters = new RecordingUpdaters();
		RecordingPrompts failingPrompts = new RecordingPrompts();
		JoinSession failingSession = new JoinSession(
				failingClient.storage, failingClient.loader, failingPrompts, failingFetcher, failingUpdaters);
		CountingTransport failureTransport = new CountingTransport();
		failingFetcher.reply(fetched(failingTarget, failingOrigin, new Secrets.Secret("", 1L), failureTransport));

		CompletableFuture<JoinOutcome> failure = failingSession.reconcile(failingOrigin, secret(), true, null);
		assertTrue(failingPrompts.originLatch.await(AWAIT_SECONDS, TimeUnit.SECONDS));
		failingPrompts.originAllowed.run();

		assertEquals(JoinOutcome.UPDATE_REQUIRED, failure.get(AWAIT_SECONDS, TimeUnit.SECONDS));
		assertEquals(1, failingPrompts.failures, "a failure after the approval shows its failure screen");
		assertEquals(FailureDestination.MULTIPLAYER, failingPrompts.lastFailure.returnDestination());
		assertEquals(1, failingPrompts.disconnects);
		assertEquals(0, failingPrompts.multiplayers);
		assertEquals(1, failureTransport.closes);
	}

	@Test
	void selfCheckStopsQuietlyWhenTheFetchFails() throws Exception {
		SelectedModpackTarget target = installed("base");
		ConnectionJsons.ConnectionInfo stored = connection("origin.example", "endpoint.example");
		ConnectionStore.saveConnection(storage, PACK, stored);
		ConnectionStore.saveClientSecret(storage, PACK, stored.origin, secret());
		fetcher.fail(new IOException("offline"));

		JoinOutcome outcome = session.selfCheck(stored.origin, null, null).get(AWAIT_SECONDS, TimeUnit.SECONDS);

		assertEquals(JoinOutcome.CONTINUE, outcome);
		assertEquals(1, fetcher.calls);
		assertEquals(0, prompts.failures, "the self-check stays quiet when only checking");
		assertEquals(0, prompts.disconnects);
		assertEquals(0, prompts.multiplayers);
	}

	private SelectedModpackTarget installed(String content) throws Exception {
		SelectedModpackTarget target = pack(client, Map.of(FILE, content));
		client.apply(target);
		return target;
	}

	private static SelectedModpackTarget pack(ClientScenario ownClient, Map<String, String> files) throws Exception {
		return ownClient.pack(PACK, files);
	}

	private static void await(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.currentTimeMillis() + AWAIT_SECONDS * 1000L;
		while (System.currentTimeMillis() < deadline) {
			if (condition.getAsBoolean()) return;
			Thread.sleep(10);
		}
		fail("condition did not become true in time");
	}

	private ModpackSync.Fetched fetched(
			SelectedModpackTarget target,
			ConnectionJsons.ConnectionInfo connection,
			Secrets.Secret secret,
			PackTransport transport) {
		PackDocument document = target.document();
		GenerationJsons.HeadDocumentFields fields = new GenerationJsons.HeadDocumentFields();
		fields.contentToken = document.contentToken();
		fields.policySha1 = document.policySha1();
		fields.createdAt = document.createdAt().toString();
		fields.ownershipLedger = document.ownershipLedger().toFields();
		fields.policy = document.manifest().toFields();
		return ModpackSync.Fetched.wire(fields, connection, secret, null, transport);
	}

	private static Secrets.Secret secret() {
		return new Secrets.Secret("join-test-secret", 1_700_000_000L);
	}

	private static InetSocketAddress origin(String host) {
		return InetSocketAddress.createUnresolved(host, 25565);
	}

	private static ConnectionJsons.ConnectionInfo connection(String originHost, String endpointHost) {
		return new ConnectionJsons.ConnectionInfo(
				origin(originHost), new InetSocketAddress(InetAddress.getLoopbackAddress(), 25566),
				ModpackConnectionMode.MAGIC, null);
	}

	/** Answers each fetch test-side, so the ladder runs against a real document without a socket. */
	private static final class ScriptedFetch implements JoinSession.Fetcher {
		private final Deque<Supplier<CompletableFuture<ModpackSync.Fetched>>> replies = new ArrayDeque<>();
		int calls;

		void reply(ModpackSync.Fetched fetched) {
			replies.add(() -> CompletableFuture.completedFuture(fetched));
		}

		void fail(Throwable failure) {
			replies.add(() -> CompletableFuture.failedFuture(failure));
		}

		@Override
		public CompletableFuture<ModpackSync.Fetched> fetch(
				ConnectionJsons.ConnectionInfo connectionInfo,
				Secrets.Secret secret,
				String validatorId) {
			calls++;
			Supplier<CompletableFuture<ModpackSync.Fetched>> reply = replies.poll();
			if (reply == null) throw new AssertionError("Unexpected fetch " + connectionInfo.origin);
			return reply.get();
		}
	}

	/** Records every updater the ladder creates and the transport ownership it receives. */
	private static final class RecordingUpdaters implements JoinSession.UpdaterFactory {
		final List<RecordingUpdater> created = new ArrayList<>();
		PackSession.SilentOutcome silentResult = PackSession.SilentOutcome.CONTINUE;
		boolean throwOnCreate;

		@Override
		public JoinSession.JoinUpdater create(
				SelectedModpackTarget target,
				ConnectionJsons.ConnectionInfo connection,
				PackTransport transport) {
			if (throwOnCreate) throw new IllegalStateException("updater construction failed");
			RecordingUpdater updater = new RecordingUpdater(transport, silentResult);
			created.add(updater);
			return updater;
		}

		RecordingUpdater only() {
			assertEquals(1, created.size());
			return created.get(0);
		}

		RecordingUpdater last() {
			return created.get(created.size() - 1);
		}
	}

	private static final class RecordingUpdater implements JoinSession.JoinUpdater {
		final PackTransport transport;
		private final PackSession.SilentOutcome silentResult;
		int silent;
		int updates;
		int attaches;
		int cancels;
		int closes;

		private RecordingUpdater(PackTransport transport, PackSession.SilentOutcome silentResult) {
			this.transport = transport;
			this.silentResult = silentResult;
		}

		@Override
		public PackSession.SilentOutcome processSilentUpdate() {
			silent++;
			return silentResult;
		}

		@Override
		public PackSession.UpdateOutcome processModpackUpdate(boolean showWaitingScreen) {
			updates++;
			return PackSession.UpdateOutcome.INCOMPLETE;
		}

		@Override
		public void attachAndSync() {
			attaches++;
		}

		@Override
		public void cancelFromPlayer() {
			cancels++;
		}

		@Override
		public void close() {
			closes++;
			if (transport != null) transport.close();
		}
	}

	/** Records the prompt the ladder chose and lets the test answer it. */
	private static final class RecordingPrompts implements JoinPrompts {
		boolean hasScreen = true;
		int offers;
		int originChanges;
		int detachedJoins;
		int repairs;
		int waits;
		int failures;
		volatile int disconnects;
		int multiplayers;
		String newOrigin;
		FailureRequest lastFailure;
		Runnable offerSync;
		Runnable offerJoinWithout;
		Runnable offerCancel;
		Runnable originAllowed;
		Runnable originRefused;
		Runnable detachedContinue;
		Runnable detachedSync;
		boolean throwOnWait;
		CountDownLatch multiplayerLatch = new CountDownLatch(1);
		CountDownLatch failureLatch = new CountDownLatch(1);
		CountDownLatch originLatch = new CountDownLatch(1);

		void reset() {
			offers = 0;
			originChanges = 0;
			detachedJoins = 0;
			repairs = 0;
			waits = 0;
			failures = 0;
			disconnects = 0;
			multiplayers = 0;
			newOrigin = null;
			lastFailure = null;
			offerSync = null;
			offerJoinWithout = null;
			offerCancel = null;
			originAllowed = null;
			originRefused = null;
			detachedContinue = null;
			detachedSync = null;
			throwOnWait = false;
			multiplayerLatch = new CountDownLatch(1);
			failureLatch = new CountDownLatch(1);
			originLatch = new CountDownLatch(1);
		}

		@Override
		public boolean hasScreen() {
			return hasScreen;
		}

		@Override
		public void modpackOffer(String origin, Runnable syncModpack, Runnable joinWithout, Runnable cancel) {
			offers++;
			offerSync = syncModpack;
			offerJoinWithout = joinWithout;
			offerCancel = cancel;
		}

		@Override
		public void originChange(
				String modpackName,
				String approvedOrigins,
				String newOrigin,
				Runnable allowed,
				Runnable refused) {
			originChanges++;
			this.newOrigin = newOrigin;
			originAllowed = allowed;
			originRefused = refused;
			originLatch.countDown();
		}

		@Override
		public void detachedJoin(
				String modpackName,
				boolean headMatchesActive,
				Runnable continueJoin,
				Runnable syncNow) {
			detachedJoins++;
			detachedContinue = continueJoin;
			detachedSync = syncNow;
		}

		@Override
		public void repairSelection(
				GenerationJsons.HeadDocumentFields fields,
				SelectionIntent savedSelection,
				Consumer<SelectionIntent> selectionAction,
				Runnable cancelAction) {
			repairs++;
		}

		@Override
		public void waiting(Runnable onCancel) {
			waits++;
			if (throwOnWait) throw new IllegalStateException("waiting screen unavailable");
		}

		@Override
		public void failure(FailureRequest request) {
			failures++;
			lastFailure = request;
			failureLatch.countDown();
		}

		@Override
		public void multiplayer() {
			multiplayers++;
			multiplayerLatch.countDown();
		}

		@Override
		public void disconnect() {
			disconnects++;
		}
	}

	/** Counts closes; every transfer is a hard test failure because the ladder decisions need no bytes. */
	private static final class CountingTransport implements PackTransport {
		int closes;

		@Override
		public CompletableFuture<Path> downloadObject(
				byte[] key,
				Path destination,
				long fileSize,
				IntConsumer progress) {
			return CompletableFuture.failedFuture(new IOException("no wire in the join policy test"));
		}

		@Override
		public CompletableFuture<Path> downloadSmallObject(
				byte[] key,
				Path destination,
				long maxBytes,
				OutputStream tap) {
			return CompletableFuture.failedFuture(new IOException("no wire in the join policy test"));
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(
				byte[] key,
				Path destination,
				PackTransport.DocumentConditional conditional,
				IntConsumer progress) {
			return CompletableFuture.failedFuture(new IOException("no wire in the join policy test"));
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(
				byte[] key,
				Path destination,
				PackTransport.DocumentConditional conditional,
				OutputStream tap) {
			return CompletableFuture.failedFuture(new IOException("no wire in the join policy test"));
		}

		@Override
		public String windowSummary() {
			return "";
		}

		@Override
		public void abortTransfers() {}

		@Override
		public void close() {
			closes++;
		}
	}
}
