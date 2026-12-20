package pl.skidam.automodpack_core.protocol;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;

/** One whole object tile into its staging directory, named only once the tile is whole; the host wire is the only transport that can measure itself this way. */
public interface HostTiles {
	CompletableFuture<Path> downloadTile(
			byte[] sha1Hex,
			Path sliceDirectory,
			long fileSize,
			long tileStart,
			IntConsumer progress);

	/**
	 * The object's bytes {@code [start, endExclusive)} written into {@code file} at the same offsets, without touching any
	 * staging marker: the caller owns what the bytes mean.
	 */
	CompletableFuture<Path> downloadRange(
			byte[] sha1Hex,
			Path file,
			long fileSize,
			long start,
			long endExclusive,
			IntConsumer progress);

	/** The fastest observed round-trip time on this host transport in nanoseconds, or -1 before any answer. */
	default long roundTripNanos() {
		return -1;
	}
}
