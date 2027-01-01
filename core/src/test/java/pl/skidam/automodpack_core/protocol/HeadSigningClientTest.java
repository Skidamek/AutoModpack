package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.IntConsumer;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.security.auth.x500.X500Principal;

import org.bouncycastle.asn1.x509.GeneralName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.client.AcceptedHeadStore;
import pl.skidam.automodpack_core.client.AdvertiseFetcher;
import pl.skidam.automodpack_core.client.BootstrapConfig;
import pl.skidam.automodpack_core.client.BootstrapInstaller;
import pl.skidam.automodpack_core.client.ManifestFetcher;
import pl.skidam.automodpack_core.client.OriginTrustStore;
import pl.skidam.automodpack_core.client.SessionNotices;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.screen.Prompt;
import pl.skidam.automodpack_core.screen.Prompts;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.ScreenService;
import pl.skidam.automodpack_core.signing.AdvertiseSignature;
import pl.skidam.automodpack_core.signing.HeadSignature;
import pl.skidam.automodpack_core.signing.HybridPublicKey;
import pl.skidam.automodpack_core.signing.HybridSigner;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ActivePointer;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Throwables;

/** Phase 3's client rules over a real TLS peer: lane binding, the content rule, the signed advertisement, the ratchet, the Verify step, and both pin files. */
class HeadSigningClientTest {
	private static final String MODPACK_ID = "abc1234";
	private static final InetSocketAddress ORIGIN = InetSocketAddress.createUnresolved("127.0.0.1", 25565);
	/** The real server's leaf in the relay tests: any leaf but the one the client actually sees. */
	private static final String REAL_LEAF = "ab".repeat(32);

	private static HybridSigner signer;
	private static HybridSigner foreignSigner;

	@TempDir
	Path temporaryDirectory;

	private TlsPeer peer;

	@BeforeAll
	static void signers() throws Exception {
		Trust.start();
		signer = HybridSigner.generate();
		foreignSigner = HybridSigner.generate();
	}

	@AfterEach
	void tearDown() throws Exception {
		if (peer != null) peer.close();
		ScreenManager.install(new ScreenService() {
		});
	}

	@Test
	void anRc8ServerWithoutASignedHeadJoinsUnpinnedThenUnderItsLegacyCertificatePin() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("rc8 host", "one");
		serve(peer, pack, null);
		Secrets.Secret secret = secret(peer);
		ClientStorage storage = storage();
		RecordingScreens screens = RecordingScreens.answering(Prompts.VERIFY);

		var first = fetch(storage, peer.connectionInfo(), secret, true);
		assertTrue(first.successful(), () -> "first contact failed: " + first.failure());
		assertShown(screens.prompts.get(0), peer.fingerprint());
		assertEquals(peer.fingerprint(), OriginTrustStore.get(storage, ORIGIN).fingerprint);
		assertNull(OriginTrustStore.signer(storage, ORIGIN), "an rc.8 host has no Server fingerprint to pin");

