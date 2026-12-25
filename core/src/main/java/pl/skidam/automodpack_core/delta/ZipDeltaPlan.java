package pl.skidam.automodpack_core.delta;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * How one target archive is rebuilt: its local headers and data descriptors written from the central directory, every
 * payload the old archive already holds copied from it, and only the rest fetched. Pure arithmetic over the two
 * directories; the target's SHA-1 is the ground truth that judges the result.
 */
final class ZipDeltaPlan {
	// Receipt (Phase 0 bench): a 12 MiB jar rebuilt from 81 sequential ranges ran 1.05x faster than a whole download,
	// at 21 ranges 3.69x, so the range count is capped. Sweeping 9 real version pairs (Modrinth, 1-140 MB): a 16 KiB gap
	// fetches no more than 64 KiB on any of them and iris 45% instead of 57%; a 32-range cap takes cobblemon from 20.7% to
	// 15.3% of its 140 MB while every smaller jar plans under 16 ranges anyway.
	static final long COALESCE_GAP_BYTES = 16 * 1024;
	static final int MAX_RANGES = 32;

	/** The payload identity two archives share: equal method, CRC and sizes. Receipt: across 13 real version pairs, every match held identical compressed bytes. */
	record Payload(int method, long crc, long compressedSize, long size) {
		static Payload of(ZipDirectory.Entry entry) {
			return new Payload(entry.method(), entry.crc(), entry.compressedSize(), entry.size());
		}
	}

	/** One reusable entry in the old archive and its exact local header+payload+descriptor span. */
	record BaseEntry(ZipDirectory.Entry entry, long localSpan) {
		boolean matchesExactLocal(ZipDirectory.Entry target, long targetSpan) {
			return localSpan == targetSpan && entry.versionNeeded() == target.versionNeeded()
					&& entry.flags() == target.flags() && entry.time() == target.time() && entry.date() == target.date()
					&& Arrays.equals(entry.name(), target.name());
		}
	}

	/**
	 * Where an old entry's payload starts, which only its local header on disk knows. Asked only for payloads copied
	 * without that header. Receipt: cobblemon reuses 45_692 entries, and reading every header held its range wave back
	 * about 550 ms on a cold HDD.
	 */
	@FunctionalInterface
	interface PayloadStart {
		long of(ZipDirectory.Entry entry) throws IOException;
	}

	/** {@code length} bytes copied from the old archive's {@code baseOffset} to the target's {@code targetOffset}. */
	record Copy(long targetOffset, long baseOffset, long length) {}

	/** Bytes written at {@code targetOffset} as they are. */
	record Literal(long targetOffset, byte[] bytes) {}

	final List<Literal> literals;
	final List<Copy> copies;
	/** Coalesced {@code [start, endExclusive)} ranges below the known tail, lowest first. */
	final List<long[]> fetches;

	private ZipDeltaPlan(List<Literal> literals, List<Copy> copies, List<long[]> fetches) {
		this.literals = literals;
		this.copies = copies;
		this.fetches = fetches;
	}

	/** Every byte the rebuild still pulls over the wire, the already-fetched tail from {@code knownFrom} included. */
	long wireBytes(long archiveSize, long knownFrom) {
		long bytes = archiveSize - knownFrom;
		for (long[] range : fetches) bytes += range[1] - range[0];
		return bytes;
	}

