package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.client.JoinOutcome;
import pl.skidam.automodpack_core.client.JoinPrompts;
import pl.skidam.automodpack_core.client.JoinSession;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupSelection;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionResolver;
import pl.skidam.automodpack_core.modpack.group.ResolvedSelection;
import pl.skidam.automodpack_core.modpack.group.SelectionResolutionException;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;

/**
 * Seeded stateful properties over the trust ladder, group selection and the join offer: literal matching never leaves the
 * process, selection resolution is a pure idempotent function, and every offer answer reaches a terminal outcome.
 */
class TrustAndJoinPropertyTest {
	private static final long HOSTNAME_SEED = 20261207L;
	private static final long GROUP_SEED = 20261208L;
	private static final long JOIN_SEED = 20261209L;

	private static final int HOSTNAME_SCHEDULES = 1_024;
	private static final int IPV4_SCHEDULES = 256;
	private static final int IPV6_SCHEDULES = 256;
	private static final int MALFORMED_SCHEDULES = 128;
	/** A leaf holds a batch of SANs so one lookup scans a handful of entries; matching across many SANs is covered by the batch count. */
	private static final int SAN_BATCH = 32;
	private static final int GROUP_SCHEDULES = 300;
	private static final int JOIN_ROUNDS = 5;

	@TempDir
	Path temporaryDirectory;

	// ---- Property 1: the trust ladder's IP matching is pure text, never DNS ----

