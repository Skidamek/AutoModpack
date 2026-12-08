package pl.skidam.automodpack_core.json;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.fs.DurableFiles;

class AppendLogTest {
	@TempDir
	Path temporaryDirectory;

	private static final Function<String, Integer> PARSER = line -> {
		JsonObject object = JsonParser.parseString(line).getAsJsonObject();
		if (object.has("ahead")) throw new AppendLog.SchemaAheadException("ahead");
		if (!object.has("value")) throw new IllegalArgumentException("no value");
		return object.get("value").getAsInt();
	};

	private Path file(String name) {
		return temporaryDirectory.resolve(name);
	}

	private AppendLog log(String name, AppendLog.Fate fate) {
		return new AppendLog(file(name), "Test log", fate);
	}

	@Test
	void invalidUtf8InsideAnEarlierLineIsCorruptForEveryReader() throws Exception {
		byte[] original = concat(
				"{\"value\":1}\n{\"value\":2,\"n\":\"".getBytes(StandardCharsets.UTF_8), new byte[]{(byte) 0xC3, 0x28},
				"\"}\n{\"value\":3}\n".getBytes(StandardCharsets.UTF_8));
		Path observed = file("observed.jsonl");
		Files.write(observed, original);
		AppendLog.UnusableContentException failure = assertThrows(
				AppendLog.UnusableContentException.class,
				() -> new AppendLog(observed, "Test log", AppendLog.Fate.UNIQUE).observe(PARSER));
		assertEquals(12, failure.offset());

		Path rebuildable = file("rebuildable.jsonl");
		Files.write(rebuildable, original);
		assertTrue(new AppendLog(rebuildable, "Test log", AppendLog.Fate.REBUILDABLE).read(PARSER).isEmpty());
		assertFalse(Files.exists(rebuildable, LinkOption.NOFOLLOW_LINKS));
		assertEquals(1, asides(rebuildable).size());
		assertArrayEquals(original, Files.readAllBytes(asides(rebuildable).get(0)));

		Path unique = file("unique.jsonl");
		Files.write(unique, original);
		assertEquals(List.of(1), new AppendLog(unique, "Test log", AppendLog.Fate.UNIQUE).read(PARSER));
		assertArrayEquals("{\"value\":1}\n".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(unique));
		assertEquals(1, asides(unique).size());
		assertArrayEquals(original, Files.readAllBytes(asides(unique).get(0)));
	}

	@Test
	void aCompleteTailWithoutNewlineIsAnEntry() throws Exception {
		Path path = file("tail.jsonl");
		Files.write(path, "{\"value\":1}\n{\"value\":2}".getBytes(StandardCharsets.UTF_8));
		AppendLog log = log("tail.jsonl", AppendLog.Fate.UNIQUE);
		assertEquals(List.of(1, 2), log.observe(PARSER));
		assertEquals(List.of(1, 2), log.read(PARSER));
		assertTrue(Files.readString(path, StandardCharsets.UTF_8).endsWith("}\n"));
	}

	@Test
	void onlyTheLastUnterminatedLineIsTorn() throws Exception {
		Path truncated = file("truncated.jsonl");
		Files.write(truncated, "{\"value\":1}\n{\"value\":2".getBytes(StandardCharsets.UTF_8));
		assertEquals(List.of(1), log("truncated.jsonl", AppendLog.Fate.UNIQUE).read(PARSER));
		assertArrayEquals("{\"value\":1}\n".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(truncated));

		Path cutCharacter = file("cut-character.jsonl");
		Files.write(
				cutCharacter,
				concat("{\"value\":1}\n{\"value\":\"".getBytes(StandardCharsets.UTF_8), new byte[]{(byte) 0xC3}));
		assertEquals(List.of(1), log("cut-character.jsonl", AppendLog.Fate.UNIQUE).read(PARSER));
		assertArrayEquals("{\"value\":1}\n".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(cutCharacter));

		byte[] malformed = "{\"value\":1}\n{\"value\":2\n{\"value\":3}\n".getBytes(StandardCharsets.UTF_8);
		Path rebuildable = file("malformed-rebuildable.jsonl");
		Files.write(rebuildable, malformed);
		assertTrue(new AppendLog(rebuildable, "Test log", AppendLog.Fate.REBUILDABLE).read(PARSER).isEmpty());
		assertFalse(Files.exists(rebuildable, LinkOption.NOFOLLOW_LINKS));
		assertEquals(1, asides(rebuildable).size());

		Path unique = file("malformed-unique.jsonl");
		Files.write(unique, malformed);
		assertEquals(List.of(1), new AppendLog(unique, "Test log", AppendLog.Fate.UNIQUE).read(PARSER));
		assertArrayEquals("{\"value\":1}\n".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(unique));
	}

