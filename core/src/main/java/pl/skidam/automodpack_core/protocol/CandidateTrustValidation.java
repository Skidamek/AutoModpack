package pl.skidam.automodpack_core.protocol;

import static pl.skidam.automodpack_core.protocol.NetUtils.TLS_CIPHERS;
import static pl.skidam.automodpack_core.protocol.NetUtils.TLS_PROTOCOL;
import static pl.skidam.automodpack_core.protocol.NetUtils.closeQuietly;
import static pl.skidam.automodpack_core.protocol.NetUtils.getFingerprint;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateParsingException;
import java.security.cert.CertificateRevokedException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.DnsPinResolver;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * The trust ladder: a saved pin is law; an unrevoked CA chain covering the typed host accepts before any DNS; a
 * published DNSSEC fingerprint decides what the CAs did not cover; the player decides the rest. A CA vouch or record is
 * never stored; acceptance pins the leaf into the session, so later handshakes pass without asking again.
 */
public final class CandidateTrustValidation {
	private static final Logger LOGGER = LogManager.getLogger(CandidateTrustValidation.class);

	public record Candidate(SSLSocket socket, CustomizableTrustManager trustManager, CustomizableTrustManager.SessionTrust sessionTrust, String originHost, String endpointHost,
			Function<X509Certificate, CompletableFuture<Boolean>> trustCallback) {}

	private CandidateTrustValidation() {}

	public static SSLContext newSslContext(CustomizableTrustManager trustManager) {
		try {
			SSLContext context = SSLContext.getInstance("TLSv1.3");
			context.init(null, new TrustManager[]{trustManager}, new SecureRandom());
			return context;
		} catch (NoSuchAlgorithmException | KeyManagementException e) {
			throw new RuntimeException("Failed to initialize SSLContext", e);
		}
	}

	public static SSLSocket wrapWithTls(Socket plainSocket, SSLContext context, String endpointHost, int endpointPort) throws IOException {
		SSLSocketFactory factory = context.getSocketFactory();
		SSLSocket sslSocket = (SSLSocket) factory.createSocket(plainSocket, endpointHost, endpointPort, true);
		sslSocket.setEnabledProtocols(new String[]{TLS_PROTOCOL});
		sslSocket.setEnabledCipherSuites(TLS_CIPHERS.toArray(String[]::new));

		SSLParameters parameters = new SSLParameters();
		parameters.setEndpointIdentificationAlgorithm("HTTPS");
		sslSocket.setSSLParameters(parameters);

		try {
			sslSocket.startHandshake();
			return sslSocket;
		} catch (IOException e) {
			closeQuietly(sslSocket);
			throw e;
		}
	}

	public static CompletableFuture<Void> validate(Candidate candidate) {
		CustomizableTrustManager trustManager = candidate.trustManager();
		CustomizableTrustManager.SessionTrust sessionTrust = candidate.sessionTrust();
		if (sessionTrust.isRevoked()) {
			closeQuietly(candidate.socket());
			return CompletableFuture.failedFuture(revokedByCa());
		}

		// A resumed handshake has no deferral: it may only present the pin or the leaf already accepted, or it is dropped.
		if (trustManager.getDeferredCertificate(candidate.socket()) == null) {
			X509Certificate[] resumed = peerChain(candidate);
			boolean acceptable = false;
			if (resumed != null) {
				try {
					acceptable = sessionTrust.pinMatches(resumed) || sessionTrust.acceptedMatches(resumed);
				} catch (CertificateEncodingException e) {
					acceptable = false;
				}
			}
			if (!acceptable) {
				candidate.socket().getSession().invalidate();
				closeQuietly(candidate.socket());
				return CompletableFuture.failedFuture(new IOException("Resumed a TLS session the trust ladder did not accept"));
			}
			return CompletableFuture.completedFuture(null);
		}

		if (trustManager.isPinMatched(candidate.socket())) return CompletableFuture.completedFuture(null);

		X509Certificate certificate = trustManager.getDeferredCertificate(candidate.socket());

		return judge(candidate, certificate).whenComplete((ignored, error) -> {
			candidate.trustManager().forget(candidate.socket());
			if (error != null) closeQuietly(candidate.socket());
		});
	}

