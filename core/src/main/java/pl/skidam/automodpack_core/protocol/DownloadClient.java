package pl.skidam.automodpack_core.protocol;

import static pl.skidam.automodpack_core.protocol.NetUtils.WIRE_CHUNK_BYTES;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.IntConsumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.Connection.ObjectTake;
import pl.skidam.automodpack_core.signing.AdvertiseSignature;
import pl.skidam.automodpack_core.signing.HeadSignature;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.mcholepunch.HolepunchRoute;

/** The client side of the host wire: one endpoint's identity, pooled lanes and object transfers. */
public class DownloadClient implements PackTransport, HostTiles {
	private static final Logger LOGGER = LogManager.getLogger(DownloadClient.class);

	/** The transport's own async callbacks (connection IO, manifest and platform fetches); app work belongs to the app's executor. */
	public static final ExecutorService NET_EXECUTOR = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "automodpack-net");
		t.setDaemon(true);
		return t;
	});

	/** One daemon clock for delayed work (Retry-After, lane cooldown re-pump, deadline watchdogs); callbacks never park a lane reader. */
	static final ScheduledExecutorService RETRY_SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "automodpack-retry-clock");
		t.setDaemon(true);
		return t;
	});

	// Loss-regime multiplication and streaming through a re-handshake are the only wins. Measured on the bench
	// fixture (101 files, ~250 MiB): at 1% loss + 100 ms delay a transfer takes 230 s at 5 lanes, 442 s at 3, 910 s
	// at 1, while clean and 0.1%-loss runs are indistinguishable across {1,3,5}; the count stays 5.
	public static final int LANES = 5;

	private enum OpenKind {
		PLAYER(NetworkTimeoutException.Phase.PRETRUST_OPEN, true, true),
		PROBE(NetworkTimeoutException.Phase.PROBE_BACKSTOP, false, false);

		final NetworkTimeoutException.Phase timeoutPhase;
		final boolean promptPausesDeadline;
		final boolean promptFetchesHeadSignature;

		OpenKind(NetworkTimeoutException.Phase timeoutPhase, boolean promptPausesDeadline,
				boolean promptFetchesHeadSignature) {
			this.timeoutPhase = timeoutPhase;
			this.promptPausesDeadline = promptPausesDeadline;
			this.promptFetchesHeadSignature = promptFetchesHeadSignature;
		}
	}

	// Receipt: a schema-1 /head.sig measures about 7.7 KB of JSON (ML-DSA-65 key and signature dominate) and
	// /advertise.sig shares its envelope; 64 KiB is the same tripwire as the advertisement's, past any honest document.
	static final int MAX_SIGNATURE_BYTES = 64 * 1024;
	static final int MAX_ADVERTISE_BYTES = 64 * 1024;

	final String endpointHost;
	private final String origin;
	final AtomicLong takesSubmitted = new AtomicLong();
	final AtomicLong takeRetries = new AtomicLong();
	final AtomicLong bytesDownloaded = new AtomicLong();
	final AtomicInteger lanesHighWater = new AtomicInteger();
	final AtomicLong nextLane = new AtomicLong();
	private final AtomicLong minRoundTripNanos = new AtomicLong(Long.MAX_VALUE);
	private final AtomicBoolean rangeIgnoredHost = new AtomicBoolean();
	private final AtomicBoolean wholeTakesLogged = new AtomicBoolean();
	private final CodingLedger codings;
	private final LanePool lanes;
	private final CustomizableTrustManager.SessionTrust sessionTrust;
	private final AtomicReference<HeadSignatureFetch> initialHeadSignature = new AtomicReference<>();

	private DownloadClient(ConnectionJsons.ConnectionInfo connectionInfo, String secret,
			Function<ManualVerify, CompletableFuture<Boolean>> trustPrompt, HolepunchRoute route, KeyStore trustStore,
			OpenDeadline openDeadline, boolean promptFetchesHeadSignature) {
		this.endpointHost = route.handshakeHost();
		this.origin = AddressHelpers.formatAddress(connectionInfo.origin);
		LaneConnector connector = new LaneConnector(
				connectionInfo, trustPrompt, route, trustStore, openDeadline.deadline(), openDeadline::enterPrompt,
				promptFetchesHeadSignature);
		this.sessionTrust = connector.sessionTrust();
		this.codings = connector.codings();
		this.lanes = new LanePool(
				this, connector, secret,
				AddressHelpers.formatAddress(AddressHelpers.format(route.handshakeHost(), route.handshakePort())));
		// A revocation the session learns after the handshake is final: the live lanes stop with it.
		connector.sessionTrust().onRevoked(this::abortTransfers);
	}

	/**
	 * Opens the session: the first lane comes up under the trust ladder, and a first lane that is {@link LaneTrust#UNBOUND}
	 * under a known signing pin gets one {@code /head.sig} attempt at binding before the client is handed out, so a
	 * signed leaf carries the secret from the first request on. {@code trustPrompt} is the player's Verify step, null
	 * when nobody can be asked.
	 */
	public static CompletableFuture<DownloadClient> createAsync(
			ConnectionJsons.ConnectionInfo connectionInfo,
			String secret,
			Function<ManualVerify, CompletableFuture<Boolean>> trustPrompt) {
		return createAsync(connectionInfo, secret, trustPrompt, null);
	}

	/** The same session under a test's own CA set. */
	static CompletableFuture<DownloadClient> createAsync(
			ConnectionJsons.ConnectionInfo connectionInfo,
			String secret,
			Function<ManualVerify, CompletableFuture<Boolean>> trustPrompt,
			KeyStore trustStore) {
		boolean holepunch = connectionInfo != null && connectionInfo.connectionMode == ModpackConnectionMode.HOLEPUNCH;
		return createAsync(
				connectionInfo, secret, trustPrompt, trustStore,
				Deadline.after(NetworkTimings.pretrustOpenTimeout(holepunch)), OpenKind.PLAYER);
	}

	/** Test seam: the same pre-trust open under a caller-owned deadline. */
	static CompletableFuture<DownloadClient> createAsync(
			ConnectionJsons.ConnectionInfo connectionInfo,
			String secret,
			Function<ManualVerify, CompletableFuture<Boolean>> trustPrompt,
			KeyStore trustStore,
			Deadline deadline) {
		return createAsync(connectionInfo, secret, trustPrompt, trustStore, deadline, OpenKind.PLAYER);
	}

	/** Probe session: no signer fetch before the prompt, bounded by the probe backstop including its callback. */
	static CompletableFuture<DownloadClient> createAsyncForProbe(
			ConnectionJsons.ConnectionInfo connectionInfo,
			Function<ManualVerify, CompletableFuture<Boolean>> trustPrompt,
			Deadline deadline) {
		return createAsync(connectionInfo, null, trustPrompt, null, deadline, OpenKind.PROBE);
	}

	private static CompletableFuture<DownloadClient> createAsync(
			ConnectionJsons.ConnectionInfo connectionInfo,
			String secret,
			Function<ManualVerify, CompletableFuture<Boolean>> trustPrompt,
			KeyStore trustStore,
			Deadline deadline,
			OpenKind kind) {
		if (connectionInfo == null || !connectionInfo.isComplete()) {
			return CompletableFuture
					.failedFuture(new IllegalArgumentException("Connection origin or endpoint is missing"));
		}
		String peer = AddressHelpers.formatAddress(connectionInfo.endpoint);
		if (deadline.expired()) {
			return CompletableFuture.failedFuture(NetworkTimeoutException.expired(kind.timeoutPhase, peer, deadline));
		}

		OpenDeadline open = new OpenDeadline(deadline, kind.timeoutPhase, peer, kind.promptPausesDeadline);
		open.start();
		CompletableFuture<DownloadClient> chain;
		try {
			chain = LaneConnector.resolveRouteAsync(connectionInfo, deadline).thenCompose(route -> {
				DownloadClient client = new DownloadClient(
						connectionInfo, secret, trustPrompt, route, trustStore, open, kind.promptFetchesHeadSignature);
				NetworkTimeoutException expired = open.register(client);
				if (expired != null) {
					client.close();
					return CompletableFuture.failedFuture(expired);
				}
				return client.lanes.withSlot(0, 0, CompletableFuture::completedFuture).thenCompose(first -> {
					if (first.trust() == LaneTrust.BOUND || client.signingPin() == null) {
						return CompletableFuture.completedFuture(client);
					}
					// A failed attempt only leaves the session unbound; the content check owns every verdict.
					return client.fetchInitialHeadSignature(deadline).handle((fetch, error) -> {
						if (error != null) {
							LOGGER.debug("Initial /head.sig binding attempt failed; continuing unbound", error);
						} else {
							client.initialHeadSignature.set(fetch);
						}
						return client;
					});
				});
			});
		} catch (RuntimeException | Error failure) {
			open.settle(null, failure);
			return open.future();
		}
		chain.whenComplete(open::settle);
		return open.future();
	}

	/** The Server fingerprint this session enforces: the caller's pin, or one a DNS {@code amp2} record supplied; null when none is known. */
	public String signingPin() {
		return sessionTrust.signingPin();
	}

	public boolean shouldPersistSigningPin() {
		return sessionTrust.shouldPersistSigningPin();
	}

	/** One {@code /head.sig} answer: its body (null when the endpoint serves none), and the serving lane's leaf and binding when it answered. */
	public record HeadSignatureFetch(byte[] body, String peerLeaf, LaneTrust lane) {}

	/** Consumes the {@code /head.sig} fetched during session open, if any, so the first content check skips a duplicate round trip. */
	public HeadSignatureFetch consumeInitialHeadSignature() {
		return initialHeadSignature.getAndSet(null);
	}

	/**
	 * Fetches {@code /head.sig}, capped at {@link #MAX_SIGNATURE_BYTES}. When it verifies under the session's signing
	 * pin and names the serving lane's own leaf, that leaf is bound: every lane on it is {@link LaneTrust#BOUND} from
	 * here on. Nothing else is judged; the caller owns the content verdict.
	 */
	public CompletableFuture<HeadSignatureFetch> fetchHeadSignature() {
		return lanes.withSlot(0, WIRE_CHUNK_BYTES, DownloadClient::headSignature).thenApply(this::bindHeadSignature);
	}

	/** Session-open head fetch: single request on a fresh lane before the client is handed out. */
	private CompletableFuture<HeadSignatureFetch> fetchInitialHeadSignature(Deadline openDeadline) {
		Deadline headDeadline = openDeadline.phase(NetworkTimings.HEAD_SIGNATURE_TIMEOUT);
		return lanes.withSlot(0, WIRE_CHUNK_BYTES, connection -> {
			try {
				connection.setReadTimeoutMillis(headDeadline.remainingMillisClamped());
			} catch (IOException e) {
				return CompletableFuture.failedFuture(e);
			}
			return NetworkDeadlines
					.within(
							headSignature(connection), headDeadline, NetworkTimeoutException.Phase.HEAD_SIGNATURE,
							endpointHost, connection::close)
					.whenComplete((fetch, error) -> {
						try {
							connection.setReadTimeoutMillis(NetworkTimings.TRANSFER_IDLE_TIMEOUT_MILLIS);
						} catch (IOException ignored) {
							// The lane may already be closed by the timeout abort.
						}
					});
		}).thenApply(this::bindHeadSignature);
	}

	private HeadSignatureFetch bindHeadSignature(HeadSignatureFetch fetch) {
		String pin = sessionTrust.signingPin();
		HeadSignature signature = pin == null ? null : verifiedOrNull(fetch.body());
		if (fetch.lane() == LaneTrust.UNBOUND && signature != null && pin.equals(signature.fingerprint())
				&& !signature.tlsLeafSha256().isEmpty() && signature.tlsLeafSha256().equals(fetch.peerLeaf())) {
			sessionTrust.rebind(fetch.peerLeaf());
			LOGGER.info(
					"Bound the certificate from {} to the server's identity: its signed head names it", endpointHost);
			return new HeadSignatureFetch(fetch.body(), fetch.peerLeaf(), LaneTrust.BOUND);
		}
		return fetch;
	}

	/** One {@code /head.sig} request on {@code connection}; a 404 or 401 means the endpoint serves no signature to this lane. */
	static CompletableFuture<HeadSignatureFetch> headSignature(Connection connection) {
		String peerLeaf;
		try {
			peerLeaf = connection.peerLeaf();
		} catch (IOException e) {
			return CompletableFuture.failedFuture(e);
		}
		return optionalSignature(connection, ContractRoutes.HEAD_SIGNATURE_KEY, "Head signature")
				.thenApply(body -> new HeadSignatureFetch(body, peerLeaf, connection.trust()));
	}

	/** One signature document on {@code connection}, capped at {@link #MAX_SIGNATURE_BYTES}; null when the endpoint serves none to this lane. */
	private static CompletableFuture<byte[]> optionalSignature(Connection connection, String key, String what) {
		CappedByteArrayOutputStream body = new CappedByteArrayOutputStream(MAX_SIGNATURE_BYTES, what);
		return connection.sendDownloadDocument(key.getBytes(StandardCharsets.UTF_8), null, null, null, body)
				.handle((fetch, error) -> {
					if (error == null) return body.toByteArray();
					Throwable cause = Throwables.unwrap(error);
					HttpStatusException.Verdict verdict = HttpStatusException.verdictOf(cause);
					// rc.8 answers 404, or 401 when it requires a secret this lane did not send.
					if (verdict == HttpStatusException.Verdict.MISSING
							|| verdict == HttpStatusException.Verdict.UNAUTHORIZED) {
						return null;
					}
					throw new CompletionException(cause);
				});
	}

	/**
	 * Fetches the exact {@code /advertise} bytes, capped at {@link #MAX_ADVERTISE_BYTES}. Under a signing pin they count
	 * only when {@code /advertise.sig} verifies under the pin and hashes to them, on any lane: a missing, invalid or
	 * foreign signature is an identity mismatch, and bytes that still disagree with a valid signature after one refetch
	 * of both fail like an unreachable host. {@code /advertise.sig} names no leaf, so it never binds a lane.
	 */
	public CompletableFuture<byte[]> fetchAdvertisement() {
		String pin = signingPin();
		return pin == null ? advertiseBytes() : signedAdvertisement(pin, true);
	}

	private CompletableFuture<byte[]> signedAdvertisement(String pin, boolean mayRefetch) {
		return lanes
				.withSlot(
						0, WIRE_CHUNK_BYTES,
						connection -> optionalSignature(
								connection, ContractRoutes.ADVERTISE_SIGNATURE_KEY, "Advertise signature"))
				.thenCompose(body -> {
					AdvertiseSignature signature;
					try {
						signature = judgeAdvertiseSignature(pin, body);
					} catch (SigningPinMismatchException mismatch) {
						return CompletableFuture.failedFuture(mismatch);
					}
					return advertiseBytes().thenCompose(advertise -> {
						if (HeadSignature.sha256Hex(advertise).equals(signature.advertiseSha256())) {
							return CompletableFuture.completedFuture(advertise);
						}
						if (mayRefetch) {
							LOGGER.debug(
									"The advertisement from {} changed between its two requests; fetching both again",
									origin);
							return signedAdvertisement(pin, false);
						}
						return CompletableFuture.failedFuture(
								new IOException("The advertisement from " + origin + " does not match its signature"));
					});
				});
	}

	private AdvertiseSignature judgeAdvertiseSignature(String pin, byte[] body) throws SigningPinMismatchException {
		if (body == null) {
			throw new SigningPinMismatchException(origin, pin, null, "the server published no signed advertisement");
		}
		AdvertiseSignature signature;
		try {
			signature = AdvertiseSignature.parse(body);
		} catch (GeneralSecurityException invalid) {
			throw new SigningPinMismatchException(
					origin, pin, null, "its signed advertisement is invalid: " + invalid.getMessage());
		}
		if (!pin.equals(signature.fingerprint())) {
			throw new SigningPinMismatchException(
					origin, pin, signature.fingerprint(), "its signed advertisement names a different key");
		}
		return signature;
	}

	private CompletableFuture<byte[]> advertiseBytes() {
		CappedByteArrayOutputStream buffer = new CappedByteArrayOutputStream(MAX_ADVERTISE_BYTES, "Advertise payload");
		return downloadDocument(ContractRoutes.ADVERTISE_KEY.getBytes(StandardCharsets.UTF_8), null, null, buffer)
				.thenApply(fetch -> buffer.toByteArray());
	}

	/** The parsed document when {@code body} is a well-formed, fully verifying {@code /head.sig}; null otherwise. */
	public static HeadSignature verifiedOrNull(byte[] body) {
		if (body == null) return null;
		try {
			return HeadSignature.parse(body);
		} catch (GeneralSecurityException invalid) {
			LOGGER.debug("Ignoring an invalid head signature: {}", invalid.getMessage());
			return null;
		}
	}

	/**
	 * One complete object transfer: {@code destination} is the slice directory {@code staging/<sha1>/}. On success
	 * every tile is present; the caller concatenates and hashes. Resume is the directory listing.
	 */
	@Override
	public CompletableFuture<Path> downloadObject(
			byte[] sha1Hex,
			Path destination,
			long fileSize,
			IntConsumer progress) {
		try {
			if (fileSize == 0 || PartialResume.complete(destination, fileSize)) {
				return CompletableFuture.completedFuture(destination);
			}
			PartialResume.SliceGuard guard = PartialResume.acquireSlice(destination);
			try {
				return new ObjectTransfer(sha1Hex, destination, fileSize, progress, lanes, lanes::epoch, this).start()
						.whenComplete((assembled, error) -> guard.close());
			} catch (IOException | RuntimeException failure) {
				guard.close();
				throw failure;
			}
		} catch (IOException e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	/** The waiting-track fetch: one identity whole-object take with no negotiation and no resume, aborted past maxBytes. */
	@Override
	public CompletableFuture<Path> downloadSmallObject(
			byte[] sha1Hex,
			Path destination,
			long maxBytes,
			OutputStream tap) {
		return lanes.withSlot(
				0, WIRE_CHUNK_BYTES,
				connection -> connection.sendDownloadFile(sha1Hex, ObjectTake.wholeObject(destination, tap, maxBytes)));
	}

	@Override
	public CompletableFuture<Path> downloadTile(
			byte[] sha1Hex,
			Path sliceDirectory,
			long fileSize,
			long tileStart,
			IntConsumer progress) {
		long length = PartialResume.sliceLength(tileStart, fileSize);
		if (length <= 0) return CompletableFuture.completedFuture(sliceDirectory);
		if (!Files.isDirectory(sliceDirectory)) {
			return CompletableFuture
					.failedFuture(new IOException("The object finished before the host tile could be taken"));
		}
		// The probe writes the same object bytes at the tile's absolute offset as every other lane, so taking a tile a
		// transfer is filling races only on identical bytes, and the commit marker decides who claims it.
		Path data = PartialResume.dataFile(sliceDirectory);
		// The take is never cancelled by the caller: it is a measurement, and it finishes on its own or fails on its own. It
		// never recreates a staging directory the promotion already removed.
		return lanes
				.withSlot(
						0, length,
						connection -> connection.sendDownloadFile(
								sha1Hex,
								ObjectTake.rangedSlice(
										data, progress, tileStart, tileStart + length - 1, fileSize, tileStart)))
				.thenApply(directory -> {
					try {
						PartialResume.commit(sliceDirectory, tileStart, fileSize);
					} catch (IOException e) {
						throw new CompletionException(e);
					}
					return directory;
				});
	}

	@Override
	public CompletableFuture<Path> downloadRange(
			byte[] sha1Hex,
			Path file,
			long fileSize,
			long start,
			long endExclusive,
			IntConsumer progress) {
		// One wire chunk per take, like the object transfer's tiles, so a long range spreads over the lanes' windows.
		List<CompletableFuture<Path>> takes = new ArrayList<>();
		for (long from = start; from < endExclusive; from += WIRE_CHUNK_BYTES) {
			long to = Math.min(endExclusive, from + WIRE_CHUNK_BYTES);
			long first = from;
			takes.add(
					lanes.withSlot(
							0, to - from, connection -> connection.sendDownloadFile(
									sha1Hex, ObjectTake.rangedSlice(file, progress, first, to - 1, fileSize, first))));
		}
		long started = System.nanoTime();
		return CompletableFuture.allOf(takes.toArray(CompletableFuture[]::new)).thenApply(done -> {
			recordRoundTrip(started);
			return file;
		});
	}

	@Override
	public long roundTripNanos() {
		long min = minRoundTripNanos.get();
		return min == Long.MAX_VALUE ? -1 : min;
	}

	private void recordRoundTrip(long startedNanos) {
		long elapsed = System.nanoTime() - startedNanos;
		if (elapsed > 0) minRoundTripNanos.accumulateAndGet(elapsed, Math::min);
	}

	/** Document fetch (reserved keys) under the conditional, null for unconditional: a matching validator answers 304 and {@code destination} is not written. */
	@Override
	public CompletableFuture<DocumentFetch> downloadDocument(
			byte[] key,
			Path destination,
			DocumentConditional conditional,
			IntConsumer chunkCallback) {
		long started = System.nanoTime();
		return lanes
				.withSlot(
						0, WIRE_CHUNK_BYTES,
						connection -> connection
								.sendDownloadDocument(key, destination, conditional, chunkCallback, null))
				.whenComplete((result, error) -> {
					if (error == null) recordRoundTrip(started);
				});
	}

	/** The same fetch with a tap: served body bytes reach the tap (decode-while-downloading) and the destination alike. */
	@Override
	public CompletableFuture<DocumentFetch> downloadDocument(
			byte[] key,
			Path destination,
			DocumentConditional conditional,
			OutputStream tap) {
		return lanes.withSlot(
				0, WIRE_CHUNK_BYTES,
				connection -> connection.sendDownloadDocument(key, destination, conditional, null, tap));
	}

	/** Drops every pooled and in-flight transfer connection so a cancelled run cannot poison the next one. */
	@Override
	public void abortTransfers() {
		lanes.abortTransfers();
	}

	/** The one-line receipt a run summary carries: takes sent, retries and bytes arrived, over the lanes the run actually opened. */
	@Override
	public String windowSummary() {
		int lanes = lanesHighWater.get();
		return takesSubmitted.get() + " takes (" + takeRetries.get() + " retried), "
				+ ByteFormat.formatSize(bytesDownloaded.get()) + " over " + lanes + (lanes == 1 ? " lane" : " lanes");
	}

	boolean rangeIgnoredHost() {
		return rangeIgnoredHost.get();
	}

	/**
	 * Whether a fresh large object should come in one coded whole take: this host codes whole answers and sends ranges
	 * plain. Receipt (netem, HAProxy in front, 170 MiB of real jars, 2026-12-18): whole took 11 to 17% less time than
	 * plain tiles at 20 to 250 ms and 2 to 1000 Mbit, and tied at 250 ms and 100 Mbit.
	 */
	boolean wholeTakesPay() {
		boolean pay = codings.wholeTakesPay();
		if (pay && wholeTakesLogged.compareAndSet(false, true)) {
			LOGGER.info(
					"Host {} compresses whole answers but not ranges, as behind a proxy; large objects now download whole",
					endpointHost);
		}
		return pay;
	}

	/** One loud line per client, naming the host every lane of it terminates on. */
	void markRangeIgnoredHost() {
		if (rangeIgnoredHost.compareAndSet(false, true)) {
			LOGGER.warn(
					"Host {} ignores HTTP Range requests; every object on this client now downloads in one open-ended take",
					endpointHost);
		}
	}

	@Override
	public void close() {
		lanes.close();
	}
}
