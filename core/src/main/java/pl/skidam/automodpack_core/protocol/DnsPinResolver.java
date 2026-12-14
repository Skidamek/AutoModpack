package pl.skidam.automodpack_core.protocol;

import static pl.skidam.automodpack_core.protocol.NetUtils.normalizeFingerprint;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.net.AddressHelpers;

public final class DnsPinResolver {
	private static final Logger LOGGER = LogManager.getLogger(DnsPinResolver.class);

	public static final String RECORD_PREFIX = "_automodpack.";
	public static final String RECORD_VERSION = "amp1";
	/** The signing record: {@code v=amp2;fp=<Server fingerprint>}, beside {@code amp1} in the same TXT RRset. */
	public static final String SIGNING_RECORD_VERSION = "amp2";

	private static final List<String> DOH_RESOLVERS = List.of(
			"https://cloudflare-dns.com/dns-query", "https://dns.quad9.net/dns-query", "https://dns.google/dns-query",
			"https://freedns.controld.com/p0");
	/**
	 * Minimum agreeing independent resolvers for an unsigned (AD=0) answer: matches multi-perspective CA validation
	 * (3+ independent operators) while still tolerating any one country-wide withdrawal (e.g. Quad9 in France or
	 * Cloudflare in Belgium).
	 */
	private static final int UNSIGNED_QUORUM = 3;
	private static final Duration MAX_PIN_CACHE_TIME = Duration.ofMinutes(5);
	private static final Duration MAX_ABSENCE_CACHE_TIME = Duration.ofSeconds(30);
	private static final int MAX_CACHE_ENTRIES = 128;
	private static final Resolver RESOLVER = new Resolver(
			DOH_RESOLVERS, DnsPinResolver::queryResolverAsync, System::currentTimeMillis);
	private static volatile Resolver activeResolver = RESOLVER;
	private static final Base64.Encoder DOH_QUERY_ENCODING = Base64.getUrlEncoder().withoutPadding();
	private static final int TYPE_SOA = 6, TYPE_TXT = 16, TYPE_OPT = 41;
	private static final int CLASS_IN = 1;
	private static final int EDNS_PAYLOAD_SIZE = 1232;
	private static final int DNSSEC_OK_FLAG = 0x00008000;
	private static final int FLAGS_RESPONSE = 0x8000, FLAGS_TRUNCATED = 0x0200, FLAGS_AUTHENTICATED_DATA = 0x0020;
	private static final int OPCODE_SHIFT = 11, OPCODE_QUERY = 0;
	private static final int RCODE_MASK = 0xF, RCODE_NXDOMAIN = 3;
	private static final int MAX_LABEL_LENGTH = 63;

	private DnsPinResolver() {}

	public sealed interface LookupResult permits Authoritative, NoPolicy, Misconfigured {}

	/** A DNS statement: the {@code amp1} certificate fingerprint and the {@code amp2} Server fingerprint, either one possibly absent, and whether DNSSEC authenticated it. */
	public record Authoritative(String fingerprint, String signingFingerprint, boolean dnssec)
			implements LookupResult {}

	public record NoPolicy(NoPolicyReason reason) implements LookupResult {}

	public record Misconfigured(String reason, boolean dnssec) implements LookupResult {}

	public enum NoPolicyReason {
		IP_LITERAL, ABSENT, UNAVAILABLE
	}

	public record Attempt(LookupResult result, long ttlSeconds) {}

	private record ResolverTxt(String value, long ttlSeconds) {}

	private record CacheEntry(LookupResult result, long expiresAtMillis) {}

	@FunctionalInterface
	public interface ResolverQuery {
		CompletableFuture<Attempt> query(String resolver, String name);
	}

	public static CompletableFuture<LookupResult> resolvePinAsync(String minecraftHost) {
		return activeResolver.resolvePinAsync(minecraftHost);
	}

	/** Replaces the active resolver for the scope of one test; always restore in a try-with-resources block. */
	static AutoCloseable withResolverForTesting(Resolver resolver) {
		Resolver previous = activeResolver;
		activeResolver = Objects.requireNonNull(resolver);
		return () -> activeResolver = previous;
	}

