package pl.skidam.automodpack_core.delta;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Threads;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * Rebuilds a ZIP object from an older version of it already in the store: the target's tail is fetched for its central
 * directory, every entry payload the old archive holds is copied from it under headers rebuilt from that directory,
 * and only the remaining ranges cross the wire. Nothing is served or stored for it, so any HTTP/1.1 Range host works.
 * The target SHA-1 judges the result; a refusal at any step leaves the caller's whole download as the path.
 */
public final class ZipDelta {
	private static final Logger LOGGER = LogManager.getLogger(ZipDelta.class);
	private static final ExecutorService COPY_EXECUTOR = Executors
			.newCachedThreadPool(Threads.daemon("AutoModpackDeltaCopy-%d"));

	/** Below this a whole download is one round trip of a few hundred kilobytes; the delta pays at least two round trips. */
	public static final long MIN_BYTES = 1024 * 1024;
	// Receipt (430 live Modrinth updates, 2026-12-25): the target's directory outgrew the old one plus this headroom, an
	// eighth of it up to 64 KiB and 16 KiB more, in 12 updates, each costing one more round trip. A fixed 256 KiB tail
	// missed 102 and fetched twice the spare bytes. The largest directory of 207 jars was 28% of its archive, so a third
	// bounds what an old archive with a far larger directory can waste.
	static final long TAIL_HEADROOM_BYTES = 16 * 1024;
	static final long MAX_TAIL_GROWTH_BYTES = 64 * 1024;
	// A rebuild pulling 70% of the object saves too little to pay its extra round trips; past it the plan is refused
	// before any body range is sent.
	static final double MAX_WIRE_FRACTION = 0.7;

	/** Fetches every {@code [start, endExclusive)} range of the target into the rebuild file at the same offsets. */
	@FunctionalInterface
	public interface RangeFetcher {
		void fetch(List<long[]> ranges) throws IOException, InterruptedException;
	}

	// Receipt (netem grid over live Modrinth, 2026-12-18): a rebuild spends about 2.2 round trips (the tail probe, then
	// one range wave) where a whole download spends about 1, so it loses only while the whole file would arrive within
	// the round trips it adds. At +250 ms and 100 Mbit cloth-config (1.1 MB) rebuilt in 570 ms against 367 whole and jei
	// (7.1 MB) tied at 882 against 874; at 2 Mbit every pair rebuilt 2 to 12 times faster. A whole transfer of 1.5 round
	// trips is the break-even at the 55 to 95% reuse those real updates showed.
	static final double MIN_TRANSFER_ROUND_TRIPS = 1.5;

	private ZipDelta() {}

	/**
	 * Whether a rebuild should beat downloading {@code size} bytes whole on a link measured at this per-file rate and
	 * minimum round trip. A link not measured yet tries the rebuild, which costs little on any link that would not
	 * profit.
	 */
	public static boolean pays(long size, double bytesPerSecond, long roundTripNanos) {
		if (bytesPerSecond <= 0 || roundTripNanos <= 0) return true;
		return size / bytesPerSecond * 1e9 >= MIN_TRANSFER_ROUND_TRIPS * roundTripNanos;
	}

	/** Whether {@code path} names an archive large enough for a rebuild to beat a whole download. */
	public static boolean eligible(String path, long size) {
		String lower = path.toLowerCase(Locale.ROOT);
		return size >= MIN_BYTES && (lower.endsWith(".jar") || lower.endsWith(".zip") || lower.endsWith(".mrpack")
				|| lower.endsWith(".litemod"));
	}

