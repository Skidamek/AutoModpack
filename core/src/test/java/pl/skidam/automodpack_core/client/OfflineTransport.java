package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import pl.skidam.automodpack_core.protocol.DocumentFetch;
import pl.skidam.automodpack_core.protocol.PackTransport;

/** A transport every transfer of which fails, for tests that need no bytes from a host; it counts its closes. */
class OfflineTransport implements PackTransport {
	final AtomicInteger closes = new AtomicInteger();

	private static <T> CompletableFuture<T> noWire() {
		return CompletableFuture.failedFuture(new IOException("This test has no host"));
	}

	@Override
	public CompletableFuture<Path> downloadObject(byte[] key, Path destination, long fileSize, IntConsumer progress) {
		return noWire();
	}

	@Override
	public CompletableFuture<Path> downloadSmallObject(byte[] key, Path destination, long maxBytes, OutputStream tap) {
		return noWire();
	}

	@Override
	public CompletableFuture<DocumentFetch> downloadDocument(
			byte[] key,
			Path destination,
			PackTransport.DocumentConditional conditional,
			IntConsumer progress) {
		return noWire();
	}

	@Override
	public CompletableFuture<DocumentFetch> downloadDocument(
			byte[] key,
			Path destination,
			PackTransport.DocumentConditional conditional,
			OutputStream tap) {
		return noWire();
	}

	@Override
	public String windowSummary() {
		return "";
	}

	@Override
	public void abortTransfers() {}

	@Override
	public void close() {
		closes.incrementAndGet();
	}
}