	/** The ladder over one deferred certificate: pin, then CA vouch for the typed origin, then record, then player. */
	private static CompletableFuture<Void> judge(Candidate candidate, X509Certificate certificate) {
		if (candidate.sessionTrust().isRevoked()) return reject(candidate, revokedByCa());
		if (candidate.sessionTrust().hasConfiguredPin()) {
			try {
				return reject(candidate, candidate.sessionTrust().mismatch(certificate));
			} catch (CertificateEncodingException e) {
				return reject(candidate, new IOException("Cannot fingerprint the deferred certificate", e));
			}
		}
		CertificateException deferredFailure = candidate.trustManager().getDeferredFailure(candidate.socket());
		if (isRevocationFailure(deferredFailure)) return reject(candidate, revokedByCa());
		// No deferral failure means the CAs vouched; the SAN must cover the typed origin, and a CA revocation is final.
		if (deferredFailure == null && leafCoversOrigin(certificate, candidate.originHost())) {
			return LeafRevocation.check(certificate, peerChain(candidate), candidate.sessionTrust()::revoke).thenCompose(status -> switch (status) {
				case GOOD -> trustCaVouch(candidate, certificate);
				case REVOKED -> reject(candidate, revokedByCa());
				case UNKNOWN -> {
					LOGGER.warn("Cannot tell whether the CA revoked the certificate from {}; only a published record or the player can trust it", candidate.endpointHost());
					yield recordOrPlayer(candidate, certificate);
				}
			});
		}
		return recordOrPlayer(candidate, certificate);
	}

	private static boolean isRevocationFailure(Throwable failure) {
		for (Throwable current = failure; current != null; current = current.getCause()) {
			if (current instanceof CertificateRevokedException) return true;
		}
		return false;
	}

	private static CertificateRejectedException revokedByCa() {
		return new CertificateRejectedException(CertificateRejectedException.Reason.CA_REVOCATION);
	}

	private static CompletableFuture<Void> trustCaVouch(Candidate candidate, X509Certificate certificate) {
		try {
			candidate.sessionTrust().accept(certificate);
			LOGGER.info("Trusting the certificate from {} because its CA chain covers the origin {}", candidate.endpointHost(), candidate.originHost());
			return CompletableFuture.completedFuture(null);
		} catch (CertificateException e) {
			return reject(candidate, new IOException("Cannot fingerprint the CA-signed certificate", e));
		}
	}

	/** Whatever the CAs did not vouch for: a published DNSSEC fingerprint decides it, and without one the player does. */
	private static CompletableFuture<Void> recordOrPlayer(Candidate candidate, X509Certificate certificate) {
		return DnsPinResolver.resolvePinAsync(candidate.originHost()).thenCompose(result -> {
			if (result instanceof DnsPinResolver.Authoritative authoritative) {
				try {
					String fingerprint = getFingerprint(certificate);
					if (!authoritative.fingerprint().equals(fingerprint)) return reject(candidate, candidate.sessionTrust().mismatch(certificate));
					candidate.sessionTrust().accept(certificate);
					LOGGER.info("Trusting the certificate from {} because it matches the published DNSSEC fingerprint for {}", candidate.endpointHost(), candidate.originHost());
					return CompletableFuture.completedFuture(null);
				} catch (CertificateException e) {
					return reject(candidate, new IOException("Failed to validate the DNSSEC-pinned certificate", e));
				}
			}
			if (result instanceof DnsPinResolver.Misconfigured misconfigured) {
				return reject(candidate, new IOException("Invalid DNSSEC AutoModpack fingerprint for " + candidate.originHost() + ": " + misconfigured.reason()));
			}
			return requestManualTrust(candidate, certificate);
		});
	}

	/** Whether the leaf's SANs name the typed origin: exact dNSName, one-label wildcard, or the literal IP address. */
	static boolean leafCoversOrigin(X509Certificate certificate, String originHost) {
		Collection<List<?>> entries;
		try {
			entries = certificate == null ? null : certificate.getSubjectAlternativeNames();
		} catch (CertificateParsingException e) {
			return false;
		}
		if (entries == null) return false;
		for (List<?> entry : entries) {
			if (entry == null || entry.size() < 2 || !(entry.get(0) instanceof Integer nameType)) continue;
			Object value = entry.get(1);
			if (nameType == 2 && value instanceof String name && nameCoversOrigin(name, originHost)) return true;
			if (nameType == 7 && value instanceof String address && addressCoversOrigin(address, originHost)) return true;
		}
		return false;
	}

