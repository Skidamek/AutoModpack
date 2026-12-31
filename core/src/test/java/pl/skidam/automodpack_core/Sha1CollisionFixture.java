package pl.skidam.automodpack_core;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

import pl.skidam.automodpack_core.utils.HashUtils;

/** The first 320 bytes of the published SHAttered PDF pair: equal size and SHA-1, distinct SHA-512. */
public final class Sha1CollisionFixture {
	public static final byte[] A = load("/sha1-collision/collision-a.bin");
	public static final byte[] B = load("/sha1-collision/collision-b.bin");
	public static final String SHA1 = HashUtils.sha1(A);
	public static final String SHA512_A = HashUtils.sha512(A);
	public static final String SHA512_B = HashUtils.sha512(B);

	private Sha1CollisionFixture() {}

	public static byte[] withSuffix(byte[] prefix, byte[] suffix) {
		byte[] combined = new byte[prefix.length + suffix.length];
		System.arraycopy(prefix, 0, combined, 0, prefix.length);
		System.arraycopy(suffix, 0, combined, prefix.length, suffix.length);
		return combined;
	}

	private static byte[] load(String resource) {
		try (InputStream in = Objects.requireNonNull(
				Sha1CollisionFixture.class.getResourceAsStream(resource), "Missing fixture " + resource)) {
			return in.readAllBytes();
		} catch (IOException e) {
			throw new ExceptionInInitializerError(e);
		}
	}
}