	@Test
	void aContractBreakOnTheTailIsCorruptionNotATornWrite() throws Exception {
		byte[] original = "{\"value\":1}\n{\"nope\":2}".getBytes(StandardCharsets.UTF_8);
		Path unique = file("contract-unique.jsonl");
		Files.write(unique, original);
		assertEquals(List.of(1), new AppendLog(unique, "Test log", AppendLog.Fate.UNIQUE).read(PARSER));
		assertArrayEquals("{\"value\":1}\n".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(unique));
		assertEquals(1, asides(unique).size());
		assertArrayEquals(original, Files.readAllBytes(asides(unique).get(0)));

		Path rebuildable = file("contract-rebuildable.jsonl");
		Files.write(rebuildable, original);
		assertTrue(new AppendLog(rebuildable, "Test log", AppendLog.Fate.REBUILDABLE).read(PARSER).isEmpty());
		assertFalse(Files.exists(rebuildable, LinkOption.NOFOLLOW_LINKS));
		assertEquals(1, asides(rebuildable).size());
	}

	@Test
	void appendNeverDropsACompleteTail() throws Exception {
		Path path = file("append-contract.jsonl");
		Files.write(path, "{\"nope\":2}".getBytes(StandardCharsets.UTF_8));
		log("append-contract.jsonl", AppendLog.Fate.UNIQUE).append(Map.of("value", 3));
		assertEquals("{\"nope\":2}\n{\"value\":3}\n", Files.readString(path, StandardCharsets.UTF_8));
	}

	@Test
	void appendRepairsOnlyATornTail() throws Exception {
		Path path = file("append-torn.jsonl");
		Files.write(path, "{\"value\":1}\n{\"val".getBytes(StandardCharsets.UTF_8));
		log("append-torn.jsonl", AppendLog.Fate.UNIQUE).append(Map.of("value", 2));
		assertEquals("{\"value\":1}\n{\"value\":2}\n", Files.readString(path, StandardCharsets.UTF_8));
	}

	@Test
	void appendReadsOnlyTheTail() throws Exception {
		Path path = file("append-tail-only.jsonl");
		byte[] original = concat(
				"{\"value\":1}\n".getBytes(StandardCharsets.UTF_8), new byte[]{(byte) 0xFF},
				"\n{\"value\":2}\n".getBytes(StandardCharsets.UTF_8));
		Files.write(path, original);
		byte[] prefix = Arrays.copyOf(original, 16);
		log("append-tail-only.jsonl", AppendLog.Fate.UNIQUE).append(Map.of("value", 3));
		assertTrue(asides(path).isEmpty());
		byte[] updated = Files.readAllBytes(path);
		assertArrayEquals(prefix, Arrays.copyOf(updated, 16));
		assertArrayEquals(original, Arrays.copyOf(updated, original.length));
		assertEquals(
				"{\"value\":3}\n",
				new String(updated, original.length, updated.length - original.length, StandardCharsets.UTF_8));
	}

	@Test
	void schemaAheadFailsInPlaceForAUniqueLog() throws Exception {
		byte[] original = "{\"value\":1}\n{\"ahead\":true}\n".getBytes(StandardCharsets.UTF_8);
		Path unique = file("ahead-unique.jsonl");
		Files.write(unique, original);
		AppendLog uniqueLog = new AppendLog(unique, "Test log", AppendLog.Fate.UNIQUE);
		IOException failure = assertThrows(IOException.class, () -> uniqueLog.read(PARSER));
		assertTrue(failure.getMessage().contains("newer AutoModpack"));
		assertArrayEquals(original, Files.readAllBytes(unique));
		assertTrue(asides(unique).isEmpty());
		IOException observed = assertThrows(IOException.class, () -> uniqueLog.observe(PARSER));
		assertTrue(observed.getMessage().contains("newer AutoModpack"));
		assertTrue(asides(unique).isEmpty());

		Path rebuildable = file("ahead-rebuildable.jsonl");
		Files.write(rebuildable, original);
		assertTrue(new AppendLog(rebuildable, "Test log", AppendLog.Fate.REBUILDABLE).read(PARSER).isEmpty());
		assertFalse(Files.exists(rebuildable, LinkOption.NOFOLLOW_LINKS));
		assertEquals(1, asides(rebuildable).size());
	}

