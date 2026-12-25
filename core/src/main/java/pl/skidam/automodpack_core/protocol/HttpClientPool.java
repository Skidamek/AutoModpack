package pl.skidam.automodpack_core.protocol;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.utils.Threads;

/**
 * The one outbound HTTP pool: two shared clients (redirect-following and never) give every caller HTTP/2 multiplexing and
 * connection reuse instead of the per-call proxy connections raw HttpURLConnection produced. {@link #request} adds the
 * User-Agent, the timeout policy, the content codings and the retry discipline: exactly one retry, only on 429 (honoring
 * a seconds-form Retry-After clamped to the network timeout, so a hostile header cannot park a worker), any 5xx, or a
 * transport failure; every other answered status is a verdict that never retries, and so is a body past its size cap
 * or its deadline. The returned body is decoded, so
 * callers never see zstd or gzip bytes; the original Content-Encoding header stays visible for diagnostics.
 */
public final class HttpClientPool {
	private static final Logger LOGGER = LogManager.getLogger(HttpClientPool.class);

	/**
	 * Receipt: the Kinto OneCRL JSON is 823_876 bytes uncompressed / 139_449 gzip; Modrinth, CurseForge, DoH, Prism meta, and
	 * CA CRLs are smaller. 8 MiB is a tripwire past any good pool caller, applied to the wire bytes and again to the decoded
	 * bytes, since a CRL arrives over plain http and neither size is the server's to choose. File downloads use
	 * {@code HttpFileDownloader}.
	 */
	static final int MAX_BODY_BYTES = 8 * 1024 * 1024;
	/**
	 * The request timeout covers the response head only. One deadline from the request start bounds the whole exchange
	 * and closes the body under its reader, so a trickling server cannot hold a caller, or the fetch every waiter of one
	 * URL shares, forever; twice the network timeout still reads a full {@link #MAX_BODY_BYTES} body at about 2.2 Mbit/s.
	 */
	private static final ScheduledExecutorService EXCHANGE_DEADLINES = Executors
			.newSingleThreadScheduledExecutor(Threads.daemon("AutoModpackHttpExchangeDeadline"));
	private static final SSLContext HTTPS_CONTEXT = sslContext(new TrustManager[]{Trust.trustManager(null)}, "HTTPS");
	private static final SSLContext REVOCATION_CONTEXT = sslContext(null, "revocation data");
	private static final HttpClient DIRECT_CLIENT = client(HttpClient.Redirect.NEVER, HTTPS_CONTEXT);
	private static final HttpClient REDIRECT_CLIENT = client(HttpClient.Redirect.NORMAL, HTTPS_CONTEXT);
	private static final HttpClient REVOCATION_CLIENT = client(HttpClient.Redirect.NORMAL, REVOCATION_CONTEXT);

	private HttpClientPool() {}

	/** The pooled redirect-following client. */
	public static HttpClient redirects() {
		return REDIRECT_CLIENT;
	}

	/**
	 * One streaming exchange on a pooled client, for a caller whose body is too large to buffer. {@code followRedirects}
	 * picks the client, so a credential-bearing request stays on the never-following one; the request carries its own
	 * head timeout, and the caller owns the returned body and must close it on every path.
	 */
	public static HttpResponse<InputStream> stream(HttpRequest request, boolean followRedirects)
			throws IOException, InterruptedException {
		try {
			return (followRedirects ? REDIRECT_CLIENT : DIRECT_CLIENT)
					.send(request, HttpResponse.BodyHandlers.ofInputStream());
		} catch (RuntimeException e) {
			throw new IOException("HTTP client protocol error for " + request.uri(), e);
		}
	}

	/**
	 * The revocation data's own exchange. A blocklist must never be able to block the fetch that repairs it, so the
	 * OneCRL feed and the CA CRLs go through the platform trust manager instead of {@link #HTTPS_CONTEXT}.
	 */
	public static Response requestForRevocationData(String url, Map<String, String> headers, byte[] body)
			throws IOException {
		try {
			return requestForRevocationData(
					url, headers, body, NetworkTimings.HTTP_EXCHANGE_DEADLINE, new CancelHandle());
		} catch (RefusedException refused) {
			LOGGER.warn(
					"{}: past AutoModpack's {} MiB / {} s cap, so this answer is unavailable; a CA CRL refused here leaves the server certificate's revocation undecided",
					refused.getMessage(), MAX_BODY_BYTES / (1024 * 1024),
					NetworkTimings.HTTP_EXCHANGE_DEADLINE.toSeconds());
			throw refused;
		}
	}

	/** The same exchange with a caller-chosen deadline and a cancellation hook. */
	static Response requestForRevocationData(
			String url,
			Map<String, String> headers,
			byte[] body,
			Duration exchangeDeadline,
			CancelHandle cancel) throws IOException {
		return new Exchange(url, headers, body, REVOCATION_CLIENT, exchangeDeadline, cancel).requestWithRetry();
	}

