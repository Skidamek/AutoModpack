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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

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
	private static final SSLContext HTTPS_CONTEXT = httpsContext();
	private static final SSLContext REVOCATION_CONTEXT = revocationContext();
	private static final HttpClient DIRECT_CLIENT = client(HttpClient.Redirect.NEVER);
	private static final HttpClient REDIRECT_CLIENT = client(HttpClient.Redirect.NORMAL);
	private static final HttpClient REVOCATION_CLIENT = client(HttpClient.Redirect.NORMAL, REVOCATION_CONTEXT);

	private HttpClientPool() {}

	/** The pooled client that never follows redirects: for requests whose credentials must not travel to a redirect target. */
	public static HttpClient direct() {
		return DIRECT_CLIENT;
	}

	/** The pooled redirect-following client: the default for downloads. */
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
			return requestForRevocationData(url, headers, body, NetworkTimings.HTTP_EXCHANGE_DEADLINE);
		} catch (BodyRefusedException refused) {
			LOGGER.warn(
					"{}: past AutoModpack's {} MiB / {} s cap, so this answer is unavailable; a CA CRL refused here leaves the server certificate's revocation undecided",
					refused.getMessage(), MAX_BODY_BYTES / (1024 * 1024),
					NetworkTimings.HTTP_EXCHANGE_DEADLINE.toSeconds());
			throw refused;
		}
	}

	/** The same exchange with a caller-chosen deadline, so a test can prove the cutoff without waiting the production one out. */
	static Response requestForRevocationData(
			String url,
			Map<String, String> headers,
			byte[] body,
			Duration exchangeDeadline) throws IOException {
		return requestWithRetry(url, headers, body, REVOCATION_CLIENT, exchangeDeadline, null);
	}

	/** One pooled API exchange; the body is fully read and decoded so the connection is reused. See the class doc for the retry discipline. */
	public static Response request(String url, Map<String, String> headers, byte[] body, boolean followRedirects)
			throws IOException {
		return requestWithRetry(
				url, headers, body, followRedirects ? REDIRECT_CLIENT : DIRECT_CLIENT,
				NetworkTimings.HTTP_EXCHANGE_DEADLINE, null);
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
		Objects.requireNonNull(exchangeDeadline, "exchangeDeadline");
		return requestWithRetry(
				url, headers, body, followRedirects ? REDIRECT_CLIENT : DIRECT_CLIENT, exchangeDeadline, cancel);
	}

	private static Response requestWithRetry(
			String url,
			Map<String, String> headers,
			byte[] body,
			HttpClient client,
			Duration exchangeDeadline,
			CancelHandle cancel) throws IOException {
		long startNanos = System.nanoTime();
		long budgetNanos = exchangeDeadline.toNanos();
		Response response;
		try {
			response = exchange(
					url, headers, body, client, exchangeDeadline, remainingNanos(startNanos, budgetNanos), cancel);
		} catch (IOException transportFailure) {
			if (Thread.currentThread().isInterrupted() || nonRetryable(transportFailure, cancel)
					|| remainingNanos(startNanos, budgetNanos) <= 0) {
				throw transportFailure;
			}
			LOGGER.warn("HTTP request to {} failed: {}, retrying once", url, transportFailure.toString());
			return decode(
					exchange(
							url, headers, body, client, exchangeDeadline, remainingNanos(startNanos, budgetNanos),
							cancel));
		}
		if (!retryable(response.statusCode())) return decode(response);
		if (cancelled(cancel)) throw new RequestCancelledException("HTTP request cancelled: " + url);
		LOGGER.warn("HTTP {} from {}, retrying once", response.statusCode(), url);
		long remaining = remainingNanos(startNanos, budgetNanos);
		if (remaining <= 0) return decode(response);
		if (response.statusCode() == 429
				&& !waitOutRetryAfter(response.headers().firstValue("Retry-After").orElse(null), remaining, cancel)) {
			if (cancelled(cancel)) throw new RequestCancelledException("HTTP request cancelled: " + url);
			return decode(response);
		}
		if (cancelled(cancel)) throw new RequestCancelledException("HTTP request cancelled: " + url);
		return decode(
				exchange(
						url, headers, body, client, exchangeDeadline, remainingNanos(startNanos, budgetNanos), cancel));
	}

	private static long remainingNanos(long startNanos, long budgetNanos) {
		return budgetNanos - (System.nanoTime() - startNanos);
	}

	private static boolean cancelled(CancelHandle cancel) {
		return cancel != null && cancel.cancelled();
	}

	private static boolean nonRetryable(IOException failure, CancelHandle cancel) {
		return failure instanceof BodyRefusedException || failure instanceof RequestCancelledException
				|| cancelled(cancel);
	}

	/** At most {@link #MAX_BODY_BYTES} from the stream; a longer body is a verdict, never retried. */
	private static byte[] readCapped(InputStream in, URI uri) throws IOException {
		byte[] bytes = in.readNBytes(MAX_BODY_BYTES + 1);
		if (bytes.length > MAX_BODY_BYTES) {
			throw new BodyRefusedException("HTTP body from " + uri + " exceeded " + MAX_BODY_BYTES + " bytes");
		}
		return bytes;
	}

	/** 429 and any 5xx deserve exactly one more try; every other status is the server's verdict. */
	private static boolean retryable(int statusCode) {
		return statusCode == 429 || statusCode >= 500;
	}

	/**
	 * Seconds-form Retry-After, clamped to the network timeout and to the caller's remaining budget so a hostile header
	 * cannot park a worker past its deadline; false means no time remains for a retry.
	 */
	private static boolean waitOutRetryAfter(String retryAfter, long remainingNanos, CancelHandle cancel)
			throws IOException {
		if (retryAfter == null) return true;
		long seconds;
		try {
			seconds = Long.parseLong(retryAfter.trim());
		} catch (NumberFormatException unparsable) {
			return true;
		}
		if (seconds <= 0) return true;
		long waitNanos = Duration.ofSeconds(Math.min(seconds, NetworkTimings.NETWORK_TIMEOUT.toSeconds())).toNanos();
		if (waitNanos >= remainingNanos) return false;
		if (cancel == null) {
			try {
				TimeUnit.NANOSECONDS.sleep(waitNanos);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				throw new IOException("Interrupted while waiting out a Retry-After");
			}
			return true;
		}
		long until = System.nanoTime() + waitNanos;
		while (true) {
			if (cancelled(cancel)) return false;
			long left = until - System.nanoTime();
			if (left <= 0) return !cancelled(cancel);
			try {
				Thread.sleep(Math.min(TimeUnit.NANOSECONDS.toMillis(left) + 1, 50));
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				throw new IOException("Interrupted while waiting out a Retry-After");
			}
		}
	}

	private static Response exchange(
			String url,
			Map<String, String> headers,
			byte[] body,
			HttpClient client,
			Duration exchangeDeadline,
			long attemptNanos,
			CancelHandle cancel) throws IOException {
		URI uri;
		try {
			uri = URI.create(url);
		} catch (IllegalArgumentException e) {
			throw new IOException("Invalid request URI: " + url, e);
		}
		if (cancelled(cancel)) throw new RequestCancelledException("HTTP request cancelled: " + url);
		if (attemptNanos <= 0) {
			throw new BodyRefusedException(
					"HTTP exchange with " + uri + " did not finish within " + exchangeDeadline.toSeconds() + " s");
		}
		Duration attemptDeadline = Duration.ofNanos(attemptNanos);
		HttpRequest.Builder request = HttpRequest.newBuilder(uri);
		request.header("User-Agent", NetUtils.userAgent())
				.header("Accept-Encoding", WireCodec.offeredEncodings())
				.timeout(min(NetworkTimings.NETWORK_TIMEOUT, attemptDeadline));
		headers.forEach(request::setHeader);
		if (body != null) request.POST(HttpRequest.BodyPublishers.ofByteArray(body));
		else request.GET();
		ExchangeControl control = new ExchangeControl(exchangeDeadline, cancel);
		ScheduledFuture<?> timer = EXCHANGE_DEADLINES.schedule(control::expire, attemptNanos, TimeUnit.NANOSECONDS);
		try {
			HttpRequest built = request.build();
			CompletableFuture<HttpResponse<InputStream>> pending;
			try {
				pending = client.sendAsync(built, HttpResponse.BodyHandlers.ofInputStream());
			} catch (RuntimeException e) {
				throw new IOException("HTTP client protocol error for " + uri, e);
			}
			control.attach(pending);
			HttpResponse<InputStream> response;
			try {
				response = pending.get();
			} catch (InterruptedException e) {
				pending.cancel(true);
				Thread.currentThread().interrupt();
				throw new IOException("HTTP request interrupted: " + url, e);
			} catch (CancellationException e) {
				if (control.aborted()) throw control.refusal(uri);
				throw new IOException("HTTP request cancelled: " + url, e);
			} catch (ExecutionException e) {
				if (control.aborted()) throw control.refusal(uri);
				Throwable cause = e.getCause();
				if (cause instanceof IOException io) throw io;
				throw new IOException("HTTP client protocol error for " + url, cause);
			}
			// The JDK body stream fails every read once closed, so a body the deadline or cancel cut never reads as a whole one.
			try (InputStream in = control.watch(response.body())) {
				return new Response(
						response.statusCode(), response.headers(), readCapped(in, response.uri()), response.uri());
			} catch (IOException e) {
				if (control.aborted() && !(e instanceof BodyRefusedException)) {
					throw control.refusal(response.uri());
				}
				throw e;
			}
		} finally {
			timer.cancel(false);
			control.close();
		}
	}

	private static Duration min(Duration left, Duration right) {
		return left.compareTo(right) <= 0 ? left : right;
	}

	/** A caller-owned latch that closes every in-flight exchange body and cancels its pending send. */
	public static final class CancelHandle implements BooleanSupplier {
		private final AtomicBoolean cancelled = new AtomicBoolean();
		private final Set<Runnable> listeners = ConcurrentHashMap.newKeySet();

		public void cancel() {
			if (!cancelled.compareAndSet(false, true)) return;
			for (Runnable listener : listeners) listener.run();
		}

		@Override
		public boolean getAsBoolean() {
			return cancelled.get();
		}

		public boolean cancelled() {
			return cancelled.get();
		}

		private void listen(Runnable listener) {
			listeners.add(listener);
			if (cancelled.get()) listener.run();
		}

		private void unlisten(Runnable listener) {
			listeners.remove(listener);
		}
	}

	/** Whether one exchange deadline or caller cancellation fired, and the exchange it aborts when it does. */
	private static final class ExchangeControl {
		private final Duration exchangeDeadline;
		private final CancelHandle cancel;
		private final AtomicBoolean expired = new AtomicBoolean();
		private final AtomicReference<InputStream> body = new AtomicReference<>();
		private final AtomicReference<CompletableFuture<?>> pending = new AtomicReference<>();
		private final Runnable onCancel = this::abort;

		ExchangeControl(Duration exchangeDeadline, CancelHandle cancel) {
			this.exchangeDeadline = exchangeDeadline;
			this.cancel = cancel;
			if (cancel != null) cancel.listen(onCancel);
		}

		void attach(CompletableFuture<?> future) {
			pending.set(future);
			if (aborted()) future.cancel(true);
		}

		InputStream watch(InputStream in) {
			body.set(in);
			if (aborted()) NetUtils.closeQuietly(in);
			return in;
		}

		void expire() {
			if (expired.compareAndSet(false, true)) abort();
		}

		boolean expired() {
			return expired.get();
		}

		boolean cancelled() {
			return cancel != null && cancel.cancelled();
		}

		boolean aborted() {
			return expired() || cancelled();
		}

		void abort() {
			CompletableFuture<?> future = pending.get();
			if (future != null) future.cancel(true);
			InputStream in = body.get();
			if (in != null) NetUtils.closeQuietly(in);
		}

		void close() {
			if (cancel != null) cancel.unlisten(onCancel);
			body.set(null);
			pending.set(null);
		}

		IOException refusal(URI uri) {
			if (cancelled()) return new RequestCancelledException("HTTP request cancelled: " + uri);
			return new BodyRefusedException(
					"HTTP exchange with " + uri + " did not finish within " + exchangeDeadline.toSeconds() + " s");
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

	/** A body the pool refuses by its own rule, size or deadline: a verdict on the answer, never retried. */
	private static final class BodyRefusedException extends IOException {
		BodyRefusedException(String message) {
			super(message);
		}
	}

	/** The caller cancelled the exchange: a verdict on the request, never retried. */
	private static final class RequestCancelledException extends IOException {
		RequestCancelledException(String message) {
			super(message);
		}
	}

	/** One answered exchange with its body read in full and decoded; the status and headers are the server's, the URI the final one after redirects. */
	public record Response(int statusCode, HttpHeaders headers, byte[] body, URI uri) {}

	private static HttpClient client(HttpClient.Redirect redirects) {
		return client(redirects, HTTPS_CONTEXT);
	}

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

	private static SSLContext revocationContext() {
		return sslContext(null, "revocation data");
	}

	private static SSLContext httpsContext() {
		return sslContext(new TrustManager[]{Trust.trustManager(null)}, "HTTPS");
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