	@Test
	void hostnamesNeverMatchIpSansAndIpLiteralsMatchTheirEquivalentForms() throws Exception {
		KeyPair keys = signingKeys();
		X509Certificate ipv4Leaf = certificate(
				keys, List.of(ip("127.0.0.1"), ip("203.0.113.9"), ip("1.2.3.4"), ip("10.0.0.255")));
		X509Certificate ipv6Leaf = certificate(
				keys,
				List.of(ip("::1"), ip("2001:db8::1"), ip("2001:0db8:0000:0000:0000:0000:0000:0001"), ip("fe80::1234")));
		List<X509Certificate> ipLeaves = List.of(ipv4Leaf, ipv6Leaf);

		try {
			Random random = new Random(HOSTNAME_SEED);
			List<String> hostnames = new ArrayList<>();
			for (int schedule = 0; schedule < HOSTNAME_SCHEDULES; schedule++) hostnames.add(randomHostname(random));

			// Warm only the names the measured loop never uses: a DNS lookup for a measured name cannot hide behind this.
			for (String warmup : List.of("warm0.fa", "warm1.be", "warm2.cafe")) {
				for (X509Certificate leaf : ipLeaves) CandidateTrustValidation.leafCoversOrigin(leaf, warmup);
			}

			long started = System.nanoTime();
			for (String hostname : hostnames) {
				for (X509Certificate leaf : ipLeaves) {
					assertFalse(
							CandidateTrustValidation.leafCoversOrigin(leaf, hostname), hostname + " matched an IP SAN");
				}
			}
			long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
			// Receipt: the same loop measured 7 ms on the reference run. A single DNS lookup costs more than this whole budget.
			assertTrue(
					elapsedMillis < 50, HOSTNAME_SCHEDULES + " hostname schedules took " + elapsedMillis
							+ " ms, so matching left the process");

			for (String hostname : List.of(hostnames.get(0), randomHostname(random))) {
				X509Certificate dnsLeaf = certificate(keys, List.of(dns(hostname)));
				assertTrue(
						CandidateTrustValidation.leafCoversOrigin(dnsLeaf, hostname),
						"a dNSName SAN must still cover its own name");
				assertTrue(
						CandidateTrustValidation.leafCoversOrigin(dnsLeaf, hostname.toUpperCase(Locale.ROOT)),
						"dNSName matching folds case");
			}

			List<String> ipv4Origins = new ArrayList<>();
			List<GeneralName> ipv4Names = new ArrayList<>();
			for (int schedule = 0; schedule < IPV4_SCHEDULES; schedule++) {
				String literal = randomIpv4(random);
				ipv4Origins.add(literal);
				ipv4Names.add(ip(literal));
			}
			List<X509Certificate> ipv4Leaves = certificates(keys, ipv4Names);
			for (int schedule = 0; schedule < IPV4_SCHEDULES; schedule++) {
				String literal = ipv4Origins.get(schedule);
				assertTrue(
						CandidateTrustValidation.leafCoversOrigin(ipv4Leaves.get(schedule / SAN_BATCH), literal),
						literal + " must cover its own SAN");
			}

			List<String> expanded = new ArrayList<>();
			List<String> compressed = new ArrayList<>();
			List<GeneralName> expandedNames = new ArrayList<>();
			List<GeneralName> compressedNames = new ArrayList<>();
			for (int schedule = 0; schedule < IPV6_SCHEDULES; schedule++) {
				String[] groups = ipv6Groups(randomIpv6(random));
				String expandedForm = String.join(":", groups);
				String compressedForm = ipv6Compressed(groups);
				expanded.add(expandedForm);
				compressed.add(compressedForm);
				expandedNames.add(ip(expandedForm));
				compressedNames.add(ip(compressedForm));
			}
			List<X509Certificate> expandedLeaves = certificates(keys, expandedNames);
			List<X509Certificate> compressedLeaves = certificates(keys, compressedNames);
			for (int schedule = 0; schedule < IPV6_SCHEDULES; schedule++) {
				int batch = schedule / SAN_BATCH;
				X509Certificate expandedLeaf = expandedLeaves.get(batch);
				X509Certificate compressedLeaf = compressedLeaves.get(batch);
				String shortForm = compressed.get(schedule);
				String upperShortForm = shortForm.toUpperCase(Locale.ROOT);
				String longForm = expanded.get(schedule);
				assertTrue(
						CandidateTrustValidation.leafCoversOrigin(expandedLeaf, shortForm),
						shortForm + " must match an expanded SAN");
				assertTrue(
						CandidateTrustValidation.leafCoversOrigin(expandedLeaf, upperShortForm),
						shortForm + " must match in uppercase");
				assertTrue(
						CandidateTrustValidation.leafCoversOrigin(expandedLeaf, "[" + upperShortForm + "]"),
						shortForm + " must match inside brackets");
				assertTrue(
						CandidateTrustValidation.leafCoversOrigin(compressedLeaf, longForm),
						longForm + " must match a compressed SAN");
				assertTrue(
						CandidateTrustValidation.leafCoversOrigin(compressedLeaf, longForm.toUpperCase(Locale.ROOT)),
						longForm + " must match in uppercase");
			}

			List<String> malformed = malformedLiterals(random);
			assertEquals(MALFORMED_SCHEDULES, malformed.size());
			for (String literal : malformed) {
				for (X509Certificate leaf : ipLeaves) {
					assertFalse(
							CandidateTrustValidation.leafCoversOrigin(leaf, literal),
							literal + " must not parse as an address");
				}
			}
			assertFalse(
					CandidateTrustValidation.leafCoversOrigin(ipv4Leaf, "::1"),
					"an IPv4 SAN never covers an IPv6 origin");
			assertFalse(
					CandidateTrustValidation.leafCoversOrigin(ipv6Leaf, "127.0.0.1"),
					"an IPv6 SAN never covers an IPv4 origin");
		} catch (RuntimeException | AssertionError failure) {
			throw new AssertionError("trust fuzz failed with seed " + HOSTNAME_SEED, failure);
		}
	}

	private static GeneralName ip(String literal) {
		return new GeneralName(GeneralName.iPAddress, literal);
	}

	private static GeneralName dns(String name) {
		return new GeneralName(GeneralName.dNSName, name);
	}

	private static final AtomicInteger SERIALS = new AtomicInteger();

