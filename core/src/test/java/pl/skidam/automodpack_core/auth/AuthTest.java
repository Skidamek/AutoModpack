package pl.skidam.automodpack_core.auth;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.auth.SecretsStore.IssuedSecret;
import pl.skidam.automodpack_core.client.ConnectionStore;
import pl.skidam.automodpack_core.client.OriginTrustStore;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.ClientSelectionStore;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.DnsPinResolver;
import pl.skidam.automodpack_core.protocol.PinQuorumPolicy;
import pl.skidam.automodpack_core.protocol.ServerAddressPin;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;

/** DNS pin records, the secrets store and provisioning capability, address pins, and connection approvals. */
class AuthTest {
	private static final String FP_A = "a".repeat(64);
	private static final String FP_B = "b".repeat(64);
	private static final int FLAG_RESPONSE = 0x8000, FLAG_RECURSION = 0x0080, FLAG_AUTHENTICATED = 0x0020,
			FLAG_TRUNCATED = 0x0200;
	private static final int FLAG_SERVFAIL = 0x0002, FLAG_NXDOMAIN = 0x0003;

	private ServerConfigJsons.ServerConfigFieldsV3 previousConfig;

	@BeforeEach
	void installConfig() {
		previousConfig = ServerConfigStore.installed();
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
	}

	@AfterEach
	void restoreConfig() {
		ProvisioningSecretStore.reset();
		ServerConfigStore.install(previousConfig);
	}

	@Test
	void parsePinAcceptsCanonicalFormsAndRejectsMalformedOrDuplicateFields() {
		assertEquals(FP_A, DnsPinResolver.parsePin("v=amp1;fp=" + FP_A));
		String pretty = String.join(":", Collections.nCopies(32, "AB"));
		assertEquals("ab".repeat(32), DnsPinResolver.parsePin("v=amp1;fp=" + pretty));
		for (String invalid : List.of(
				"fp=" + FP_A, "v=amp2;fp=" + FP_A, "v=amp1", "v=amp1;fp=" + "a".repeat(63),
				"v=amp1;fp=" + FP_A + ";host=downloads.example.com", "v=amp1;v=amp1;fp=" + FP_A,
				"v=amp1;fp=" + FP_A + ";fp=" + FP_B)) {
			assertThrows(IllegalArgumentException.class, () -> DnsPinResolver.parsePin(invalid), invalid);
		}
	}

	@Test
	void txtRecordsCombineIntoOneRecordAndIgnoreUnrelatedEntries() {
		assertInstanceOf(
				DnsPinResolver.Misconfigured.class,
				DnsPinResolver.parseTxtRecords(List.of("v=amp1;fp=" + FP_A, "v=amp1;fp=" + FP_B), true).result());
		var pin = assertInstanceOf(
				DnsPinResolver.Authoritative.class,
				DnsPinResolver.parseTxtRecords(List.of("google-site-verification=example", "v=amp1;fp=" + FP_A), true)
						.result());
		assertEquals(FP_A, pin.fingerprint());
		assertEquals(
				"_automodpack.play.example.com. IN TXT \"v=amp1;fp=" + FP_A + "\"",
				DnsPinResolver.formatRecord("Play.Example.COM.", FP_A));
		assertThrows(IllegalArgumentException.class, () -> DnsPinResolver.formatRecord("192.0.2.1", FP_A));
		String signing = DnsPinResolver.formatSigningRecord("Play.Example.COM.", FP_B);
		assertEquals("_automodpack.play.example.com. IN TXT \"v=amp2;fp=" + FP_B + "\"", signing);
		assertEquals(
				FP_B,
				DnsPinResolver.parseSigningPin(signing.substring(signing.indexOf('"') + 1, signing.length() - 1)));
	}

	@Test
	void wireformatParsesTxtAnswersAndDerivesNegativeTtlFromSoa() {
		byte[] direct = dnsResponse(
				FLAG_RESPONSE | FLAG_RECURSION | FLAG_AUTHENTICATED,
				List.of(txtRecord(nameBytes("_automodpack.play.example.com"), 600, "v=amp1;fp=" + FP_A)), List.of());
		DnsPinResolver.Attempt attempt = DnsPinResolver.parseDnsResponse(direct);
		DnsPinResolver.Authoritative pin = assertInstanceOf(DnsPinResolver.Authoritative.class, attempt.result());
		assertEquals(FP_A, pin.fingerprint());
		assertTrue(pin.dnssec());
		assertEquals(600, attempt.ttlSeconds());
		byte[] split = dnsResponse(
				FLAG_RESPONSE | FLAG_RECURSION | FLAG_AUTHENTICATED,
				List.of(txtRecord(nameBytes("_automodpack.play.example.com"), 600, "v=amp1;", "fp=" + FP_A)),
				List.of());
		DnsPinResolver.Authoritative splitPin = assertInstanceOf(
				DnsPinResolver.Authoritative.class, DnsPinResolver.parseDnsResponse(split).result());
		assertEquals(FP_A, splitPin.fingerprint());
		assertTrue(splitPin.dnssec());
		byte[] soa = record(
				nameBytes("play.example.com"), 6, 120,
				soaRdata(nameBytes("ns.example.com"), nameBytes("hostmaster.example.com"), 90));
		DnsPinResolver.Attempt absent = DnsPinResolver.parseDnsResponse(
				dnsResponse(
						FLAG_RESPONSE | FLAG_RECURSION | FLAG_AUTHENTICATED | FLAG_NXDOMAIN, List.of(), List.of(soa)));
		var noPolicy = assertInstanceOf(DnsPinResolver.NoPolicy.class, absent.result());
		assertEquals(DnsPinResolver.NoPolicyReason.ABSENT, noPolicy.reason());
		assertEquals(90, absent.ttlSeconds());
		byte[] pointed = pointerBytes(12);
		byte[] compressed = dnsResponse(
				FLAG_RESPONSE | FLAG_RECURSION | FLAG_AUTHENTICATED,
				List.of(txtRecord(pointed, 600, "v=amp1;fp=" + FP_A)),
				List.of(record(nameBytes("play.example.com"), 6, 120, soaRdata(pointed, pointed, 90))));
		DnsPinResolver.Authoritative compressedPin = assertInstanceOf(
				DnsPinResolver.Authoritative.class, DnsPinResolver.parseDnsResponse(compressed).result());
		assertEquals(FP_A, compressedPin.fingerprint());
		assertTrue(compressedPin.dnssec());
	}

