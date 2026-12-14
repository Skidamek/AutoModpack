package pl.skidam.automodpack_core.signing;

/** Both halves of one hybrid signature over the same message: a DER {@code SHA384withECDSA} signature and a raw FIPS 204 ML-DSA-65 signature. */
public record HybridSignature(byte[] classical, byte[] pq) {
	public HybridSignature {
		classical = classical.clone();
		pq = pq.clone();
	}

	@Override
	public byte[] classical() {
		return classical.clone();
	}

	@Override
	public byte[] pq() {
		return pq.clone();
	}
}
