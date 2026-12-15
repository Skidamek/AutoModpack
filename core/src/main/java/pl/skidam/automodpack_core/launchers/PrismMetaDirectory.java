package pl.skidam.automodpack_core.launchers;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.protocol.HttpClientPool;

/**
 * Session-scoped {@link LauncherVersionDirectory} over the Prism meta server: one HTTP call per component version no
 * matter how many planning passes (preview, reselect, replan, boot recovery, cross-version probe) ask for it, with
 * concurrent callers coalesced onto the in-flight lookup. Definitive Known and Unknown answers are memoized for the
 * session; Unavailable is never memoized so the next attempt after an outage can recover. Cancelling the session clears
 * the memo, closes any in-flight HTTP body, and stops further lookups immediately.
 */
public final class PrismMetaDirectory implements LauncherVersionDirectory {
	private static final Logger LOGGER = LogManager.getLogger(PrismMetaDirectory.class);

	private record Key(String componentUid, String version) {}

	private final String baseUrl;
	private final PrismMeta.Client client;
	private final Duration deadline;
	private final Map<Key, Availability> memoized = new ConcurrentHashMap<>();
	private final HttpClientPool.CancelHandle cancellation = new HttpClientPool.CancelHandle();
	private final Map<Key, CompletableFuture<Availability>> inFlight = new ConcurrentHashMap<>();

	public PrismMetaDirectory() {
		this(PrismMeta.META_URL, PrismMeta.HTTP, PrismMeta.DEADLINE);
	}

	public PrismMetaDirectory(String baseUrl, Duration deadline) {
		this(baseUrl, PrismMeta.HTTP, deadline);
	}

	public PrismMetaDirectory(String baseUrl, PrismMeta.Client client, Duration deadline) {
		this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
		this.client = Objects.requireNonNull(client, "client");
		this.deadline = Objects.requireNonNull(deadline, "deadline");
	}

	@Override
	public Availability lookup(String componentUid, String version) {
		if (componentUid == null || version == null || version.isBlank()) return UNKNOWN;
		if (cancellation.cancelled()) return UNAVAILABLE;
		Key key = new Key(componentUid, version);
		Availability cached = memoized.get(key);
		if (cached != null) return cached;
		CompletableFuture<Availability> owner = new CompletableFuture<>();
		CompletableFuture<Availability> shared = inFlight.putIfAbsent(key, owner);
		if (shared != null) return await(shared);
		Availability answer = UNAVAILABLE;
		try {
			answer = query(componentUid, version);
			if (cancellation.cancelled()) {
				answer = UNAVAILABLE;
			} else if (answer instanceof Known || answer instanceof Unknown) {
				memoized.put(key, answer);
			}
			return answer;
		} finally {
			inFlight.remove(key, owner);
			owner.complete(answer);
		}
	}

	private Availability query(String componentUid, String version) {
		try {
			Availability answer = client
					.check(PrismMeta.versionUrl(baseUrl, componentUid, version), deadline, cancellation);
			return answer == null ? UNAVAILABLE : answer;
		} catch (RuntimeException e) {
			LOGGER.warn("Launcher version lookup for {} {} failed", componentUid, version, e);
			return UNAVAILABLE;
		}
	}

	private static Availability await(CompletableFuture<Availability> shared) {
		try {
			return shared.join();
		} catch (CompletionException e) {
			return UNAVAILABLE;
		}
	}

	@Override
	public void cancel() {
		cancellation.cancel();
		memoized.clear();
		for (CompletableFuture<Availability> pending : inFlight.values()) pending.complete(UNAVAILABLE);
	}
}