	/** One pooled API exchange; the body is fully read and decoded so the connection is reused. See the class doc for the retry discipline. */
	public static Response request(String url, Map<String, String> headers, byte[] body, boolean followRedirects)
			throws IOException {
		return request(url, headers, body, followRedirects, NetworkTimings.HTTP_EXCHANGE_DEADLINE, new CancelHandle());
	}

	/**
	 * One pooled API exchange with a caller deadline and cancellation hook. The deadline bounds the whole exchange,
	 * retries included, and cancellation closes the in-flight body under its reader so a blocked caller returns
	 * immediately instead of waiting out its request timeout.
	 */
	public static Response request(
			String url,
			Map<String, String> headers,
			byte[] body,
			boolean followRedirects,
			Duration exchangeDeadline,
			CancelHandle cancel) throws IOException {
		HttpClient client = followRedirects ? REDIRECT_CLIENT : DIRECT_CLIENT;
		return new Exchange(url, headers, body, client, exchangeDeadline, cancel).requestWithRetry();
	}

	/** At most {@link #MAX_BODY_BYTES} from the stream; a longer body is a verdict, never retried. */
	private static byte[] readCapped(InputStream in, URI uri) throws IOException {
		byte[] bytes = in.readNBytes(MAX_BODY_BYTES + 1);
		if (bytes.length > MAX_BODY_BYTES) {
			throw new RefusedException("HTTP body from " + uri + " exceeded " + MAX_BODY_BYTES + " bytes");
		}
		return bytes;
	}

	/** One request under its whole-exchange deadline: the sends it may take, and what aborts the one in flight. */
	private static final class Exchange {
		private final String url;
		private final Map<String, String> headers;
		private final byte[] requestBody;
		private final HttpClient client;
		private final Duration deadline;
		private final CancelHandle cancel;
		private final long startNanos = System.nanoTime();
		private volatile boolean expired;
		private volatile InputStream body;
		private volatile CompletableFuture<?> pending;

		Exchange(String url, Map<String, String> headers, byte[] requestBody, HttpClient client, Duration deadline,
				CancelHandle cancel) {
			this.url = url;
			this.headers = headers;
			this.requestBody = requestBody;
			this.client = client;
			this.deadline = Objects.requireNonNull(deadline, "exchangeDeadline");
			this.cancel = cancel;
		}

		private long remainingNanos() {
			return deadline.toNanos() - (System.nanoTime() - startNanos);
		}

		private boolean aborted() {
			return expired || cancel.cancelled();
		}

		private RefusedException refusal() {
			if (cancel.cancelled()) return new RefusedException("HTTP request cancelled: " + url);
			return new RefusedException(
					"HTTP exchange with " + url + " did not finish within " + deadline.toSeconds() + " s");
		}

		/** 429 and any 5xx deserve exactly one more try; every other status is the server's verdict. */
		Response requestWithRetry() throws IOException {
			try {
				Response response = send();
				int status = response.statusCode();
				if (status != 429 && status < 500) return decode(response);
				if (cancel.cancelled()) throw refusal();
				LOGGER.warn("HTTP {} from {}, retrying once", status, url);
				if (remainingNanos() <= 0) return decode(response);
				if (status == 429 && !waitOutRetryAfter(response)) return decode(response);
			} catch (RefusedException verdict) {
				throw verdict;
			} catch (IOException transportFailure) {
				if (Thread.currentThread().isInterrupted() || cancel.cancelled() || remainingNanos() <= 0) {
					throw transportFailure;
				}
				LOGGER.warn("HTTP request to {} failed: {}, retrying once", url, transportFailure.toString());
			}
			return decode(send());
		}

		/**
		 * Seconds-form Retry-After, clamped to the network timeout and to the remaining budget so a hostile header cannot
		 * park a worker past its deadline; false means no time remains for a retry.
		 */
		private boolean waitOutRetryAfter(Response response) throws IOException {
			long waitNanos = TimeUnit.MILLISECONDS.toNanos(
					NetworkTimings.parseRetryAfterMillis(response.headers().firstValue("Retry-After").orElse(null)));
			if (waitNanos >= remainingNanos()) return false;
			long until = System.nanoTime() + waitNanos;
			try {
				for (long left = waitNanos; left > 0; left = until - System.nanoTime()) {
					if (cancel.cancelled()) throw refusal();
					Thread.sleep(Math.min(TimeUnit.NANOSECONDS.toMillis(left) + 1, 50));
				}
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				throw new IOException("Interrupted while waiting out a Retry-After");
			}
			return true;
		}