	@Test
	void wireformatParsesUnsignedAnswersAndUnsignedNxdomain() {
		DnsPinResolver.Attempt unsignedAmp1 = DnsPinResolver.parseDnsResponse(
				dnsResponse(
						FLAG_RESPONSE | FLAG_RECURSION,
						List.of(txtRecord(nameBytes("_automodpack.play.example.com"), 600, "v=amp1;fp=" + FP_A)),
						List.of()));
		DnsPinResolver.Authoritative amp1Pin = assertInstanceOf(
				DnsPinResolver.Authoritative.class, unsignedAmp1.result());
		assertEquals(FP_A, amp1Pin.fingerprint());
		assertNull(amp1Pin.signingFingerprint());
		assertFalse(amp1Pin.dnssec());
		assertEquals(600, unsignedAmp1.ttlSeconds());

		DnsPinResolver.Attempt unsignedAmp2 = DnsPinResolver.parseDnsResponse(
				dnsResponse(
						FLAG_RESPONSE | FLAG_RECURSION,
						List.of(txtRecord(nameBytes("_automodpack.play.example.com"), 300, "v=amp2;fp=" + FP_B)),
						List.of()));
		DnsPinResolver.Authoritative amp2Pin = assertInstanceOf(
				DnsPinResolver.Authoritative.class, unsignedAmp2.result());
		assertNull(amp2Pin.fingerprint());
		assertEquals(FP_B, amp2Pin.signingFingerprint());
		assertFalse(amp2Pin.dnssec());
		assertEquals(300, unsignedAmp2.ttlSeconds());

		byte[] soa = record(
				nameBytes("play.example.com"), 6, 120,
				soaRdata(nameBytes("ns.example.com"), nameBytes("hostmaster.example.com"), 90));
		DnsPinResolver.Attempt absent = DnsPinResolver
				.parseDnsResponse(dnsResponse(FLAG_RESPONSE | FLAG_RECURSION | FLAG_NXDOMAIN, List.of(), List.of(soa)));
		assertEquals(
				DnsPinResolver.NoPolicyReason.ABSENT,
				assertInstanceOf(DnsPinResolver.NoPolicy.class, absent.result()).reason());
		assertEquals(90, absent.ttlSeconds());
	}

	@Test
	void wireformatRejectsErrorsTruncationNonQueriesAndMalformedMessages() {
		List<byte[]> answer = List.of(txtRecord(nameBytes("_automodpack.play.example.com"), 600, "v=amp1;fp=" + FP_A));
		assertUnavailable(
				DnsPinResolver.parseDnsResponse(dnsResponse(FLAG_RECURSION, answer, List.of())),
				"a non-response must be unavailable");
		assertUnavailable(
				DnsPinResolver
						.parseDnsResponse(dnsResponse(FLAG_RESPONSE | FLAG_RECURSION | (1 << 11), answer, List.of())),
				"a non-query opcode must be unavailable");
		for (int base : List.of(FLAG_RESPONSE | FLAG_RECURSION, FLAG_RESPONSE | FLAG_RECURSION | FLAG_AUTHENTICATED)) {
			assertUnavailable(
					DnsPinResolver.parseDnsResponse(dnsResponse(base | FLAG_SERVFAIL, answer, List.of())),
					"a bogus DNSSEC SERVFAIL must never downgrade to unsigned");
			assertUnavailable(
					DnsPinResolver.parseDnsResponse(dnsResponse(base | FLAG_TRUNCATED, answer, List.of())),
					"a truncated answer must be unavailable");
		}
		byte[] cyclicOwner = new byte[22];
		cyclicOwner[0] = 19;
		Arrays.fill(cyclicOwner, 1, 20, (byte) 'a');
		cyclicOwner[20] = (byte) 0xC0;
		cyclicOwner[21] = 47;
		List<byte[]> malformed = List.of(
				new byte[]{0, 0, (byte) 0x81, (byte) 0xA0, 0, 1, 0, 1, 0, 0, 0, 0},
				record(new byte[]{(byte) 0x80, 3}, 16, 600, new byte[]{4, 'a', 'b', 'c', 'd'}),
				record(new byte[]{(byte) 0xC0, 47}, 16, 600, new byte[]{4, 'a', 'b', 'c', 'd'}),
				record(cyclicOwner, 16, 600, new byte[]{4, 'a', 'b', 'c', 'd'}),
				record(nameBytes("play.example.com"), 16, 600, new byte[]{20, 'a', 'b'}),
				record(nameBytes("play.example.com"), 6, 120, new byte[]{9, 'n', 's', 2, 'n', 's', 0, 1, 2, 3}));
		for (int i = 0; i < malformed.size(); i++) {
			assertUnavailable(DnsPinResolver.parseDnsResponse(malformed.get(i)), "expected rejection at index " + i);
		}
	}

