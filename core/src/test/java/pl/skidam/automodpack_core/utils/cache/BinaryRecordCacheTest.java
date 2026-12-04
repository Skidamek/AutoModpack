package pl.skidam.automodpack_core.utils.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BinaryRecordCacheTest {
	private static final int MAGIC = 0x414D5043;

	@TempDir
	Path temporaryDirectory;

	@Test
	void newerFormatWrittenDuringReadIsNotOverwritten() throws Exception {
		Path seeded = temporaryDirectory.resolve("seeded.bin");
		writeCache(seeded, Map.of("alpha", "alpha", "beta", "beta"));
		Path cacheFile = temporaryDirectory.resolve("cache.bin");
		Files.copy(seeded, cacheFile);
		byte[] newer = newerFormatBytes();
		try (TestCache cache = TestCache.open(cacheFile, () -> write(cacheFile, newer))) {
			cache.writeRecord("gamma", "gamma");
		}

		assertArrayEquals(newer, Files.readAllBytes(cacheFile));
	}

	@Test
	void pendingWriteSurvivesANewerFormatThatLeavesTheDisk() throws Exception {
		Path cacheFile = temporaryDirectory.resolve("cache.bin");
		byte[] newer = newerFormatBytes();
		Files.write(cacheFile, newer);
		try (TestCache cache = TestCache.open(cacheFile)) {
			cache.writeRecord("alpha", "alpha");
			cache.flush();
			assertArrayEquals(newer, Files.readAllBytes(cacheFile));

			Files.delete(cacheFile);
			cache.flush();
			assertTrue(Files.exists(cacheFile), "the pending write must still be flushed once the newer file is gone");
		}

		Path restarted = temporaryDirectory.resolve("restarted.bin");
		Files.copy(cacheFile, restarted);
		try (TestCache cache = TestCache.open(restarted)) {
			assertEquals("alpha", cache.readRecord("alpha"));
		}
	}

	@Test
	void removingARecordPrunesItsUsedDay() throws Exception {
		Path cacheFile = temporaryDirectory.resolve("cache.bin");
		try (TestCache cache = TestCache.open(cacheFile)) {
			cache.writeRecord("alpha", "alpha");
			Map<String, Integer> usedDays = usedDays(cache);
			assertTrue(usedDays.containsKey("alpha"));

			cache.removeRecord("alpha");
			assertFalse(usedDays.containsKey("alpha"));
		}
	}

	@Test
	void pendingRecordKeepsItsUsedDayWhenFlushMergesAnotherWriter() throws Exception {
		Path initial = temporaryDirectory.resolve("initial.bin");
		writeCache(initial, Map.of("disk", "disk"));
		Path changed = temporaryDirectory.resolve("changed.bin");
		writeCache(changed, Map.of("disk2", "disk2"));
		Path cacheFile = temporaryDirectory.resolve("cache.bin");
		Files.copy(initial, cacheFile);
		try (TestCache cache = TestCache.open(cacheFile)) {
			cache.writeRecord("pending", "pending");
			Files.copy(changed, cacheFile, StandardCopyOption.REPLACE_EXISTING);
			cache.flush();
		}

		Path restarted = temporaryDirectory.resolve("restarted.bin");
		Files.copy(cacheFile, restarted);
		try (TestCache cache = TestCache.open(restarted)) {
			assertTrue(usedDays(cache).getOrDefault("pending", 0) > 0, "the pending write must keep the day it was used");
		}
	}

	private static void writeCache(Path cacheFile, Map<String, String> records) throws IOException {
		try (TestCache cache = TestCache.open(cacheFile)) {
			records.forEach(cache::writeRecord);
		}
	}

	private static byte[] newerFormatBytes() {
		return ByteBuffer.allocate(24).putInt(MAGIC).putInt(2).putInt(0).putInt(7).putLong(42).array();
	}

	private static void write(Path file, byte[] bytes) {
		try {
			Files.write(file, bytes);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Integer> usedDays(BinaryRecordCache<?> cache) throws ReflectiveOperationException {
		Field storeField = BinaryRecordCache.class.getDeclaredField("store");
		storeField.setAccessible(true);
		Object store = storeField.get(cache);
		Field usedDaysField = store.getClass().getDeclaredField("usedDays");
		usedDaysField.setAccessible(true);
		return (Map<String, Integer>) usedDaysField.get(store);
	}

	private static final class TestCache extends BinaryRecordCache<String> {
		private final Runnable afterRead;

		private TestCache(Path cacheFile, Runnable afterRead) {
			super(cacheFile, "test");
			this.afterRead = afterRead;
		}

		static TestCache open(Path cacheFile) {
			return open(cacheFile, null);
		}

		static TestCache open(Path cacheFile, Runnable afterRead) {
			TestCache cache = new TestCache(cacheFile, afterRead);
			cache.syncFromDisk();
			return cache;
		}

		@Override
		void afterReadFile() {
			if (afterRead != null) afterRead.run();
		}

		@Override
		protected int formatVersion() {
			return 1;
		}

		@Override
		protected void writeValue(DataOutputStream out, String record) throws IOException {
			writeString(out, record);
		}

		@Override
		protected String readValue(DataInputStream in) throws IOException {
			return readString(in);
		}

		@Override
		protected boolean belongsTo(String record, String key) {
			return record != null && record.equals(key);
		}

		@Override
		protected boolean releaseFromRegistry() {
			return true;
		}
	}
}
