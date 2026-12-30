package pl.skidam.automodpack_core.protocol;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.Year;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.List;
import java.util.Locale;

/**
 * The one owner of semantic network timing budgets and their derivations. Protocol classes read these values
 * instead of defining local numbers; implementation polling slices may remain local with their own receipt.
 *
 * <p>Operation deadlines are monotonic and use {@link Deadline}. Cache freshness stays wall-clock in its owning
 * cache because it must survive restarts. The isolated {@code TrustBoundary} classloader is JDK-only and keeps its
 * own literals; it must not reference this class.
 */
public final class NetworkTimings {
	private NetworkTimings() {}

	/** Connect, MAGIC/TLS handshake, HTTP connect/head, holepunch negotiation envelope and Retry-After clamp. */
	public static final Duration NETWORK_TIMEOUT = Duration.ofSeconds(15);
	// The read deadline guards bulk transfers too: it catches a dead peer, never a slow pipe.
	public static final Duration TRANSFER_IDLE_TIMEOUT = Duration.ofSeconds(60);
	// The write-stall tripwire: at the 20-client share of a 5 Mbps uplink (~31 KB/s per client) a
	// STREAM_WRITE_BYTES write completes every ~17 s, 5x inside this window; a live link resets it on every
	// completed write, and a dead peer also surfaces through its own 60 s read deadline. This 20-client envelope
	// is load-bearing for TAKE_RATE_FLOOR_BYTES_PER_SECOND: changing it requires re-deriving that floor.
	public static final Duration TRANSFER_WRITE_STALL_TIMEOUT = Duration.ofSeconds(90);
	// The all-idle reap sits far past any keep-alive reuse window and 3.5x inside a draining stream's ~17 s write
	// cadence at ~31 KB/s per client; the same 20-client envelope bounds TAKE_RATE_FLOOR_BYTES_PER_SECOND. It shares
	// the 60 s read-idle envelope so client and server idle guards never drift apart.
	public static final int HTTP_IDLE_REAP_SECONDS = Math.toIntExact(TRANSFER_IDLE_TIMEOUT.toSeconds());
	// The trickle fuse floor, counted from a take's FIRST drained byte; queueing behind a lane's serially served
	// predecessors is the flow control working, and only an actively draining take can prove a trickle. The per-lane
	// congested share is 6.25 KiB/s = 5 mbit / 20 clients / 5 lanes, where a 4 MiB take needs ~655 s; the old 16 KiB/s
	// floor mass-failed that regime against its 256 s budget. 4 KiB/s gives a uniform 1.56x margin above the 90 s stall
	// floor and still holds ~30 clients (5 mbit / 30 clients / 5 lanes = ~4.2 KiB/s per lane). The trade: a 5 KiB/s
	// dripping host completes a 4 MiB take in ~819 s (~14 minutes), cancellable; dead peers still die at the 60 s
	// read deadline. This is a long-tail backstop against sub-floor drips, not a fast-fail.
	public static final int TAKE_RATE_FLOOR_BYTES_PER_SECOND = 4 * 1024;
	public static final int NETWORK_TIMEOUT_MILLIS = Math.toIntExact(NETWORK_TIMEOUT.toMillis());
	public static final int TRANSFER_IDLE_TIMEOUT_MILLIS = Math.toIntExact(TRANSFER_IDLE_TIMEOUT.toMillis());

	/**
	 * One direct-hostname lookup. glibc's default resolver timeout is 5 s with two attempts, so a single 5 s cap
	 * fails a lookup that would succeed after one lost UDP packet at 5 to 6 s. 10 s is the OS resolver envelope and
	 * still bounds abandoned lookups well inside the pre-trust open backstop.
	 */
	public static final Duration DIRECT_DNS_TIMEOUT = Duration.ofSeconds(10);