	@Test
	void combineResolverResultsSkipsUnreachableResolversButFailsClosedOnDisagreement() {
		assertEquals(
				"unknown amp1 field: host",
				assertInstanceOf(
						DnsPinResolver.Misconfigured.class,
						PinQuorumPolicy.combine(
								"play.example.com", List.of(misconfigured("unknown amp1 field: host"), pin(FP_A, 300)))
								.result())
						.reason());
		assertEquals(
				"resolvers disagree on the fingerprint",
				assertInstanceOf(
						DnsPinResolver.Misconfigured.class,
						PinQuorumPolicy.combine("play.example.com", List.of(pin(FP_A, 300), pin(FP_B, 300))).result())
						.reason());
		var unanimous = PinQuorumPolicy.combine("play.example.com", List.of(pin(FP_A, 300), pin(FP_A, 600)));
		assertEquals(FP_A, assertInstanceOf(DnsPinResolver.Authoritative.class, unanimous.result()).fingerprint());
		assertEquals(300, unanimous.ttlSeconds());
		assertEquals(
				DnsPinResolver.NoPolicyReason.UNAVAILABLE,
				assertInstanceOf(
						DnsPinResolver.NoPolicy.class,
						PinQuorumPolicy.combine("play.example.com", List.of(pin(FP_A, 300), absent(120))).result())
						.reason());
		var survivor = PinQuorumPolicy.combine("play.example.com", List.of(unavailable(), pin(FP_A, 300)));
		assertEquals(FP_A, assertInstanceOf(DnsPinResolver.Authoritative.class, survivor.result()).fingerprint());
		assertEquals(300, survivor.ttlSeconds());
		assertInstanceOf(
				DnsPinResolver.Misconfigured.class,
				PinQuorumPolicy.combine("play.example.com", List.of(pin(FP_A, 300), unavailable(), pin(FP_B, 300)))
						.result());
		var absent = PinQuorumPolicy.combine("play.example.com", List.of(absent(120), absent(60)));
		assertEquals(
				DnsPinResolver.NoPolicyReason.ABSENT,
				assertInstanceOf(DnsPinResolver.NoPolicy.class, absent.result()).reason());
		assertEquals(60, absent.ttlSeconds());
		assertInstanceOf(
				DnsPinResolver.Misconfigured.class,
				PinQuorumPolicy
						.combine("play.example.com", List.of(pin(FP_A, 300), misconfigured("unsupported amp1 version")))
						.result());
		var absentSurvivor = PinQuorumPolicy.combine("play.example.com", List.of(unavailable(), absent(120)));
		assertEquals(
				DnsPinResolver.NoPolicyReason.ABSENT,
				assertInstanceOf(DnsPinResolver.NoPolicy.class, absentSurvivor.result()).reason());
		assertEquals(120, absentSurvivor.ttlSeconds());
		var silence = PinQuorumPolicy.combine("play.example.com", List.of(unavailable(), unavailable()));
		assertEquals(
				DnsPinResolver.NoPolicyReason.UNAVAILABLE,
				assertInstanceOf(DnsPinResolver.NoPolicy.class, silence.result()).reason());
		assertEquals(0, silence.ttlSeconds());
	}

	@Test
	void combineResolverResultsRequiresThreeAgreeingUnsignedResolversAndOneAuthenticatedResolver() {
		var unsignedQuorum = PinQuorumPolicy.combine(
				"play.example.com",
				List.of(pin(FP_A, FP_B, false, 300), pin(FP_A, FP_B, false, 600), pin(FP_A, FP_B, false, 450)));
		DnsPinResolver.Authoritative unsignedPin = assertInstanceOf(
				DnsPinResolver.Authoritative.class, unsignedQuorum.result());
		assertEquals(FP_A, unsignedPin.fingerprint());
		assertEquals(FP_B, unsignedPin.signingFingerprint());
		assertFalse(unsignedPin.dnssec());
		assertEquals(300, unsignedQuorum.ttlSeconds());

		// Three agreeing unsigned resolvers survive one country-wide withdrawal (e.g. Quad9 in France, Cloudflare in Belgium).
		var withUnavailable = PinQuorumPolicy.combine(
				"play.example.com",
				List.of(
						pin(FP_A, FP_B, false, 300), unavailable(), pin(FP_A, FP_B, false, 200),
						pin(FP_A, FP_B, false, 500)));
		DnsPinResolver.Authoritative survivorPin = assertInstanceOf(
				DnsPinResolver.Authoritative.class, withUnavailable.result());
		assertFalse(survivorPin.dnssec());
		assertEquals(200, withUnavailable.ttlSeconds());

		assertUnavailable(
				PinQuorumPolicy.combine(
						"play.example.com",
						List.of(
								pin(FP_A, FP_B, false, 300), pin(FP_A, FP_B, false, 300), unavailable(),
								unavailable())),
				"two unsigned resolvers are below the quorum of three");

		// A lone dissenting or malformed unsigned resolver falls back to unavailable rather than vetoing first joins.
		assertUnavailable(
				PinQuorumPolicy.combine(
						"play.example.com",
						List.of(
								pin(FP_A, FP_B, false, 300), pin(FP_A, FP_B, false, 300), pin(FP_A, FP_B, false, 300),
								pin(FP_A, FP_A, false, 300))),
				"unsigned disagreement must fall back to unavailable");
		assertUnavailable(
				PinQuorumPolicy.combine(
						"play.example.com",
						List.of(
								pin(FP_A, FP_B, false, 300), pin(FP_A, FP_B, false, 300), pin(FP_A, FP_B, false, 300),
								misconfigured("unknown amp2 field: host", false))),
				"a lone malformed unsigned answer must not veto");
		var brokenUnsigned = PinQuorumPolicy.combine(
				"play.example.com",
				List.of(
						misconfigured("unknown amp2 field: host", false),
						misconfigured("unknown amp2 field: host", false), unavailable(), unavailable()));
		DnsPinResolver.Misconfigured broken = assertInstanceOf(
				DnsPinResolver.Misconfigured.class, brokenUnsigned.result());
		assertEquals("unknown amp2 field: host", broken.reason());
		assertFalse(broken.dnssec());

		assertUnavailable(
				PinQuorumPolicy.combine(
						"play.example.com",
						List.of(
								pin(FP_A, FP_B, false, 300), pin(FP_A, FP_B, false, 300), pin(FP_A, FP_B, false, 300),
								absent(120))),
				"a pin beside an absence is mid-propagation");

		var mixed = PinQuorumPolicy
				.combine("play.example.com", List.of(pin(FP_A, FP_B, true, 300), pin(FP_A, FP_B, false, 600)));
		DnsPinResolver.Authoritative mixedPin = assertInstanceOf(DnsPinResolver.Authoritative.class, mixed.result());
		assertTrue(mixedPin.dnssec());
		assertEquals(300, mixed.ttlSeconds());

		var dnssecAlone = PinQuorumPolicy.combine(
				"play.example.com", List.of(pin(FP_A, null, true, 300), unavailable(), unavailable(), unavailable()));
		DnsPinResolver.Authoritative dnssecPin = assertInstanceOf(
				DnsPinResolver.Authoritative.class, dnssecAlone.result());
		assertTrue(dnssecPin.dnssec());
		assertEquals(300, dnssecAlone.ttlSeconds());
	}

