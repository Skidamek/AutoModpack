package pl.skidam.automodpack_core.utils;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;

/** Bit-exact CurseForge MurmurHash2 over whitespace-stripped bytes in one channel pass. */
public final class CurseForgeMurmur2 {
	private static final int MURMUR_M = 0x5bd1e995;
	private static final int MURMUR_R = 24;
	private static final int MURMUR_SEED = 1;
	private static final int STREAM_BUFFER = 32 * 1024;
	private static final long BYTE_ONES = 0x0101010101010101L;
	private static final long BYTE_HIGHS = 0x8080808080808080L;
	private static final VarHandle LITTLE_ENDIAN_LONGS = MethodHandles
			.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

	private CurseForgeMurmur2() {}

	public static String hash(FileChannel channel, long nonWhitespaceLength) throws IOException {
		byte[] array = new byte[STREAM_BUFFER];
		ByteBuffer buffer = ByteBuffer.wrap(array);
		long h = MURMUR_SEED ^ nonWhitespaceLength;
		long k = 0;
		int shift = 0;
		int bytesRead;
		while ((bytesRead = channel.read(buffer)) != -1) {
			int i = 0;
			while (i < bytesRead) {
				if (shift == 0 && i + 8 <= bytesRead) {
					long word = (long) LITTLE_ENDIAN_LONGS.get(array, i);
					if (whitespaceHighBits(word) == 0) {
						h = murmurMix(h, word & 0xFFFFFFFFL);
						h = murmurMix(h, word >>> 32);
						i += 8;
						continue;
					}
				}
				byte b = array[i++];
				if (isWhitespace(b)) continue;
				k |= (long) (b & 0xFF) << shift;
				shift += 8;
				if (shift == 32) {
					h = murmurMix(h, k);
					k = 0;
					shift = 0;
				}
			}
			buffer.clear();
		}
		if (shift > 0) {
			h ^= k;
			h = (h * MURMUR_M) & 0xFFFFFFFFL;
		}
		h ^= h >>> 13;
		h = (h * MURMUR_M) & 0xFFFFFFFFL;
		h ^= h >>> 15;
		return String.valueOf(h);
	}

	static long countNonWhitespace(byte[] array, int length) {
		long validLength = 0;
		int i = 0;
		while (i + 8 <= length) {
			long word = (long) LITTLE_ENDIAN_LONGS.get(array, i);
			if (whitespaceHighBits(word) == 0) {
				validLength += 8;
				i += 8;
				continue;
			}
			int end = i + 8;
			while (i < end) {
				if (!isWhitespace(array[i])) validLength++;
				i++;
			}
		}
		while (i < length) {
			if (!isWhitespace(array[i])) validLength++;
			i++;
		}
		return validLength;
	}

	private static long murmurMix(long h, long k) {
		k = (k * MURMUR_M) & 0xFFFFFFFFL;
		k ^= k >>> MURMUR_R;
		k = (k * MURMUR_M) & 0xFFFFFFFFL;
		h = (h * MURMUR_M) & 0xFFFFFFFFL;
		return h ^ k;
	}

	private static long whitespaceHighBits(long word) {
		return repeatedByteHighBits(word, 0x09) | repeatedByteHighBits(word, 0x0A) | repeatedByteHighBits(word, 0x0D)
				| repeatedByteHighBits(word, 0x20);
	}

	private static long repeatedByteHighBits(long word, int value) {
		long n = word ^ (BYTE_ONES * (value & 0xFF));
		return (n - BYTE_ONES) & ~n & BYTE_HIGHS;
	}

	private static boolean isWhitespace(byte b) {
		return b == 0x9 || b == 0xA || b == 0xD || b == 0x20;
	}
}