		int before = peer.requestLog.size();
		var pinned = fetch(storage, pinned(peer, null), secret, false);
		assertTrue(pinned.successful(), () -> "the legacy cert pin fetch failed: " + pinned.failure());
		assertEquals(1, screens.prompts.size(), "a pinned recheck never asks");
		List<TlsPeer.Request> recheck = peer.requestLog.subList(before, peer.requestLog.size());
		assertEquals("/head.sig", recheck.get(0).path());
		assertTrue(
				recheck.stream().allMatch(request -> ("Bearer " + secret.secret()).equals(request.authorization())),
				"a pinned lane is bound and carries the secret on every request");
		assertNull(OriginTrustStore.signer(storage, ORIGIN));
	}

	@Test
	void anAcceptedCertificateThatCannotBeSavedFailsTheFetchInsteadOfLeavingItWaiting() throws Exception {
		peer = new TlsPeer();
		serve(peer, pack("unsaved trust", "one"), null);
		ClientStorage storage = storage();
		AtomicInteger prompts = new AtomicInteger();
		ScreenManager.install(new ScreenService() {
			@Override
			public CompletableFuture<String> show(Prompt prompt) {
				prompts.incrementAndGet();
				try {
					Files.deleteIfExists(storage.knownHostsLockFile());
					Files.createDirectories(storage.knownHostsLockFile());
				} catch (IOException e) {
					return CompletableFuture.failedFuture(e);
				}
				return CompletableFuture.completedFuture(Prompts.VERIFY);
			}

			@Override
			public Optional<String> getScreenKind() {
				return Optional.of("PlayerScreen");
			}
		});

		var result = fetch(storage, peer.connectionInfo(), secret(peer), true);

		assertEquals(1, prompts.get());
		assertFalse(result.successful());
		assertNotNull(Throwables.findCause(result.failure(), LocalStorageException.class));
	}

	/** One unusable local folder per step that writes: the policy object, the head mirror and the journal mirror. */
	@Test
	void aFetchThisComputerCannotStoreIsALocalStorageFailure() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("full disk", "one");
		serve(peer, pack, null);
		Secrets.Secret secret = secret(peer);
		List<Function<ClientStorage, Path>> blocked = List.of(
				storage -> storage.objectFile(pack.fields.policySha1),
				storage -> storage.historyHeadFile(pack.fields.policy.modpackId),
				storage -> storage.historyJournalFile(pack.fields.policy.modpackId));
		for (Function<ClientStorage, Path> target : blocked) {
			ClientStorage storage = storage();
			Path file = target.apply(storage);
			Files.createDirectories(file.resolve("in the way"));

			var result = fetch(storage, pinned(peer, null), secret, false);

			assertFalse(result.successful(), () -> file + " did not block the fetch");
			assertInstanceOf(LocalStorageException.class, result.failure(), () -> "blocked: " + file);
		}
	}

	@Test
	void aHeadThatContradictsItselfIsTheServersFailure() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("contradiction", "one");
		pack.fields.contentToken = "0".repeat(40);
		serve(
				peer,
				new Pack(
						pack.fields, ConfigTools.GSON.toJson(pack.fields).getBytes(StandardCharsets.UTF_8),
						pack.journal),
				null);

		var result = fetch(storage(), pinned(peer, null), secret(peer), false);

		assertEquals(ManifestFetcher.ManifestFetchState.OPERATION_FAILED, result.state());
		assertNull(Throwables.findCause(result.failure(), LocalStorageException.class));
	}

	@Test
	void aPinnedOriginServingNoSignedHeadIsRefusedBeforeAnyContent() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("pinned 404", "one");
		serve(peer, pack, null);
		ClientStorage storage = storage();

		var result = fetch(storage, pinned(peer, signer.fingerprint()), secret(peer), false);
		var mismatch = assertInstanceOf(SigningPinMismatchException.class, result.failure());
		assertEquals(signer.fingerprint(), mismatch.getExpectedFingerprint());
		assertNull(mismatch.getPresentedFingerprint());
		assertEquals(List.of("/head.sig"), peer.requests, "identity is judged before any head byte is requested");
		assertFalse(Files.exists(storage.historyHeadFile(MODPACK_ID)));
	}

	@Test
	void aForgedHeadUnderAValidOldSignatureIsRefusedAndBadSignaturesAreIdentityMismatches() throws Exception {
		peer = new TlsPeer();
		Pack old = pack("forged head", "old");
		Pack forged = pack("forged head", "forged");
		serve(peer, forged, signed(signer, old, ""));
		ClientStorage storage = storage();
		ConnectionJsons.ConnectionInfo info = pinned(peer, signer.fingerprint());

		var replayed = fetch(storage, info, secret(peer), false);
		assertInstanceOf(PackUpdatingException.class, replayed.failure());
		assertEquals(2, count(peer, "/head.sig"), "a valid signature that disagrees is refetched exactly once");
		assertFalse(Files.exists(storage.historyHeadFile(MODPACK_ID)), "nothing the signature disowns is written");

		byte[] good = signed(signer, forged, "");
		String headSha256 = HeadSignature.parse(good).headSha256();
		byte[] tampered = new String(good, StandardCharsets.UTF_8)
				.replace(headSha256, HeadSignature.sha256Hex(old.head))
				.getBytes(StandardCharsets.UTF_8);
		peer.store.put("head.sig", tampered);
		var tamperedResult = fetch(storage, info, secret(peer), false);
		var invalid = assertInstanceOf(SigningPinMismatchException.class, tamperedResult.failure());
		assertNull(invalid.getPresentedFingerprint());

		peer.store.put("head.sig", signed(foreignSigner, forged, ""));
		var foreignResult = fetch(storage, info, secret(peer), false);
		var foreign = assertInstanceOf(SigningPinMismatchException.class, foreignResult.failure());
		assertEquals(signer.fingerprint(), foreign.getExpectedFingerprint());
		assertEquals(foreignSigner.fingerprint(), foreign.getPresentedFingerprint());
		assertFalse(Files.exists(storage.historyHeadFile(MODPACK_ID)));
	}

	@Test
	void aSignatureRacingAPublishIsRefetchedOnceAndAPersistentSkewIsAnUpdateNotAnIdentityMismatch() throws Exception {
		Pack old = pack("skew", "old");
		Pack current = pack("skew", "current");
		byte[] oldSignature = signed(signer, old, "");
		byte[] currentSignature = signed(signer, current, "");
		AtomicInteger signatureRequests = new AtomicInteger();
		AtomicInteger staleAnswers = new AtomicInteger(1);
		peer = new TlsPeer(request -> switch (request.path()) {
			case "/head.sig" -> {
				signatureRequests.incrementAndGet();
				yield TlsPeer.Response.ok(staleAnswers.getAndDecrement() > 0 ? oldSignature : currentSignature);
			}
			case "/head" -> TlsPeer.Response.ok(current.head);
			case "/journal" -> TlsPeer.Response.ok(current.journal);
			default -> null;
		});
		ClientStorage storage = storage();
		ConnectionJsons.ConnectionInfo info = pinned(peer, signer.fingerprint());

		var raced = fetch(storage, info, null, false);
		assertTrue(raced.successful(), () -> "one stale signature must only cost a refetch: " + raced.failure());
		assertEquals(current.fields.contentToken, raced.content().contentToken);
		assertEquals(2, signatureRequests.get());

		staleAnswers.set(Integer.MAX_VALUE);
		var persistent = fetch(storage(), info, null, false);
		assertInstanceOf(PackUpdatingException.class, persistent.failure());
		assertFalse(persistent.failure() instanceof CertificatePinMismatchException);
	}

	@Test
	void aSignedRollbackAsksOnceAndIsFollowedAfterThePlayerChoseAlways() throws Exception {
		peer = new TlsPeer();
		ClientStorage storage = storage();
		ConnectionJsons.ConnectionInfo info = pinned(peer, signer.fingerprint());
		Secrets.Secret secret = secret(peer);
		serveVersion(5);
		sync(storage, info);

		serveVersion(4);
		var refused = fetch(storage, info, secret, false);
		HeadMovedBackwardsException asked = Throwables.findCause(refused.failure(), HeadMovedBackwardsException.class);
		assertNotNull(asked, () -> "an older signed version must ask first: " + refused.failure());
		assertTrue(asked.followable());

		AcceptedHeadStore.recordAcceptedBackwards(storage, asked.key(), 4, asked.newHasSha512(), true);
		SessionNotices.take();
		sync(storage, info);
		assertEquals(List.of(), SessionNotices.take(), "the version the player just accepted is no news");

		serveVersion(3);
		sync(storage, info);
		assertEquals(
				List.of("Modpack", "3"), SessionNotices.take().get(0).args(), "a followed rollback tells the player");
		sync(storage, info);
		assertEquals(List.of(), SessionNotices.take(), "and tells them once");
	}

	private void serveVersion(long number) throws Exception {
		Pack built = pack("rollback", "version " + number);
		built.fields.journalHead = number;
		Pack numbered = new Pack(
				built.fields, ConfigTools.GSON.toJson(built.fields).getBytes(StandardCharsets.UTF_8), built.journal);
		serve(peer, numbered, signed(signer, numbered, ""));
	}

	@Test
	void anInstalledPackTheSignatureStillNamesIsCheckedWithTheSignatureAlone() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("held", "one");
		serve(peer, pack, signed(signer, pack, peer.fingerprint()));
		ConnectionJsons.ConnectionInfo bound = pinned(peer, signer.fingerprint());
		ConnectionJsons.ConnectionInfo boundBySignature = unpinned(peer, signer.fingerprint());
		for (ConnectionJsons.ConnectionInfo info : List.of(bound, boundBySignature)) {
			ClientStorage storage = installed(info, pack);
			assertEquals(List.of("/head.sig"), requestsOf(() -> {
				var held = fetch(storage, info, secret(peer), false);
				assertTrue(held.successful(), () -> "the held check failed: " + held.failure());
				assertEquals(pack.fields.contentToken, held.content().contentToken);
				assertTrue(
						((HostTiles) held.transport()).roundTripNanos() > 0,
						"later downloads still know the round trip");
				held.transport().close();
			}));
		}
	}

	@Test
	void aHeldPackStillRatchetsItsServerFingerprint() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("held ratchet", "one");
		serve(peer, pack, signed(signer, pack, peer.fingerprint()));
		ClientStorage storage = installed(pinned(peer, null), pack);
		assertNull(OriginTrustStore.signer(storage, ORIGIN), "a session-only pin saved nothing yet");
		OriginTrustStore.save(
				storage, ORIGIN,
				new ConnectionJsons.CertificateTrustEntry(peer.fingerprint(), ConnectionJsons.Reason.TOFU.name()));

		assertEquals(List.of("/head.sig"), requestsOf(() -> sync(storage, pinned(peer, null))));
		assertEquals(signer.fingerprint(), OriginTrustStore.signer(storage, ORIGIN).fingerprint);
	}

	@Test
	void aSignedFirstInstallPipelinesHeadAndJournalTogether() throws Exception {
		Pack pack = pack("first pipeline", "one");
		byte[] signature = signed(signer, pack, "");
		peer = new TlsPeer(request -> switch (request.path()) {
			case "/head.sig" -> {
				peer.expectPipeline(2);
				yield TlsPeer.Response.ok(signature);
			}
			case "/head" -> TlsPeer.Response.ok(pack.head);
			case "/journal" -> TlsPeer.Response.ok(pack.journal);
			default -> TlsPeer.Response.status("404 Not Found");
		});
		ConnectionJsons.ConnectionInfo info = pinned(peer, signer.fingerprint());
		ClientStorage storage = storage();
		assertEquals(List.of("/head.sig", "/head", "/journal"), requestsOf(() -> sync(storage, info)));
		assertTrue(peer.pipelineArrived(), "/journal must be sent beside /head on a signed first install");
	}

	@Test
	void onlyTheDocumentTheSignatureNoLongerNamesIsFetched() throws Exception {
		peer = new TlsPeer();
		Pack first = pack("partial", "one");
		serve(peer, first, signed(signer, first, ""));
		ConnectionJsons.ConnectionInfo info = pinned(peer, signer.fingerprint());
		ClientStorage storage = installed(info, first);

		Pack second = pack("partial", "two");
		Pack journalMoved = new Pack(first.fields, first.head, second.journal);
		serve(peer, journalMoved, signed(signer, journalMoved, ""));
		assertEquals(List.of("/head.sig", "/journal"), requestsOf(() -> sync(storage, info)));
		assertArrayEquals(second.journal, Files.readAllBytes(storage.historyJournalFile(MODPACK_ID)));

		serve(peer, second, signed(signer, second, ""));
		assertEquals(List.of("/head.sig", "/head"), requestsOf(() -> sync(storage, info)));
		assertArrayEquals(second.head, Files.readAllBytes(storage.historyHeadFile(MODPACK_ID)));
	}

	@Test
	void aFetchedHeadThatWasNeverInstalledStillNeedsAnAcceptedSecret() throws Exception {
		Pack installed = pack("installed", "one");
		Pack newContent = pack("installed", "two");
		Pack newPolicy = pack("renamed", "one");
		assertEquals(installed.fields.contentToken, newPolicy.fields.contentToken);
		assertNotEquals(installed.fields.policySha1, newPolicy.fields.policySha1);
		for (Pack waiting : List.of(newContent, newPolicy)) {
			try (TlsPeer host = new TlsPeer()) {
				serve(host, installed, signed(signer, installed, ""));
				ConnectionJsons.ConnectionInfo info = pinned(host, signer.fingerprint());
				ClientStorage storage = installed(info, installed);
				serve(host, waiting, signed(signer, waiting, ""));
				sync(storage, info);
				assertArrayEquals(waiting.head, Files.readAllBytes(storage.historyHeadFile(MODPACK_ID)));

				host.requireAuth = true;
				host.bearerSecret = "another secret";
				var refused = fetch(storage, info, new Secrets.Secret("revoked", 0L), false);
				var unauthorized = assertInstanceOf(HttpStatusException.class, refused.failure());
				assertEquals(HttpStatusException.Verdict.UNAUTHORIZED, unauthorized.verdict());
			}
		}
	}

	@Test
	void damagedMirrorsAreFetchedAgain() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("damaged", "one");
		serve(peer, pack, signed(signer, pack, ""));
		ConnectionJsons.ConnectionInfo info = pinned(peer, signer.fingerprint());
		ClientStorage storage = installed(info, pack);
		Path head = storage.historyHeadFile(MODPACK_ID);
		Path journal = storage.historyJournalFile(MODPACK_ID);

		for (byte[] damage : List.of(
				"not json".getBytes(StandardCharsets.UTF_8),
				(new String(pack.head, StandardCharsets.UTF_8) + "\n").getBytes(StandardCharsets.UTF_8))) {
			Files.write(head, damage);
			assertEquals(List.of("/head.sig", "/head"), requestsOf(() -> sync(storage, info)));
			assertArrayEquals(pack.head, Files.readAllBytes(head));
		}
		Files.writeString(journal, "not a journal");
		assertEquals(List.of("/head.sig", "/journal"), requestsOf(() -> sync(storage, info)));
		assertArrayEquals(pack.journal, Files.readAllBytes(journal));
		Files.delete(head);
		Files.delete(journal);
		assertEquals(List.of("/head.sig", "/head", "/journal"), requestsOf(() -> sync(storage, info)));
	}

	@Test
	void heldMirrorsNeverExcuseAMissingOrForeignSignature() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("held identity", "one");
		serve(peer, pack, signed(signer, pack, ""));
		ConnectionJsons.ConnectionInfo info = pinned(peer, signer.fingerprint());
		ClientStorage storage = installed(info, pack);

		peer.store.put("head.sig", signed(foreignSigner, pack, ""));
		assertEquals(
				List.of("/head.sig"),
				requestsOf(
						() -> assertInstanceOf(
								SigningPinMismatchException.class,
								fetch(storage, info, secret(peer), false).failure())));
		peer.store.remove("head.sig");
		assertEquals(
				List.of("/head.sig"),
				requestsOf(
						() -> assertInstanceOf(
								SigningPinMismatchException.class,
								fetch(storage, info, secret(peer), false).failure())));
	}

	/** A client that synced and installed the served {@code pack}. */
	private ClientStorage installed(ConnectionJsons.ConnectionInfo info, Pack pack) throws Exception {
		ClientStorage storage = storage();
		sync(storage, info);
		storage.writeActiveState(new ActivePointer(PackDocument.fromFields(pack.fields), null));
		return storage;
	}

	private static void sync(ClientStorage storage, ConnectionJsons.ConnectionInfo info) throws Exception {
		var result = fetch(storage, info, null, false);
		assertTrue(result.successful(), () -> "the sync failed: " + result.failure());
		result.transport().close();
	}

	private interface Step {
		void run() throws Exception;
	}

	private List<String> requestsOf(Step step) throws Exception {
		int before = peer.requests.size();
		step.run();
		return List.copyOf(peer.requests.subList(before, peer.requests.size()));
	}

	@Test
	void aRelayServingTheRealSignedHeadNeverReceivesTheSecret() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("relay", "one");
		serve(peer, pack, signed(signer, pack, REAL_LEAF));
		peer.requireAuth = true;
		Secrets.Secret secret = secret(peer);
		ClientStorage storage = storage();
		ConnectionJsons.ConnectionInfo info = unpinned(peer, signer.fingerprint());

		var refused = fetch(storage, info, secret, false);
		var withheld = assertInstanceOf(HttpStatusException.class, refused.failure());
		assertEquals(HttpStatusException.Verdict.UNAUTHORIZED, withheld.verdict());
		assertTrue(withheld.getMessage().contains("did not send it"), withheld.getMessage());
		assertNoSecretSent(peer);

		peer.requireAuth = false;
		var served = fetch(storage, info, secret, false);
		assertTrue(
				served.successful(), () -> "a secretless relay of authentic content still syncs: " + served.failure());
		assertNoSecretSent(peer);
		assertNull(OriginTrustStore.get(storage, ORIGIN), "an unbound leaf is never pinned");
	}

	@Test
	void aCaCoveredOriginCarriesTheSecret(@TempDir Path directory) throws Exception {
		KeyStore trustStore = caCoveredPeer();
		peer.requireAuth = true;
		peer.bearerSecret = "ca-secret";
		peer.store.put("head", "head-document".getBytes(StandardCharsets.UTF_8));
		try (DownloadClient client = DownloadClient.createAsync(peer.connectionInfo(), "ca-secret", null, trustStore)
				.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
			TlsPeer.downloadDocument(client, "head", directory.resolve("head"));
		}
		assertEquals("Bearer ca-secret", peer.requestLog.get(0).authorization());
	}

	@Test
	void aCaCoveredOriginCarriesTheSecretPastAStaleCertificatePinOnlyUnderASigningPin(@TempDir Path directory)
			throws Exception {
		KeyStore trustStore = caCoveredPeer();
		peer.requireAuth = true;
		peer.bearerSecret = "ca-secret";
		peer.store.put("head", "head-document".getBytes(StandardCharsets.UTF_8));
		String staleLeaf = "cd".repeat(32);

		// rc.8 rule: without a Server fingerprint the saved pin is law, whatever the CAs say.
		ConnectionJsons.ConnectionInfo legacy = peer.connectionInfo();
		legacy.expectedFingerprint = staleLeaf;
		ExecutionException refused = assertThrows(
				ExecutionException.class,
				() -> DownloadClient.createAsync(legacy, "ca-secret", null, trustStore)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)
						.close());
		assertInstanceOf(CertificatePinMismatchException.class, Throwables.unwrap(refused));
		assertTrue(peer.requests.isEmpty());

		// A tunnel or proxy that moved the origin onto a CA certificate needs no Verify step and no signed binding.
		ConnectionJsons.ConnectionInfo info = unpinned(peer, signer.fingerprint());
		info.expectedFingerprint = staleLeaf;
		try (DownloadClient client = DownloadClient.createAsync(info, "ca-secret", null, trustStore)
				.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
			TlsPeer.downloadDocument(client, "head", directory.resolve("head"));
			TlsPeer.downloadDocument(client, "head", directory.resolve("head-again"));
		}
		assertEquals(List.of("/head", "/head"), peer.requests, "a CA-bound lane needs no binding probe");
		assertTrue(
				peer.requestLog.stream().allMatch(request -> "Bearer ca-secret".equals(request.authorization())),
				"the CA-vouched leaf replaced the stale pin for the session");
	}

	@Test
	void underASigningPinOnAnUnboundLaneOnlyASignatureCoveringTheExactAdvertisementCounts() throws Exception {
		byte[] genuine = advertisement("1.21.1");
		peer = new TlsPeer();
		serveAdvertisement(peer, genuine, AdvertiseSignature.sign(signer, genuine));
		RecordingScreens screens = RecordingScreens.answering(Prompts.VERIFY);
		ConnectionJsons.ConnectionInfo info = unpinned(peer, signer.fingerprint());

		assertEquals("1.21.1", advertised(info).mcVersion);
		assertTrue(screens.prompts.isEmpty(), "a signing pin needs no Verify step to read a signed advertisement");
		assertEquals(
				List.of("/advertise.sig", "/advertise"), peer.requests,
				"an advertisement-only session carries no secret and skips /head.sig");

		// The signed advertisement binds nothing: the lane stays unbound and the secret stays home.
		Secrets.Secret secret = secret(peer);
		peer.store.put("head", "head-document".getBytes(StandardCharsets.UTF_8));
		try (DownloadClient client = DownloadClient.createAsync(info, secret.secret(), null)
				.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
			assertArrayEquals(genuine, client.fetchAdvertisement().get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
			client.downloadDocument("head".getBytes(StandardCharsets.UTF_8), null, null, (IntConsumer) null)
					.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
		}
		assertNoSecretSent(peer);

		assertForgedAdvertisementsRefused(info, null);
	}

	@Test
	void underASigningPinOnACaBoundLaneOnlyASignatureCoveringTheExactAdvertisementCounts() throws Exception {
		KeyStore trustStore = caCoveredPeer();
		byte[] genuine = advertisement("1.21.1");
		serveAdvertisement(peer, genuine, AdvertiseSignature.sign(signer, genuine));
		peer.requireAuth = true;
		peer.bearerSecret = "ca-secret";
		ConnectionJsons.ConnectionInfo info = unpinned(peer, signer.fingerprint());

		try (DownloadClient client = DownloadClient.createAsync(info, "ca-secret", null, trustStore)
				.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
			assertArrayEquals(genuine, client.fetchAdvertisement().get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
		}
		assertEquals(List.of("/advertise.sig", "/advertise"), peer.requests, "a CA-bound lane needs no binding probe");
		assertTrue(
				peer.requestLog.stream().allMatch(request -> "Bearer ca-secret".equals(request.authorization())),
				"the lane is CA-bound, so it carries the secret");

		// A rogue CA-trusted intermediary still cannot change the advertisement.
		assertForgedAdvertisementsRefused(info, trustStore);
	}

	@Test
	void anUnpinnedClientReadsAnRc8AdvertisementWithoutAskingForItsSignature() throws Exception {
		peer = new TlsPeer();
		serveAdvertisement(peer, advertisement("1.20.1"), null);

		assertEquals("1.20.1", advertised(pinned(peer, null)).mcVersion);
		assertEquals(List.of("/advertise"), peer.requests);
	}

	@Test
	void aSignedAdvertisementPipelinesSignatureAndBodyInOneRoundTrip() throws Exception {
		byte[] genuine = advertisement("1.21.1");
		peer = new TlsPeer();
		serveAdvertisement(peer, genuine, AdvertiseSignature.sign(signer, genuine));
		peer.expectPipeline(2);

		assertEquals("1.21.1", advertised(unpinned(peer, signer.fingerprint())).mcVersion);
		assertEquals(List.of("/advertise.sig", "/advertise"), peer.requests);
		assertTrue(peer.pipelineArrived(), "/advertise.sig and /advertise must be sent together");
	}

	@Test
	void anAdvertisementSwappedBetweenItsTwoRequestsIsRefetchedOnce() throws Exception {
		byte[] stale = advertisement("1.20.1");
		byte[] current = advertisement("1.21.1");
		byte[] signature = AdvertiseSignature.sign(signer, current);
		AtomicInteger staleAnswers = new AtomicInteger(1);
		peer = new TlsPeer(request -> switch (request.path()) {
			case "/advertise.sig" -> TlsPeer.Response.ok(signature);
			case "/advertise" -> TlsPeer.Response.ok(staleAnswers.getAndDecrement() > 0 ? stale : current);
			default -> null;
		});
		ConnectionJsons.ConnectionInfo info = unpinned(peer, signer.fingerprint());

		assertEquals("1.21.1", advertised(info).mcVersion);
		assertEquals(2, count(peer, "/advertise.sig"));
		assertEquals(2, count(peer, "/advertise"));
	}

	/** Every forgery of the advertisement under {@code signer}'s pin: changed bytes, and a missing, tampered or foreign signature. None is ever read; only a present signature can name another identity. */
	private void assertForgedAdvertisementsRefused(ConnectionJsons.ConnectionInfo info, KeyStore trustStore)
			throws Exception {
		byte[] genuine = peer.store.get("advertise");
		byte[] signature = peer.store.get("advertise.sig");

		byte[] forged = advertisement("1.12.2");
		peer.store.put("advertise", forged);
		int before = peer.requests.size();
		Throwable changed = advertiseFailure(info, trustStore);
		assertInstanceOf(IOException.class, changed);
		assertFalse(
				changed instanceof CertificatePinMismatchException, "a hash mismatch is never an identity mismatch");
		List<String> retried = peer.requests.subList(before, peer.requests.size());
		assertEquals(2, retried.stream().filter("/advertise.sig"::equals).count(), "both are refetched exactly once");
		assertEquals(2, retried.stream().filter("/advertise"::equals).count(), "both are refetched exactly once");
		peer.store.put("advertise", genuine);

		peer.store.remove("advertise.sig");
		assertFalse(
				advertiseFailure(info, trustStore) instanceof CertificatePinMismatchException,
				"an endpoint that advertises nothing, such as a static host, is not another identity");

		String advertiseSha256 = AdvertiseSignature.parse(signature).advertiseSha256();
		peer.store.put(
				"advertise.sig",
				new String(signature, StandardCharsets.UTF_8).replace(advertiseSha256, HeadSignature.sha256Hex(forged))
						.getBytes(StandardCharsets.UTF_8));
		peer.store.put("advertise", forged);
		var tampered = assertInstanceOf(SigningPinMismatchException.class, advertiseFailure(info, trustStore));
		assertNull(tampered.getPresentedFingerprint());

		peer.store.put("advertise.sig", AdvertiseSignature.sign(foreignSigner, forged));
		var foreign = assertInstanceOf(SigningPinMismatchException.class, advertiseFailure(info, trustStore));
		assertEquals(foreignSigner.fingerprint(), foreign.getPresentedFingerprint());
	}

	/** The verdict on the served advertisement: through {@link AdvertiseFetcher} on an unbound lane, or a CA-bound client. */
	private static Throwable advertiseFailure(ConnectionJsons.ConnectionInfo info, KeyStore trustStore) {
		ExecutionException failure = assertThrows(ExecutionException.class, () -> {
			if (trustStore == null) {
				AdvertiseFetcher.fetchAsync(info).get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				return;
			}
			try (DownloadClient client = DownloadClient.createAsync(info, null, null, trustStore)
					.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
				client.fetchAdvertisement().get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
			}
		});
		return Throwables.unwrap(failure);
	}

	private static WireJsons.AdvertiseFields advertised(ConnectionJsons.ConnectionInfo info) throws Exception {
		return AdvertiseFetcher.fetchAsync(info).get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
	}

	private static byte[] advertisement(String mcVersion) {
		WireJsons.AdvertiseFields fields = new WireJsons.AdvertiseFields();
		fields.mcVersion = mcVersion;
		fields.loader = "fabric";
		return fields.toJson().getBytes(StandardCharsets.UTF_8);
	}

	private static void serveAdvertisement(TlsPeer host, byte[] advertise, byte[] signature) {
		host.store.put("advertise", advertise);
		if (signature != null) host.store.put("advertise.sig", signature);
	}

	/** Starts {@link #peer} on a leaf a test CA issued for the origin and returns a trust store holding only that CA. */
	private KeyStore caCoveredPeer() throws Exception {
		return caCoveredPeer("localhost");
	}

	private KeyStore caCoveredPeer(String dnsName) throws Exception {
		X500Principal caName = new X500Principal("CN=Phase 3 CA");
		X509Certificate ca = DownloadClientTest.mint(
				caName, DownloadClientTest.SHARED_CA_KEY_PAIR.getPublic(), caName,
				DownloadClientTest.SHARED_CA_KEY_PAIR.getPrivate(), true, List.of());
		List<Object[]> sans = new ArrayList<>();
		sans.add(new Object[]{GeneralName.dNSName, "localhost"});
		sans.add(new Object[]{GeneralName.iPAddress, "127.0.0.1"});
		if (!"localhost".equals(dnsName)) sans.add(new Object[]{GeneralName.dNSName, dnsName});
		X509Certificate leaf = DownloadClientTest.mint(
				new X500Principal("CN=" + dnsName), DownloadClientTest.SHARED_KEY_PAIR.getPublic(), caName,
				DownloadClientTest.SHARED_CA_KEY_PAIR.getPrivate(), false, sans);
		KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
		trustStore.load(null, null);
		trustStore.setCertificateEntry("phase-3-ca", ca);
		peer = new TlsPeer(DownloadClientTest.SHARED_KEY_PAIR, leaf);
		return trustStore;
	}

	@Test
	void aStaticHostWithoutASecretServesHeadJournalAndObjectsOnAnUnboundLane(@TempDir Path directory) throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("bucket", "one");
		serve(peer, pack, signed(signer, pack, ""));
		byte[] object = "object-on-a-bucket".getBytes(StandardCharsets.UTF_8);
		String sha1 = HashUtils.sha1(object);
		peer.store.put(sha1, object);
		ClientStorage storage = storage();

		var result = fetch(storage, unpinned(peer, signer.fingerprint()), secret(peer), false);
		assertTrue(result.successful(), () -> "a signed bucket must sync without a secret: " + result.failure());
		try (var transport = result.transport()) {
			Path destination = directory.resolve("object");
			transport.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, object.length, null)
					.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
			assertArrayEquals(object, TlsPeer.assembledBytes(destination, object.length));
		}
		assertEquals(
				List.of("/head", "/head.sig", "/journal", "/objects/" + sha1),
				peer.requests.stream().sorted().toList());
		assertNoSecretSent(peer);
	}

	@Test
	void staleOrBrokenDnsRecordFallsThroughToUnboundWhenASigningPinIsKnown() throws Exception {
		X509Certificate leaf = DownloadClientTest.mint(
				new X500Principal("CN=play.example.com"), DownloadClientTest.SHARED_KEY_PAIR.getPublic(),
				new X500Principal("CN=play.example.com"), DownloadClientTest.SHARED_KEY_PAIR.getPrivate(), false,
				List.of());
		var pinnedTrust = new CustomizableTrustManager.SessionTrust(
				"play.example.com:25565", null, signer.fingerprint());
		var pinnedCandidate = new CandidateTrustValidation.Candidate(
				null, new CustomizableTrustManager(pinnedTrust, null), pinnedTrust, "play.example.com",
				"play.example.com", false);
		assertEquals(
				CandidateTrustValidation.Verdict.UNBOUND,
				CandidateTrustValidation
						.resolveVouch(
								pinnedCandidate, leaf,
								new CandidateTrustValidation.Vouch(
										CandidateTrustValidation.Vouch.Kind.RECORD_MISMATCH, null, null, true))
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS),
				"a stale amp1 record must not block a session with a signing pin");
		assertEquals(
				CandidateTrustValidation.Verdict.UNBOUND,
				CandidateTrustValidation
						.resolveVouch(
								pinnedCandidate, leaf,
								new CandidateTrustValidation.Vouch(
										CandidateTrustValidation.Vouch.Kind.RECORD_MISCONFIGURED, "broken", null, true))
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS),
				"a misconfigured DNS record must not block a session with a signing pin");

		var adoptedTrust = new CustomizableTrustManager.SessionTrust("play.example.com:25565", null, null);
		var adoptedCandidate = new CandidateTrustValidation.Candidate(
				null, new CustomizableTrustManager(adoptedTrust, null), adoptedTrust, "play.example.com",
				"play.example.com", false);
		assertEquals(
				CandidateTrustValidation.Verdict.UNBOUND,
				CandidateTrustValidation
						.resolveVouch(
								adoptedCandidate, leaf,
								new CandidateTrustValidation.Vouch(
										CandidateTrustValidation.Vouch.Kind.RECORD_MISMATCH, null, signer.fingerprint(),
										true))
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS),
				"a stale amp1 paired with an amp2 record adopts the signing pin and falls through unbound");
		assertEquals(signer.fingerprint(), adoptedTrust.signingPin());

		var unpinnedTrust = new CustomizableTrustManager.SessionTrust("play.example.com:25565", null, null);
		var unpinnedCandidate = new CandidateTrustValidation.Candidate(
				(SSLSocket) SSLSocketFactory.getDefault().createSocket(),
				new CustomizableTrustManager(unpinnedTrust, null), unpinnedTrust, "play.example.com",
				"play.example.com", false);
		ExecutionException refused = assertThrows(
				ExecutionException.class,
				() -> CandidateTrustValidation
						.resolveVouch(
								unpinnedCandidate, leaf,
								new CandidateTrustValidation.Vouch(
										CandidateTrustValidation.Vouch.Kind.RECORD_MISMATCH, REAL_LEAF, null, true))
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
		var mismatch = assertInstanceOf(CertificatePinMismatchException.class, refused.getCause());
		assertEquals(REAL_LEAF, mismatch.getExpectedFingerprint(), "the player sees the fingerprint the record names");
	}

	@Test
	void unsignedDnsAmp2BindsViaHeadSignatureAndPersistsSigningPin() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("unsigned-dns-direct", "one");
		serve(peer, pack, signed(signer, pack, peer.fingerprint()));
		ClientStorage storage = storage("unsigned-dns-direct");
		InetSocketAddress dnsOrigin = InetSocketAddress.createUnresolved("play.example.com", 25565);
		ConnectionJsons.ConnectionInfo info = dnsUnpinned(peer, dnsOrigin, null);
		try (AutoCloseable ignored = DnsPinResolver
				.withResolverForTesting(stubResolver(null, signer.fingerprint(), false))) {
			var result = fetch(storage, info, secret(peer), false);
			assertTrue(result.successful(), () -> "unsigned DNS fetch failed: " + result.failure());
			result.transport().close();
		}
		assertEquals(signer.fingerprint(), OriginTrustStore.signingFingerprint(storage, dnsOrigin));
	}

	@Test
	void unsignedDnsAmp2PersistsSigningPinEvenOnAnUnboundLane() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("unsigned-dns-unbound", "one");
		serve(peer, pack, signed(signer, pack, REAL_LEAF));
		ClientStorage storage = storage("unsigned-dns-unbound");
		InetSocketAddress dnsOrigin = InetSocketAddress.createUnresolved("play.example.com", 25565);
		ConnectionJsons.ConnectionInfo info = dnsUnpinned(peer, dnsOrigin, null);
		try (AutoCloseable ignored = DnsPinResolver
				.withResolverForTesting(stubResolver(null, signer.fingerprint(), false))) {
			var result = fetch(storage, info, secret(peer), false);
			assertTrue(result.successful(), () -> "unsigned DNS unbound fetch failed: " + result.failure());
			result.transport().close();
		}
		assertNoSecretSent(peer);
		assertEquals(signer.fingerprint(), OriginTrustStore.signingFingerprint(storage, dnsOrigin));
	}

	@Test
	void unsignedDnsNeverVouchesForTlsLeafOrLeaksSecretAgainstSavedPin() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("unsigned-dns-hijack", "one");
		serve(peer, pack, signed(foreignSigner, pack, peer.fingerprint()));
		ClientStorage storage = storage("unsigned-dns-hijack");
		InetSocketAddress dnsOrigin = InetSocketAddress.createUnresolved("play.example.com", 25565);
		OriginTrustStore.saveSigner(storage, dnsOrigin, signer.fingerprint(), ConnectionJsons.Reason.RATCHET);
		ConnectionJsons.ConnectionInfo info = dnsUnpinned(peer, dnsOrigin, signer.fingerprint());
		// Attacker publishes both amp1=<attacker leaf> and amp2=<attacker key> in unsigned DNS.
		try (AutoCloseable ignored = DnsPinResolver
				.withResolverForTesting(stubResolver(peer.fingerprint(), foreignSigner.fingerprint(), false))) {
			var result = fetch(storage, info, secret(peer), false);
			assertFalse(result.successful());
			assertInstanceOf(SigningPinMismatchException.class, Throwables.unwrap(result.failure()));
		}
		assertNoSecretSent(peer);
		assertEquals(signer.fingerprint(), OriginTrustStore.signingFingerprint(storage, dnsOrigin));
	}

	@Test
	void unsignedDnsAmp1OnlyFallsBackToVerificationScreen() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("unsigned-amp1-only", "one");
		serve(peer, pack, null);
		ClientStorage storage = storage("unsigned-amp1-only");
		InetSocketAddress dnsOrigin = InetSocketAddress.createUnresolved("play.example.com", 25565);
		ConnectionJsons.ConnectionInfo info = dnsUnpinned(peer, dnsOrigin, null);
		RecordingScreens screens = RecordingScreens.answering(Prompts.BACK);
		try (AutoCloseable ignored = DnsPinResolver
				.withResolverForTesting(stubResolver(peer.fingerprint(), null, false))) {
			var result = fetch(storage, info, secret(peer), true);
			assertFalse(result.successful());
		}
		assertEquals(1, screens.prompts.size(), "unsigned amp1-only must fall back to the verification screen");
		assertNoSecretSent(peer);
	}

	@Test
	void dnssecAmp2StaysDynamicWithoutSavingToKnownSigners() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("dnssec-dynamic", "one");
		serve(peer, pack, signed(signer, pack, REAL_LEAF));
		ClientStorage storage = storage("dnssec-dynamic");
		InetSocketAddress dnsOrigin = InetSocketAddress.createUnresolved("play.example.com", 25565);
		ConnectionJsons.ConnectionInfo info = dnsUnpinned(peer, dnsOrigin, null);
		try (AutoCloseable ignored = DnsPinResolver
				.withResolverForTesting(stubResolver(null, signer.fingerprint(), true))) {
			var result = fetch(storage, info, secret(peer), false);
			assertTrue(result.successful(), () -> "DNSSEC fetch failed: " + result.failure());
			result.transport().close();
		}
		assertFalse(Files.exists(storage.knownSignersFile()));
		assertNull(OriginTrustStore.signer(storage, dnsOrigin));
	}

	@Test
	void aCaCoveredOriginStillEnforcesPublishedAmp2Records() throws Exception {
		KeyStore trustStore = caCoveredPeer("play.example.com");
		byte[] genuine = advertisement("1.21.1");
		serveAdvertisement(peer, genuine, AdvertiseSignature.sign(signer, genuine));
		peer.requireAuth = true;
		peer.bearerSecret = "ca-secret";
		InetSocketAddress dnsOrigin = InetSocketAddress.createUnresolved("play.example.com", 25565);
		ConnectionJsons.ConnectionInfo info = dnsUnpinned(peer, dnsOrigin, null);

		// DNSSEC amp2: CA vouches for the TLS lane, DNSSEC pins the signing key dynamically without persisting it.
		try (AutoCloseable ignored = DnsPinResolver
				.withResolverForTesting(stubResolver(null, signer.fingerprint(), true))) {
			try (DownloadClient client = DownloadClient.createAsync(info, "ca-secret", null, trustStore)
					.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
				assertEquals(signer.fingerprint(), client.signingPin());
				assertFalse(client.shouldPersistSigningPin(), "DNSSEC amp2 must stay dynamic");
				assertArrayEquals(genuine, client.fetchAdvertisement().get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
			}
			assertTrue(
					peer.requestLog.stream().allMatch(request -> "Bearer ca-secret".equals(request.authorization())),
					"the CA-bound lane still carries the secret");

			// A rogue or forged CA presenting another key or no signature cannot bypass DNSSEC amp2.
			assertForgedAdvertisementsRefused(info, trustStore);
		}

		// Unsigned DNS amp2 (quorum): CA vouches for TLS, unsigned DNS pins the signing key and marks it to persist.
		serveAdvertisement(peer, genuine, AdvertiseSignature.sign(signer, genuine));
		try (AutoCloseable ignored = DnsPinResolver
				.withResolverForTesting(stubResolver(null, signer.fingerprint(), false))) {
			try (DownloadClient client = DownloadClient.createAsync(info, "ca-secret", null, trustStore)
					.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
				assertEquals(signer.fingerprint(), client.signingPin());
				assertTrue(client.shouldPersistSigningPin(), "unsigned DNS amp2 must persist once verified");
				assertArrayEquals(genuine, client.fetchAdvertisement().get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
			}
			assertForgedAdvertisementsRefused(info, trustStore);
		}

		// Absent DNS record: CA-only origin stays bound with no signing pin (ratchets on first signed head).
		try (AutoCloseable ignored = DnsPinResolver.withResolverForTesting(
				stubAttemptResolver(
						new DnsPinResolver.Attempt(
								new DnsPinResolver.NoPolicy(DnsPinResolver.NoPolicyReason.ABSENT), 30)))) {
			try (DownloadClient client = DownloadClient.createAsync(info, "ca-secret", null, trustStore)
					.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
				assertNull(client.signingPin());
				assertFalse(client.shouldPersistSigningPin());
			}
		}
	}

	@Test
	void aCaCoveredOriginFailsClosedOnBrokenDnsUnlessSigningPinIsKnown() throws Exception {
		KeyStore trustStore = caCoveredPeer("play.example.com");
		peer.requireAuth = true;
		peer.bearerSecret = "ca-secret";
		InetSocketAddress dnsOrigin = InetSocketAddress.createUnresolved("play.example.com", 25565);
		AtomicInteger queries = new AtomicInteger();
		DnsPinResolver.Resolver broken = new DnsPinResolver.Resolver(
				List.of("r1", "r2", "r3", "r4"), (resolver, name, deadline, cancel) -> {
					queries.incrementAndGet();
					return CompletableFuture.completedFuture(
							new DnsPinResolver.Attempt(
									new DnsPinResolver.Misconfigured("resolvers disagree", true), 0));
				}, System::currentTimeMillis);

		try (AutoCloseable ignored = DnsPinResolver.withResolverForTesting(broken)) {
			// Without a known signing pin, a broken DNSSEC record fails closed even when a CA covers the origin.
			ConnectionJsons.ConnectionInfo unpinned = dnsUnpinned(peer, dnsOrigin, null);
			ExecutionException refused = assertThrows(
					ExecutionException.class,
					() -> DownloadClient.createAsync(unpinned, "ca-secret", null, trustStore)
							.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)
							.close());
			Throwable cause = Throwables.unwrap(refused);
			assertInstanceOf(IOException.class, cause);
			assertTrue(cause.getMessage().contains("Invalid DNSSEC AutoModpack fingerprint"), cause.getMessage());
			assertTrue(queries.get() > 0);

			// With a known signing pin, CA already vouches for the lane and DNS is not consulted.
			queries.set(0);
			ConnectionJsons.ConnectionInfo pinned = dnsUnpinned(peer, dnsOrigin, signer.fingerprint());
			try (DownloadClient client = DownloadClient.createAsync(pinned, "ca-secret", null, trustStore)
					.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
				assertEquals(signer.fingerprint(), client.signingPin());
			}
			assertEquals(0, queries.get(), "a CA-bound lane with a known signing pin must skip DNS");
		}
	}

	@Test
	void aSignatureVerifiedOverAPinnedLaneRatchetsAndTheSavedPinIsEnforcedNextTime() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("ratchet", "one");
		serve(peer, pack, signed(signer, pack, peer.fingerprint()));
		ClientStorage storage = storage();
		OriginTrustStore.save(
				storage, ORIGIN,
				new ConnectionJsons.CertificateTrustEntry(peer.fingerprint(), ConnectionJsons.Reason.TOFU.name()));

		var first = fetch(storage, pinned(peer, null), secret(peer), false);
		assertTrue(first.successful(), () -> "ratchet fetch failed: " + first.failure());
		ConnectionJsons.SignerTrustEntry saved = OriginTrustStore.signer(storage, ORIGIN);
		assertEquals(signer.fingerprint(), saved.fingerprint);
		assertEquals(HybridPublicKey.SUITE, saved.suite);
		assertEquals(ConnectionJsons.Reason.RATCHET.name(), saved.reason);

		peer.store.put("head.sig", signed(foreignSigner, pack, peer.fingerprint()));
		var next = fetch(
				storage, pinned(peer, OriginTrustStore.signingFingerprint(storage, ORIGIN)), secret(peer), false);
		var mismatch = assertInstanceOf(SigningPinMismatchException.class, next.failure());
		assertEquals(foreignSigner.fingerprint(), mismatch.getPresentedFingerprint());
	}

	@Test
	void aSessionOnlyAddressPinDoesNotRatchetIntoSavedTrust() throws Exception {
		peer = new TlsPeer();
		Pack pack = pack("session-pin", "one");
		serve(peer, pack, signed(signer, pack, peer.fingerprint()));
		ClientStorage storage = storage();

		var first = fetch(storage, pinned(peer, null), secret(peer), false);
		assertTrue(first.successful(), () -> "session-pinned fetch failed: " + first.failure());
		assertNull(
				OriginTrustStore.signer(storage, ORIGIN),
				"a session-only #amp1= pin must never persist a signing pin into known-signers.json");
	}

	@Test
	void anRc8KnownHostsFileIsReadAndLeftByteForByteUntouched() throws Exception {
		byte[] fixture;
		try (InputStream in = HeadSigningClientTest.class.getResourceAsStream("rc.8-known-hosts.json")) {
			fixture = in.readAllBytes();
		}
		InetSocketAddress rc8Origin = AddressHelpers.parseOrigin("play.example.net");
		String rc8Fingerprint = "5f0c7e2a9b1d4c3e8f6a7b2c1d0e9f8a7b6c5d4e3f2a1b0c9d8e7f6a5b4c3d2e";

		// The receipt that the fixture is rc.8's shape: the writer, unchanged since v5.0.0-rc.8, emits these exact bytes.
		ClientStorage written = TestDataRoot
				.open(temporaryDirectory.resolve("writer-game"), temporaryDirectory.resolve("writer-data"));
		OriginTrustStore.save(
				written, rc8Origin,
				new ConnectionJsons.CertificateTrustEntry(rc8Fingerprint, ConnectionJsons.Reason.TOFU.name()));
		assertArrayEquals(fixture, Files.readAllBytes(written.knownHostsFile()));

		peer = new TlsPeer();
		Pack pack = pack("rc8 fixture", "one");
		serve(peer, pack, signed(signer, pack, peer.fingerprint()));
		ClientStorage storage = storage();
		Files.createDirectories(storage.knownHostsFile().getParent());
		Files.write(storage.knownHostsFile(), fixture);

		assertEquals(rc8Fingerprint, OriginTrustStore.get(storage, rc8Origin).fingerprint);
		var ratcheted = fetch(storage, pinned(peer, null), secret(peer), false);
		assertTrue(ratcheted.successful(), () -> "fetch failed: " + ratcheted.failure());
		OriginTrustStore
				.saveSigner(storage, rc8Origin, foreignSigner.fingerprint(), ConnectionJsons.Reason.ADDRESS_PIN);
		OriginTrustStore.remove(storage, ORIGIN);
		assertNull(OriginTrustStore.signer(storage, ORIGIN));
		assertNotNull(OriginTrustStore.signer(storage, rc8Origin));
		assertEquals(rc8Fingerprint, OriginTrustStore.get(storage, rc8Origin).fingerprint);
		assertArrayEquals(fixture, Files.readAllBytes(storage.knownHostsFile()), "known-hosts.json stays rc.8's");
	}

	@Test
	void unchangedPinsDoNotRewriteEitherFileAndBothKeepTheirShippedLocks() throws Exception {
		ClientStorage storage = storage();
		InetSocketAddress origin = AddressHelpers.parseOrigin("play.example.com");
		String certificate = "11".repeat(32);
		OriginTrustStore
				.replace(storage, origin, certificate, foreignSigner.fingerprint(), ConnectionJsons.Reason.TOFU);
		Path hosts = storage.knownHostsFile();
		Path signers = storage.knownSignersFile();
		assertTrue(Files.exists(storage.knownHostsLockFile()), "known-hosts.json.lock is the shipped lock");
		assertTrue(Files.exists(storage.knownSignersLockFile()), "known-signers.json.lock is the shipped lock");
		FileTime old = FileTime.from(Instant.parse("2000-01-01T00:00:00Z"));
		Files.setLastModifiedTime(hosts, old);
		Files.setLastModifiedTime(signers, old);
		FileTime hostsStamp = Files.getLastModifiedTime(hosts);
		FileTime signersStamp = Files.getLastModifiedTime(signers);

		OriginTrustStore.save(
				storage, origin,
				new ConnectionJsons.CertificateTrustEntry(certificate, ConnectionJsons.Reason.TOFU.name()));
		OriginTrustStore.saveSigner(storage, origin, foreignSigner.fingerprint(), ConnectionJsons.Reason.TOFU);
		OriginTrustStore
				.replace(storage, origin, certificate, foreignSigner.fingerprint(), ConnectionJsons.Reason.TOFU);

		assertEquals(hostsStamp, Files.getLastModifiedTime(hosts), "an unchanged certificate pin is not rewritten");
		assertEquals(
				signersStamp, Files.getLastModifiedTime(signers), "an unchanged Server fingerprint is not rewritten");
	}

	@Test
	void theVerifyStepOffersTheServerFingerprintOnlyForASignedHeadNamingThisLeaf() throws Exception {
		// Signed and naming the leaf: the Server fingerprint is shown, either paste verifies, both pins are saved.
		peer = new TlsPeer();
		Pack pack = pack("verify", "one");
		serve(peer, pack, signed(signer, pack, peer.fingerprint()));
		ClientStorage signedStorage = storage("signed");
		RecordingScreens screens = RecordingScreens.answering(Prompts.VERIFY);
		var signedResult = fetch(signedStorage, peer.connectionInfo(), secret(peer), true);
		assertTrue(signedResult.successful(), () -> "verify fetch failed: " + signedResult.failure());
		Prompt shown = screens.prompts.get(0);
		assertShown(shown, signer.fingerprint());
		assertTrue(acceptsPaste(shown, signer.fingerprint()));
		assertTrue(acceptsPaste(shown, peer.fingerprint()));
		assertFalse(acceptsPaste(shown, foreignSigner.fingerprint()));
		assertEquals(peer.fingerprint(), OriginTrustStore.get(signedStorage, ORIGIN).fingerprint);
		ConnectionJsons.SignerTrustEntry signerPin = OriginTrustStore.signer(signedStorage, ORIGIN);
		assertEquals(signer.fingerprint(), signerPin.fingerprint);
		assertEquals(ConnectionJsons.Reason.TOFU.name(), signerPin.reason);

		// An rc.8 host: the certificate fingerprint is shown and only the leaf is saved.
		peer.store.remove("head.sig");
		ClientStorage rc8Storage = storage("rc8");
		screens.prompts.clear();
		var rc8Result = fetch(rc8Storage, peer.connectionInfo(), secret(peer), true);
		assertTrue(rc8Result.successful(), () -> "rc.8 verify fetch failed: " + rc8Result.failure());
		assertShown(screens.prompts.get(0), peer.fingerprint());
		assertFalse(acceptsPaste(screens.prompts.get(0), signer.fingerprint()));
		assertEquals(peer.fingerprint(), OriginTrustStore.get(rc8Storage, ORIGIN).fingerprint);
		assertNull(OriginTrustStore.signer(rc8Storage, ORIGIN));

		// A relay of the real signed head: its leaf is not the one named, so only the certificate is offered.
		peer.store.put("head.sig", signed(signer, pack, REAL_LEAF));
		ClientStorage relayStorage = storage("relay");
		screens.prompts.clear();
		var relayResult = fetch(relayStorage, peer.connectionInfo(), secret(peer), true);
		assertTrue(relayResult.successful(), () -> "relay verify fetch failed: " + relayResult.failure());
		assertShown(screens.prompts.get(0), peer.fingerprint());
		assertFalse(acceptsPaste(screens.prompts.get(0), signer.fingerprint()));
		// The Verify step saved no signer; the later pin is the content ratchet over the lane the player bound.
		assertEquals(ConnectionJsons.Reason.RATCHET.name(), OriginTrustStore.signer(relayStorage, ORIGIN).reason);
	}

	@Test
	void removingAndBootstrapImportingCoverBothPinFiles() throws Exception {
		Path game = Files.createDirectory(temporaryDirectory.resolve("bootstrap-game"));
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("bootstrap-data"));
		InetSocketAddress origin = AddressHelpers.parseOrigin("play.example.com");
		String oldCertificate = "11".repeat(32);
		String newCertificate = "22".repeat(32);
		String lastCertificate = "33".repeat(32);
		OriginTrustStore
				.replace(storage, origin, oldCertificate, foreignSigner.fingerprint(), ConnectionJsons.Reason.TOFU);

		importBootstrap(storage, origin, newCertificate, signer.fingerprint());
		assertEquals(newCertificate, OriginTrustStore.get(storage, origin).fingerprint);
		assertEquals(signer.fingerprint(), OriginTrustStore.signingFingerprint(storage, origin));
		assertEquals(ConnectionJsons.Reason.SEED.name(), OriginTrustStore.signer(storage, origin).reason);

		importBootstrap(storage, origin, lastCertificate, null);
		assertEquals(lastCertificate, OriginTrustStore.get(storage, origin).fingerprint);
		assertNull(
				OriginTrustStore.signer(storage, origin),
				"a bootstrap naming no Server fingerprint drops the stale one");

		OriginTrustStore.saveSigner(storage, origin, signer.fingerprint(), ConnectionJsons.Reason.ADDRESS_PIN);
		OriginTrustStore.remove(storage, origin);
		assertNull(OriginTrustStore.get(storage, origin));
		assertNull(OriginTrustStore.signer(storage, origin));
	}

	/**
	 * The property: whatever an endpoint serves and whatever the client asks of it, a lane nothing bound never carries
	 * {@code Authorization}. Every unbindable shape is drawn (no signature, a foreign key, a tampered body, a relay naming
	 * another leaf, a bucket naming none; unpinned or under a stale certificate pin) against a random sequence of every
	 * route a session requests, the signed advertisement on that session and the cross-version advertise probe included.
	 * A leaf the signature names is the control: it
	 * binds, and from then on carries the secret.
	 */
	@Test
	void noRequestOnAnUnboundLaneEverCarriesTheSecret(@TempDir Path directory) throws Exception {
		Random random = new Random(0x5eed_a3_2026L);
		Pack pack = pack("property", "one");
		byte[] object = "property-object".getBytes(StandardCharsets.UTF_8);
		String sha1 = HashUtils.sha1(object);
		for (int run = 0; run < 24; run++) {
			Shape shape = Shape.values()[random.nextInt(Shape.values().length)];
			boolean stalePin = random.nextBoolean();
			try (TlsPeer host = new TlsPeer()) {
				serve(host, pack, shape.signature(pack, host.fingerprint()));
				host.store.put(sha1, object);
				serveAdvertisement(
						host, advertisement("1.21.1"), AdvertiseSignature.sign(signer, advertisement("1.21.1")));
				Secrets.Secret secret = secret(host);
				ConnectionJsons.ConnectionInfo info = unpinned(host, signer.fingerprint());
				if (stalePin) info.expectedFingerprint = "ee".repeat(32);
				String context = "run=" + run + " shape=" + shape + " stalePin=" + stalePin;
				List<String> steps = new ArrayList<>();
				try (DownloadClient client = DownloadClient.createAsync(info, secret.secret(), null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
					int operations = 3 + random.nextInt(5);
					for (int i = 0; i < operations; i++) {
						Route route = Route.values()[random.nextInt(Route.values().length)];
						steps.add(route.name());
						route.run(client, info, secret, directory.resolve(run + "-" + i), sha1, object.length);
					}
				}
				String trace = context + " steps=" + steps + " requests=" + host.requests;
				List<TlsPeer.Request> log = host.requestLog;
				if (shape == Shape.NAMES_THIS_LEAF) {
					// Each session's binding probe goes out bare, and the advertise probe never holds a secret.
					assertTrue(
							log.stream()
									.filter(request -> !request.path().equals("/head.sig"))
									.filter(request -> !request.path().equals("/advertise"))
									.filter(request -> !request.path().equals("/advertise.sig"))
									.allMatch(request -> ("Bearer " + secret.secret()).equals(request.authorization())),
							"the control binds and carries the secret: " + trace);
				} else {
					for (TlsPeer.Request request : log) {
						assertNull(
								request.authorization(),
								"secret sent on an unbound lane: " + request.path() + " " + trace);
					}
				}
			}
		}
		// Manual Verify's /head.sig probe on an unpinned lane holding a secret also runs unbound and never leaks it.
		try (TlsPeer host = new TlsPeer()) {
			serve(host, pack, signed(signer, pack, host.fingerprint()));
			Secrets.Secret secret = secret(host);
			ConnectionJsons.ConnectionInfo info = unpinned(host, null);
			assertThrows(
					ExecutionException.class,
					() -> DownloadClient
							.createAsync(info, secret.secret(), verify -> CompletableFuture.completedFuture(false))
							.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
			assertTrue(host.requests.contains("/head.sig"), "Verify probed /head.sig before asking the player");
			assertNoSecretSent(host);
		}
	}

	private enum Shape {
		NO_SIGNATURE, FOREIGN_KEY, TAMPERED, NAMES_ANOTHER_LEAF, NAMES_NO_LEAF, NAMES_THIS_LEAF;

		byte[] signature(Pack pack, String leaf) throws Exception {
			return switch (this) {
				case NO_SIGNATURE -> null;
				case FOREIGN_KEY -> signed(foreignSigner, pack, leaf);
				case TAMPERED -> {
					byte[] good = signed(signer, pack, leaf);
					String headSha256 = HeadSignature.parse(good).headSha256();
					yield new String(good, StandardCharsets.UTF_8).replace(headSha256, "0".repeat(64))
							.getBytes(StandardCharsets.UTF_8);
				}
				case NAMES_ANOTHER_LEAF -> signed(signer, pack, REAL_LEAF);
				case NAMES_NO_LEAF -> signed(signer, pack, "");
				case NAMES_THIS_LEAF -> signed(signer, pack, leaf);
			};
		}
	}

	private enum Route {
		ADVERTISE, SIGNED_ADVERTISE, SIGNATURE, HEAD, JOURNAL, OBJECT, SESSION_FETCH;

		void run(
				DownloadClient client,
				ConnectionJsons.ConnectionInfo info,
				Secrets.Secret secret,
				Path destination,
				String sha1,
				long size) throws Exception {
			CompletableFuture<?> future = switch (this) {
				case ADVERTISE -> AdvertiseFetcher.fetchAsync(info);
				case SIGNED_ADVERTISE -> client.fetchAdvertisement();
				case SIGNATURE -> client.fetchHeadSignature();
				case HEAD -> client.downloadDocument(
						"head".getBytes(StandardCharsets.UTF_8), destination, null, (IntConsumer) null);
				case JOURNAL -> client.downloadDocument(
						"journal".getBytes(StandardCharsets.UTF_8), destination, null, (IntConsumer) null);
				case OBJECT -> client.downloadObject(sha1.getBytes(StandardCharsets.UTF_8), destination, size, null);
				case SESSION_FETCH -> {
					ClientStorage storage = TestDataRoot.open(destination.resolve("game"), destination.resolve("data"));
					Files.createDirectories(storage.modsDirectory());
					yield ManifestFetcher.requestServerModpackContentAsync(storage, info, secret, false, MODPACK_ID)
							.thenAccept(result -> {
								if (result.transport() != null) result.transport().close();
							});
				}
			};
			// The verdicts belong to the other tests; this one only watches what went on the wire.
			try {
				future.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
			} catch (ExecutionException ignored) {
				// A refused route is a fine outcome here.
			}
		}
	}

	private record Pack(GenerationJsons.HeadDocumentFields fields, byte[] head, byte[] journal) {}

	private Pack pack(String description, String content) throws IOException {
		GroupManifest manifest = TestPacks.manifest(description, "config/example.txt", content);
		GenerationJsons.HeadDocumentFields head = TestPacks.head(manifest);
		return new Pack(
				head, ConfigTools.GSON.toJson(head).getBytes(StandardCharsets.UTF_8),
				journalBytes(head.contentToken, manifest));
	}

	private byte[] journalBytes(String headToken, GroupManifest manifest) throws IOException {
		Path file = Files.createTempFile(temporaryDirectory, "journal-", ".jsonl");
		Journal journal = Journal.open(file);
		journal.append(
				new JournalEntry(
						1, headToken,
						HashUtils.sha1(ConfigTools.GSON.toJson(manifest.toFields()).getBytes(StandardCharsets.UTF_8)),
						TestPacks.CREATED, "First", JournalEntry.NO_RESTORE,
						List.of(JournalEntry.Change.added("config/example.txt", headToken, 1))));
		byte[] bytes = Files.readAllBytes(file);
		Files.delete(file);
		return bytes;
	}

	private static byte[] signed(HybridSigner key, Pack pack, String leaf) throws Exception {
		return HeadSignature.sign(key, pack.head, pack.journal, leaf);
	}

	private static void serve(TlsPeer host, Pack pack, byte[] signature) {
		host.store.put("head", pack.head);
		host.store.put("journal", pack.journal);
		if (signature != null) host.store.put("head.sig", signature);
	}

	private static Secrets.Secret secret(TlsPeer host) {
		byte[] bytes = new byte[32];
		new SecureRandom().nextBytes(bytes);
		Secrets.Secret secret = new Secrets.Secret(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), 0L);
		host.bearerSecret = secret.secret();
		return secret;
	}

	private static ConnectionJsons.ConnectionInfo pinned(TlsPeer host, String signingFingerprint) {
		ConnectionJsons.ConnectionInfo info = host.pinnedConnectionInfo();
		info.expectedSigningFingerprint = signingFingerprint;
		return info;
	}

	private static ConnectionJsons.ConnectionInfo unpinned(TlsPeer host, String signingFingerprint) {
		ConnectionJsons.ConnectionInfo info = host.connectionInfo();
		info.expectedSigningFingerprint = signingFingerprint;
		return info;
	}

	private ClientStorage storage() throws Exception {
		return storage("default-" + System.nanoTime());
	}

	private ClientStorage storage(String name) throws Exception {
		ClientStorage storage = TestDataRoot.open(
				temporaryDirectory.resolve(name).resolve("game"), temporaryDirectory.resolve(name).resolve("data"));
		Files.createDirectories(storage.modsDirectory());
		return storage;
	}

	private static ManifestFetcher.ManifestFetchResult fetch(
			ClientStorage storage,
			ConnectionJsons.ConnectionInfo info,
			Secrets.Secret secret,
			boolean ask) throws Exception {
		var result = ManifestFetcher.requestServerModpackContentAsync(storage, info, secret, ask, MODPACK_ID)
				.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
		if (result.transport() != null && !result.successful()) result.transport().close();
		return result;
	}

	private static ConnectionJsons.ConnectionInfo dnsUnpinned(
			TlsPeer host,
			InetSocketAddress origin,
			String signingFingerprint) {
		ConnectionJsons.ConnectionInfo base = host.connectionInfo();
		ConnectionJsons.ConnectionInfo info = new ConnectionJsons.ConnectionInfo(
				origin, base.endpoint, base.connectionMode, null);
		info.expectedSigningFingerprint = signingFingerprint;
		return info;
	}

	private static DnsPinResolver.Resolver stubResolver(
			String certificateFingerprint,
			String signingFingerprint,
			boolean dnssec) {
		return stubAttemptResolver(
				new DnsPinResolver.Attempt(
						new DnsPinResolver.Authoritative(certificateFingerprint, signingFingerprint, dnssec), 300));
	}

	private static DnsPinResolver.Resolver stubAttemptResolver(DnsPinResolver.Attempt answer) {
		return new DnsPinResolver.Resolver(
				List.of("r1", "r2", "r3", "r4"),
				(resolver, name, deadline, cancel) -> CompletableFuture.completedFuture(answer),
				System::currentTimeMillis);
	}

	private static long count(TlsPeer host, String path) {
		return host.requests.stream().filter(path::equals).count();
	}

	private static void assertNoSecretSent(TlsPeer host) {
		for (TlsPeer.Request request : host.requestLog) {
			assertNull(request.authorization(), "the secret reached " + request.path() + ": " + host.requests);
		}
	}

	private static void importBootstrap(
			ClientStorage storage,
			InetSocketAddress origin,
			String certificate,
			String signingFingerprint) throws Exception {
		ConnectionJsons.KnownHostsBootstrapFields fields = BootstrapConfig.install(
				origin, signingFingerprint, MODPACK_ID, AddressHelpers.parseEndpoint("downloads.example.com:25564"),
				ModpackConnectionMode.HTTP, Secrets.generateSecret().secret(), "Pack Server");
		// Exports carry no certificate pin; files from servers on rc.10 and older do.
		fields.fingerprint = certificate;
		Durable.rebuildable(
				storage.bootstrapFile(), ConnectionJsons.KnownHostsBootstrapFields.class, "Bootstrap export")
				.write(fields);
		BootstrapInstaller.importIfPresent(storage, new ClientConfigJsons.ClientConfigFieldsV3()).orElseThrow();
	}

	/** The Verify step displays {@code expected}, in its shortened on-screen form. */
	private static void assertShown(Prompt prompt, String expected) {
		Prompt.Segments shown = (Prompt.Segments) prompt.stack().get(0).line();
		assertEquals(new Prompt.Literal(" " + NetUtils.shortenFingerprint(expected, 16)), shown.parts().get(1));
	}

	private static boolean acceptsPaste(Prompt prompt, String pasted) {
		return NetUtils.matchesFingerprint(pasted, ((Prompt.Literal) prompt.field().expected()).value());
	}

	/** A headless screen stack that answers every prompt the same way and keeps what it was shown. */
	private static final class RecordingScreens implements ScreenService {
		final List<Prompt> prompts = new CopyOnWriteArrayList<>();
		private final String answer;

		private RecordingScreens(String answer) {
			this.answer = answer;
		}

		static RecordingScreens answering(String answer) {
			RecordingScreens screens = new RecordingScreens(answer);
			ScreenManager.install(screens);
			return screens;
		}

		@Override
		public CompletableFuture<String> show(Prompt prompt) {
			prompts.add(prompt);
			return CompletableFuture.completedFuture(answer);
		}

		@Override
		public Optional<String> getScreenKind() {
			return Optional.of("RecordingScreens");
		}
	}
}
