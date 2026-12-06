package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

class JsonLinesTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void aReaderRacingARealAppendNeverCallsTheTornTailCorruption() throws Exception {
		String head = "{\"n\":1}";
		String tail = "{\"n\":2,\"pad\":\"" + "x".repeat(32_000) + "\"}";
		int split = tail.length() / 2;
		for (int iteration = 0; iteration < 750; iteration++) {
			Path file = temporaryDirectory.resolve("race-" + iteration + ".jsonl");
			Files.writeString(file, head + "\n", StandardCharsets.UTF_8);
			boolean holdTheTailOpen = iteration % 2 == 0;
			CountDownLatch partialAppend = new CountDownLatch(1);
			CountDownLatch read = new CountDownLatch(1);
			AtomicReference<Throwable> writerFailure = new AtomicReference<>();
			AtomicReference<Throwable> readerFailure = new AtomicReference<>();
			Thread writer = new Thread(() -> {
				try {
					if (holdTheTailOpen) {
						Files.writeString(file, tail.substring(0, split), StandardCharsets.UTF_8, StandardOpenOption.APPEND);
						partialAppend.countDown();
						read.await(30, TimeUnit.SECONDS);
						Files.writeString(file, tail.substring(split) + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
					} else {
						partialAppend.countDown();
						Files.writeString(file, tail + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
					}
				} catch (Throwable failure) {
					writerFailure.set(failure);
					partialAppend.countDown();
				}
			}, "journal-writer");
			Thread reader = new Thread(() -> {
				try {
					assertTrue(partialAppend.await(30, TimeUnit.SECONDS), "the concurrent append starts");
					List<JsonObject> entries = JsonLines.readIgnoringTornTail(file, "test", line -> JsonParser.parseString(line).getAsJsonObject());
					assertTrue(entries.size() == 1 || entries.size() == 2, "the intact prefix holds the head and at most the new entry");
					assertEquals(1, entries.get(0).get("n").getAsInt());
					if (entries.size() == 2) assertEquals(2, entries.get(1).get("n").getAsInt());
				} catch (Throwable failure) {
					readerFailure.set(failure);
				} finally {
					read.countDown();
				}
			}, "journal-reader");
			writer.start();
			reader.start();
			writer.join(30_000);
			reader.join(30_000);
			assertTrue(!writer.isAlive() && !reader.isAlive(), "both threads finish in iteration " + iteration);
			if (writerFailure.get() != null) throw new AssertionError("the writer failed in iteration " + iteration, writerFailure.get());
			if (readerFailure.get() != null) throw new AssertionError("the reader failed in iteration " + iteration, readerFailure.get());
		}
	}

	@Test
	void aLineAppendedDuringTheReadCountsAsATornTail() throws Exception {
		Path file = temporaryDirectory.resolve("journal.jsonl");
		String first = "{\"n\":1}";
		String second = "{\"n\":2,\"pad\":\"" + "x".repeat(20_000) + "\"}";
		Files.writeString(file, first + "\n" + second + "\n", StandardCharsets.UTF_8);
		AtomicBoolean appended = new AtomicBoolean();
		Function<String, JsonObject> parser = line -> {
			if (appended.compareAndSet(false, true)) {
				try {
					Files.writeString(file, "{\"n\":3,\"par", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
			}
			return JsonParser.parseString(line).getAsJsonObject();
		};
		List<JsonObject> entries = JsonLines.readIgnoringTornTail(file, "test", parser);
		assertEquals(2, entries.size());
		assertEquals(1, entries.get(0).get("n").getAsInt());
		assertEquals(2, entries.get(1).get("n").getAsInt());
	}
}
