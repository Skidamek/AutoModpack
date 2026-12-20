package pl.skidam.automodpack_core.delta;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;

/**
 * The ZIP facts a delta needs (PKWARE APPNOTE 4.3): where the central directory sits and what every entry declares.
 * Single-disk ZIP and Zip64 archives parse; per-entry Zip64 values are refused, because no mod or pack carries a 4 GiB
 * entry and the local offsets those entries hide are what the delta plans on.
 */
final class ZipDirectory {
	private static final int EOCD_SIGNATURE = 0x06054b50;
	private static final int ZIP64_LOCATOR_SIGNATURE = 0x07064b50;
	private static final int ZIP64_EOCD_SIGNATURE = 0x06064b50;
	private static final int CENTRAL_SIGNATURE = 0x02014b50;
	static final int LOCAL_SIGNATURE = 0x04034b50;
	static final int DESCRIPTOR_SIGNATURE = 0x08074b50;
	static final int LOCAL_HEADER_BYTES = 30;
	private static final int EOCD_BYTES = 22;
	private static final int ZIP64_LOCATOR_BYTES = 20;
	private static final int CENTRAL_HEADER_BYTES = 46;
	private static final long UNSET32 = 0xFFFFFFFFL;
	/** The EOCD is the last record and its comment is at most 64 KiB, so the signature lies within this many tail bytes. */
	static final int EOCD_SEARCH_BYTES = EOCD_BYTES + 0xFFFF;
	// Receipt: the largest central directory of 13 sampled Modrinth jars is cobblemon's 4.6 MB for 42_888 entries;
	// 64 MiB is a tripwire past any real archive, so a hostile tail cannot make the reader allocate without bound.
	private static final long MAX_DIRECTORY_BYTES = 64L * 1024 * 1024;

	/** Where the central directory sits in an archive. */
	record Location(long offset, long size, long entries) {}

	/** One central directory entry, the fields a local header and data descriptor are rebuilt from. */
	record Entry(
			byte[] name,
			int versionNeeded,
			int flags,
			int method,
			int time,
			int date,
			long crc,
			long compressedSize,
			long size,
			long localOffset,
			byte[] extra) {
		boolean dataDescriptor() {
			return (flags & 8) != 0;
		}
	}

	private ZipDirectory() {}

	/**
	 * Locates the central directory of an {@code archiveSize}-byte archive whose bytes from {@code readableFrom} on are in
	 * {@code channel}. Anything that is not one well-formed single-disk archive throws.
	 */
	static Location locate(FileChannel channel, long archiveSize, long readableFrom) throws IOException {
		long searchStart = Math.max(readableFrom, archiveSize - EOCD_SEARCH_BYTES);
		ByteBuffer tail = read(channel, searchStart, (int) (archiveSize - searchStart));
		int eocd = -1;
		for (int at = tail.limit() - EOCD_BYTES; at >= 0; at--) {
			if (tail.getInt(at) == EOCD_SIGNATURE
					&& at + EOCD_BYTES + (tail.getShort(at + 20) & 0xFFFF) == tail.limit()) {
				eocd = at;
				break;
			}
		}
		if (eocd < 0) throw new IOException("No end of central directory record");
		if (tail.getShort(eocd + 4) != 0 || tail.getShort(eocd + 6) != 0) throw new IOException("Multi-disk archive");
		long entries = tail.getShort(eocd + 10) & 0xFFFF;
		long size = tail.getInt(eocd + 12) & UNSET32;
		long offset = tail.getInt(eocd + 16) & UNSET32;
		long eocdOffset = searchStart + eocd;
		if (entries == 0xFFFF || size == UNSET32 || offset == UNSET32) {
			long locator = eocdOffset - ZIP64_LOCATOR_BYTES;
			if (locator < readableFrom) throw new IOException("Zip64 locator outside the readable tail");
			ByteBuffer located = read(channel, locator, ZIP64_LOCATOR_BYTES);
			if (located.getInt(0) != ZIP64_LOCATOR_SIGNATURE || located.getInt(4) != 0 || located.getInt(16) != 1) {
				throw new IOException("Malformed Zip64 locator");
			}
			long record = located.getLong(8);
			if (record < readableFrom || record > locator - 56) {
				throw new IOException("Zip64 record outside the readable tail");
			}
			ByteBuffer zip64 = read(channel, record, 56);
			if (zip64.getInt(0) != ZIP64_EOCD_SIGNATURE) throw new IOException("Malformed Zip64 end record");
			entries = zip64.getLong(32);
			size = zip64.getLong(40);
			offset = zip64.getLong(48);
			eocdOffset = record;
		}
		if (offset < 0 || size < 0 || size > MAX_DIRECTORY_BYTES || offset > eocdOffset - size) {
			throw new IOException("Central directory outside the archive");
		}
		return new Location(offset, size, entries);
	}

