package pl.skidam.automodpack_core.protocol;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.EllipticCurve;

/** Prime-curve EC point math the JCA does not expose: the public point behind a private scalar, and the curve equation check. */
public final class EcPublicKeys {
	private static final BigInteger THREE = BigInteger.valueOf(3);

	private EcPublicKeys() {}

	/** The public key d·G of a prime-curve EC private key, on the private key's own curve parameters. */
	public static ECPublicKey derive(ECPrivateKey key) throws GeneralSecurityException {
		ECParameterSpec params = key.getParams();
		if (!(params.getCurve().getField() instanceof ECFieldFp field)) {
			throw new GeneralSecurityException("only a prime-curve EC private key has a derivable public point");
		}
		BigInteger scalar = key.getS().mod(params.getOrder());
		if (scalar.signum() == 0) throw new GeneralSecurityException("EC private key scalar is zero");
		ECPoint q = multiply(params.getGenerator(), scalar, params.getCurve().getA(), field.getP());
		if (q == null) throw new GeneralSecurityException("EC public point is at infinity");
		return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(q, params));
	}

	/** Whether {@code point} is a finite point of the prime curve in {@code params}: reduced coordinates satisfying y² = x³ + ax + b. */
	public static boolean isOnCurve(ECPoint point, ECParameterSpec params) {
		EllipticCurve curve = params.getCurve();
		if (point == null || point.equals(ECPoint.POINT_INFINITY)) return false;
		if (!(curve.getField() instanceof ECFieldFp field)) return false;
		BigInteger p = field.getP();
		BigInteger x = point.getAffineX();
		BigInteger y = point.getAffineY();
		if (x.signum() < 0 || x.compareTo(p) >= 0 || y.signum() < 0 || y.compareTo(p) >= 0) return false;
		BigInteger left = y.multiply(y).mod(p);
		BigInteger right = x.multiply(x).add(curve.getA()).multiply(x).add(curve.getB()).mod(p);
		return left.equals(right);
	}

	/**
	 * {@code scalar · generator} in affine coordinates; null at infinity. Not constant time: it runs once per load on
	 * this machine's own key. Never reuse on a peer-timed secret.
	 */
	private static ECPoint multiply(ECPoint generator, BigInteger scalar, BigInteger a, BigInteger p) {
		ECPoint result = null;
		ECPoint addend = generator;
		for (int bit = 0; bit < scalar.bitLength(); bit++) {
			if (scalar.testBit(bit)) result = add(result, addend, a, p);
			addend = twice(addend, a, p);
		}
		return result;
	}

	private static ECPoint add(ECPoint first, ECPoint second, BigInteger a, BigInteger p) {
		if (first == null) return second;
		if (second == null) return first;
		BigInteger x1 = first.getAffineX();
		BigInteger y1 = first.getAffineY();
		BigInteger x2 = second.getAffineX();
		BigInteger y2 = second.getAffineY();
		if (x1.equals(x2)) return y1.equals(y2) ? twice(first, a, p) : null;
		BigInteger lambda = y2.subtract(y1).multiply(x2.subtract(x1).mod(p).modInverse(p)).mod(p);
		BigInteger x3 = lambda.multiply(lambda).subtract(x1).subtract(x2).mod(p);
		BigInteger y3 = lambda.multiply(x1.subtract(x3)).subtract(y1).mod(p);
		return new ECPoint(x3, y3);
	}

	private static ECPoint twice(ECPoint point, BigInteger a, BigInteger p) {
		if (point == null || point.getAffineY().signum() == 0) return null;
		BigInteger x = point.getAffineX();
		BigInteger y = point.getAffineY();
		BigInteger lambda = x.multiply(x).multiply(THREE).add(a).multiply(y.shiftLeft(1).modInverse(p)).mod(p);
		BigInteger x3 = lambda.multiply(lambda).subtract(x.shiftLeft(1)).mod(p);
		BigInteger y3 = lambda.multiply(x.subtract(x3)).subtract(y).mod(p);
		return new ECPoint(x3, y3);
	}
}