	public static final class Resolver {
		private final List<String> resolvers;
		private final ResolverQuery query;
		private final LongSupplier currentTimeMillis;
		private final Map<String, CacheEntry> cache = new LinkedHashMap<>(16, 0.75f, true);
		private final ConcurrentHashMap<String, CompletableFuture<LookupResult>> inFlight = new ConcurrentHashMap<>();

		public Resolver(List<String> resolvers, ResolverQuery query, LongSupplier currentTimeMillis) {
			this.resolvers = List.copyOf(resolvers);
			this.query = query;
			this.currentTimeMillis = currentTimeMillis;
		}

		public CompletableFuture<LookupResult> resolvePinAsync(String minecraftHost) {
			Optional<String> normalizedHost = AddressHelpers.normalizeDnsHost(minecraftHost);
			if (normalizedHost.isEmpty()) {
				return CompletableFuture.completedFuture(new NoPolicy(NoPolicyReason.IP_LITERAL));
			}

			String host = normalizedHost.get();
			LookupResult cached = getCached(host);
			if (cached != null) return CompletableFuture.completedFuture(cached);

			// One placeholder per host: concurrent cold lookups join the single DoH fan-out instead of each starting
			// its own. The mapping function only allocates, so a resolver answering synchronously cannot re-enter the map.
			CompletableFuture<LookupResult> owner = new CompletableFuture<>();
			CompletableFuture<LookupResult> shared = inFlight.computeIfAbsent(host, ignored -> owner);
			if (shared != owner) return shared;

			// Registered before the query runs, so a synchronously completed query cannot leave the entry behind.
			owner.whenComplete((result, error) -> inFlight.remove(host, owner));
			queryResolvers(host).whenComplete((result, error) -> {
				if (error != null) owner.completeExceptionally(error);
				else owner.complete(result);
			});
			return owner;
		}

		private CompletableFuture<LookupResult> queryResolvers(String host) {
			String name = RECORD_PREFIX + host;
			List<CompletableFuture<Attempt>> futures = resolvers.stream().map(resolver -> {
				try {
					return query.query(resolver, name).exceptionally(error -> unavailable());
				} catch (Exception e) {
					return CompletableFuture.completedFuture(unavailable());
				}
			}).toList();

			return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).thenApply(ignored -> {
				Attempt combined = combineResolverResults(host, futures.stream().map(CompletableFuture::join).toList());
				cache(host, combined);
				return combined.result();
			});
		}

		private LookupResult getCached(String host) {
			synchronized (cache) {
				CacheEntry entry = cache.get(host);
				if (entry == null) return null;
				if (entry.expiresAtMillis() <= currentTimeMillis.getAsLong()) {
					cache.remove(host);
					return null;
				}
				return entry.result();
			}
		}