	/**
	 * Plans the bytes {@code [0, knownFrom)} of the target archive whose entries end at {@code directoryOffset}.
	 * {@code baseData} maps a payload to the old archive's entry holding the same compressed bytes. Entries out of order
	 * or overlapping throw: such an archive is refused, never guessed.
	 */
	static ZipDeltaPlan plan(
			List<ZipDirectory.Entry> target,
			long directoryOffset,
			long knownFrom,
			Map<Payload, BaseEntry> baseData,
			PayloadStart payloadStart) throws IOException {
		List<ZipDirectory.Entry> entries = new ArrayList<>(target);
		entries.sort(Comparator.comparingLong(ZipDirectory.Entry::localOffset));
		List<Literal> literals = new ArrayList<>();
		List<Copy> copies = new ArrayList<>();
		List<long[]> fetches = new ArrayList<>();
		long cursor = 0;
		for (int i = 0; i < entries.size(); i++) {
			ZipDirectory.Entry entry = entries.get(i);
			long start = entry.localOffset();
			long next = i + 1 < entries.size() ? entries.get(i + 1).localOffset() : directoryOffset;
			if (start < cursor || next < start) throw new IOException("Overlapping or out-of-order local entries");
			if (start > cursor) fetches.add(new long[]{cursor, start});
			BaseEntry base = baseData.get(Payload.of(entry));
			long span = next - start;
			if (base != null && base.matchesExactLocal(entry, span)) {
				// Exact local block reuse: preserves tool-specific LFH extra fields (e.g. 0x5455 / 0xCAFE) and data
				// descriptors byte for byte without synthesizing headers.
				copies.add(new Copy(start, base.entry().localOffset(), span));
			} else {
				int descriptor = descriptorBytes(entry, span);
				if (base == null || descriptor < 0) {
					fetches.add(new long[]{start, next});
				} else {
					byte[] header = localHeader(entry);
					long payloadAt = start + header.length;
					literals.add(new Literal(start, header));
					copies.add(new Copy(payloadAt, payloadStart.of(base.entry()), entry.compressedSize()));
					if (descriptor > 0) {
						literals.add(new Literal(payloadAt + entry.compressedSize(), descriptor(entry, descriptor)));
					}
				}
			}
			cursor = next;
		}
		if (cursor < directoryOffset) fetches.add(new long[]{cursor, directoryOffset});
		List<long[]> plannedFetches = cap(coalesce(clipRanges(fetches, knownFrom)));
		return new ZipDeltaPlan(
				excludeLiterals(clipLiterals(literals, knownFrom), plannedFetches),
				coalesceCopies(excludeCopies(clipCopies(copies, knownFrom), plannedFetches)), plannedFetches);
	}

	/**
	 * The data descriptor length the entry's span leaves room for once its local header mirrors the central one (local
	 * extra equal to central extra), or -1 when the span fits no such layout. Receipt: across 13 real Modrinth jars and
	 * packs, all 66_813 entries fit one of three layouts - no descriptor, the 12-byte one, or the signed 16-byte one
	 * {@code ZipOutputStream} writes - and the rebuilt header and descriptor matched the archive byte for byte.
	 */
	static int descriptorBytes(ZipDirectory.Entry entry, long span) {
		long gap = span - ZipDirectory.LOCAL_HEADER_BYTES - entry.name().length - entry.extra().length
				- entry.compressedSize();
		if (!entry.dataDescriptor()) return gap == 0 ? 0 : -1;
		return gap == 12 || gap == 16 ? (int) gap : -1;
	}

	/** The local header the central entry implies; a descriptor-carrying entry leaves its CRC and sizes zero. */
	static byte[] localHeader(ZipDirectory.Entry entry) {
		boolean deferred = entry.dataDescriptor();
		ByteBuffer header = ByteBuffer
				.allocate(ZipDirectory.LOCAL_HEADER_BYTES + entry.name().length + entry.extra().length)
				.order(ByteOrder.LITTLE_ENDIAN);
		header.putInt(ZipDirectory.LOCAL_SIGNATURE)
				.putShort((short) entry.versionNeeded())
				.putShort((short) entry.flags())
				.putShort((short) entry.method())
				.putShort((short) entry.time())
				.putShort((short) entry.date())
				.putInt(deferred ? 0 : (int) entry.crc())
				.putInt(deferred ? 0 : (int) entry.compressedSize())
				.putInt(deferred ? 0 : (int) entry.size())
				.putShort((short) entry.name().length)
				.putShort((short) entry.extra().length)
				.put(entry.name())
				.put(entry.extra());
		return header.array();
	}

	static byte[] descriptor(ZipDirectory.Entry entry, int length) {
		ByteBuffer descriptor = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
		if (length == 16) descriptor.putInt(ZipDirectory.DESCRIPTOR_SIGNATURE);
		return descriptor.putInt((int) entry.crc())
				.putInt((int) entry.compressedSize())
				.putInt((int) entry.size())
				.array();
	}

	private static List<long[]> clipRanges(List<long[]> ranges, long knownFrom) {
		List<long[]> clipped = new ArrayList<>();
		for (long[] range : ranges) {
			long end = Math.min(range[1], knownFrom);
			if (range[0] < end) clipped.add(new long[]{range[0], end});
		}
		return clipped;
	}

