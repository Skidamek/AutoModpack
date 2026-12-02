package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;

class ImmutableFilesTest {
	@Test
	void protectionAndContentShareOneForce(@TempDir Path directory) throws Exception {
		Path file = Files.writeString(directory.resolve("private.bin"), "verified content");
		Path control = Files.writeString(directory.resolve("control.bin"), "control");
		ImmutableFiles.protect(control);
		boolean expectedProtection = ImmutableFiles.isProtected(control);
		Path recording = directory.resolve("forces.jfr");
		try (Recording events = new Recording()) {
			events.enable("jdk.FileForce").withThreshold(Duration.ZERO);
			events.start();
			ImmutableFiles.protectAndForce(file);
			events.stop();
			events.dump(recording);
		}
		try {
			assertEquals("verified content", Files.readString(file));
			assertEquals(expectedProtection, ImmutableFiles.isProtected(file), "the existing enforcement or degraded policy is unchanged");
			assertEquals(1, forceEvents(recording, file), "a content force is never skipped or followed by a redundant protection force");
		} finally {
			ImmutableFiles.unprotect(file);
			ImmutableFiles.unprotect(control);
		}
	}

	@Test
	void protectAndForceReopensAFileSealedByAnEarlierRun(@TempDir Path directory) throws Exception {
		Path file = Files.writeString(directory.resolve("sealed.bin"), "verified content");
		Path control = Files.writeString(directory.resolve("control.bin"), "control");
		ImmutableFiles.protect(control);
		boolean expectedProtection = ImmutableFiles.isProtected(control);
		try {
			ImmutableFiles.protectAndForce(file);
			assertEquals(expectedProtection, ImmutableFiles.isProtected(file));
			ImmutableFiles.protectAndForce(file);
			assertEquals("verified content", Files.readString(file));
			assertEquals(expectedProtection, ImmutableFiles.isProtected(file), "resealing leaves the same policy");
		} finally {
			ImmutableFiles.unprotect(file);
			ImmutableFiles.unprotect(control);
		}
	}

	@Test
	void reopeningASealedFileStillForcesItOnce(@TempDir Path directory) throws Exception {
		Path file = Files.writeString(directory.resolve("sealed.bin"), "verified content");
		ImmutableFiles.protectAndForce(file);
		Path recording = directory.resolve("reopen-forces.jfr");
		try (Recording events = new Recording()) {
			events.enable("jdk.FileForce").withThreshold(Duration.ZERO);
			events.start();
			ImmutableFiles.protectAndForce(file);
			events.stop();
			events.dump(recording);
		}
		try {
			assertEquals("verified content", Files.readString(file));
			assertEquals(1, forceEvents(recording, file), "reopening a sealed file still forces its content once");
		} finally {
			ImmutableFiles.unprotect(file);
		}
	}

	private static long forceEvents(Path recording, Path file) throws IOException {
		Path expected = file.toAbsolutePath().normalize();
		return RecordingFile.readAllEvents(recording).stream()
				.filter(event -> event.getEventType().getName().equals("jdk.FileForce"))
				.map(event -> event.getString("path"))
				.filter(Objects::nonNull)
				.map(path -> Path.of(path).toAbsolutePath().normalize())
				.filter(expected::equals)
				.count();
	}

	@Test
	void forceAndProtectRejectsDirectoriesAndMissingFiles(@TempDir Path directory) {
		assertThrows(IOException.class, () -> ImmutableFiles.protectAndForce(directory));
		assertThrows(IOException.class, () -> ImmutableFiles.protectAndForce(directory.resolve("missing")));
	}

	@Test
	void secondProtectOnTheSameStoreLeavesNoProbeFiles(@TempDir Path directory) throws IOException {
		Path first = Files.writeString(directory.resolve("a.bin"), "a", StandardCharsets.UTF_8);
		Path second = Files.writeString(directory.resolve("b.bin"), "b", StandardCharsets.UTF_8);
		try {
			ImmutableFiles.protect(first);
			ImmutableFiles.protect(second);
			try (Stream<Path> stream = Files.list(directory)) {
				assertTrue(stream.noneMatch(path -> path.getFileName().toString().startsWith(".read-only-probe-")));
			}
		} finally {
			ImmutableFiles.unprotect(first);
			ImmutableFiles.unprotect(second);
		}
	}