	@Test
	void coalescesParallelResolverPairsAndCapsPositiveCache() {
		AtomicLong clock = new AtomicLong();
		AtomicInteger calls = new AtomicInteger();
		List<CompletableFuture<DnsPinResolver.Attempt>> pending = new ArrayList<>();
		DnsPinResolver.Resolver resolver = new DnsPinResolver.Resolver(
				List.of("one", "two"), (ignoredResolver, ignoredName, deadline, cancel) -> {
					calls.incrementAndGet();
					CompletableFuture<DnsPinResolver.Attempt> future = new CompletableFuture<>();
					pending.add(future);
					return future;
				}, clock::get);
		CompletableFuture<DnsPinResolver.LookupResult> first = resolver.resolvePinAsync("play.example.com");
		CompletableFuture<DnsPinResolver.LookupResult> second = resolver.resolvePinAsync("PLAY.EXAMPLE.COM.");
		assertSame(first, second);
		assertEquals(2, calls.get());
		pending.get(0).complete(pin(FP_A, 3600));
		assertFalse(first.isDone());
		pending.get(1).complete(pin(FP_A, 3600));
		assertEquals(FP_A, assertInstanceOf(DnsPinResolver.Authoritative.class, first.join()).fingerprint());
		clock.set(299_999);
		assertEquals(
				FP_A,
				assertInstanceOf(
						DnsPinResolver.Authoritative.class, resolver.resolvePinAsync("play.example.com").join())
						.fingerprint());
		assertEquals(2, calls.get());
		clock.set(300_001);
		resolver.resolvePinAsync("play.example.com");
		assertEquals(4, calls.get());
	}

	@Test
	void brieflyCachesAuthoritativeAbsenceButNotUnavailableResults() {
		AtomicLong clock = new AtomicLong();
		AtomicInteger absentCalls = new AtomicInteger();
		DnsPinResolver.Resolver absentResolver = new DnsPinResolver.Resolver(
				List.of("one", "two"), (ignoredResolver, ignoredName, deadline, cancel) -> {
					absentCalls.incrementAndGet();
					return CompletableFuture.completedFuture(absent(120));
				}, clock::get);
		assertEquals(
				DnsPinResolver.NoPolicyReason.ABSENT,
				assertInstanceOf(
						DnsPinResolver.NoPolicy.class, absentResolver.resolvePinAsync("play.example.com").join())
						.reason());
		clock.set(29_999);
		absentResolver.resolvePinAsync("play.example.com").join();
		assertEquals(2, absentCalls.get());
		clock.set(30_001);
		absentResolver.resolvePinAsync("play.example.com").join();
		assertEquals(4, absentCalls.get());
		AtomicInteger unavailableCalls = new AtomicInteger();
		DnsPinResolver.Resolver unavailableResolver = new DnsPinResolver.Resolver(
				List.of("one", "two"), (ignoredResolver, ignoredName, deadline, cancel) -> {
					unavailableCalls.incrementAndGet();
					return CompletableFuture.completedFuture(unavailable());
				}, clock::get);
		unavailableResolver.resolvePinAsync("other.example.com").join();
		unavailableResolver.resolvePinAsync("other.example.com").join();
		assertEquals(4, unavailableCalls.get());
	}

	@Test
	void detectsOnlyValidIpLiterals() {
		assertTrue(AddressHelpers.isIpLiteral("192.168.1.1"));
		assertTrue(AddressHelpers.isIpLiteral("::1"));
		assertTrue(AddressHelpers.isIpLiteral("[2001:db8::1]"));
		assertFalse(AddressHelpers.isIpLiteral("999.168.1.1"));
		assertFalse(AddressHelpers.isIpLiteral("example.com"));
	}

	@Test
	void persistedSecretsNeverHoldTheRawSecretAndRotateTheOldOneOut(@TempDir Path directory) throws Exception {
		Path file = directory.resolve("secrets.json");
		SecretsStore.SecretsCache store = new SecretsStore.SecretsCache(file);
		String secret = Secrets.generateSecret().secret();
		String player = UUID.randomUUID().toString();
		store.save(player, new Secrets.Secret(secret, now()), "alice");
		String persisted = Files.readString(file);
		assertFalse(persisted.contains(secret));
		JsonObject secrets = persistedSecrets(persisted);
		assertEquals(1, secrets.size());
		for (String key : secrets.keySet()) assertTrue(key.matches("[0-9a-f]{64}"), key);
		store.save(player, new Secrets.Secret("fresh-secret", now()), "alice");
		assertNull(store.bySecret(secret));
		IssuedSecret issued = store.bySecret("fresh-secret");
		assertNotNull(issued);
		assertEquals(player, issued.playerId());
		assertEquals("alice", issued.name());
		SecretsStore.SecretsCache reloaded = new SecretsStore.SecretsCache(file);
		assertNull(reloaded.bySecret(secret));
		assertNotNull(reloaded.bySecret("fresh-secret"));
	}

	@Test
	void sharedNodesSeeEachOthersSecretsAndSavingPrunesExpiredOnes(@TempDir Path directory) throws Exception {
		Path file = directory.resolve("secrets.json");
		SecretsStore.SecretsCache nodeA = new SecretsStore.SecretsCache(file);
		SecretsStore.SecretsCache nodeB = new SecretsStore.SecretsCache(file);
		try {
			nodeA.save(UUID.randomUUID().toString(), new Secrets.Secret("alice-secret", now()), "alice");
			awaitSecret(nodeB, "alice-secret", "alice");
			nodeB.save(UUID.randomUUID().toString(), new Secrets.Secret("bob-secret", now()), "bob");
			awaitSecret(nodeA, "bob-secret", "bob");
			assertNotNull(nodeA.bySecret("alice-secret"));
		} finally {
			nodeA.stopRefresher();
			nodeB.stopRefresher();
		}
		ServerConfigStore.current().secretLifetime = 336;
		SecretsStore.SecretsCache store = new SecretsStore.SecretsCache(directory.resolve("expiring.json"));
		try {
			long now = now();
			store.save(UUID.randomUUID().toString(), new Secrets.Secret("stale-secret", now - 2 * 3600), "ghost");
			assertEquals(1, persistedSecrets(Files.readString(directory.resolve("expiring.json"))).size());
			ServerConfigStore.current().secretLifetime = 1;
			store.save(UUID.randomUUID().toString(), new Secrets.Secret("fresh-secret", now), "alice");
			assertNull(store.bySecret("stale-secret"));
			assertNotNull(store.bySecret("fresh-secret"));
			assertEquals(1, persistedSecrets(Files.readString(directory.resolve("expiring.json"))).size());
		} finally {
			store.stopRefresher();
		}
	}

	@Test
	void aSecretAnotherProcessIssuesOrRevokesAppliesWithinTheRefreshWindow(@TempDir Path directory) throws Exception {
		Path file = directory.resolve("secrets.json");
		SecretsStore.SecretsCache issuing = new SecretsStore.SecretsCache(file);
		SecretsStore.SecretsCache reading = new SecretsStore.SecretsCache(file);
		try {
			String player = UUID.randomUUID().toString();
			issuing.save(player, new Secrets.Secret("shared-secret", now()), "alice");
			awaitSecret(reading, "shared-secret", "alice");
			issuing.removeByPlayer(player);
			awaitRevoked(reading, "shared-secret");
		} finally {
			issuing.stopRefresher();
			reading.stopRefresher();
		}
	}

