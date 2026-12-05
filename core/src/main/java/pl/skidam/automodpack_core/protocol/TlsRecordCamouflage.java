package pl.skidam.automodpack_core.protocol;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Objects;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLKeyException;

/**
 * Masks TLS record headers on the post-handoff holepunch stream with zero outer framing. Vanilla's outer
 * {@code AES/CFB8} hides plaintext length prefixes; after the handoff to TLS 1.3 a raw record header
 * ({@code 17 03 03 ...}) would expose it, while a VarInt wrapper would leak a repeating prefix every ~16 KiB
 * (TLS 1.3's RFC 8446 fragment limit). Instead each five-byte header is XORed with a per-record AES-ECB
 * counter block keyed from the transport secret and direction, the payload streams untouched, and both peers
 * share the ordered stream and implicit counter (TLS 1.3's own AEAD nonce model). TLS stays the sole
 * confidentiality and authentication boundary; the wire adds zero framing bytes.
 */
final class TlsRecordCamouflage {
	static final int TLS_HEADER_LENGTH = 5;
	private static final int AES_BLOCK_LENGTH = 16;
	static final int MAX_RECORD_LENGTH = 16 * 1024 + 2048;
	private static final byte[] CLIENT_TO_SERVER = "AUTOMODPACK-TLS-HEADER-CTR/CLIENT-TO-SERVER".getBytes(StandardCharsets.UTF_8);
	private static final byte[] SERVER_TO_CLIENT = "AUTOMODPACK-TLS-HEADER-CTR/SERVER-TO-CLIENT".getBytes(StandardCharsets.UTF_8);

	private final Cipher maskCipher;
	private final byte[] header = new byte[TLS_HEADER_LENGTH];
	private final byte[] counterBlock = new byte[AES_BLOCK_LENGTH];
	private final byte[] maskBlock = new byte[AES_BLOCK_LENGTH];
	private int headerBytes;
	private int payloadRemaining;
	private long recordSequence;

	private TlsRecordCamouflage(byte[] maskKey) throws GeneralSecurityException {
		maskCipher = Cipher.getInstance("AES/ECB/NoPadding");
		maskCipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(Objects.requireNonNull(maskKey, "maskKey"), "AES"));
	}

	static Pair create(byte[] transportSecret, boolean client) throws SSLKeyException {
		Objects.requireNonNull(transportSecret, "transportSecret");
		try {
			byte[] outboundKey = key(transportSecret, client ? CLIENT_TO_SERVER : SERVER_TO_CLIENT);
			byte[] inboundKey = key(transportSecret, client ? SERVER_TO_CLIENT : CLIENT_TO_SERVER);
			return new Pair(new TlsRecordCamouflage(outboundKey), new TlsRecordCamouflage(inboundKey));
		} catch (GeneralSecurityException exception) {
			SSLKeyException failure = new SSLKeyException("Failed to initialize TLS record camouflage");
			failure.initCause(exception);
			throw failure;
		}
	}

	private static byte[] key(byte[] transportSecret, byte[] direction) throws GeneralSecurityException {
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec(transportSecret, "HmacSHA256"));
		return mac.doFinal(direction);
	}

	synchronized void encode(ByteBuffer input, ByteBuffer output) throws IOException {
		transform(input, output, true);
	}

	synchronized void decode(ByteBuffer input, ByteBuffer output) throws IOException {
		transform(input, output, false);
	}

	/** Number of partial header bytes buffered across calls (0..4), bounding output expansion on the next call. */
	int pendingHeaderBytes() {
		return headerBytes;
	}

	private void transform(ByteBuffer input, ByteBuffer output, boolean encode) throws IOException {
		while (input.hasRemaining()) {
			if (payloadRemaining > 0) {
				int copy = Math.min(input.remaining(), payloadRemaining);
				if (output.remaining() < copy) {
					throw new IOException("TLS record camouflage output buffer is too small");
				}
				int savedLimit = input.limit();
				input.limit(input.position() + copy);
				output.put(input);
				input.limit(savedLimit);
				payloadRemaining -= copy;
				continue;
			}
			int take = Math.min(input.remaining(), TLS_HEADER_LENGTH - headerBytes);
			input.get(header, headerBytes, take);
			headerBytes += take;
			if (headerBytes < TLS_HEADER_LENGTH) {
				return;
			}
			if (output.remaining() < TLS_HEADER_LENGTH) {
				throw new IOException("TLS record camouflage output buffer is too small");
			}
			computeMask(recordSequence++);
			if (encode) {
				validateHeader(header);
				payloadRemaining = recordLength(header);
				for (int index = 0; index < TLS_HEADER_LENGTH; index++) {
					output.put((byte) (header[index] ^ maskBlock[index]));
				}
			} else {
				for (int index = 0; index < TLS_HEADER_LENGTH; index++) {
					header[index] ^= maskBlock[index];
				}
				validateHeader(header);
				payloadRemaining = recordLength(header);
				output.put(header, 0, TLS_HEADER_LENGTH);
			}
			headerBytes = 0;
		}
	}

	private void computeMask(long sequence) throws IOException {
		long value = sequence;
		for (int index = AES_BLOCK_LENGTH - 1; index >= 8; index--) {
			counterBlock[index] = (byte) value;
			value >>>= 8;
		}
		try {
			maskCipher.doFinal(counterBlock, 0, AES_BLOCK_LENGTH, maskBlock, 0);
		} catch (GeneralSecurityException exception) {
			throw new IOException("TLS record header mask failed", exception);
		}
	}

	private static void validateHeader(byte[] header) throws IOException {
		int contentType = header[0] & 0xff;
		if (contentType < 20 || contentType > 24) {
			throw new IOException("invalid TLS record content type: " + contentType);
		}
		int version = ((header[1] & 0xff) << 8) | (header[2] & 0xff);
		if (version < 0x0300 || version > 0x0304) {
			throw new IOException("invalid TLS record version: " + Integer.toHexString(version));
		}
		if (recordLength(header) > MAX_RECORD_LENGTH) {
			throw new IOException("TLS record is too large");
		}
	}

	private static int recordLength(byte[] header) {
		return ((header[3] & 0xff) << 8) | (header[4] & 0xff);
	}

	record Pair(TlsRecordCamouflage outbound, TlsRecordCamouflage inbound) {}
}
