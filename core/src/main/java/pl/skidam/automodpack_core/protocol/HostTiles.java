package pl.skidam.automodpack_core.protocol;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;

/** What only the host wire can do for a download it does not own: measure itself, and serve single ranges of an object. */
public interface HostTiles {
	/** Fetches the object's first tile and throws the bytes away: a measurement, which never touches a file. */
	CompletableFuture<Void> measureTile(byte[] sha1Hex, long fileSize, IntConsumer progress);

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