	/** Every entry of the directory {@code location} names, in directory order. */
	static List<Entry> entries(FileChannel channel, Location location) throws IOException {
		ByteBuffer directory = read(channel, location.offset(), (int) location.size());
		List<Entry> entries = new ArrayList<>();
		int at = 0;
		while (at + CENTRAL_HEADER_BYTES <= directory.limit() && directory.getInt(at) == CENTRAL_SIGNATURE) {
			int nameLength = directory.getShort(at + 28) & 0xFFFF;
			int extraLength = directory.getShort(at + 30) & 0xFFFF;
			int commentLength = directory.getShort(at + 32) & 0xFFFF;
			int end = at + CENTRAL_HEADER_BYTES + nameLength + extraLength + commentLength;
			if (end > directory.limit()) throw new IOException("Central directory entry past its directory");
			long compressedSize = directory.getInt(at + 20) & UNSET32;
			long size = directory.getInt(at + 24) & UNSET32;
			long localOffset = directory.getInt(at + 42) & UNSET32;
			if (compressedSize == UNSET32 || size == UNSET32 || localOffset == UNSET32) {
				throw new IOException("Per-entry Zip64 values");
			}
			if ((directory.getShort(at + 34) & 0xFFFF) != 0) throw new IOException("Multi-disk entry");
			int flags = directory.getShort(at + 8) & 0xFFFF;
			int method = directory.getShort(at + 10) & 0xFFFF;
			if ((flags & 1) != 0) throw new IOException("Encrypted archive entry");
			if (method != 0 && method != 8) throw new IOException("Unsupported compression method " + method);
			entries.add(
					new Entry(
							bytes(directory, at + CENTRAL_HEADER_BYTES, nameLength),
							directory.getShort(at + 6) & 0xFFFF, flags, method, directory.getShort(at + 12) & 0xFFFF,
							directory.getShort(at + 14) & 0xFFFF, directory.getInt(at + 16) & UNSET32, compressedSize,
							size, localOffset, bytes(directory, at + CENTRAL_HEADER_BYTES + nameLength, extraLength)));
			at = end;
		}
		if (entries.size() != location.entries()) throw new IOException("Central directory entry count mismatch");
		return entries;
	}

	/** Where an entry's compressed bytes start in its own archive, read from its real local header. */
	static long dataOffset(FileChannel channel, Entry entry) throws IOException {
		ByteBuffer header = read(channel, entry.localOffset(), LOCAL_HEADER_BYTES);
		if (header.getInt(0) != LOCAL_SIGNATURE) throw new IOException("No local header at " + entry.localOffset());
		return entry.localOffset() + LOCAL_HEADER_BYTES + (header.getShort(26) & 0xFFFF)
				+ (header.getShort(28) & 0xFFFF);
	}

	static ByteBuffer read(FileChannel channel, long position, int length) throws IOException {
		ByteBuffer buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
		while (buffer.hasRemaining()) {
			if (channel.read(buffer, position + buffer.position()) < 0) throw new IOException("Archive ends early");
		}
		return buffer.flip();
	}

	private static byte[] bytes(ByteBuffer buffer, int at, int length) {
		byte[] bytes = new byte[length];
		buffer.get(at, bytes);
		return bytes;
	}
}