	/** IP origins match as addresses, since a short IPv6 form never textually equals a SAN's full form; no DNS here. */
	private static boolean addressCoversOrigin(String address, String originHost) {
		if (address.equalsIgnoreCase(originHost)) return true;
		if (!looksLikeIpLiteral(originHost)) return false;
		byte[] origin = parseAddress(originHost);
		if (origin == null) return false;
		byte[] san = parseAddress(address);
		return san != null && Arrays.equals(san, origin);
	}

	/** Whether the host holds only characters an IP literal can: hex digits, dots, and colons, with a dot or colon present. */
	private static boolean looksLikeIpLiteral(String host) {
		if (host.isEmpty()) return false;
		boolean separator = false;
		for (int i = 0; i < host.length(); i++) {
			char c = host.charAt(i);
			boolean hexOrSeparator = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == ':' || c == '.';
			if (!hexOrSeparator) return false;
			separator |= c == ':' || c == '.';
		}
		return separator; // every IPv4 literal has a dot and every IPv6 literal a colon, so hex hostnames never parse here
	}

	private static byte[] parseAddress(String host) {
		try {
			return InetAddress.getByName(host).getAddress();
		} catch (UnknownHostException e) {
			return null; // only reachable for malformed literals; a hostname never gets this far
		}
	}

	/** RFC 6125 identity matching: the whole name, or a wildcard in its leftmost label covering exactly one label. */
	private static boolean nameCoversOrigin(String name, String originHost) {
		String san = name.toLowerCase(Locale.ROOT);
		String origin = originHost.toLowerCase(Locale.ROOT);
		if (!san.startsWith("*.")) return san.equals(origin);
		String remainder = san.substring(1); // ".example.com"
		return origin.endsWith(remainder) && origin.indexOf('.') == origin.length() - remainder.length() && origin.length() > remainder.length();
	}

	private static CompletableFuture<Void> requestManualTrust(Candidate candidate, X509Certificate certificate) {
		if (candidate.trustCallback() == null) {
			CertificateException failure = candidate.trustManager().getDeferredFailure(candidate.socket());
			return reject(candidate, failure == null ? new IOException("Certificate is not trusted") : failure);
		}

		CompletableFuture<Boolean> decision;
		try {
			decision = Objects.requireNonNull(candidate.trustCallback().apply(certificate), "trust callback result");
		} catch (Exception e) {
			return reject(candidate, new IOException("Certificate trust callback failed", e));
		}

		return decision.handle((trusted, error) -> {
			if (error != null) {
				closeQuietly(candidate.socket());
				Throwable cause = Throwables.unwrap(error);
				if (cause instanceof CertificateTrustCancelledException cancelled) throw new CompletionException(cancelled);
				throw new CompletionException(new IOException("Certificate trust decision failed", cause));
			}
			if (!trusted) {
				candidate.socket().getSession().invalidate();
				closeQuietly(candidate.socket());
				throw new CompletionException(new CertificateRejectedException(CertificateRejectedException.Reason.PLAYER));
			}
			try {
				candidate.sessionTrust().accept(certificate);
				return null;
			} catch (CertificateException e) {
				closeQuietly(candidate.socket());
				throw new CompletionException(e);
			}
		});
	}

	private static X509Certificate[] peerChain(Candidate candidate) {
		try {
			Certificate[] peers = candidate.socket().getSession().getPeerCertificates();
			return peers instanceof X509Certificate[] certificates ? certificates : null;
		} catch (Throwable e) {
			return null;
		}
	}

	private static CompletableFuture<Void> reject(Candidate candidate, Throwable error) {
		// The condemned session dies with the verdict, so no later lane can resume past the ladder.
		candidate.socket().getSession().invalidate();
		closeQuietly(candidate.socket());
		return CompletableFuture.failedFuture(error);
	}
}
