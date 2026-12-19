package pl.skidam.automodpack_core.protocol;

import java.net.InetSocketAddress;
import java.security.KeyStore;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * Whether a bootstrap file carries a pin. A pin outranks every later CA chain and record, so pinning a certificate
 * that a CA or an AMP1 record already vouches for only locks players out at its next rotation. Only this server's own
 * certificate is ever pinned; a remote one nothing vouches for refuses the export.
 */
public final class BootstrapPin {
	private BootstrapPin() {}

	/** {@code fingerprint} is the pin to export, null when {@code vouchedBy} names what already trusts the certificate. */
	public record Decision(String fingerprint, String vouchedBy) {}

	/** The built-in listener: judges the chain this process serves through the client's ladder, without connecting to itself. */
	public static CompletableFuture<Decision> forServedChain(
			X509Certificate[] chain,
			String originHost,
			String endpointHost) {
		return forServedChain(chain, originHost, endpointHost, null);
	}

	/** Tests inject the CA set; production passes null for the JDK's. */
	static CompletableFuture<Decision> forServedChain(
			X509Certificate[] chain,
			String originHost,
			String endpointHost,
			KeyStore trustStore) {
		if (chain == null || chain.length == 0) {
			return CompletableFuture.failedFuture(new IllegalArgumentException("No served certificate to judge"));
		}
		X509Certificate leaf = chain[0];
		CertificateException caFailure = null;
		try {
			// "UNKNOWN" is the auth type TLS 1.3 handshakes pass, so the key-usage check matches a real client's.
			Trust.trustManager(trustStore).checkServerTrusted(chain, "UNKNOWN");
			if (!CandidateTrustValidation.leafCoversOrigin(leaf, endpointHost)) {
				caFailure = new CertificateException("The certificate does not name the endpoint " + endpointHost);
			}
		} catch (CertificateException e) {
			caFailure = e;
		}
		return CandidateTrustValidation.vouch(leaf, chain, caFailure, originHost, endpointHost, () -> {})
				.thenApply(vouch -> switch (vouch.kind()) {
					case CA -> new Decision(null, "its CA chain covers " + originHost);
					case RECORD -> new Decision(null, "the AMP1 record for " + originHost + " matches it");
					case NONE -> pin(leaf);
					case REVOKED -> throw new IllegalArgumentException("The host certificate was revoked by its CA");
					case RECORD_MISMATCH -> throw new IllegalArgumentException(
							"The AMP1 record for " + originHost
									+ " names a different certificate; fix the record before exporting");
					case RECORD_MISCONFIGURED -> throw new IllegalArgumentException(
							"The AMP1 record for " + originHost + " is invalid: " + vouch.detail());
				});
	}

	/**
	 * An externally served endpoint: one unpinned handshake through the client's own ladder, with the player's step
	 * answered no. A finished handshake means a CA chain or record vouched. An unvouched certificate is pinned only when
	 * it is {@code ownFingerprint}, the certificate in this server's credentials: the TLS 1.3 handshake proved the
	 * endpoint holds its key, so no on-path attacker can present it. Anything else this server sees at a remote
	 * endpoint is unauthenticated, and pinning it would hand every player an attacker's certificate as law.
	 */
	public static CompletableFuture<Decision> probe(
			InetSocketAddress origin,
			InetSocketAddress endpoint,
			ModpackConnectionMode mode,
			String ownFingerprint) {
		return probe(
				origin, endpoint, mode, ownFingerprint,
				Deadline.after(NetworkTimings.probeBackstop(mode == ModpackConnectionMode.HOLEPUNCH)));
	}

	/** Test seam: the same probe under a caller-owned deadline. */
	static CompletableFuture<Decision> probe(
			InetSocketAddress origin,
			InetSocketAddress endpoint,
			ModpackConnectionMode mode,
			String ownFingerprint,
			Deadline deadline) {
		AtomicReference<String> unvouched = new AtomicReference<>();
		return DownloadClient
				.createAsyncForProbe(new ConnectionJsons.ConnectionInfo(origin, endpoint, mode, null), verify -> {
					unvouched.set(verify.certificateFingerprint());
					return CompletableFuture.completedFuture(false);
				}, deadline)
				.handle((client, error) -> {
					if (error == null) {
						client.close();
						return new Decision(
								null, "a CA chain or AMP1 record for " + origin.getHostString() + " vouches for it");
					}
					String presented = unvouched.get();
					if (presented == null) throw new CompletionException(Throwables.unwrap(error));
					if (presented.equals(ownFingerprint)) return new Decision(ownFingerprint, null);
					throw new IllegalArgumentException(
							"Nothing vouches for the certificate at " + AddressHelpers.formatAddress(endpoint)
									+ " and it is not this server's certificate; publish an AMP1 record for "
									+ origin.getHostString() + " or use a CA certificate that covers it");
				});
	}

	private static Decision pin(X509Certificate leaf) {
		try {
			return new Decision(NetUtils.getFingerprint(leaf), null);
		} catch (CertificateEncodingException e) {
			throw new IllegalArgumentException("Cannot fingerprint the certificate", e);
		}
	}
}