	/**
	 * Builds the {@code size}-byte object {@code sha1} into {@code output} from {@code base}; returns how many bytes came
	 * from the base, or -1 when the plan saves too little or the result does not verify. A malformed archive or a failed
	 * fetch throws. {@code output} holds the verified object only on a non-negative return.
	 */
	public static long build(Path base, Path output, long size, String sha1, RangeFetcher fetcher)
			throws IOException, InterruptedException {
		Files.deleteIfExists(output);
		long knownFrom;
		ZipDeltaPlan plan;
		try (FileChannel old = FileChannel.open(base, StandardOpenOption.READ)) {
			ZipDirectory.Location oldLocation = ZipDirectory.locate(old, old.size(), 0);
			List<ZipDirectory.Entry> oldEntries = ZipDirectory.entries(old, oldLocation);
			knownFrom = size - tailProbe(old.size() - oldLocation.offset(), size);
			fetcher.fetch(List.of(new long[]{knownFrom, size}));
			try (FileChannel rebuilt = FileChannel.open(output, StandardOpenOption.READ)) {
				ZipDirectory.Location location = ZipDirectory.locate(rebuilt, size, knownFrom);
				if (location.offset() < knownFrom) {
					fetcher.fetch(List.of(new long[]{location.offset(), knownFrom}));
					knownFrom = location.offset();
				}
				List<ZipDirectory.Entry> entries = ZipDirectory.entries(rebuilt, location);
				plan = ZipDeltaPlan.plan(
						entries, location.offset(), knownFrom, baseData(oldEntries, oldLocation.offset(), entries),
						entry -> ZipDirectory.dataOffset(old, entry));
			}
		}
		long wire = plan.wireBytes(size, knownFrom);
		Path label = output.getParent() != null ? output.getParent().getFileName() : output.getFileName();
		if (wire >= MAX_WIRE_FRACTION * size) {
			LOGGER.debug("ZIP delta of {} would fetch {} of {} bytes; downloading it whole", label, wire, size);
			return -1;
		}
		// Local copies/literals and coalesced fetches are strictly disjoint, so overlap local disk IO with network RTT.
		boolean hasLocal = !plan.literals.isEmpty() || !plan.copies.isEmpty();
		if (hasLocal && !plan.fetches.isEmpty()) {
			CompletableFuture<Void> localWrite = CompletableFuture.runAsync(() -> {
				try {
					write(base, output, plan);
				} catch (IOException e) {
					throw new CompletionException(e);
				}
			}, COPY_EXECUTOR);
			try {
				fetcher.fetch(plan.fetches);
			} finally {
				// Always drain the local write handle before returning or throwing so Windows NTFS can delete output.
				awaitWriteQuietly(localWrite);
			}
			rethrowWriteFailure(localWrite);
		} else {
			if (hasLocal) write(base, output, plan);
			if (!plan.fetches.isEmpty()) fetcher.fetch(plan.fetches);
		}
		String built = HashUtils.hashFile(output);
		if (!built.equals(sha1)) {
			LOGGER.warn("ZIP delta of {} rebuilt {} instead; downloading it whole", label, built);
			return -1;
		}
		return size - wire;
	}

	/** How much of the target's end to ask for first: the old archive's directory and end records, plus room to grow. */
	static long tailProbe(long oldTailBytes, long size) {
		long growth = Math.min(oldTailBytes / 8, MAX_TAIL_GROWTH_BYTES);
		return Math.min(oldTailBytes + growth + TAIL_HEADROOM_BYTES, size / 3);
	}

	/** The old archive's entry behind each payload the target names; {@code oldDirectoryOffset} ends the last one. */
	static Map<ZipDeltaPlan.Payload, ZipDeltaPlan.BaseEntry> baseData(
			List<ZipDirectory.Entry> oldEntries,
			long oldDirectoryOffset,
			List<ZipDirectory.Entry> target) {
		Set<ZipDeltaPlan.Payload> wanted = new HashSet<>();
		for (ZipDirectory.Entry entry : target) wanted.add(ZipDeltaPlan.Payload.of(entry));
		Map<ZipDeltaPlan.Payload, ZipDeltaPlan.BaseEntry> data = new HashMap<>();
		List<ZipDirectory.Entry> ordered = new ArrayList<>(oldEntries);
		ordered.sort(Comparator.comparingLong(ZipDirectory.Entry::localOffset));
		for (int i = 0; i < ordered.size(); i++) {
			ZipDirectory.Entry entry = ordered.get(i);
			ZipDeltaPlan.Payload payload = ZipDeltaPlan.Payload.of(entry);
			if (!wanted.contains(payload) || data.containsKey(payload)) continue;
			long next = i + 1 < ordered.size() ? ordered.get(i + 1).localOffset() : oldDirectoryOffset;
			data.put(payload, new ZipDeltaPlan.BaseEntry(entry, next - entry.localOffset()));
		}
		return data;
	}

	private static void awaitWriteQuietly(CompletableFuture<Void> future) {
		boolean interrupted = false;
		while (true) {
			try {
				future.get();
				break;
			} catch (InterruptedException e) {
				interrupted = true;
			} catch (ExecutionException ignored) {
				break;
			}
		}
		if (interrupted) Thread.currentThread().interrupt();
	}

	private static void rethrowWriteFailure(CompletableFuture<Void> future) throws IOException {
		if (!future.isCompletedExceptionally()) return;
		try {
			future.get();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted while finishing local delta copy", e);
		} catch (ExecutionException e) {
			Throwable cause = Throwables.unwrap(e);
			throw cause instanceof IOException io ? io : new IOException("Local delta copy failed", cause);
		}
	}

	private static void write(Path base, Path output, ZipDeltaPlan plan) throws IOException {
		try (FileChannel rebuilt = FileChannel.open(output, StandardOpenOption.WRITE);
				FileChannel old = FileChannel.open(base, StandardOpenOption.READ)) {
			for (ZipDeltaPlan.Literal literal : plan.literals) {
				ByteBuffer bytes = ByteBuffer.wrap(literal.bytes());
				while (bytes.hasRemaining()) rebuilt.write(bytes, literal.targetOffset() + bytes.position());
			}
			for (ZipDeltaPlan.Copy copy : plan.copies) {
				long done = 0;
				while (done < copy.length()) {
					old.position(copy.baseOffset() + done);
					long moved = rebuilt.transferFrom(old, copy.targetOffset() + done, copy.length() - done);
					if (moved <= 0) throw new IOException("Old archive ended inside a copied payload");
					done += moved;
				}
			}
		}
	}
}
