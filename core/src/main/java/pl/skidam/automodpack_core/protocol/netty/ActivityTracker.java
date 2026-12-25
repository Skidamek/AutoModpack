package pl.skidam.automodpack_core.protocol.netty;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.protocol.ContractRoutes;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * One server's request activity for the {@code activity} command: exact counters plus a bounded ring of transfers that
 * moved bytes or failed, and for the Server screen how fast bytes left over time and when each player downloaded.
 * Routine checks (a 304, a served signature or advertisement) count but never ring. All in memory, wiped on restart.
 */
public final class ActivityTracker {
	// 256 completed transfers is ≈25 KB resident: the useful window is "what happened today", not an audit log.
	private static final int RING_CAPACITY = 256;
	private static final int STATUS_UNCHANGED = 304;
	/** A response that never finished because the connection died mid-stream. */
	public static final int STATUS_DROPPED = 0;

	/** Points in one speed history: about one for every two pixels of the graph on a full-width page. */
	private static final int HISTORY_POINTS = 180;
	/** One sync asks for many files one after another; a pause longer than this starts a new download. */
	private static final long SAME_TRANSFER_MILLIS = 30_000;
	/** Tripwire for one player: a page row cannot show more bars apart, and the oldest go first. */
	private static final int TRANSFERS_CAP = 32;

	/** How far back a speed history reaches. */
	public enum Range {
		HALF_HOUR(10_000), DAY(480_000);

		private final long pointMillis;

		Range(long pointMillis) {
			this.pointMillis = pointMillis;
		}

		public long millis() {
			return pointMillis * HISTORY_POINTS;
		}
	}

	/** One request from head-parse to fully-written response. Identity semantics; never on a Gson graph. */
	public static final class Span {
		public final long startMillis;
		public final String address;
		// Set on the connection's thread after the span is already visible to a snapshot.
		public volatile String routeKey;
		public volatile String actor;
		private long bytes;
		private boolean completed;

		Span(String address, long startMillis) {
			this.startMillis = startMillis;
			this.address = address;
		}

		public long bytes() {
			return bytes;
		}
	}

	/** One finished request; displayName resolves the sha1 route key against the current generation. */
	public record Entry(
			long startMillis,
			long endMillis,
			long bytes,
			int status,
			String routeKey,
			String displayName,
			String actor,
			String address) {}

	/** Files one player downloaded without a longer pause; the end moves on while it runs. */
	public record Transfer(long startMillis, long endMillis, long bytes) {}

	/**
	 * What one player did here. The name is null for a downloader without a secret, {@code file} is the one on its way
	 * right now, and {@code checkedMillis} is when they last asked for the pack's head document, or 0. A client whose
	 * installed pack is still the signed one does not ask, so it only tells who has asked since a publish.
	 */
	public record PlayerStats(
			String name,
			long requests,
			long bytes,
			long lastMillis,
			long checkedMillis,
			String file,
			List<Transfer> transfers) {}

	public record Snapshot(
			long startedMillis,
			long nowMillis,
			long totalRequests,
			long totalBytes,
			long unauthorized,
			long lastUnauthorizedMillis,
			long writeThroughput,
			long speed,
			Map<Range, long[]> speeds,
			List<PlayerStats> players,
			List<Entry> inFlight,
			List<Entry> recent) {}

	private record Completed(
			long startMillis,
			long endMillis,
			long bytes,
			int status,
			String routeKey,
			String actor,
			String address) {}

	private static final class Player {
		private final String name;
		private final ArrayDeque<Transfer> transfers = new ArrayDeque<>();
		private long requests;
		private long bytes;
		private long lastMillis;
		private long checkedMillis;

		private Player(String name) {
			this.name = name;
		}

		private void sent(long now, long count) {
			bytes += count;
			// The wall clock may step back, and a download never ends before it started.
			now = Math.max(now, lastMillis);
			lastMillis = now;
			Transfer last = transfers.peekLast();
			if (last != null && now - last.endMillis() <= SAME_TRANSFER_MILLIS) {
				transfers.removeLast();
				transfers.addLast(new Transfer(last.startMillis(), now, last.bytes() + count));
				return;
			}
			transfers.addLast(new Transfer(now, now, count));
			if (transfers.size() > TRANSFERS_CAP) transfers.removeFirst();
		}
	}

