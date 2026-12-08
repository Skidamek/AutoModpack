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
}
