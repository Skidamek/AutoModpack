package pl.skidam.automodpack_core.protocol;

import java.io.BufferedOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

public final class LocalFileWriter {
	private LocalFileWriter() {}

	public static OutputStream open(Path destination) throws LocalStorageException {
		try {
			Path parent = destination.getParent();
			if (parent != null) Files.createDirectories(parent);
			return new LocalOutputStream(
					new BufferedOutputStream(
							Files.newOutputStream(
									destination, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
									StandardOpenOption.WRITE)));
		} catch (IOException e) {
			throw new LocalStorageException("Failed to open local destination " + destination, e);
		}
	}

	/** Opens the destination for a ranged body: bytes land at their absolute offsets, concurrent writers included. */
	public static OutputStream openAt(Path destination, long offset) throws LocalStorageException {
		return new LocalOutputStream(Channels.newOutputStream(channelAt(destination, offset)));
	}

	/** The positioned channel {@link #openAt} writes through, for callers that need the same offset-safe writes without an adapter. */
	public static FileChannel channelAt(Path destination, long offset) throws LocalStorageException {
		try {
			Path parent = destination.getParent();
			if (parent != null) Files.createDirectories(parent);
			FileChannel channel = FileChannel.open(destination, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
			channel.position(offset);
			return channel;
		} catch (IOException e) {
			throw new LocalStorageException("Failed to open local destination at " + offset + ": " + destination, e);
		}
	}

	/** Empties the destination so a stale oversized tile restarts at offset zero; an absent destination is created empty. */
	public static void truncate(Path destination) throws LocalStorageException {
		trim(destination, 0);
	}

	/** Cuts the destination back to {@code size} bytes, so stale bytes past an object can never reach its hash. */
	public static void trim(Path destination, long size) throws LocalStorageException {
		try {
			Path parent = destination.getParent();
			if (parent != null) Files.createDirectories(parent);
			try (FileChannel channel = FileChannel
					.open(destination, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
				channel.truncate(size);
			}
		} catch (IOException e) {
			throw new LocalStorageException("Failed to truncate local destination " + destination + " to " + size, e);
		}
	}

	private static final class LocalOutputStream extends FilterOutputStream {
		private LocalOutputStream(OutputStream output) {
			super(output);
		}

		@Override
		public void write(int value) throws IOException {
			try {
				out.write(value);
			} catch (IOException e) {
				throw new LocalStorageException("Failed to write local destination", e);
			}
		}

		@Override
		public void write(byte[] bytes, int offset, int length) throws IOException {
			try {
				out.write(bytes, offset, length);
			} catch (IOException e) {
				throw new LocalStorageException("Failed to write local destination", e);
			}
		}

		@Override
		public void flush() throws IOException {
			try {
				out.flush();
			} catch (IOException e) {
				throw new LocalStorageException("Failed to flush local destination", e);
			}
		}

		@Override
		public void close() throws IOException {
			try {
				out.close();
			} catch (IOException e) {
				throw new LocalStorageException("Failed to close local destination", e);
			}
		}
	}
}