	/** Absolute TCP connect ceiling; the socket timeout is the operation deadline, not a per-read idle guard. */
	public static final Duration CONNECT_TIMEOUT = NETWORK_TIMEOUT;
	/** Absolute MAGIC + TLS handshake ceiling. */
	public static final Duration HANDSHAKE_TIMEOUT = NETWORK_TIMEOUT;
	/** Holepunch connect and negotiation remain two 15 s phases; a bounded transport open may use both. */
	public static final Duration HOLEPUNCH_CONNECT_TIMEOUT = NETWORK_TIMEOUT.multipliedBy(2);
	/**
	 * The whole DoH fan-out deadline, retries included. Receipt: a healthy DoH answer returns in a few hundred
	 * milliseconds, while without a deadline one blackholed provider parked first joins for 30 to 60 seconds. Every
	 * resolver that answered before it takes part in the quorum, so a slow dissenting answer cannot be hidden behind an
	 * early completion; one that did not is UNAVAILABLE.
	 */
	public static final Duration DOH_DEADLINE = Duration.ofSeconds(5);
	/** CRL check deadline, already receipted and unchanged. */
	public static final Duration CRL_DEADLINE = Duration.ofSeconds(4);

	/**
	 * Control-response ceiling for {@code /head.sig}. Receipt: the document is capped at 64 KiB and the slowest
	 * supported transfer floor is 4 KiB/s, so 64 KiB / 4 KiB/s = 16 s, with 4 s of RTT slack. It is absolute and only
	 * applied in single-request windows; bulk transfers keep the 60 s progress-idle timeout.
	 */
	public static final Duration HEAD_SIGNATURE_TIMEOUT = Duration.ofSeconds(20);

	/**
	 * Whole direct lane-open envelope before an interactive prompt owns time: connect + handshake + parallel trust
	 * max(DoH, CRL) + head control response. DNS resolution has its own phase before route resolution.
	 */
	public static final Duration LANE_OPEN_TIMEOUT = CONNECT_TIMEOUT.plus(HANDSHAKE_TIMEOUT)
			.plus(DOH_DEADLINE)
			.plus(HEAD_SIGNATURE_TIMEOUT);
	/** Holepunch keeps both 15 s transport phases, so its lane-open envelope is 15 s longer. */
	public static final Duration HOLEPUNCH_LANE_OPEN_TIMEOUT = HOLEPUNCH_CONNECT_TIMEOUT.plus(HANDSHAKE_TIMEOUT)
			.plus(DOH_DEADLINE)
			.plus(HEAD_SIGNATURE_TIMEOUT);
	/** Whole direct pre-trust open including its DNS phase. */
	public static final Duration PRETRUST_OPEN_TIMEOUT = DIRECT_DNS_TIMEOUT.plus(LANE_OPEN_TIMEOUT);
	/** Whole holepunch pre-trust open including its DNS phase. */
	public static final Duration HOLEPUNCH_PRETRUST_OPEN_TIMEOUT = DIRECT_DNS_TIMEOUT.plus(HOLEPUNCH_LANE_OPEN_TIMEOUT);
	public static Duration pretrustOpenTimeout(boolean holepunch) {
		return holepunch ? HOLEPUNCH_PRETRUST_OPEN_TIMEOUT : PRETRUST_OPEN_TIMEOUT;
	}

	public static Duration laneOpenTimeout(boolean holepunch) {
		return holepunch ? HOLEPUNCH_LANE_OPEN_TIMEOUT : LANE_OPEN_TIMEOUT;
	}

	// Refused lane opens back off exponentially from 1 s to 30 s with 0.5x to 1.5x jitter.
	static final long LANE_OPEN_COOLDOWN_BASE_MILLIS = 1000;
	static final long LANE_OPEN_COOLDOWN_CAP_MILLIS = 30_000;
	/** One-byte liveness probe on a lane parked across the player's decision. */
	public static final int PEER_LIVENESS_TIMEOUT_MILLIS = 500;
	/** Vanilla status ping resolve, connect and read timeout. */
	public static final Duration STATUS_PING_TIMEOUT = Duration.ofSeconds(3);
	public static final int STATUS_PING_TIMEOUT_MILLIS = Math.toIntExact(STATUS_PING_TIMEOUT.toMillis());
	/** One trickle-rate window; 90 s stall / 6 gives the existing 15 s cadence. */
	public static final int STALL_FUSE_TICK_SECONDS = Math.toIntExact(TRANSFER_WRITE_STALL_TIMEOUT.toSeconds() / 6);
	/** Auth snapshot lag response header; matches the client's throttled retry band. */
	public static final int AUTH_RETRY_AFTER_SECONDS = 2;
	/** Throttled retry fallback when the host sent no Retry-After. */
	public static final int THROTTLE_RETRY_FALLBACK_MIN_MILLIS = 1000;
	public static final int THROTTLE_RETRY_FALLBACK_JITTER_MILLIS = 1000;