	private static X509Certificate certificate(KeyPair keys, List<GeneralName> names) throws Exception {
		X500Name subject = new X500Name("CN=trust-property-" + SERIALS.incrementAndGet());
		JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
				subject, BigInteger.valueOf(SERIALS.get()), Date.from(Instant.now().minusSeconds(60)),
				Date.from(Instant.now().plusSeconds(3600)), subject, keys.getPublic());
		builder.addExtension(
				Extension.subjectAlternativeName, false, new GeneralNames(names.toArray(GeneralName[]::new)));
		return new JcaX509CertificateConverter()
				.getCertificate(builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(keys.getPrivate())));
	}

	/** EC keys keep the property fast; these leaves are never chain-validated, only their SANs are read. */
	private static KeyPair signingKeys() throws Exception {
		KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
		generator.initialize(256);
		return generator.generateKeyPair();
	}

	private static List<X509Certificate> certificates(KeyPair keys, List<GeneralName> names) throws Exception {
		List<X509Certificate> leaves = new ArrayList<>();
		for (int offset = 0; offset < names.size(); offset += SAN_BATCH) {
			leaves.add(certificate(keys, names.subList(offset, Math.min(offset + SAN_BATCH, names.size()))));
		}
		return leaves;
	}

	private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();
	private static final char[] HEX_LETTERS = "abcdef".toCharArray();

	private static String randomHostname(Random random) {
		return hexLabel(random, HEX_DIGITS, 1 + random.nextInt(8)) + "."
				+ hexLabel(random, HEX_LETTERS, 2 + random.nextInt(3));
	}

	private static String hexLabel(Random random, char[] alphabet, int length) {
		StringBuilder label = new StringBuilder(length);
		for (int index = 0; index < length; index++) label.append(alphabet[random.nextInt(alphabet.length)]);
		return label.toString();
	}

	private static String randomIpv4(Random random) {
		return random.nextInt(256) + "." + random.nextInt(256) + "." + random.nextInt(256) + "." + random.nextInt(256);
	}

	private static byte[] randomIpv6(Random random) {
		byte[] address = new byte[16];
		random.nextBytes(address);
		int zeroStart = random.nextInt(7);
		int zeroGroups = Math.min(8 - zeroStart, 2 + random.nextInt(3));
		Arrays.fill(address, zeroStart * 2, (zeroStart + zeroGroups) * 2, (byte) 0);
		return address;
	}

	private static String[] ipv6Groups(byte[] address) {
		String[] groups = new String[8];
		for (int group = 0; group < 8; group++) {
			int value = ((address[group * 2] & 0xFF) << 8) | (address[group * 2 + 1] & 0xFF);
			groups[group] = padHex(value);
		}
		return groups;
	}

	private static String padHex(int value) {
		char[] digits = new char[4];
		for (int index = 3; index >= 0; index--) {
			digits[index] = HEX_DIGITS[value & 0xF];
			value >>>= 4;
		}
		return new String(digits);
	}

	private static String ipv6Compressed(String[] groups) {
		int bestStart = -1;
		int bestLength = 0;
		for (int start = 0; start < groups.length;) {
			if (!groups[start].equals("0000")) {
				start++;
				continue;
			}
			int end = start;
			while (end < groups.length && groups[end].equals("0000")) end++;
			if (end - start > bestLength) {
				bestStart = start;
				bestLength = end - start;
			}
			start = end;
		}
		if (bestLength < 2) return String.join(":", groups);
		String head = String.join(":", Arrays.copyOfRange(groups, 0, bestStart));
		String tail = String.join(":", Arrays.copyOfRange(groups, bestStart + bestLength, groups.length));
		return head + "::" + tail;
	}

	/** Fixed shapes plus generated ones; none of these can parse into any SAN of the four-entry leaves above. */
	private static List<String> malformedLiterals(Random random) {
		List<String> malformed = new ArrayList<>(
				List.of(
						"999.1.1.1", "256.0.0.1", "1.2.3", "1.2.3.4.5", "1..2.3", "1.2.3.", ".1.2.3", "-1.2.3.4",
						"1.2.3.4/24", "0x1.2.3.4", "::1::2", "1:::2", ":::", ":", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8:9",
						"1:2:3:4:5:6:7:8::", "abcd", "g::1", "[::1", "::1]", "[]", "1:2:3:4:5:6:7:8:"));
		while (malformed.size() < MALFORMED_SCHEDULES) {
			switch (random.nextInt(4)) {
				case 0 -> malformed.add(random.nextInt(256) + "." + random.nextInt(256) + "." + random.nextInt(256));
				case 1 -> malformed.add(
						random.nextInt(256) + "." + random.nextInt(256) + "." + random.nextInt(256) + "."
								+ random.nextInt(256) + "." + random.nextInt(256));
				case 2 -> malformed.add(
						Integer.toHexString(0x10000 + random.nextInt(0xF0000)) + "::"
								+ Integer.toHexString(random.nextInt(0x10000)));
				default -> malformed.add(
						(random.nextInt(256) + 256) + "." + random.nextInt(256) + "." + random.nextInt(256) + "."
								+ random.nextInt(256));
			}
		}
		return malformed;
	}

	// ---- Property 2: resolution is a deterministic function of the declared catalogue ----

	@Test
	void groupSelectionResolutionIsIdempotentAndDeclarationOrderIndependent() {
		int resolved = 0;
		int rejected = 0;
		int compared = 0;
		for (int schedule = 0; schedule < GROUP_SCHEDULES; schedule++) {
			long seed = GROUP_SEED + schedule;
			Random random = new Random(seed);
			try {
				GroupManifest manifest = randomManifest(random);
				ClientPlatform platform = platform(random);
				SelectionIntent intent = randomIntent(random, manifest);

				ResolvedSelection first;
				try {
					first = GroupSelectionResolver.resolve(manifest, intent, platform);
				} catch (SelectionResolutionException failure) {
					rejected++;
					// A rejection's error text lists members in declaration order, so only idempotence is compared for it.
					assertIdempotentFailure(manifest, platform, failure);
					continue;
				}
				resolved++;

				ResolvedSelection repeated = GroupSelectionResolver.resolve(manifest, first.intent(), platform);
				assertSameSelection(first, repeated, manifest.groups().keySet());

				Set<String> stale = new TreeSet<>(intent.enabled());
				stale.removeAll(manifest.groups().keySet());
				assertEquals(
						stale, first.staleGroups(),
						"stale asks are exactly the enabled ids the catalogue does not name");

				// An EXACTLY_ONE category with no RECOMMENDED member picks the first declared member, so order may decide that one pick.
				if (usesDeclarationFallback(first, manifest.groups().keySet())) continue;

				ResolvedSelection shuffled = GroupSelectionResolver
						.resolve(shuffle(manifest, random), intent, platform);
				assertSameSelection(first, shuffled, manifest.groups().keySet());
				compared++;
			} catch (RuntimeException | AssertionError failure) {
				throw new AssertionError("group selection schedule " + schedule + " failed with seed " + seed, failure);
			}
		}
		// Receipt for seed 20261208: 231 resolved, 69 rejected, 218 order comparisons. The floors only catch a vacuous run.
		assertTrue(resolved >= 200, "only " + resolved + " schedules resolved");
		assertTrue(rejected >= 50, "only " + rejected + " schedules were rejected");
		assertTrue(compared >= 180, "only " + compared + " schedules compared declaration orders");
	}

	private static final GroupSelectionMode[] MODES = GroupSelectionMode.values();
	private static final CategoryPickMode[] PICKS = CategoryPickMode.values();

	private static GroupManifest randomManifest(Random random) {
		int size = 3 + random.nextInt(6);
		String[] ids = new String[size];
		GroupSelectionMode[] modes = new GroupSelectionMode[size];
		for (int index = 0; index < size; index++) {
			ids[index] = "g" + index;
			modes[index] = MODES[random.nextInt(MODES.length)];
		}

		Map<String, GroupManifest.Category> categories = new LinkedHashMap<>();
		List<String> categoryIds = new ArrayList<>();
		for (int index = 0; index < random.nextInt(3); index++) {
			String id = "c" + index;
			categoryIds.add(id);
			categories
					.put(id, new GroupManifest.Category("Category " + index, "", PICKS[random.nextInt(PICKS.length)]));
		}

		Set<String> exclusiveRecommended = new LinkedHashSet<>();
		String[] assigned = new String[size];
		for (int index = 0; index < size; index++) {
			assigned[index] = "";
			if (categoryIds.isEmpty() || random.nextInt(3) != 0) continue;
			String categoryId = categoryIds.get(random.nextInt(categoryIds.size()));
			CategoryPickMode pick = categories.get(categoryId).pick();
			if (!pick.isExclusive()) {
				assigned[index] = categoryId;
				continue;
			}
			if (modes[index] == GroupSelectionMode.REQUIRED) continue;
			if (modes[index] == GroupSelectionMode.RECOMMENDED && pick == CategoryPickMode.EXACTLY_ONE
					&& !exclusiveRecommended.add(categoryId)) {
				continue;
			}
			assigned[index] = categoryId;
		}

		List<Set<String>> conflicts = new ArrayList<>();
		for (int index = 0; index < size; index++) conflicts.add(new TreeSet<>());
		for (int later = 1; later < size; later++) {
			for (int earlier = 0; earlier < later; earlier++) {
				if (random.nextInt(16) == 0) conflicts.get(later).add(ids[earlier]);
			}
		}

		Map<String, GroupManifest.Group> groups = new LinkedHashMap<>();
		for (int index = 0; index < size; index++) {
			Set<String> requires = new TreeSet<>();
			if (index > 0 && random.nextInt(3) == 0) requires.add(ids[random.nextInt(index)]);
			if (index > 1 && random.nextInt(6) == 0) requires.add(ids[random.nextInt(index)]);
			Set<ClientPlatform> platforms = Set.of();
			if (random.nextInt(8) == 0) {
				ClientPlatform restricted = platform(random);
				if (restricted != null) platforms = Set.of(restricted);
			}
			groups.put(
					ids[index],
					new GroupManifest.Group(
							"Group " + index, "", assigned[index], modes[index], requires, platforms, new TreeMap<>(),
							conflicts.get(index)));
		}
		return new GroupManifest("prop123", "", "", "", "", "", categories, groups);
	}

	private static final ClientPlatform[] PLATFORM_POOL = {null, ClientPlatform.LINUX, ClientPlatform.WINDOWS,
			ClientPlatform.MACOS, ClientPlatform.parse("android")};

	private static ClientPlatform platform(Random random) {
		return PLATFORM_POOL[random.nextInt(PLATFORM_POOL.length)];
	}

	private static SelectionIntent randomIntent(Random random, GroupManifest manifest) {
		Set<String> enabled = new TreeSet<>();
		Set<String> disabled = new TreeSet<>();
		for (String id : manifest.groups().keySet()) {
			switch (random.nextInt(6)) {
				case 0 -> enabled.add(id);
				case 1 -> disabled.add(id);
				default -> {
				}
			}
		}
		if (random.nextInt(6) == 0) enabled.add("stale" + random.nextInt(4));
		return new SelectionIntent(enabled, disabled, platform(random));
	}

	private static GroupManifest shuffle(GroupManifest manifest, Random random) {
		List<Map.Entry<String, GroupManifest.Category>> categories = new ArrayList<>(manifest.categories().entrySet());
		Collections.shuffle(categories, random);
		List<Map.Entry<String, GroupManifest.Group>> groups = new ArrayList<>(manifest.groups().entrySet());
		Collections.shuffle(groups, random);
		Map<String, GroupManifest.Category> shuffledCategories = new LinkedHashMap<>();
		for (Map.Entry<String, GroupManifest.Category> entry : categories) {
			shuffledCategories.put(entry.getKey(), entry.getValue());
		}
		Map<String, GroupManifest.Group> shuffledGroups = new LinkedHashMap<>();
		for (Map.Entry<String, GroupManifest.Group> entry : groups) {
			shuffledGroups.put(entry.getKey(), entry.getValue());
		}
		return new GroupManifest(
				manifest.modpackId(), manifest.modpackName(), manifest.automodpackVersion(), manifest.loader(),
				manifest.loaderVersion(), manifest.mcVersion(), shuffledCategories, shuffledGroups);
	}

	private static boolean usesDeclarationFallback(ResolvedSelection selection, Set<String> groupIds) {
		for (String groupId : groupIds) {
			GroupSelection.Explanation explanation = selection.explanation(groupId);
			if (explanation != null && explanation.reasons().contains(GroupSelection.Reason.CATEGORY_DEFAULT)) {
				return true;
			}
		}
		return false;
	}

	private static void assertIdempotentFailure(
			GroupManifest manifest,
			ClientPlatform platform,
			SelectionResolutionException first) {
		ResolvedSelection partial = assertInstanceOf(
				ResolvedSelection.class, first.selection(), "a rejection still renders its partial resolution");
		SelectionResolutionException repeated = assertThrows(
				SelectionResolutionException.class,
				() -> GroupSelectionResolver.resolve(manifest, partial.intent(), platform));
		assertEquals(
				new TreeSet<>(first.errors()), new TreeSet<>(repeated.errors()),
				"the same input must reject with the same reasons");
		assertSameSelection(
				partial, assertInstanceOf(ResolvedSelection.class, repeated.selection()), manifest.groups().keySet());
	}

	private static void assertSameSelection(
			ResolvedSelection expected,
			ResolvedSelection actual,
			Set<String> groupIds) {
		assertEquals(expected.intent(), actual.intent());
		assertEquals(expected.selectedGroups(), actual.selectedGroups());
		assertEquals(expected.staleGroups(), actual.staleGroups());
		assertEquals(expected.requiredGroups(), actual.requiredGroups());
		assertEquals(expected.dependencyGroups(), actual.dependencyGroups());
		assertEquals(expected.unavailableGroups(), actual.unavailableGroups());
		assertEquals(expected.requestedUnavailableGroups(), actual.requestedUnavailableGroups());
		for (String groupId : groupIds) {
			assertEquals(expected.explanation(groupId), actual.explanation(groupId), groupId);
		}
	}

	// ---- Property 3: every answer to the optional-pack offer settles ----

	private enum OfferSchedule {
		ACCEPT_AND_SYNCED(true),
		ACCEPT_AND_FETCH(true),
		ACCEPT_AND_SYNC_THROWS(true),
		DECLINED(true),
		CANCELLED(true),
		NO_SCREEN(false);

		final boolean hasScreen;

		OfferSchedule(boolean hasScreen) {
			this.hasScreen = hasScreen;
		}
	}

	@Test
	void joinReconcileAnswersEveryOfferScheduleWithinOneSecond() throws Exception {
		Environment previousEnvironment = TestEnvironment.swap("fabric", "1.20.1", "test", "0.16.0");
		try {
			if (LoaderServices.modpackLoaderOrNull() == null) {
				LoaderServices.installModpackLoader(TestEnvironment.noopLoader());
			}
			ModpackLoaderService loader = LoaderServices.modpackLoaderOrNull();
			assertNotNull(loader, "a join needs a loader even when it loads nothing");
			ClientStorage storage = TestDataRoot
					.openWithMods(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
			int closedPort;
			try (ServerSocket closed = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
				closedPort = closed.getLocalPort();
			}
			int runs = 0;
			for (int round = 0; round < JOIN_ROUNDS; round++) {
				for (OfferSchedule schedule : OfferSchedule.values()) {
					try {
						runOfferSchedule(storage, loader, closedPort, schedule, round);
					} catch (RuntimeException | AssertionError failure) {
						throw new AssertionError(
								"join offer schedule " + schedule + " round " + round + " failed with seed "
										+ JOIN_SEED,
								failure);
					}
					runs++;
				}
			}
			assertEquals(OfferSchedule.values().length * JOIN_ROUNDS, runs);
		} finally {
			TestEnvironment.restore(previousEnvironment);
		}
	}

	private static void runOfferSchedule(
			ClientStorage storage,
			ModpackLoaderService loader,
			int closedPort,
			OfferSchedule schedule,
			int round) throws Exception {
		RecordingPrompts prompts = new RecordingPrompts(schedule.hasScreen);
		JoinSession session = new JoinSession(storage, loader, prompts);
		RuntimeException versionSyncFailure = new RuntimeException("version sync exploded in round " + round);
		Supplier<Boolean> throwingSync = () -> { throw versionSyncFailure; };
		Supplier<Boolean> versionSync = switch (schedule) {
			case ACCEPT_AND_SYNCED -> () -> true;
			case ACCEPT_AND_FETCH -> () -> false;
			case ACCEPT_AND_SYNC_THROWS -> throwingSync;
			default -> null;
		};

		long started = System.nanoTime();
		CompletableFuture<JoinOutcome> answered = session
				.reconcile(connection(closedPort), secret(), false, versionSync);

		if (schedule.hasScreen) {
			assertEquals(1, prompts.offers, "the optional pack asks exactly one offer");
			switch (schedule) {
				case ACCEPT_AND_SYNCED, ACCEPT_AND_FETCH, ACCEPT_AND_SYNC_THROWS -> prompts.offerSync.run();
				case DECLINED -> prompts.offerJoinWithout.run();
				case CANCELLED -> prompts.offerCancel.run();
				case NO_SCREEN -> fail("a screenful schedule must offer");
			}
		} else {
			assertEquals(0, prompts.offers, "no screen means the pack is treated as required");
		}

		JoinOutcome outcome;
		try {
			outcome = answered.get(1, TimeUnit.SECONDS);
		} catch (ExecutionException failure) {
			assertTrue(
					schedule == OfferSchedule.ACCEPT_AND_SYNC_THROWS,
					"only the throwing version sync may answer exceptionally");
			assertSame(versionSyncFailure, failure.getCause(), "the version sync failure must surface unwrapped");
			outcome = null;
		} catch (TimeoutException hang) {
			throw new AssertionError(
					"join offer schedule " + schedule + " round " + round + " hung past one second", hang);
		}
		long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
		assertTrue(
				elapsedMillis < 1_000,
				"join offer schedule " + schedule + " round " + round + " took " + elapsedMillis + " ms");

		JoinOutcome expected = switch (schedule) {
			case ACCEPT_AND_SYNCED -> JoinOutcome.UPDATE_REQUIRED;
			case ACCEPT_AND_FETCH, NO_SCREEN -> JoinOutcome.HOST_ERROR;
			case DECLINED -> JoinOutcome.CONTINUE;
			case CANCELLED -> JoinOutcome.JOIN_CANCELLED;
			case ACCEPT_AND_SYNC_THROWS -> null;
		};
		if (expected != null) assertEquals(expected, outcome, "join offer schedule " + schedule);

		int expectedFailures = switch (schedule) {
			case ACCEPT_AND_FETCH, NO_SCREEN -> 1;
			default -> 0;
		};
		assertEquals(expectedFailures, prompts.failures, "failure screens for schedule " + schedule);
		if (schedule == OfferSchedule.CANCELLED) {
			// The cancel answers the future before it returns to multiplayer, so the latch is the ordering edge, not a sleep.
			assertTrue(prompts.multiplayerLatch.await(1, TimeUnit.SECONDS), "cancel returns to the multiplayer hub");
			assertEquals(1, prompts.multiplayers);
			assertEquals(1, prompts.disconnects);
		} else {
			boolean disconnectedForWork = schedule == OfferSchedule.ACCEPT_AND_FETCH
					|| schedule == OfferSchedule.NO_SCREEN;
			// The failure path answers before it disconnects so the answer flushes first, so the latch is the ordering edge.
			if (disconnectedForWork) {
				assertTrue(
						prompts.disconnectLatch.await(1, TimeUnit.SECONDS), "the failure disconnects for " + schedule);
			}
			assertEquals(disconnectedForWork ? 1 : 0, prompts.disconnects, "disconnects for schedule " + schedule);
			assertEquals(0, prompts.multiplayers, "no other schedule returns to multiplayer");
		}

		if (prompts.offerSync != null) prompts.offerSync.run();
		if (prompts.offerJoinWithout != null) prompts.offerJoinWithout.run();
		if (prompts.offerCancel != null) prompts.offerCancel.run();
		if (outcome != null) {
			assertEquals(
					outcome, answered.get(1, TimeUnit.SECONDS), "a late answer never replaces the settled outcome");
		}
	}

	private static ConnectionJsons.ConnectionInfo connection(int closedPort) {
		return new ConnectionJsons.ConnectionInfo(
				InetSocketAddress.createUnresolved("origin.example", 25565),
				new InetSocketAddress(InetAddress.getLoopbackAddress(), closedPort), ModpackConnectionMode.MAGIC, null);
	}

	private static Secrets.Secret secret() {
		return new Secrets.Secret("join-property-secret", 1_700_000_000L);
	}

	private static final class RecordingPrompts implements JoinPrompts {
		private final boolean hasScreen;
		int offers;
		int failures;
		int disconnects;
		int multiplayers;
		final CountDownLatch multiplayerLatch = new CountDownLatch(1);
		final CountDownLatch disconnectLatch = new CountDownLatch(1);
		Runnable offerSync;
		Runnable offerJoinWithout;
		Runnable offerCancel;

		private RecordingPrompts(boolean hasScreen) {
			this.hasScreen = hasScreen;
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
		public void repairSelection(
				GenerationJsons.HeadDocumentFields fields,
				SelectionIntent savedSelection,
				Consumer<SelectionIntent> selectionAction,
				Runnable cancelAction) {
			fail("a no-pack offer never opens the repair screen");
		}

		@Override
		public void failure(FailureRequest request) {
			failures++;
		}

		@Override
		public void multiplayer() {
			multiplayers++;
			multiplayerLatch.countDown();
		}

		@Override
		public void disconnect() {
			disconnects++;
			disconnectLatch.countDown();
		}
	}
}
