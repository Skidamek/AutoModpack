package pl.skidam.automodpack_core.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import io.airlift.compress.zstd.ZstdIncrementalFrameDecompressor;
import io.airlift.compress.zstd.ZstdInputStream;

/**
 * Lends zstd stream decoders so a file stream reuses the ~400 KB of window, entropy-table and input buffers instead of
 * allocating them. A decoder serves one open stream and returns once it is closed with no read running.
 *
 * <p>
 * The window is {@link #MAX_WINDOW_BYTES} (8 MiB, aircompressor's default and the HTTP zstd cap; Cloudflare emits
 * 2 MiB, and this protocol's compressor emits up to 1 MiB entries). A decoder that saw a sub-MiB stream holds 256 KiB
 * and a MiB-window stream 1792 KiB, so the pool charges retained bytes and keeps at most {@link #MAX_IDLE} decoders
 * within {@link #MAX_RETAINED_BYTES}; one over budget is dropped for GC.
 */
final class ZstdDecoderPool {
	static final int MAX_IDLE = 8;
	static final int MAX_WINDOW_BYTES = 1 << 23;
	static final long MAX_RETAINED_BYTES = 8L << 20;

	private static final ConcurrentLinkedQueue<ZstdIncrementalFrameDecompressor> IDLE = new ConcurrentLinkedQueue<>();
	private static final AtomicInteger IDLE_COUNT = new AtomicInteger();
	private static final AtomicLong IDLE_BYTES = new AtomicLong();

	private ZstdDecoderPool() {}

	static InputStream open(InputStream source) {
		ZstdIncrementalFrameDecompressor decoder = IDLE.poll();
		if (decoder == null) {
			decoder = new ZstdIncrementalFrameDecompressor(MAX_WINDOW_BYTES);
		} else {
			IDLE_COUNT.decrementAndGet();
			IDLE_BYTES.addAndGet(-decoder.retainedWindowBytes());
		}
		return new PooledStream(new ZstdInputStream(source, decoder), decoder);
	}

	/** The number of idle decoders, for tests. */
	static int idle() {
		return IDLE_COUNT.get();
	}

	/** The window bytes the idle decoders hold, for tests. */
	static long idleBytes() {
		return IDLE_BYTES.get();
	}

	private static void giveBack(ZstdIncrementalFrameDecompressor decoder) {
		long retained = decoder.retainedWindowBytes();
		int count = IDLE_COUNT.incrementAndGet();
		long bytes = IDLE_BYTES.addAndGet(retained);
		if (count > MAX_IDLE || bytes > MAX_RETAINED_BYTES) {
			IDLE_COUNT.decrementAndGet();
			IDLE_BYTES.addAndGet(-retained);
			return;
		}
		IDLE.offer(decoder);
	}

	/** Hands the decoder back only after close with no read running; both sides follow the closed-then-readers order. */
	private static final class PooledStream extends InputStream {
		private final ZstdInputStream delegate;
		private final ZstdIncrementalFrameDecompressor decoder;
		private final AtomicInteger readers = new AtomicInteger();
		private final AtomicBoolean released = new AtomicBoolean();
		private volatile boolean closed;

		PooledStream(ZstdInputStream delegate, ZstdIncrementalFrameDecompressor decoder) {
			this.delegate = delegate;
			this.decoder = decoder;
		}

		@Override
		public int read() throws IOException {
			enter();
			try {
				return delegate.read();
			} finally {
				exit();
			}
		}

		@Override
		public int read(byte[] buffer, int offset, int length) throws IOException {
			enter();
			try {
				return delegate.read(buffer, offset, length);
			} finally {
				exit();
			}
		}

		@Override
		public int available() throws IOException {
			enter();
			try {
				return delegate.available();
			} finally {
				exit();
			}
		}

		@Override
		public void close() throws IOException {
			closed = true;
			try {
				delegate.close();
			} finally {
				if (readers.get() == 0) release();
			}
		}

		private void enter() throws IOException {
			readers.incrementAndGet();
			if (closed) {
				exit();
				throw new IOException("Stream is closed");
			}
		}

		private void exit() {
			if (readers.decrementAndGet() == 0 && closed) release();
		}

		private void release() {
			if (!released.compareAndSet(false, true)) return;
			giveBack(decoder);
		}
	}
}