	/** The last {@link #HISTORY_POINTS} equal steps of time, each with the bytes of its fastest half-hour step. */
	private static final class SpeedHistory {
		private final long pointMillis;
		private final long[] points = new long[HISTORY_POINTS];
		private long newest;

		private SpeedHistory(long pointMillis, long now) {
			this.pointMillis = pointMillis;
			this.newest = now / pointMillis;
		}

		/** Adds to the running step and returns what it holds now. */
		private long add(long now, long bytes) {
			advance(now);
			return points[(int) (newest % HISTORY_POINTS)] += bytes;
		}

		private void raise(long now, long bytes) {
			advance(now);
			int running = (int) (newest % HISTORY_POINTS);
			points[running] = Math.max(points[running], bytes);
		}

		private void advance(long now) {
			long point = now / pointMillis;
			if (point - newest >= HISTORY_POINTS) newest = point - HISTORY_POINTS;
			while (newest < point) points[(int) (++newest % HISTORY_POINTS)] = 0;
		}

		/** Bytes per second, oldest first. */
		private long[] speeds(long now) {
			advance(now);
			long[] speeds = new long[HISTORY_POINTS];
			for (int i = 0; i < HISTORY_POINTS; i++) {
				speeds[i] = points[(int) ((newest + 1 + i) % HISTORY_POINTS)] * 1000 / Range.HALF_HOUR.pointMillis;
			}
			return speeds;
		}

		/** The speed right now. The running step borrows the one before it, or it would start at zero. */
		private long current(long now) {
			advance(now);
			long lastTwo = points[(int) (newest % HISTORY_POINTS)]
					+ points[(int) ((newest + HISTORY_POINTS - 1) % HISTORY_POINTS)];
			return lastTwo * 1000 / (pointMillis + Math.max(0, now - newest * pointMillis));
		}
	}

	private final LongSupplier clock;
	private final long startedMillis;
	private final Object lock = new Object();
	private final ArrayDeque<Completed> ring = new ArrayDeque<>();
	private final List<Span> inFlight = new ArrayList<>();
	/** Least recently active first, so a full map sheds who has been away longest and never a running download. */
	private final Map<String, Player> players = new LinkedHashMap<>(16, 0.75f, true);
	private final Map<Range, SpeedHistory> speeds = new EnumMap<>(Range.class);
	private long totalRequests;
	private long totalBytes;
	private long unauthorized;
	private long lastUnauthorizedMillis;
	private long writeThroughput;

	public ActivityTracker() {
		this(System::currentTimeMillis);
	}

	ActivityTracker(LongSupplier clock) {
		this.clock = clock;
		this.startedMillis = clock.getAsLong();
		for (Range range : Range.values()) speeds.put(range, new SpeedHistory(range.pointMillis, startedMillis));
	}

	/** Starts one span; the reference is only handed to the connection's own call chain. */
	public Span start(String address) {
		Span span = new Span(address, clock.getAsLong());
		synchronized (lock) {
			inFlight.add(span);
		}
		return span;
	}

	/** Reports streamed bytes so an in-flight entry shows progress. */
	public void progress(Span span, long bytes) {
		synchronized (lock) {
			sent(span, bytes, clock.getAsLong());
		}
	}

	private void sent(Span span, long bytes, long now) {
		long count = bytes - span.bytes;
		if (count <= 0) return;
		span.bytes = bytes;
		long fastest = speeds.get(Range.HALF_HOUR).add(now, count);
		speeds.get(Range.DAY).raise(now, fastest);
		// The documents every check reads are no download of the pack.
		if (isObject(span)) player(span).sent(now, count);
	}

	private static boolean isObject(Span span) {
		return HashUtils.isSha1(span.routeKey);
	}

	/** What anyone may read without a secret: the signatures and the advertisement every check and ping asks for. */
	private static boolean isPublicDocument(Span span) {
		return ContractRoutes.HEAD_SIGNATURE_KEY.equals(span.routeKey)
				|| ContractRoutes.ADVERTISE_KEY.equals(span.routeKey)
				|| ContractRoutes.ADVERTISE_SIGNATURE_KEY.equals(span.routeKey);
	}

	/** A client opens several connections, so without a name one address is one player whatever the port. */
	private static String playerKey(Span span) {
		return span.actor != null ? span.actor
				: "?" + span.address.substring(0, Math.max(0, span.address.lastIndexOf(':')));
	}

