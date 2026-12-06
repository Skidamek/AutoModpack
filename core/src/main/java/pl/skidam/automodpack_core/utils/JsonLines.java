package pl.skidam.automodpack_core.utils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonParseException;

/**
 * Line-oriented JSON file mechanics shared by append-only journals: strict line parsing with torn-tail crash
 * recovery. A crash or power cut mid-append tears the final line, so the tolerant read truncates to the intact
 * prefix and restores a missing trailing newline; anything unparsable earlier is real corruption.
 */
public final class JsonLines {
	private static final Logger LOGGER = LogManager.getLogger(JsonLines.class);

	/** Unusable *content*, not a locked or missing file: callers may aside the evidence. Physical IO stays a plain {@link IOException}. */
	public static final class UnusableContentException extends IOException {
		private final int lineNumber;

		public UnusableContentException(int lineNumber, String message, Throwable cause) {
			super(message, cause);
			this.lineNumber = lineNumber;
		}

	}

	/** Receives one parsed line; an IO failure aborts the read and propagates to the caller. */
	@FunctionalInterface
	public interface LineConsumer<T> {
		void accept(T value) throws IOException;
	}

	private JsonLines() {}

	/**
	 * Reads every line of an append-only JSON lines file through {@code parser}. A {@link JsonParseException} on the
	 * final line is a torn write when {@code tolerateTornTail} is set and is repaired away; a parser
	 * {@link IllegalArgumentException} is an entry-contract break and is corruption anywhere, tail included.
	 */
	public static <T> List<T> read(Path file, String description, Function<String, T> parser, boolean tolerateTornTail) throws IOException {
		return read(file, description, parser, tolerateTornTail, tolerateTornTail);
	}

	/** Reads the intact prefix and leaves the file as it is: a torn final line is ignored in memory, never repaired, for readers that may race a locked append. */
	public static <T> List<T> readIgnoringTornTail(Path file, String description, Function<String, T> parser) throws IOException {
		return read(file, description, parser, true, false);
	}

	/**
	 * Same read and torn-tail contract as {@link #read}, but hands each value to {@code consumer} instead of collecting
	 * them, so a rewrite of a long timeline never holds the whole file.
	 */
	public static <T> void readEach(Path file, String description, Function<String, T> parser, boolean tolerateTornTail, LineConsumer<T> consumer) throws IOException {
		read(file, description, parser, tolerateTornTail, tolerateTornTail, consumer);
	}

	private static <T> List<T> read(Path file, String description, Function<String, T> parser, boolean tolerateTornTail, boolean repair) throws IOException {
		List<T> values = new ArrayList<>();
		read(file, description, parser, tolerateTornTail, repair, values::add);
		return List.copyOf(values);
	}

	private static <T> void read(Path file, String description, Function<String, T> parser, boolean tolerateTornTail, boolean repair, LineConsumer<T> consumer) throws IOException {
		if (!Files.exists(file)) return;
		long sizeAtStart = Files.size(file);
		boolean endsWithNewline = endsWithNewline(file, sizeAtStart);
		int accepted = 0;
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(boundedPrefix(Files.newInputStream(file), sizeAtStart),
				StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)))) {
			String line = reader.readLine();
			while (line != null) {
				String next = reader.readLine();
				if (!line.isBlank()) {
					try {
						consumer.accept(parser.apply(line));
						accepted++;
					} catch (IllegalArgumentException e) {
						// A line that parses as JSON but breaks the entry contract is real corruption, never a torn write - even at the tail.
						throw new UnusableContentException(accepted + 1, "Corrupt " + description + " line " + (accepted + 1) + " in " + file, e);
					} catch (JsonParseException e) {
						boolean finalLine = next == null && !endsWithNewline;
						if (!finalLine || !tolerateTornTail) throw new UnusableContentException(accepted + 1, "Malformed " + description + " line " + (accepted + 1) + " in " + file, e);
						if (!repair) return;
						LOGGER.warn("{} {} ends in a torn line after {} intact entries; dropping the last bytes and keeping the intact prefix", description, file, accepted);
						truncate(file, finalLineStart(file));
						return;
					}
				}
				line = next;
			}
		}
		if (repair && Files.size(file) > 0 && !endsWithNewline(file, Files.size(file))) {
			// A crash can land after the entry's bytes but before its newline; the entry parsed fine, so restore the newline before the next append fuses two entries into one line.
			Files.writeString(file, "\n", StandardCharsets.UTF_8, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
		}
	}

	/** Caps the stream to the byte prefix present when the read began, so a concurrent multi-write append cannot split one line across two readLine calls. */
	private static InputStream boundedPrefix(InputStream delegate, long limit) {
		return new InputStream() {
			private long remaining = limit;

			@Override
			public int read() throws IOException {
				if (remaining <= 0) return -1;
				int value = delegate.read();
				if (value >= 0) remaining--;
				return value;
			}

			@Override
			public int read(byte[] buffer, int offset, int length) throws IOException {
				if (remaining <= 0) return -1;
				int allowed = (int) Math.min(length, remaining);
				int read = delegate.read(buffer, offset, allowed);
				if (read > 0) remaining -= read;
				return read;
			}

			@Override
			public void close() throws IOException {
				delegate.close();
			}
		};
	}

	private static boolean endsWithNewline(Path file, long size) throws IOException {
		if (size <= 0) return false;
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
			ByteBuffer last = ByteBuffer.allocate(1);
			while (last.hasRemaining()) {
				int read = channel.read(last, size - 1);
				if (read < 0) return false;
			}
			return last.get(0) == '\n';
		}
	}

	/** Byte offset just past the last newline, which is where a torn final line begins. */
	private static long finalLineStart(Path file) throws IOException {
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
			long size = channel.size();
			ByteBuffer buffer = ByteBuffer.allocate(8192);
			long position = size;
			while (position > 0) {
				int wanted = (int) Math.min(buffer.capacity(), position);
				position -= wanted;
				buffer.clear().limit(wanted);
				int read = 0;
				while (read < wanted) {
					int count = channel.read(buffer, position + read);
					if (count < 0) break;
					read += count;
				}
				for (int index = read - 1; index >= 0; index--) if (buffer.get(index) == '\n') return position + index + 1;
			}
			return 0;
		}
	}

	/** Repairs the torn tail away, so later appends and the served file start from the intact prefix. */
	private static void truncate(Path file, long intactBytes) throws IOException {
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
			channel.truncate(intactBytes);
			channel.force(true);
		}
	}

	/** Appends one line durably: the bytes reach stable storage before the call returns, so a crash never corrupts the journal head. */
	public static void appendLine(Path file, String line) throws IOException {
		Files.createDirectories(file.getParent());
		Files.writeString(file, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
			channel.force(true);
		}
	}
}