	@Test
	void aFailedHostSecretsRefreshRejectsThePreviousSnapshotAndRecovers(@TempDir Path directory) throws Exception {
		Path file = directory.resolve("secrets.json");
		Path lockFile = file.resolveSibling(file.getFileName() + ".lock");
		SecretsStore.SecretsCache store = new SecretsStore.SecretsCache(file);
		try {
			String secret = Secrets.generateSecret().secret();
			store.save(UUID.randomUUID().toString(), new Secrets.Secret(secret, now()), "alice");
			assertNotNull(store.bySecret(secret));
			Files.delete(lockFile);
			Files.createDirectory(lockFile);
			String replacement = "restored-host-secret";
			SecretsStore.SecretsFields fields = new SecretsStore.SecretsFields();
			fields.secrets = Map
					.of(SecretsStore.hash(replacement), new IssuedSecret(UUID.randomUUID().toString(), now(), "bob"));
			Files.writeString(file, ConfigTools.GSON.toJson(fields), StandardCharsets.UTF_8);
			store.refresh();
			assertNull(store.bySecret(secret), "a failed refresh must revoke the previous host secret snapshot");
			Files.delete(lockFile);
			awaitSecret(store, replacement, "bob");
		} finally {
			store.stopRefresher();
			if (Files.isDirectory(lockFile)) Files.deleteIfExists(lockFile);
		}
	}

	@Test
	void fileStampFollowsSymlinksOnlyWhenAsked(@TempDir Path directory) throws Exception {
		Path target = directory.resolve("target");
		Files.writeString(target, "one", StandardCharsets.UTF_8);
		Path link = directory.resolve("link");
		try {
			Files.createSymbolicLink(link, target.getFileName());
		} catch (UnsupportedOperationException | IOException e) {
			assumeTrue(false, "symbolic links are not available here: " + e.getMessage());
		}
		FileStamp unfollowed = FileStamp.read(link, LinkOption.NOFOLLOW_LINKS);
		FileStamp followed = FileStamp.read(link);
		assertEquals(FileStamp.read(target), followed);
		Files.writeString(target, "a longer secret", StandardCharsets.UTF_8);
		assertFalse(followed.matches(FileStamp.read(link)));
		assertEquals(unfollowed, FileStamp.read(link, LinkOption.NOFOLLOW_LINKS));
	}

