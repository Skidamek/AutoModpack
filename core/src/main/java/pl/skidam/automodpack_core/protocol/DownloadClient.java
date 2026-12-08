package pl.skidam.automodpack_core.protocol;

import static pl.skidam.automodpack_core.protocol.NetUtils.WIRE_CHUNK_BYTES;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.IntConsumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.protocol.Connection.ObjectTake;
import pl.skidam.automodpack_core.utils.ByteFormat;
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

	/** One daemon clock for delayed work (a throttled host's Retry-After, a refused endpoint's lane-open cooldown re-pump); the wait never parks a lane's reader. */
	static final ScheduledExecutorService RETRY_SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "automodpack-retry-clock");
		t.setDaemon(true);
		return t;
	});

	// Loss-regime multiplication and streaming through a re-handshake are the only wins. Measured on the bench
	// fixture (101 files, ~250 MiB): at 1% loss + 100 ms delay a transfer takes 230 s at 5 lanes, 442 s at 3, 910 s
	// at 1, while clean and 0.1%-loss runs are indistinguishable across {1,3,5}; the count stays 5.
	public static final int LANES = 5;

	// Receipt: the 1 s base sits >1000x past a refused connect and inside the retry band; the 30 s cap is half the
	// 90 s stall window and twice the 15 s network timeout.
	static final long LANE_OPEN_COOLDOWN_BASE_MILLIS = 1000;
	static final long LANE_OPEN_COOLDOWN_CAP_MILLIS = 30_000;

	final String endpointHost;
	final AtomicLong takesSubmitted = new AtomicLong();
	final AtomicLong takeRetries = new AtomicLong();
	final AtomicLong bytesDownloaded = new AtomicLong();
	final AtomicInteger lanesHighWater = new AtomicInteger();
	final AtomicLong nextLane = new AtomicLong();
	private final AtomicBoolean rangeIgnoredHost = new AtomicBoolean();
	private final LanePool lanes;

	private DownloadClient(ConnectionJsons.ConnectionInfo connectionInfo, String secret,
			Function<X509Certificate, CompletableFuture<Boolean>> trustCallback, HolepunchRoute route) {
		this.endpointHost = route.handshakeHost();
		LaneConnector connector = new LaneConnector(connectionInfo, trustCallback, route);
		this.lanes = new LanePool(
				this, connector, secret,
				AddressHelpers.formatAddress(AddressHelpers.format(route.handshakeHost(), route.handshakePort())));
		// A revocation the session learns after the handshake is final: the live lanes stop with it.
		connector.sessionTrust().onRevoked(this::abortTransfers);
	}

	public static CompletableFuture<DownloadClient> createAsync(
			ConnectionJsons.ConnectionInfo connectionInfo,
			String secret,
			Function<X509Certificate, CompletableFuture<Boolean>> trustCallback) {
		if (connectionInfo == null || !connectionInfo.isComplete()) {
			return CompletableFuture
					.failedFuture(new IllegalArgumentException("Connection origin or endpoint is missing"));
		}

		return LaneConnector.resolveRouteAsync(connectionInfo).thenCompose(route -> {
			DownloadClient client = new DownloadClient(connectionInfo, secret, trustCallback, route);
			return client.lanes.withSlot(0, 0, CompletableFuture::completedFuture).thenApply(ignored -> client);
		}).whenComplete((client, error) -> { if (error != null && client != null) client.close(); });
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
			return new ObjectTransfer(sha1Hex, destination, fileSize, progress, lanes, lanes::epoch, this).start();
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

	/** Document fetch (reserved keys) under the conditional, null for unconditional: a matching validator answers 304 and {@code destination} is not written. */
	@Override
	public CompletableFuture<DocumentFetch> downloadDocument(
			byte[] key,
			Path destination,
			DocumentConditional conditional,
			IntConsumer chunkCallback) {
		return lanes.withSlot(
				0, WIRE_CHUNK_BYTES,
				connection -> connection.sendDownloadDocument(key, destination, conditional, chunkCallback, null));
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