	@Test
	void everyIoErrorFromTheForceInvocationIsTerminal() throws Exception {
		for (var cause : List.of(new IOException("Input/output error"), new AccessDeniedException("sharing"), new ClosedByInterruptException())) {
			AtomicInteger calls = new AtomicInteger();
			try (var channel = new ForceChannel(cause, calls)) {
				var failure = assertThrows(ImmutableFiles.ForceFailedException.class, () -> ImmutableFiles.force(channel, Path.of("held.obj")));
				assertSame(cause, failure.getCause());
				assertEquals(1, calls.get());
				assertTrue(channel.metadata);
			} finally {
				Thread.interrupted();
			}
		}
	}

	@Test
	void aKnownPreCallInterruptNeverInvokesTheForceAndStaysRetryable() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		try (var channel = new ForceChannel(null, calls)) {
			Thread.currentThread().interrupt();
			assertThrows(ClosedByInterruptException.class, () -> ImmutableFiles.force(channel, Path.of("held.obj")));
			assertEquals(0, calls.get());
			assertTrue(Thread.currentThread().isInterrupted());
		} finally {
			Thread.interrupted();
		}
	}

	@Test
	void successfulForcesKeepTheSameSingleMetadataBarrier() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		try (var channel = new ForceChannel(null, calls)) {
			ImmutableFiles.force(channel, Path.of("held.obj"));
			assertEquals(1, calls.get());
			assertTrue(channel.metadata);
		}
	}

	/** A force call that reports the given error, so no real media fault or native code is needed. */
	private static final class ForceChannel extends FileChannel {
		private final IOException error;
		private final AtomicInteger calls;
		private boolean metadata;
		ForceChannel(IOException error, AtomicInteger calls) {
			this.error = error;
			this.calls = calls;
		}

		@Override
		public void force(boolean metadata) throws IOException {
			this.metadata = metadata;
			calls.incrementAndGet();
			if (error instanceof ClosedByInterruptException) Thread.currentThread().interrupt();
			if (error != null) throw error;
		}

		@Override
		protected void implCloseChannel() {}

		@Override
		public int read(ByteBuffer buffer) {
			throw new UnsupportedOperationException();
		}

		@Override
		public long read(ByteBuffer[] buffers, int offset, int length) {
			throw new UnsupportedOperationException();
		}

		@Override
		public int write(ByteBuffer buffer) {
			throw new UnsupportedOperationException();
		}

		@Override
		public long write(ByteBuffer[] buffers, int offset, int length) {
			throw new UnsupportedOperationException();
		}

		@Override
		public long position() {
			throw new UnsupportedOperationException();
		}

		@Override
		public FileChannel position(long position) {
			throw new UnsupportedOperationException();
		}

		@Override
		public long size() {
			throw new UnsupportedOperationException();
		}

		@Override
		public FileChannel truncate(long size) {
			throw new UnsupportedOperationException();
		}

		@Override
		public long transferTo(long position, long count, WritableByteChannel target) {
			throw new UnsupportedOperationException();
		}

		@Override
		public long transferFrom(ReadableByteChannel source, long position, long count) {
			throw new UnsupportedOperationException();
		}

		@Override
		public int read(ByteBuffer buffer, long position) {
			throw new UnsupportedOperationException();
		}

		@Override
		public int write(ByteBuffer buffer, long position) {
			throw new UnsupportedOperationException();
		}

		@Override
		public MappedByteBuffer map(MapMode mode, long position, long size) {
			throw new UnsupportedOperationException();
		}

		@Override
		public FileLock lock(long position, long size, boolean shared) {
			throw new UnsupportedOperationException();
		}

		@Override
		public FileLock tryLock(long position, long size, boolean shared) {
			throw new UnsupportedOperationException();
		}
	}
}