	private static List<Literal> clipLiterals(List<Literal> literals, long knownFrom) {
		List<Literal> clipped = new ArrayList<>();
		for (Literal literal : literals) {
			long room = knownFrom - literal.targetOffset();
			if (room <= 0) continue;
			clipped.add(
					room >= literal.bytes().length ? literal
							: new Literal(literal.targetOffset(), Arrays.copyOf(literal.bytes(), (int) room)));
		}
		return clipped;
	}

	private static List<Copy> clipCopies(List<Copy> copies, long knownFrom) {
		List<Copy> clipped = new ArrayList<>();
		for (Copy copy : copies) {
			long length = Math.min(copy.length(), knownFrom - copy.targetOffset());
			if (length > 0) clipped.add(new Copy(copy.targetOffset(), copy.baseOffset(), length));
		}
		return clipped;
	}

	/** Drops any literal covered by a coalesced fetch range so local writes and network fetches are strictly disjoint. */
	private static List<Literal> excludeLiterals(List<Literal> literals, List<long[]> fetches) {
		if (fetches.isEmpty() || literals.isEmpty()) return literals;
		List<Literal> out = new ArrayList<>(literals.size());
		int f = 0;
		for (Literal literal : literals) {
			long start = literal.targetOffset();
			long end = start + literal.bytes().length;
			while (f < fetches.size() && fetches.get(f)[1] <= start) f++;
			if (f < fetches.size() && fetches.get(f)[0] < end) continue;
			out.add(literal);
		}
		return out;
	}

	/** Drops any copy covered by a coalesced fetch range so local copies and network fetches never touch the same bytes. */
	private static List<Copy> excludeCopies(List<Copy> copies, List<long[]> fetches) {
		if (fetches.isEmpty() || copies.isEmpty()) return copies;
		List<Copy> out = new ArrayList<>(copies.size());
		int f = 0;
		for (Copy copy : copies) {
			long start = copy.targetOffset();
			long end = start + copy.length();
			while (f < fetches.size() && fetches.get(f)[1] <= start) f++;
			if (f < fetches.size() && fetches.get(f)[0] < end) continue;
			out.add(copy);
		}
		return out;
	}

	/** Merges adjacent copies whose target and base offsets are both contiguous into one bulk transferFrom call. */
	static List<Copy> coalesceCopies(List<Copy> copies) {
		if (copies.size() <= 1) return copies;
		List<Copy> merged = new ArrayList<>(copies.size());
		Copy cur = copies.get(0);
		for (int i = 1; i < copies.size(); i++) {
			Copy next = copies.get(i);
			if (cur.targetOffset() + cur.length() == next.targetOffset()
					&& cur.baseOffset() + cur.length() == next.baseOffset()) {
				cur = new Copy(cur.targetOffset(), cur.baseOffset(), cur.length() + next.length());
			} else {
				merged.add(cur);
				cur = next;
			}
		}
		merged.add(cur);
		return merged;
	}

	/** Joins ranges whose gap is at most {@link #COALESCE_GAP_BYTES}; the input is sorted and disjoint. */
	static List<long[]> coalesce(List<long[]> ranges) {
		List<long[]> merged = new ArrayList<>();
		for (long[] range : ranges) {
			long[] last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
			if (last != null && range[0] - last[1] <= COALESCE_GAP_BYTES) last[1] = Math.max(last[1], range[1]);
			else merged.add(range.clone());
		}
		return merged;
	}

	/** Keeps the {@code MAX_RANGES - 1} widest gaps as splits and fetches across every other one: the fewest extra bytes. */
	static List<long[]> cap(List<long[]> ranges) {
		if (ranges.size() <= MAX_RANGES) return ranges;
		Integer[] gaps = new Integer[ranges.size() - 1];
		for (int i = 0; i < gaps.length; i++) gaps[i] = i;
		Arrays.sort(gaps, Comparator.comparingLong((Integer i) -> ranges.get(i + 1)[0] - ranges.get(i)[1]).reversed());
		boolean[] split = new boolean[gaps.length];
		for (int i = 0; i < MAX_RANGES - 1; i++) split[gaps[i]] = true;
		List<long[]> capped = new ArrayList<>();
		long start = ranges.get(0)[0];
		for (int i = 0; i < ranges.size(); i++) {
			if (i == gaps.length || split[i]) {
				capped.add(new long[]{start, ranges.get(i)[1]});
				if (i < gaps.length) start = ranges.get(i + 1)[0];
			}
		}
		return capped;
	}
}