	@Test
	void aUniqueLogWhoseFirstLineIsCorruptIsSetAsideWhole() throws Exception {
		byte[] original = "{\"nope\":1}\n{\"value\":2}\n".getBytes(StandardCharsets.UTF_8);
		Path path = file("first-line.jsonl");
		Files.write(path, original);
		assertTrue(log("first-line.jsonl", AppendLog.Fate.UNIQUE).read(PARSER).isEmpty());
		assertFalse(Files.exists(path, LinkOption.NOFOLLOW_LINKS));
		assertEquals(1, asides(path).size());
		assertArrayEquals(original, Files.readAllBytes(asides(path).get(0)));
	}

	@Test
	void nonRegularPathsAreUnusable() throws Exception {
		Path directory = temporaryDirectory.resolve("directory.jsonl");
		Files.createDirectory(directory);
		assertThrows(
				AppendLog.UnusableContentException.class,
				() -> new AppendLog(directory, "Test log", AppendLog.Fate.UNIQUE).observe(PARSER));
		assertThrows(
				AppendLog.UnusableContentException.class,
				() -> new AppendLog(directory, "Test log", AppendLog.Fate.UNIQUE).append(Map.of("value", 1)));
		assertTrue(new AppendLog(directory, "Test log", AppendLog.Fate.UNIQUE).read(PARSER).isEmpty());
		assertFalse(Files.exists(directory, LinkOption.NOFOLLOW_LINKS));
		assertEquals(1, asides(directory).size());

		Path rebuilableDirectory = temporaryDirectory.resolve("directory-rebuildable.jsonl");
		Files.createDirectory(rebuilableDirectory);
		assertTrue(new AppendLog(rebuilableDirectory, "Test log", AppendLog.Fate.REBUILDABLE).read(PARSER).isEmpty());
		assertFalse(Files.exists(rebuilableDirectory, LinkOption.NOFOLLOW_LINKS));
		assertEquals(1, asides(rebuilableDirectory).size());

		Path symlink = temporaryDirectory.resolve("symlink.jsonl");
		symlink(symlink, temporaryDirectory.resolve("symlink-target.json"));
		assertThrows(
				AppendLog.UnusableContentException.class,
				() -> new AppendLog(symlink, "Test log", AppendLog.Fate.UNIQUE).observe(PARSER));
		assertThrows(
				AppendLog.UnusableContentException.class,
				() -> new AppendLog(symlink, "Test log", AppendLog.Fate.UNIQUE).append(Map.of("value", 1)));
		assertTrue(new AppendLog(symlink, "Test log", AppendLog.Fate.REBUILDABLE).read(PARSER).isEmpty());
		assertFalse(Files.exists(symlink, LinkOption.NOFOLLOW_LINKS));
		assertEquals(1, asides(symlink).size());
	}

	@Test
	void missingAndEmptyFilesReadAsEmpty() throws Exception {
		Path missing = file("missing.jsonl");
		assertTrue(new AppendLog(missing, "Test log", AppendLog.Fate.UNIQUE).read(PARSER).isEmpty());
		assertFalse(Files.exists(missing.resolveSibling("missing.jsonl.lock"), LinkOption.NOFOLLOW_LINKS));

		Path empty = file("empty.jsonl");
		Files.createFile(empty);
		assertTrue(new AppendLog(empty, "Test log", AppendLog.Fate.UNIQUE).read(PARSER).isEmpty());
		assertEquals(0, Files.size(empty));
	}