	@Test
	void unknownSecretsNeverTouchTheDocumentAndFreshSavesStayImmediate(@TempDir Path directory) throws Exception {
		Path file = directory.resolve("secrets.json");
		SecretsStore.SecretsCache store = new SecretsStore.SecretsCache(file);
		try {
			store.stopRefresher();
			Path lockFile = file.resolveSibling(file.getFileName() + ".lock");
			try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
					FileLock ignored = channel.lock()) {
				for (int i = 0; i < 1000; i++) assertNull(store.bySecret("bogus-" + i));
			}
			String secret = Secrets.generateSecret().secret();
			String player = UUID.randomUUID().toString();
			store.save(player, new Secrets.Secret(secret, now()), "alice");
			IssuedSecret issued = store.bySecret(secret);
			assertNotNull(issued, "a secret saved by this process is visible without waiting for the reload window");
			assertEquals(player, issued.playerId());
		} finally {
			store.stopRefresher();
		}
	}

	@Test
	void bySecretReadsOnlyTheSnapshotWithoutTouchingTheDocumentOrItsLock(@TempDir Path directory) throws Exception {
		Path file = directory.resolve("secrets.json");
		SecretsStore.SecretsCache store = new SecretsStore.SecretsCache(file);
		try {
			String secret = Secrets.generateSecret().secret();
			store.save(UUID.randomUUID().toString(), new Secrets.Secret(secret, now()), "alice");
			store.stopRefresher();
			Path lockFile = file.resolveSibling(file.getFileName() + ".lock");
			try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
					FileLock ignored = channel.lock()) {
				for (int i = 0; i < 1000; i++) assertNull(store.bySecret("unknown-" + i));
				assertNotNull(
						store.bySecret(secret),
						"the snapshot still serves an issued secret while the document lock is held");
			}
		} finally {
			store.stopRefresher();
		}
	}

	@Test
	void theRefresherRunsOnItsOwnDaemonThreadRatherThanAnEventLoop(@TempDir Path directory) throws Exception {
		Path file = directory.resolve("secrets.json");
		SecretsStore.SecretsCache store = new SecretsStore.SecretsCache(file);
		try {
			Thread refresher = null;
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
			while (refresher == null && System.nanoTime() < deadline) {
				for (Thread thread : Thread.getAllStackTraces().keySet()) {
					if (thread.isAlive() && thread.getName().startsWith("AutoModpack Secrets Refresher")) {
						refresher = thread;
						break;
					}
				}
				if (refresher == null) Thread.sleep(25);
			}
			assertNotNull(refresher, "the refresher thread never started");
			assertTrue(refresher.isDaemon(), "the refresher must run on a daemon thread");
			assertTrue(refresher.getName().startsWith("AutoModpack Secrets Refresher"), refresher.getName());

			String external = "external-secret";
			String player = UUID.randomUUID().toString();
			Files.writeString(
					file, "{\"secrets\":{\"" + SecretsStore.hash(external) + "\":{\"playerId\":\"" + player
							+ "\",\"timestamp\":" + now() + ",\"name\":\"alice\"}}}",
					StandardCharsets.UTF_8);
			long refreshDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
			while (store.bySecret(external) == null && System.nanoTime() < refreshDeadline) Thread.sleep(25);
			assertNotNull(
					store.bySecret(external), "the refresher must publish a changed document from its own thread");
		} finally {
			store.stopRefresher();
		}
	}

	@Test
	void provisioningSecretBypassesPlayerLookupAndRevokesWhenItsFileIsDeleted() throws Exception {
		ServerConfigStore.current().validateSecrets = true;
		Secrets.Secret seeded = Secrets.generateSecret();
		ProvisioningSecretStore.load(seeded.secret());
		assertTrue(provisioningAllows(seeded.secret()));
		assertEquals(seeded.secret(), ProvisioningSecretStore.get());
		ProvisioningSecretStore.reset();
		try {
			String secret = ProvisioningSecretStore.ensure();
			Files.deleteIfExists(StoragePaths.PROVISIONING_SECRET_FILE);
			awaitProvisioningValidity(secret, false);
		} finally {
			ProvisioningSecretStore.reset();
		}
	}

	@Test
	void provisioningSecretRefusesADanglingSymlinkInsteadOfTreatingItAsAbsent(@TempDir Path directory)
			throws Exception {
		Path file = StoragePaths.PROVISIONING_SECRET_FILE;
		Files.deleteIfExists(file);
		Files.createDirectories(file.getParent());
		try {
			Files.createSymbolicLink(file, directory.resolve("missing-secret"));
		} catch (UnsupportedOperationException | IOException e) {
			assumeTrue(false, "symbolic links are not available here: " + e.getMessage());
		}
		try {
			ProvisioningSecretStore.reset();
			assertThrows(ConfigTools.ConfigException.class, ProvisioningSecretStore::get);
		} finally {
			ProvisioningSecretStore.reset();
			Files.deleteIfExists(file);
		}
	}

	@Test
	void provisioningSecretRevokesTheOldSecretWhenTheFileBecomesInvalidContent() throws Exception {
		assertProvisioningSecretRevokesInvalidContent(secret -> "this is not a provisioning secret!");
	}

	@Test
	void provisioningSecretRevokesTheOldSecretOnATruncatedPartialWrite() throws Exception {
		assertProvisioningSecretRevokesInvalidContent(secret -> secret.substring(0, 16));
	}

	@Test
	void provisioningSecretReadSurfacesInvalidContentAsConfigError() throws Exception {
		Path file = StoragePaths.PROVISIONING_SECRET_FILE;
		Files.deleteIfExists(file);
		Files.createDirectories(file.getParent());
		ProvisioningSecretStore.reset();
		try {
			Files.writeString(file, "this is not a provisioning secret!", StandardCharsets.UTF_8);
			assertThrows(ConfigTools.ConfigException.class, ProvisioningSecretStore::get);
		} finally {
			ProvisioningSecretStore.reset();
			Files.deleteIfExists(file);
		}
	}

	private void assertProvisioningSecretRevokesInvalidContent(Function<String, String> invalidContent)
			throws Exception {
		ServerConfigStore.current().validateSecrets = true;
		Path file = StoragePaths.PROVISIONING_SECRET_FILE;
		Files.deleteIfExists(file);
		ProvisioningSecretStore.reset();
		try {
			String secret = ProvisioningSecretStore.ensure();
			assertTrue(provisioningAllows(secret), "the freshly written provisioning secret must be accepted");
			Files.writeString(file, invalidContent.apply(secret), StandardCharsets.UTF_8);
			ProvisioningSecretStore.refresh();
			assertFalse(provisioningAllows(secret), "invalid content must revoke the previous provisioning secret");
			assertNull(ProvisioningSecretStore.get());
			String replacement = Secrets.generateSecret().secret();
			Files.writeString(file, replacement + "\n", StandardCharsets.UTF_8);
			awaitProvisioningValidity(replacement, true);
		} finally {
			ProvisioningSecretStore.reset();
			Files.deleteIfExists(file);
		}
	}

	@Test
	void provisioningSecretIsDetectedWhenItsFileAppearsAfterBoot() throws Exception {
		ServerConfigStore.current().validateSecrets = true;
		Path file = StoragePaths.PROVISIONING_SECRET_FILE;
		Files.deleteIfExists(file);
		ProvisioningSecretStore.reset();
		try {
			assertNull(ProvisioningSecretStore.get(), "no provisioning secret exists at boot");
			String secret = Secrets.generateSecret().secret();
			Files.createDirectories(file.getParent());
			Files.writeString(file, secret + "\n", StandardCharsets.UTF_8);
			awaitProvisioningValidity(secret, true);
		} finally {
			ProvisioningSecretStore.reset();
			Files.deleteIfExists(file);
		}
	}

	private static boolean provisioningAllows(String secret) {
		return new AuthorizationGate()
				.evaluate(secret, InetSocketAddress.createUnresolved("127.0.0.1", 25565)) == AccessVerdict.ALLOWED;
	}

	private static void awaitProvisioningValidity(String secret, boolean expected) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
		while (System.nanoTime() < deadline) {
			if (provisioningAllows(secret) == expected) return;
			Thread.sleep(25);
		}
		fail("the provisioning secret never became " + (expected ? "valid" : "invalid"));
	}

	@Test
	void parsesAndFormatsPinnedAddresses() {
		String fingerprint = "ab".repeat(32);
		String pinned = ServerAddressPin.format("play.example.com:25565", fingerprint.toUpperCase(Locale.ROOT));
		assertEquals("play.example.com:25565#amp1=" + fingerprint, pinned);
		var parsed = ServerAddressPin.parse(pinned);
		assertEquals("play.example.com:25565", parsed.address());
		assertEquals(fingerprint, parsed.fingerprint());
		assertFalse(parsed.isMalformed());
		String signingPinned = ServerAddressPin.formatSigning("play.example.com:25565", fingerprint);
		assertEquals("play.example.com:25565#amp2=" + fingerprint, signingPinned);
		assertEquals(fingerprint, ServerAddressPin.parse(signingPinned).signingFingerprint());
		assertNull(ServerAddressPin.parse(signingPinned).fingerprint());
		assertThrows(IllegalArgumentException.class, () -> ServerAddressPin.formatSigning(pinned, fingerprint));
		String pretty = String.join(":", Collections.nCopies(32, "AB"));
		var ipv6 = ServerAddressPin.parse("[2001:db8::1]:25565#amp1=" + pretty);
		assertEquals("[2001:db8::1]:25565", ipv6.address());
		assertEquals(fingerprint, ipv6.fingerprint());
		assertEquals(
				"[2001:db8::1]:25565",
				AddressHelpers.formatAddress(InetSocketAddress.createUnresolved("2001:DB8::1", 25565)));
		assertEquals("play.example.com", ServerAddressPin.parse("play.example.com").address());
		assertFalse(ServerAddressPin.parse("play.example.com").hasPin());
		assertEquals(
				"play.example.com#othermod1=value",
				ServerAddressPin.lenientAddress("play.example.com#othermod1=value"));
	}

	@Test
	void preservesOtherMetadataInEitherOrderAndRejectsMalformedPins() {
		String fingerprint = "ab".repeat(32);
		String first = "play.example.com:25565#amp1=" + fingerprint + "#othermod1=value";
		String last = "play.example.com:25565#othermod1=value#amp1=" + fingerprint;
		assertEquals("play.example.com:25565#othermod1=value", ServerAddressPin.lenientAddress(first));
		assertEquals("play.example.com:25565#othermod1=value", ServerAddressPin.lenientAddress(last));
		assertEquals(last, ServerAddressPin.format("play.example.com:25565#othermod1=value", fingerprint));
		for (String malformed : List.of(
				"#amp1=" + fingerprint, "play.example.com#amp1=abc",
				"play.example.com#amp1=" + fingerprint + "#amp1=" + fingerprint,
				"play.example.com#amp1=" + fingerprint + "&other=value")) {
			assertTrue(ServerAddressPin.parse(malformed).isMalformed(), malformed);
		}
		assertEquals(
				"play.example.com#other=value",
				ServerAddressPin.parse("play.example.com#amp1=abc#other=value").address());
		assertEquals("play.example.com#amp1=abc", ServerAddressPin.lenientAddress("play.example.com#amp1=abc"));
	}

	@Test
	void approvalsSurviveAReconnectToAnotherServer(@TempDir Path temporaryDirectory) throws Exception {
		ClientStorage storage = storage(temporaryDirectory);
		ConnectionJsons.ConnectionInfo creative = new ConnectionJsons.ConnectionInfo(
				AddressHelpers.parseOrigin("creative.example.com"),
				AddressHelpers.parseEndpoint("downloads.example.com:25564"), ModpackConnectionMode.HTTP, null);
		ConnectionStore.saveConnection(storage, "pack111", creative);
		ConnectionJsons.ConnectionInfo survival = new ConnectionJsons.ConnectionInfo(
				AddressHelpers.parseOrigin("survival.example.com"),
				AddressHelpers.parseEndpoint("downloads2.example.com:25564"), ModpackConnectionMode.HTTP, null);
		ConnectionStore.saveConnection(storage, "pack111", survival);
		ConnectionJsons.ConnectionInfo reloaded = ConnectionStore.getConnection(storage, "pack111");
		assertTrue(reloaded.isApprovedOrigin(AddressHelpers.parseOrigin("creative.example.com")));
		assertTrue(reloaded.isApprovedOrigin(AddressHelpers.parseOrigin("survival.example.com")));
		assertEquals("survival.example.com:25565", AddressHelpers.formatAddress(reloaded.origin));
	}

	@Test
	void aRecordWithoutApprovalsTreatsEveryOriginAsUnapproved(@TempDir Path temporaryDirectory) throws Exception {
		ClientStorage storage = storage(temporaryDirectory);
		Files.createDirectories(storage.connectionFile("pack111").getParent());
		Files.writeString(
				storage.connectionFile("pack111"),
				"{\"connection\": {\"origin\": \"creative.example.com\", \"endpoint\": \"downloads.example.com:25564\", \"connectionMode\": \"HTTP\"}}\n");
		ConnectionJsons.ConnectionInfo stored = ConnectionStore.getConnection(storage, "pack111");
		assertEquals(List.of(), stored.approvedOrigins());
		assertFalse(stored.isApprovedOrigin(AddressHelpers.parseOrigin("creative.example.com")));
	}

	@Test
	void aCorruptKnownHostsFileRefusesInsteadOfReadingEmpty(@TempDir Path temporaryDirectory) throws Exception {
		ClientStorage storage = storage(temporaryDirectory);
		Path knownHosts = storage.knownHostsFile();
		Files.createDirectories(knownHosts.getParent());
		byte[] garbage = "{not json".getBytes(StandardCharsets.UTF_8);
		Files.write(knownHosts, garbage);
		assertThrows(
				IOException.class, () -> OriginTrustStore.get(storage, AddressHelpers.parseOrigin("play.example.com")));
		assertArrayEquals(garbage, Files.readAllBytes(knownHosts));
	}

	@Test
	void aPersistedRemovedConnectionModeRefusesInsteadOfReadingAsAbsent(@TempDir Path temporaryDirectory)
			throws Exception {
		ClientStorage storage = storage(temporaryDirectory);
		Path record = storage.connectionFile("pack111");
		Files.createDirectories(record.getParent());
		byte[] original = "{\"connection\": {\"origin\": \"creative.example.com\", \"endpoint\": \"downloads.example.com:25564\", \"connectionMode\": \"DIRECT\"}}\n"
				.getBytes(StandardCharsets.UTF_8);
		Files.write(record, original);
		assertThrows(IOException.class, () -> ConnectionStore.getConnection(storage, "pack111"));
		assertArrayEquals(original, Files.readAllBytes(record));
		try (var evidence = Files.list(record.getParent())) {
			assertFalse(
					evidence.anyMatch(file -> file.getFileName().toString().startsWith("connection.json.corrupt-")));
		}
	}

	@Test
	void stalePacksAreTheInstalledOnesThisOriginNoLongerServes(@TempDir Path temporaryDirectory) throws Exception {
		ClientStorage storage = storage(temporaryDirectory);
		ConnectionJsons.ConnectionInfo shared = new ConnectionJsons.ConnectionInfo(
				AddressHelpers.parseOrigin("shared.example.com"),
				AddressHelpers.parseEndpoint("downloads.example.com:25564"), ModpackConnectionMode.HTTP, null);
		ConnectionJsons.ConnectionInfo elsewhere = new ConnectionJsons.ConnectionInfo(
				AddressHelpers.parseOrigin("elsewhere.example.com"),
				AddressHelpers.parseEndpoint("other.example.com:25564"), ModpackConnectionMode.HTTP, null);
		ConnectionStore.saveConnection(storage, "abc1234", shared);
		ConnectionStore.saveConnection(storage, "xyz9876", shared);
		ConnectionStore.saveConnection(storage, "pqr5432", elsewhere);
		TestPacks.stageGeneration(storage, TestPacks.document(manifestFor("abc1234", "active", "config/a.txt", "a")));
		TestPacks.stageGeneration(storage, TestPacks.document(manifestFor("xyz9876", "stale", "config/b.txt", "b")));
		TestPacks.stageGeneration(
				storage, TestPacks.document(manifestFor("pqr5432", "other origin", "config/c.txt", "c")));
		ClientSelectionStore selections = storage.selections();
		selections.put("xyz9876", SelectionIntent.DEFAULTS);
		selections.put("pqr5432", SelectionIntent.DEFAULTS);
		assertEquals(List.of("xyz9876"), ConnectionStore.staleSameOriginPackIds(storage, "abc1234"));
		selections.remove("xyz9876");
		assertEquals(List.of(), ConnectionStore.staleSameOriginPackIds(storage, "abc1234"));
	}

	private static ClientStorage storage(Path directory) throws Exception {
		return TestDataRoot.open(
				Files.createDirectory(directory.resolve("game")), Files.createDirectory(directory.resolve("data")));
	}

	private static GroupManifest manifestFor(String modpackId, String description, String path, String content) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = modpackId;
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.description = description;
		String sha1 = HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8));
		group.files = new TreeMap<>(
				Map.of(
						path, new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
								String.valueOf(content.length()), false, sha1, null)));
		fields.groups = Map.of("main", group);
		return GroupManifestValidator.validate(fields);
	}

	private static JsonObject persistedSecrets(String persisted) {
		return JsonParser.parseString(persisted).getAsJsonObject().getAsJsonObject("secrets");
	}

	private static long now() {
		return System.currentTimeMillis() / 1000;
	}

	private static void awaitSecret(SecretsStore.SecretsCache store, String secret, String name)
			throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
		while (System.nanoTime() < deadline) {
			IssuedSecret issued = store.bySecret(secret);
			if (issued != null) {
				assertEquals(name, issued.name());
				return;
			}
			Thread.sleep(25);
		}
		fail("the shared document refresh never published " + secret);
	}

	private static void awaitRevoked(SecretsStore.SecretsCache store, String secret) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
		while (System.nanoTime() < deadline) {
			if (store.bySecret(secret) == null) return;
			Thread.sleep(25);
		}
		fail("the shared document refresh never revoked " + secret);
	}

	private static DnsPinResolver.Attempt pin(String fingerprint, long ttlSeconds) {
		return pin(fingerprint, null, true, ttlSeconds);
	}

	private static DnsPinResolver.Attempt pin(
			String fingerprint,
			String signingFingerprint,
			boolean dnssec,
			long ttlSeconds) {
		return new DnsPinResolver.Attempt(
				new DnsPinResolver.Authoritative(fingerprint, signingFingerprint, dnssec), ttlSeconds);
	}

	private static DnsPinResolver.Attempt absent(long ttlSeconds) {
		return new DnsPinResolver.Attempt(
				new DnsPinResolver.NoPolicy(DnsPinResolver.NoPolicyReason.ABSENT), ttlSeconds);
	}

	private static DnsPinResolver.Attempt unavailable() {
		return new DnsPinResolver.Attempt(new DnsPinResolver.NoPolicy(DnsPinResolver.NoPolicyReason.UNAVAILABLE), 0);
	}

	private static DnsPinResolver.Attempt misconfigured(String reason) {
		return misconfigured(reason, true);
	}

	private static DnsPinResolver.Attempt misconfigured(String reason, boolean dnssec) {
		return new DnsPinResolver.Attempt(new DnsPinResolver.Misconfigured(reason, dnssec), 0);
	}

	private static void assertUnavailable(DnsPinResolver.Attempt attempt) {
		assertEquals(
				DnsPinResolver.NoPolicyReason.UNAVAILABLE,
				assertInstanceOf(DnsPinResolver.NoPolicy.class, attempt.result()).reason());
	}

	private static void assertUnavailable(DnsPinResolver.Attempt attempt, String message) {
		assertEquals(
				DnsPinResolver.NoPolicyReason.UNAVAILABLE,
				assertInstanceOf(DnsPinResolver.NoPolicy.class, attempt.result(), message).reason());
	}

	private static byte[] dnsResponse(int flags, List<byte[]> answers, List<byte[]> authority) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		putShort(out, 0);
		putShort(out, flags);
		putShort(out, 1);
		putShort(out, answers.size());
		putShort(out, authority.size());
		putShort(out, 0);
		nameBytesInto(out, "_automodpack.play.example.com");
		putShort(out, 16);
		putShort(out, 1);
		answers.forEach(out::writeBytes);
		authority.forEach(out::writeBytes);
		return out.toByteArray();
	}

	private static byte[] txtRecord(byte[] owner, long ttl, String... chunks) {
		ByteArrayOutputStream rdata = new ByteArrayOutputStream();
		for (String chunk : chunks) {
			byte[] bytes = chunk.getBytes(StandardCharsets.UTF_8);
			if (bytes.length > 255) throw new IllegalArgumentException("chunk too long");
			rdata.write(bytes.length);
			rdata.writeBytes(bytes);
		}
		return record(owner, 16, ttl, rdata.toByteArray());
	}

	private static byte[] record(byte[] owner, int type, long ttl, byte[] rdata) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.writeBytes(owner);
		putShort(out, type);
		putShort(out, 1);
		putInt(out, ttl);
		putShort(out, rdata.length);
		out.writeBytes(rdata);
		return out.toByteArray();
	}

	private static byte[] soaRdata(byte[] mname, byte[] rname, long minimum) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.writeBytes(mname);
		out.writeBytes(rname);
		putInt(out, 1);
		putInt(out, 2);
		putInt(out, 3);
		putInt(out, 4);
		putInt(out, minimum);
		return out.toByteArray();
	}

	private static byte[] nameBytes(String name) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		nameBytesInto(out, name);
		return out.toByteArray();
	}

	private static void nameBytesInto(ByteArrayOutputStream out, String name) {
		for (String label : name.split("\\.")) {
			out.write(label.length());
			out.writeBytes(label.getBytes(StandardCharsets.US_ASCII));
		}
		out.write(0);
	}

	private static byte[] pointerBytes(int offset) {
		return new byte[]{(byte) (0xC0 | offset >> 8), (byte) offset};
	}

	private static void putShort(ByteArrayOutputStream out, int value) {
		out.write(value >>> 8 & 0xFF);
		out.write(value & 0xFF);
	}

	private static void putInt(ByteArrayOutputStream out, long value) {
		out.write((int) (value >>> 24 & 0xFF));
		out.write((int) (value >>> 16 & 0xFF));
		out.write((int) (value >>> 8 & 0xFF));
		out.write((int) (value & 0xFF));
	}
}