	private Player player(Span span) {
		String key = playerKey(span);
		Player player = players.get(key);
		if (player != null) return player;
		while (players.size() >= PLAYERS_CAP) players.remove(players.keySet().iterator().next());
		player = new Player(span.actor);
		players.put(key, player);
		return player;
	}

	/** A host-secret name that keeps joining forever must not grow the stats map without bound. */
	private static final int PLAYERS_CAP = 1024;

	/** Ends one span; re-completion (a drop racing the normal finish) is ignored. */
	public void complete(Span span, int status, long bytes) {
		synchronized (lock) {
			if (span.completed) return;
			span.completed = true;
			inFlight.remove(span);
			long endMillis = clock.getAsLong();
			sent(span, bytes, endMillis);
			totalRequests++;
			totalBytes += bytes;
			if (status == 401) {
				unauthorized++;
				lastUnauthorizedMillis = endMillis;
			}
			boolean answered = status >= 200 && status <= STATUS_UNCHANGED;
			if (status != STATUS_UNCHANGED && !(answered && isPublicDocument(span))) {
				ring.addLast(
						new Completed(
								span.startMillis, endMillis, bytes, status, span.routeKey, span.actor, span.address));
				while (ring.size() > RING_CAPACITY) ring.removeFirst();
			}
			if (span.actor != null || isObject(span) && bytes > 0) {
				Player player = player(span);
				player.requests++;
				player.lastMillis = Math.max(player.lastMillis, endMillis);
				if (answered && GenerationHosting.HEAD_DOCUMENT_KEY.equals(span.routeKey)) {
					player.checkedMillis = endMillis;
				}
			}
		}
	}

	/** Publishes the shaper's current outbound rate for the summary line; zero hides the field. */
	public void writeThroughput(long bytesPerSecond) {
		synchronized (lock) {
			writeThroughput = bytesPerSecond;
		}
	}

	/** The command's read model; names resolve object hashes against the names of the current generation. */
	public Snapshot snapshot(Map<String, String> names) {
		synchronized (lock) {
			List<Entry> inFlightEntries = new ArrayList<>();
			for (Span span : inFlight) {
				inFlightEntries.add(
						new Entry(
								span.startMillis, 0, span.bytes, STATUS_DROPPED, span.routeKey,
								displayName(span.routeKey, names), span.actor, span.address));
			}
			List<Entry> recent = new ArrayList<>(ring.size());
			for (Completed completed : ring) {
				recent.add(
						new Entry(
								completed.startMillis(), completed.endMillis(), completed.bytes(), completed.status(),
								completed.routeKey(), displayName(completed.routeKey(), names), completed.actor(),
								completed.address()));
			}
			Collections.reverse(recent);
			Map<String, String> files = new HashMap<>();
			for (Span span : inFlight) {
				if (isObject(span)) files.put(playerKey(span), displayName(span.routeKey, names));
			}
			List<PlayerStats> playerStats = players.entrySet()
					.stream()
					.map(entry -> stats(entry.getValue(), files.get(entry.getKey())))
					.sorted(Comparator.comparingLong(PlayerStats::bytes).reversed())
					.toList();
			long now = clock.getAsLong();
			Map<Range, long[]> sentSpeeds = new EnumMap<>(Range.class);
			speeds.forEach((range, history) -> sentSpeeds.put(range, history.speeds(now)));
			return new Snapshot(
					startedMillis, now, totalRequests, totalBytes, unauthorized, lastUnauthorizedMillis,
					writeThroughput, speeds.get(Range.HALF_HOUR).current(now), sentSpeeds, playerStats, inFlightEntries,
					recent);
		}
	}

	private static PlayerStats stats(Player player, String file) {
		return new PlayerStats(
				player.name, player.requests, player.bytes, player.lastMillis, player.checkedMillis, file,
				List.copyOf(player.transfers));
	}

	/** head/journal speak for themselves; a hash resolves to its pack path when the current generation knows it, else shortens. */
	private static String displayName(String routeKey, Map<String, String> names) {
		if (routeKey == null) return "-";
		String name = names.get(routeKey);
		if (name != null) return name;
		return routeKey.length() == 40 ? routeKey.substring(0, 10) + "…" : routeKey;
	}
}