		private Response send() throws IOException {
			URI uri;
			try {
				uri = URI.create(url);
			} catch (IllegalArgumentException e) {
				throw new IOException("Invalid request URI: " + url, e);
			}
			long attemptNanos = remainingNanos();
			if (cancel.cancelled() || attemptNanos <= 0) throw refusal();
			long headNanos = Math.min(NetworkTimings.NETWORK_TIMEOUT.toNanos(), attemptNanos);
			HttpRequest.Builder request = HttpRequest.newBuilder(uri)
					.header("User-Agent", NetUtils.userAgent())
					.header("Accept-Encoding", WireCodec.offeredEncodings())
					.timeout(Duration.ofNanos(headNanos));
			headers.forEach(request::setHeader);
			if (requestBody != null) request.POST(HttpRequest.BodyPublishers.ofByteArray(requestBody));
			Runnable abort = this::abort;
			cancel.listen(abort);
			ScheduledFuture<?> timer = EXCHANGE_DEADLINES.schedule(() -> {
				expired = true;
				abort();
			}, attemptNanos, TimeUnit.NANOSECONDS);
			try {
				HttpResponse<InputStream> response = await(request.build());
				// The JDK body stream fails every read once closed, so a body the deadline or cancel cut never reads as a whole one.
				try (InputStream in = response.body()) {
					body = in;
					if (aborted()) abort();
					return new Response(
							response.statusCode(), response.headers(), readCapped(in, response.uri()), response.uri());
				} catch (RefusedException tooLarge) {
					throw tooLarge;
				} catch (IOException e) {
					throw aborted() ? refusal() : e;
				}
			} finally {
				timer.cancel(false);
				cancel.listeners.remove(abort);
				body = null;
				pending = null;
			}
		}

		private HttpResponse<InputStream> await(HttpRequest request) throws IOException {
			CompletableFuture<HttpResponse<InputStream>> sent;
			try {
				sent = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
			} catch (RuntimeException e) {
				throw new IOException("HTTP client protocol error for " + url, e);
			}
			pending = sent;
			if (aborted()) abort();
			try {
				return sent.get();
			} catch (InterruptedException e) {
				sent.cancel(true);
				Thread.currentThread().interrupt();
				throw new IOException("HTTP request interrupted: " + url, e);
			} catch (CancellationException e) {
				throw aborted() ? refusal() : new IOException("HTTP request cancelled: " + url, e);
			} catch (ExecutionException e) {
				if (aborted()) throw refusal();
				if (e.getCause() instanceof IOException io) throw io;
				throw new IOException("HTTP client protocol error for " + url, e.getCause());
			}
		}

		private void abort() {
			CompletableFuture<?> future = pending;
			if (future != null) future.cancel(true);
			NetUtils.closeQuietly(body);
		}
	}

	/** A caller-owned latch that closes every in-flight exchange body and cancels its pending send. */
	public static final class CancelHandle {
		private final AtomicBoolean cancelled = new AtomicBoolean();
		private final Set<Runnable> listeners = ConcurrentHashMap.newKeySet();

		public void cancel() {
			if (!cancelled.compareAndSet(false, true)) return;
			for (Runnable listener : listeners) listener.run();
		}

		public boolean cancelled() {
			return cancelled.get();
		}

		private void listen(Runnable listener) {
			listeners.add(listener);
			if (cancelled.get()) listener.run();
		}
	}

	private static Response decode(Response response) throws IOException {
		if (response.body().length == 0) return response;
		WireCodec codec = WireCodec.responseCoding(response.headers().firstValue("Content-Encoding").orElse(null));
		if (codec == null) return response;
		try (InputStream in = codec.unwrap(new ByteArrayInputStream(response.body()))) {
			return new Response(
					response.statusCode(), response.headers(), readCapped(in, response.uri()), response.uri());
		}
	}

	/** An exchange ended by the pool's own rule (size or deadline) or by its caller's cancel: a verdict, never retried. */
	private static final class RefusedException extends IOException {
		RefusedException(String message) {
			super(message);
		}
	}

	/** One answered exchange with its body read in full and decoded; the status and headers are the server's, the URI the final one after redirects. */
	public record Response(int statusCode, HttpHeaders headers, byte[] body, URI uri) {}

	private static HttpClient client(HttpClient.Redirect redirects, SSLContext context) {
		// Daemon pool threads: a parked client must never hold the JVM open.
		return HttpClient.newBuilder()
				.version(HttpClient.Version.HTTP_2)
				.followRedirects(redirects)
				.connectTimeout(NetworkTimings.NETWORK_TIMEOUT)
				.sslContext(context)
				.executor(Executors.newCachedThreadPool(Threads.daemon("AutoModpackHttpClient-%d")))
				.build();
	}

	private static SSLContext sslContext(TrustManager[] trustManagers, String purpose) {
		try {
			SSLContext context = SSLContext.getInstance("TLS");
			context.init(null, trustManagers, new SecureRandom());
			return context;
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException("Failed to initialize " + purpose + " trust", e);
		}
	}
}