	/** Whole pooled HTTP exchange including retry and body, twice the single network timeout. */
	public static final Duration HTTP_EXCHANGE_DEADLINE = NETWORK_TIMEOUT.multipliedBy(2);
	/** Non-interactive manifest fetch surrender budget; it is a best-effort surrender, not a hard cancellation bound. */
	public static final Duration NONINTERACTIVE_MANIFEST_BUDGET = NETWORK_TIMEOUT.multipliedBy(6);

	// Freshness and refresh policy. These are wall-clock cache ages or background refresh deadlines, not operation deadlines.
	public static final Duration DOH_PIN_CACHE_TIME = Duration.ofMinutes(5);
	public static final Duration DOH_ABSENCE_CACHE_TIME = Duration.ofSeconds(30);
	public static final Duration CRL_REFRESH_DEADLINE = Duration.ofMinutes(2);
	public static final Duration FETCH_CACHE_MAX_AGE = Duration.ofHours(6);
	public static final Duration ONECRL_REFRESH_WAIT = Duration.ofMinutes(2);
	/** TLS session-cache lifetime, 30 minutes. */
	public static final int TLS_SESSION_TIMEOUT_SECONDS = 1800;

	/**
	 * {@code Retry-After} in either form RFC 9110 §10.2.3 allows, seconds or a date, clamped to {@link #NETWORK_TIMEOUT}
	 * so a hostile header cannot park a worker; returns {@code -1} when absent, negative, or unparseable.
	 */
	public static long parseRetryAfterMillis(String headerValue) {
		if (headerValue == null || headerValue.isBlank()) return -1;
		String value = headerValue.trim();
		long seconds;
		try {
			seconds = Long.parseLong(value);
			if (seconds < 0) return -1;
		} catch (NumberFormatException notSeconds) {
			Instant until = parseHttpDate(value);
			if (until == null) return -1;
			seconds = Math.max(0, Duration.between(Instant.now(), until).toSeconds());
		}
		return Math.min(seconds, NETWORK_TIMEOUT.toSeconds()) * 1000L;
	}

	/** RFC 9110 §5.6.7: a recipient accepts all three date forms; null for anything else. */
	private static Instant parseHttpDate(String value) {
		// The two-digit form is read without its weekday, which only fits the century the sender meant.
		String date = value.matches("[A-Z][a-z]+day, .*") ? value.substring(value.indexOf(' ') + 1) : value;
		// HTTP dates name days and months in English, whatever the machine speaks.
		DateTimeFormatter twoDigitYear = new DateTimeFormatterBuilder().appendPattern("dd-MMM-")
				.appendValueReduced(ChronoField.YEAR, 2, 2, Year.now(ZoneOffset.UTC).getValue() - 49)
				.appendPattern(" HH:mm:ss 'GMT'")
				.toFormatter(Locale.ENGLISH)
				.withZone(ZoneOffset.UTC);
		DateTimeFormatter asctime = DateTimeFormatter.ofPattern("EEE MMM ppd HH:mm:ss yyyy", Locale.ENGLISH)
				.withZone(ZoneOffset.UTC);
		for (DateTimeFormatter form : List.of(DateTimeFormatter.RFC_1123_DATE_TIME, twoDigitYear, asctime)) {
			try {
				return Instant.from(form.parse(date));
			} catch (DateTimeException otherForm) {
				// The next form decides.
			}
		}
		return null;
	}
}