		private void cache(String host, Attempt combined) {
			long maxMillis;
			if (combined.result() instanceof Authoritative) {
				maxMillis = MAX_PIN_CACHE_TIME.toMillis();
			} else if (combined.result() instanceof NoPolicy noPolicy && noPolicy.reason() == NoPolicyReason.ABSENT) {
				maxMillis = MAX_ABSENCE_CACHE_TIME.toMillis();
			} else {
				maxMillis = 0;
			}
			if (maxMillis == 0 || combined.ttlSeconds() <= 0) return;

			long ttlMillis = Math.min(combined.ttlSeconds(), maxMillis / 1000) * 1000;
			long expiresAt = currentTimeMillis.getAsLong() + ttlMillis;
			synchronized (cache) {
				cache.put(host, new CacheEntry(combined.result(), expiresAt));
				while (cache.size() > MAX_CACHE_ENTRIES) {
					String eldest = cache.keySet().iterator().next();
					cache.remove(eldest);
				}
			}
		}
	}

	public static Attempt combineResolverResults(String host, List<Attempt> results) {
		// Unreachable resolvers are left out because one provider can withdraw from a whole country (Quad9 in France,
		// Cloudflare in Belgium). A DNSSEC-authenticated answer stands on its own, and DNSSEC contradictions or
		// malformed records fail closed. Unsigned answers require UNSIGNED_QUORUM agreeing resolvers with zero
		// disagreements; a lone dissenting or malformed unsigned resolver falls back to unavailable rather than vetoing
		// first joins.
		Authoritative pin = null;
		int pinCount = 0;
		boolean anyDnssecPin = false;
		boolean disagreement = false;
		boolean anyAbsent = false;
		Misconfigured firstUnsignedMisconfigured = null;
		int unsignedMisconfiguredCount = 0;
		List<Attempt> answers = new ArrayList<>(results.size());
		for (Attempt attempt : results) {
			LookupResult result = attempt.result();
			if (result instanceof Misconfigured misconfigured) {
				if (misconfigured.dnssec()) {
					LOGGER.error("DNSSEC AutoModpack fingerprint for {} is invalid: {}", host, misconfigured.reason());
					return new Attempt(misconfigured, 0);
				}
				if (firstUnsignedMisconfigured == null) firstUnsignedMisconfigured = misconfigured;
				unsignedMisconfiguredCount++;
			} else if (result instanceof Authoritative authoritative) {
				if (pin == null) {
					pin = authoritative;
				} else
					if (!Objects.equals(pin.fingerprint(), authoritative.fingerprint())
							|| !Objects.equals(pin.signingFingerprint(), authoritative.signingFingerprint())) {
								disagreement = true;
							}
				pinCount++;
				if (authoritative.dnssec()) anyDnssecPin = true;
				answers.add(attempt);
			} else if (result instanceof NoPolicy noPolicy) {
				if (noPolicy.reason() == NoPolicyReason.ABSENT) {
					anyAbsent = true;
					answers.add(attempt);
				}
			} else {
				// No lookup result is a policy statement here: a future variant fails closed instead of reading as absent.
				return unavailable();
			}
		}

		if (disagreement) {
			if (anyDnssecPin) {
				LOGGER.error("DNSSEC resolvers disagree on the AutoModpack fingerprint for {}", host);
				return new Attempt(new Misconfigured("resolvers disagree on the fingerprint", true), 0);
			}
			LOGGER.warn("Unsigned DNS resolvers disagree on the AutoModpack fingerprint for {}", host);
			return unavailable();
		}
		if (unsignedMisconfiguredCount > 0) {
			if (unsignedMisconfiguredCount >= 2 && pinCount == 0) {
				LOGGER.error(
						"DNS AutoModpack fingerprint for {} is invalid: {}", host, firstUnsignedMisconfigured.reason());
				return new Attempt(firstUnsignedMisconfigured, 0);
			}
			LOGGER.warn(
					"Ignoring lone malformed unsigned DNS fingerprint for {}: {}", host,
					firstUnsignedMisconfigured.reason());
			return unavailable();
		}

		// A pin beside an absence is a record mid-propagation: neither side gets to decide.
		if (pinCount > 0 && anyAbsent) return unavailable();
		if (pinCount > 0) {
			if (anyDnssecPin) {
				return new Attempt(
						new Authoritative(pin.fingerprint(), pin.signingFingerprint(), true), minimumTtl(answers));
			}
			if (pinCount >= UNSIGNED_QUORUM) {
				return new Attempt(
						new Authoritative(pin.fingerprint(), pin.signingFingerprint(), false), minimumTtl(answers));
			}
			return unavailable();
		}
		if (anyAbsent) return new Attempt(new NoPolicy(NoPolicyReason.ABSENT), minimumTtl(answers));
		return unavailable();
	}

	private static long minimumTtl(List<Attempt> answers) {
		long minimum = Long.MAX_VALUE;
		for (Attempt attempt : answers) {
			if (attempt.ttlSeconds() <= 0) return 0;
			minimum = Math.min(minimum, attempt.ttlSeconds());
		}
		return minimum == Long.MAX_VALUE ? 0 : minimum;
	}

	private static Attempt unavailable() {
		return new Attempt(new NoPolicy(NoPolicyReason.UNAVAILABLE), 0);
	}

	private static CompletableFuture<Attempt> queryResolverAsync(String resolver, String name) {
		return CompletableFuture.supplyAsync(() -> {
			try {
				String url = resolver + "?dns=" + DOH_QUERY_ENCODING.encodeToString(buildTxtQuery(name));
				HttpClientPool.Response response = HttpClientPool
						.request(url, Map.of("Accept", "application/dns-message"), null, false);
				if (response.statusCode() < 200 || response.statusCode() >= 300) {
					LOGGER.warn(
							"DNS fingerprint resolver {} returned HTTP {} for {}", resolver, response.statusCode(),
							name);
					return unavailable();
				}
				return parseDnsResponse(response.body());
			} catch (Exception e) {
				LOGGER.debug("DNS fingerprint lookup for {} via {} failed", name, resolver, e);
				return unavailable();
			}
		}, DownloadClient.NET_EXECUTOR);
	}

	/**
	 * Builds a TXT query with an EDNS0 OPT record and the DNSSEC OK bit: Cloudflare, Quad9, Google and Control D only
	 * set AD on wire answers when the query asks for DNSSEC (measured on all four).
	 */
	private static byte[] buildTxtQuery(String name) {
		ByteBuffer query = ByteBuffer.allocate(32 + name.length());
		query.putShort((short) 0)
				.putShort((short) 0x0100)
				.putShort((short) 1)
				.putShort((short) 0)
				.putShort((short) 0)
				.putShort((short) 1);
		for (String label : name.split("\\.")) {
			byte[] bytes = label.getBytes(StandardCharsets.US_ASCII);
			if (label.isEmpty() || bytes.length > MAX_LABEL_LENGTH) {
				throw new IllegalArgumentException("invalid dns label: " + label);
			}
			query.put((byte) bytes.length).put(bytes);
		}
		query.put((byte) 0).putShort((short) TYPE_TXT).putShort((short) CLASS_IN).put((byte) 0);
		query.putShort((short) TYPE_OPT).putShort((short) EDNS_PAYLOAD_SIZE).putInt(DNSSEC_OK_FLAG).putShort((short) 0);
		return Arrays.copyOf(query.array(), query.position());
	}

	/**
	 * Parses a DoH wire answer from Cloudflare, Quad9, Google or Control D: an answer carries the AD bit as its DNSSEC
	 * verdict (AD=0 is parsed as unsigned rather than rejected), NXDOMAIN carries the SOA's negative TTL, errors and
	 * malformed messages are unavailable.
	 */
	public static Attempt parseDnsResponse(byte[] message) {
		try {
			Reader reader = new Reader(message);
			reader.readUnsignedShort(); // id
			int flags = reader.readUnsignedShort();
			int questionCount = reader.readUnsignedShort();
			int answerCount = reader.readUnsignedShort();
			int authorityCount = reader.readUnsignedShort();
			reader.readUnsignedShort(); // additional count, resolvers echo the OPT record there

			if ((flags & FLAGS_RESPONSE) == 0 || (flags & FLAGS_TRUNCATED) != 0
					|| (flags >>> OPCODE_SHIFT & 0xF) != OPCODE_QUERY) {
				return unavailable();
			}
			boolean authenticated = (flags & FLAGS_AUTHENTICATED_DATA) != 0;

			for (int i = 0; i < questionCount; i++) {
				reader.skipName();
				reader.skip(4); // question type + class
			}

			List<ResolverTxt> txtRecords = new ArrayList<>();
			for (int i = 0; i < answerCount; i++) {
				reader.skipName();
				int type = reader.readUnsignedShort();
				reader.readUnsignedShort(); // class
				long ttl = reader.readUnsignedInt();
				int length = reader.readUnsignedShort();
				if (type == TYPE_TXT) txtRecords.add(new ResolverTxt(reader.readTxtStrings(length), ttl));
				else reader.skip(length);
			}
			long negativeTtl = readNegativeTtl(reader, authorityCount);

			int rcode = flags & RCODE_MASK;
			if (rcode == RCODE_NXDOMAIN) return new Attempt(new NoPolicy(NoPolicyReason.ABSENT), negativeTtl);
			if (rcode != 0) return unavailable();

			Attempt result = parseTxtRecordsWithTtl(txtRecords, authenticated);
			if (result.result() instanceof NoPolicy noPolicy && noPolicy.reason() == NoPolicyReason.ABSENT) {
				return new Attempt(noPolicy, negativeTtl);
			}
			return result;
		} catch (Exception e) {
			LOGGER.debug("Failed to parse DNS fingerprint response", e);
			return unavailable();
		}
	}

	private static long readNegativeTtl(Reader reader, int count) {
		long minimum = Long.MAX_VALUE;
		for (int i = 0; i < count; i++) {
			reader.skipName();
			int type = reader.readUnsignedShort();
			reader.readUnsignedShort(); // class
			long recordTtl = reader.readUnsignedInt();
			int length = reader.readUnsignedShort();
			if (type != TYPE_SOA) {
				reader.skip(length);
				continue;
			}
			int end = reader.offset + length;
			reader.skipName(); // primary nameserver
			reader.skipName(); // hostmaster mailbox
			reader.skip(16); // serial, refresh, retry, expire
			long soaMinimum = reader.readUnsignedInt();
			if (reader.offset != end) throw new IllegalArgumentException("soa record length mismatch");
			long ttl;
			if (recordTtl == 0) {
				ttl = soaMinimum;
			} else if (soaMinimum == 0) {
				ttl = recordTtl;
			} else {
				ttl = Math.min(recordTtl, soaMinimum);
			}
			if (ttl > 0) minimum = Math.min(minimum, ttl);
		}
		return minimum == Long.MAX_VALUE ? 0 : minimum;
	}

	public static Attempt parseTxtRecords(List<String> txtRecords, boolean authenticated) {
		return parseTxtRecordsWithTtl(
				txtRecords.stream().map(value -> new ResolverTxt(value, 0)).toList(), authenticated);
	}

	private static Attempt parseTxtRecordsWithTtl(List<ResolverTxt> txtRecords, boolean authenticated) {
		String fingerprint = null;
		String signingFingerprint = null;
		long ttl = Long.MAX_VALUE;
		for (ResolverTxt record : txtRecords) {
			String txt = record.value();
			boolean certificate = isRecord(txt, RECORD_VERSION);
			if (!certificate && !isRecord(txt, SIGNING_RECORD_VERSION)) continue;
			String version = certificate ? RECORD_VERSION : SIGNING_RECORD_VERSION;
			if (certificate ? fingerprint != null : signingFingerprint != null) {
				return new Attempt(
						new Misconfigured("multiple " + version + " records are not allowed", authenticated), 0);
			}

			try {
				String pin = parseRecord(txt, version);
				if (certificate) fingerprint = pin;
				else signingFingerprint = pin;
				ttl = Math.min(ttl, record.ttlSeconds());
			} catch (IllegalArgumentException e) {
				return new Attempt(new Misconfigured(e.getMessage(), authenticated), 0);
			}
		}

		return fingerprint == null && signingFingerprint == null ? new Attempt(new NoPolicy(NoPolicyReason.ABSENT), 0)
				: new Attempt(new Authoritative(fingerprint, signingFingerprint, authenticated), ttl);
	}

	public static String parsePin(String txt) {
		return parseRecord(txt, RECORD_VERSION);
	}

	public static String parseSigningPin(String txt) {
		return parseRecord(txt, SIGNING_RECORD_VERSION);
	}

	private static String parseRecord(String txt, String version) {
		if (txt == null) throw new IllegalArgumentException("empty " + version + " record");

		Map<String, String> fields = new HashMap<>(2);
		for (String rawPart : txt.split(";", -1)) {
			String part = rawPart.trim();
			int separator = part.indexOf('=');
			if (separator <= 0) throw new IllegalArgumentException("invalid " + version + " field: " + part);
			String key = part.substring(0, separator).trim().toLowerCase(Locale.ROOT);
			String value = part.substring(separator + 1).trim();
			if (!key.equals("v") && !key.equals("fp")) {
				throw new IllegalArgumentException("unknown " + version + " field: " + key);
			}
			if (fields.putIfAbsent(key, value) != null) {
				throw new IllegalArgumentException("duplicate " + version + " field: " + key);
			}
		}

		if (!version.equals(fields.get("v"))) throw new IllegalArgumentException("unsupported " + version + " version");
		String fingerprint = fields.get("fp");
		if (fingerprint == null) throw new IllegalArgumentException(version + " fingerprint is missing");
		return normalizeFingerprint(fingerprint);
	}

	/** The {@code amp1} certificate record, the only one AutoModpack rc.8 and older read. */
	public static String formatRecord(String minecraftHost, String fingerprint) {
		return formatRecord(minecraftHost, RECORD_VERSION, fingerprint);
	}

	/** The {@code amp2} Server fingerprint record. */
	public static String formatSigningRecord(String minecraftHost, String signingFingerprint) {
		return formatRecord(minecraftHost, SIGNING_RECORD_VERSION, signingFingerprint);
	}

	private static String formatRecord(String minecraftHost, String version, String fingerprint) {
		String owner = AddressHelpers.normalizeDnsHost(minecraftHost)
				.orElseThrow(() -> new IllegalArgumentException("Minecraft address must be a DNS hostname"));
		return RECORD_PREFIX + owner + ". IN TXT \"v=" + version + ";fp=" + normalizeFingerprint(fingerprint) + "\"";
	}

	private static final class Reader {
		private final byte[] message;
		private int offset;

		Reader(byte[] message) {
			this.message = message;
		}

		int readUnsignedByte() {
			return (int) read(1);
		}

		int readUnsignedShort() {
			return (int) read(2);
		}

		long readUnsignedInt() {
			return read(4);
		}

		private long read(int count) {
			if (count < 1 || offset + count > message.length) {
				throw new IllegalArgumentException("dns message truncated");
			}
			long value = 0;
			for (int i = 0; i < count; i++) value = value << 8 | (message[offset++] & 0xFF);
			return value;
		}

		void skip(int count) {
			if (count < 0 || offset + count > message.length) {
				throw new IllegalArgumentException("dns message truncated");
			}
			offset += count;
		}

		void skipName() {
			int walk = offset;
			int resume = -1;
			int jumpsLeft = 128;
			while (true) {
				if (walk >= message.length) throw new IllegalArgumentException("dns message truncated");
				int length = message[walk++] & 0xFF;
				if (length == 0) break;
				if ((length & 0xC0) == 0xC0) {
					if (walk >= message.length) throw new IllegalArgumentException("dns message truncated");
					int pointer = (length & 0x3F) << 8 | (message[walk++] & 0xFF);
					if (pointer >= walk - 2) {
						throw new IllegalArgumentException("dns name pointer does not point backwards");
					}
					if (resume < 0) resume = walk;
					if (--jumpsLeft == 0) throw new IllegalArgumentException("too many dns name pointers");
					walk = pointer;
				} else if ((length & 0xC0) != 0) {
					throw new IllegalArgumentException("reserved dns label type");
				} else {
					walk += length;
				}
			}
			offset = resume < 0 ? walk : resume;
		}

		String readTxtStrings(int recordLength) {
			int end = offset + recordLength;
			if (end > message.length) throw new IllegalArgumentException("dns message truncated");
			StringBuilder value = new StringBuilder();
			while (offset < end) {
				int chunkLength = readUnsignedByte();
				if (offset + chunkLength > end) throw new IllegalArgumentException("txt chunk overruns record");
				value.append(new String(message, offset, chunkLength, StandardCharsets.UTF_8));
				offset += chunkLength;
			}
			return value.toString();
		}
	}

	private static boolean isRecord(String txt, String version) {
		if (txt == null) return false;
		for (String rawPart : txt.split(";", -1)) {
			String part = rawPart.trim();
			int separator = part.indexOf('=');
			if (separator > 0 && part.substring(0, separator).trim().equalsIgnoreCase("v")
					&& part.substring(separator + 1).trim().equalsIgnoreCase(version)) {
				return true;
			}
		}
		return false;
	}
}