	@Test
	void observerRacingRealAppendsSeesOnlyPrefixes() throws Exception {
		Path path = file("race.jsonl");
		AppendLog log = new AppendLog(path, "Test log", AppendLog.Fate.UNIQUE);
		int total = 300;
		AtomicReference<Throwable> writerFailure = new AtomicReference<>();
		CountDownLatch start = new CountDownLatch(1);
		Thread writer = new Thread(() -> {
			try {
				start.await();
				for (int index = 0; index < total; index++) log.append(Map.of("value", index));
			} catch (Throwable failure) {
				writerFailure.set(failure);
			}
		}, "append-log-writer");
		writer.start();
		start.countDown();
		while (writer.isAlive()) {
			List<Integer> observed = log.observe(PARSER);
			for (int index = 0; index < observed.size(); index++) {
				assertEquals(index, observed.get(index), "the observation is a prefix of the log");
			}
		}
		writer.join(TimeUnit.SECONDS.toMillis(30));
		assertFalse(writer.isAlive(), "the writer completes");
		if (writerFailure.get() != null) throw new AssertionError("the writer failed", writerFailure.get());
		assertEquals(total, log.observe(PARSER).size());
	}

	@Test
	void aLineAppendedDuringTheReadIsOutsideTheSnapshot() throws Exception {
		Path path = file("during-read.jsonl");
		String first = "{\"value\":1}";
		String second = "{\"value\":2,\"pad\":\"" + "x".repeat(20_000) + "\"}";
		Files.writeString(path, first + "\n" + second + "\n", StandardCharsets.UTF_8);
		AtomicBoolean appended = new AtomicBoolean();
		Function<String, JsonObject> parser = line -> {
			if (appended.compareAndSet(false, true)) {
				try {
					Files.writeString(path, "{\"value\":3,\"par", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
			}
			return JsonParser.parseString(line).getAsJsonObject();
		};
		List<JsonObject> entries = new AppendLog(path, "Test log", AppendLog.Fate.UNIQUE).observe(parser);
		assertEquals(2, entries.size());
		assertEquals(1, entries.get(0).get("value").getAsInt());
		assertEquals(2, entries.get(1).get("value").getAsInt());
	}

	@Test
	void rewriteReplacesEveryLine() throws Exception {
		Path path = file("rewrite.jsonl");
		AppendLog log = new AppendLog(path, "Test log", AppendLog.Fate.UNIQUE);
		log.append(Map.of("value", 1));
		log.append(Map.of("value", 2));
		log.rewrite(List.of(Map.of("value", 3), Map.of("value", 4), Map.of("value", 5)));
		assertEquals(List.of(3, 4, 5), log.read(PARSER));
		assertEquals(
				ConfigTools.COMPACT.toJson(Map.of("value", 3)) + "\n" + ConfigTools.COMPACT.toJson(Map.of("value", 4))
						+ "\n" + ConfigTools.COMPACT.toJson(Map.of("value", 5)) + "\n",
				Files.readString(path, StandardCharsets.UTF_8));
	}

	@Test
	void parseCompleteRefusesATornTail() throws Exception {
		byte[] original = "{\"value\":1}\n{\"val".getBytes(StandardCharsets.UTF_8);
		Path path = file("complete.jsonl");
		Files.write(path, original);
		assertThrows(AppendLog.UnusableContentException.class, () -> AppendLog.parseComplete(path, "Test log", PARSER));
		assertArrayEquals(original, Files.readAllBytes(path));
	}

	private List<Path> asides(Path path) throws IOException {
		String prefix = path.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER;
		try (var entries = Files.list(path.getParent())) {
			return entries.filter(candidate -> candidate.getFileName().toString().startsWith(prefix)).toList();
		}
	}

	private static byte[] concat(byte[]... parts) {
		int total = 0;
		for (byte[] part : parts) total += part.length;
		byte[] combined = new byte[total];
		int offset = 0;
		for (byte[] part : parts) {
			System.arraycopy(part, 0, combined, offset, part.length);
			offset += part.length;
		}
		return combined;
	}

	private void symlink(Path link, Path target) throws IOException {
		Files.writeString(target, "{\"value\":5}", StandardCharsets.UTF_8);
		try {
			Files.createSymbolicLink(link, target);
		} catch (UnsupportedOperationException | FileSystemException unavailable) {
			Assumptions.assumeTrue(false, "Symbolic links are unavailable: " + unavailable);
		}
	}
}
