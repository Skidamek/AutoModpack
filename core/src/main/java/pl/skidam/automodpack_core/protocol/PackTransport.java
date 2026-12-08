package pl.skidam.automodpack_core.protocol;

import java.io.OutputStream;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;

/** The client transfer seam: one session to the pack's host; each transport owns its tiling behind {@link #downloadObject}. */
public interface PackTransport extends AutoCloseable {
	/** One object transfer into the slice directory {@code destination}; on success every tile is present. */
	CompletableFuture<Path> downloadObject(byte[] sha1Hex, Path destination, long fileSize, IntConsumer progress);

	/** The waiting-track fetch: single identity GET (no negotiation, no resume), aborted past maxBytes. */
	CompletableFuture<Path> downloadSmallObject(byte[] sha1Hex, Path destination, long maxBytes, OutputStream tap);

	/** Document fetch under a conditional; the 200 body hash against the vouched sha1 is the ground truth. */
	CompletableFuture<DocumentFetch> downloadDocument(
			byte[] key,
			Path destination,
			DocumentConditional conditional,
			IntConsumer progress);

	/** The same fetch with a tap receiving every served body byte; transports without byte access drop it. */
	CompletableFuture<DocumentFetch> downloadDocument(
			byte[] key,
			Path destination,
			DocumentConditional conditional,
			OutputStream tap);

	/**
	 * The validators one conditional fetch sends: the vouched sha1 and the host's own raw ETag behind it, so a foreign host can answer 304; the ETag is never sent alone, because a 304 must mean the vouched mirror is
	 * current.
	 */
	record DocumentConditional(String sha1Hex, String hostEtag) {
		/** The If-None-Match header value: one quoted sha1, or a comma-separated list carrying the host's own etag too. */
		public String ifNoneMatchValue() {
			if (sha1Hex == null) return null;
			return hostEtag == null ? '"' + sha1Hex + '"' : '"' + sha1Hex + "\", " + hostEtag;
		}
	}

	/** The one-line transfer receipt (takes, retries, bytes over the lanes) a run summary carries. */
	String windowSummary();

	/** Drops every in-flight transfer so a cancelled run cannot poison the next one. */
	void abortTransfers();

	@Override
	void close();
}
