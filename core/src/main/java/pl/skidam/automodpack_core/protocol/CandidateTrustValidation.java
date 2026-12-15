package pl.skidam.automodpack_core.protocol;

import static pl.skidam.automodpack_core.protocol.NetUtils.TLS_CIPHERS;
import static pl.skidam.automodpack_core.protocol.NetUtils.TLS_PROTOCOL;
import static pl.skidam.automodpack_core.protocol.NetUtils.closeQuietly;
import static pl.skidam.automodpack_core.protocol.NetUtils.getFingerprint;

import java.io.IOException;
import java.net.Socket;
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
import java.util.concurrent.CompletableFuture;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * The trust ladder: a saved pin is law; an unrevoked CA chain covering the typed host vouches for the TLS lane while
 * still consulting DNS for a published {@code amp2} signing pin when none is known yet; a published DNS fingerprint
 * decides what the CAs did not cover; the player decides the rest. A CA vouch or DNSSEC record is never stored, while
 * an unsigned DNS {@code amp2} record only supplies the signing pin (never vouching for a TLS leaf) and is saved once
 * {@code /head.sig} verifies. Acceptance pins the leaf into the session, so later handshakes pass without asking again.
 * When the origin's signing pin is known, a saved pin is only the first rung: a changed leaf climbs the rest of the
 * ladder, and one nothing vouched for stays up {@link LaneTrust#UNBOUND} instead: its content is verified by the signed
 * head, and it never carries the download secret.
 */
public final class CandidateTrustValidation {
	private static final Logger LOGGER = LogManager.getLogger(CandidateTrustValidation.class);

	public record Candidate(
			SSLSocket socket,
			CustomizableTrustManager trustManager,
			CustomizableTrustManager.SessionTrust sessionTrust,
			String originHost,
			String endpointHost,
			boolean playerDecides) {}

	/** Where the ladder left one live lane: bound to the origin's identity, up but unbound, or waiting on the player's Verify step. */
	public enum Verdict {
		BOUND, UNBOUND, PLAYER
	}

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

	public static SSLSocket wrapWithTls(Socket plainSocket, SSLContext context, String endpointHost, int endpointPort)
			throws IOException {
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

	public static CompletableFuture<Verdict> validate(Candidate candidate) {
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
			if (acceptable) return CompletableFuture.completedFuture(Verdict.BOUND);
			// An unbound lane's session resumes unbound: resumption never reaches the accepted set.
			if (sessionTrust.signingPin() != null) return CompletableFuture.completedFuture(Verdict.UNBOUND);
			candidate.socket().getSession().invalidate();
			closeQuietly(candidate.socket());
			return CompletableFuture
					.failedFuture(new IOException("Resumed a TLS session the trust ladder did not accept"));
		}

		if (trustManager.isPinMatched(candidate.socket())) {
			trustManager.forget(candidate.socket());
			return CompletableFuture.completedFuture(Verdict.BOUND);
		}

		X509Certificate certificate = trustManager.getDeferredCertificate(candidate.socket());

		return judge(candidate, certificate).whenComplete((ignored, error) -> {
			candidate.trustManager().forget(candidate.socket());
			if (error != null) closeQuietly(candidate.socket());
		});
	}

	/** The ladder over one deferred certificate: pin, then CA vouch for the typed origin, then record, then player. */
	private static CompletableFuture<Verdict> judge(Candidate candidate, X509Certificate certificate) {
		if (candidate.sessionTrust().isRevoked()) return reject(candidate, revokedByCa());
		// Under a known signing pin a changed leaf is a TLS change, not an identity change: the ladder below still decides.
		if (candidate.sessionTrust().hasConfiguredPin() && candidate.sessionTrust().signingPin() == null) {
			try {
				return reject(candidate, candidate.sessionTrust().mismatch(certificate));
			} catch (CertificateEncodingException e) {
				return reject(candidate, new IOException("Cannot fingerprint the deferred certificate", e));
			}
		}
		CertificateException deferredFailure = candidate.trustManager().getDeferredFailure(candidate.socket());
		boolean checkDnsSigningPin = candidate.sessionTrust().signingPin() == null;
		return vouch(
				certificate, peerChain(candidate), deferredFailure, candidate.originHost(), candidate.endpointHost(),
				checkDnsSigningPin, candidate.sessionTrust()::revoke)
				.thenCompose(vouch -> resolveVouch(candidate, certificate, vouch));
	}

	/** Turns a post-pin vouch into the lane verdict: a known signing pin lets a stale DNS record fall through to {@link Verdict#UNBOUND}. */
	static CompletableFuture<Verdict> resolveVouch(Candidate candidate, X509Certificate certificate, Vouch vouch) {
		String recordKind = vouch.dnssec() ? "DNSSEC" : "DNS";
		return switch (vouch.kind()) {
			case CA -> {
				candidate.sessionTrust().adoptSigningPin(vouch.signingPin(), !vouch.dnssec());
				yield accept(candidate, certificate, "its CA chain covers the origin " + candidate.originHost());
			}
			case RECORD -> {
				candidate.sessionTrust().adoptSigningPin(vouch.signingPin(), !vouch.dnssec());
				yield accept(
						candidate, certificate,
						"it matches the published " + recordKind + " fingerprint for " + candidate.originHost());
			}
			case REVOKED -> reject(candidate, revokedByCa());
			case RECORD_MISMATCH -> {
				candidate.sessionTrust().adoptSigningPin(vouch.signingPin(), !vouch.dnssec());
				if (candidate.sessionTrust().signingPin() != null) {
					yield CompletableFuture.completedFuture(Verdict.UNBOUND);
				}
				try {
					yield reject(candidate, candidate.sessionTrust().mismatch(certificate));
				} catch (CertificateEncodingException e) {
					yield reject(
							candidate,
							new IOException("Failed to validate the " + recordKind + "-pinned certificate", e));
				}
			}
			case RECORD_MISCONFIGURED -> {
				if (candidate.sessionTrust().signingPin() != null) {
					yield CompletableFuture.completedFuture(Verdict.UNBOUND);
				}
				yield reject(
						candidate,
						new IOException(
								"Invalid " + recordKind + " AutoModpack fingerprint for " + candidate.originHost()
										+ ": " + vouch.detail()));
			}
			case NONE -> {
				candidate.sessionTrust().adoptSigningPin(vouch.signingPin(), !vouch.dnssec());
				if (candidate.sessionTrust().signingPin() != null) {
					yield CompletableFuture.completedFuture(Verdict.UNBOUND);
				}
				if (candidate.playerDecides()) yield CompletableFuture.completedFuture(Verdict.PLAYER);
				CertificateException failure = candidate.trustManager().getDeferredFailure(candidate.socket());
				yield reject(candidate, failure == null ? new IOException("Certificate is not trusted") : failure);
			}
		};
	}

	private static CertificateRejectedException revokedByCa() {
		return new CertificateRejectedException(CertificateRejectedException.Reason.CA_REVOCATION);
	}

	private static CompletableFuture<Verdict> accept(Candidate candidate, X509Certificate certificate, String because) {
		CustomizableTrustManager.SessionTrust sessionTrust = candidate.sessionTrust();
		try {
			if (sessionTrust.hasConfiguredPin() && sessionTrust.signingPin() != null) {
				sessionTrust.rebind(getFingerprint(certificate));
			} else {
				sessionTrust.accept(certificate);
			}
		} catch (CertificateException e) {
			return reject(candidate, new IOException("Cannot fingerprint the vouched certificate", e));
		}
		LOGGER.info("Trusting the certificate from {} because {}", candidate.endpointHost(), because);
		return CompletableFuture.completedFuture(Verdict.BOUND);
	}

	/**
	 * What a ladder step after the pin concluded about a certificate nobody pinned; {@code detail} carries a misconfigured
	 * record's reason, {@code signingPin} the {@code amp2} fingerprint the record step found, if any, and {@code dnssec}
	 * whether DNSSEC authenticated that record.
	 */
	record Vouch(Kind kind, String detail, String signingPin, boolean dnssec) {
		enum Kind {
			CA, RECORD, NONE, REVOKED, RECORD_MISMATCH, RECORD_MISCONFIGURED
		}

		static Vouch of(Kind kind) {
			return new Vouch(kind, null, null, false);
		}
	}

	/**
	 * The ladder below the pin, shared by every caller that must agree with a first connection: an unrevoked CA chain
	 * covering the typed origin, else the DNS record, else nobody and the player decides. {@code caFailure} is the JDK
	 * chain and endpoint-name verdict, null when the CAs vouched.
	 */
	static CompletableFuture<Vouch> vouch(
			X509Certificate certificate,
			X509Certificate[] presented,
			CertificateException caFailure,
			String originHost,
			String endpointHost,
			Runnable onRevoked) {
		return vouch(certificate, presented, caFailure, originHost, endpointHost, false, onRevoked);
	}

	/**
	 * The same ladder, optionally checking DNS in parallel with CA revocation when no signing pin is known yet so a CA
	 * certificate can never bypass a published {@code amp2} record.
	 */
	static CompletableFuture<Vouch> vouch(
			X509Certificate certificate,
			X509Certificate[] presented,
			CertificateException caFailure,
			String originHost,
			String endpointHost,
			boolean checkDnsSigningPin,
			Runnable onRevoked) {
		for (Throwable current = caFailure; current != null; current = current.getCause()) {
			if (current instanceof CertificateRevokedException) {
				return CompletableFuture.completedFuture(Vouch.of(Vouch.Kind.REVOKED));
			}
		}
		if (caFailure != null || !leafCoversOrigin(certificate, originHost)) return record(certificate, originHost);
		CompletableFuture<LeafRevocation.Status> revocation = LeafRevocation.check(certificate, presented, onRevoked);
		CompletableFuture<DnsPinResolver.LookupResult> dns = checkDnsSigningPin
				? DnsPinResolver.resolvePinAsync(originHost)
				: null;
		return revocation.thenCompose(status -> switch (status) {
			case GOOD -> dns == null ? CompletableFuture.completedFuture(Vouch.of(Vouch.Kind.CA))
					: dns.thenApply(CandidateTrustValidation::caVouchWithDns);
			case REVOKED -> CompletableFuture.completedFuture(Vouch.of(Vouch.Kind.REVOKED));
			case UNKNOWN -> {
				LOGGER.warn(
						"Cannot tell whether the CA revoked the certificate from {}; only a published record or the player can trust it",
						endpointHost);
				yield (dns == null ? DnsPinResolver.resolvePinAsync(originHost) : dns)
						.thenApply(result -> recordVouch(certificate, result));
			}
		});
	}

	/** A CA chain vouched for the TLS leaf; a published {@code amp2} record still pins the signing key and a broken record fails closed. */
	private static Vouch caVouchWithDns(DnsPinResolver.LookupResult result) {
		if (result instanceof DnsPinResolver.Misconfigured misconfigured) {
			return new Vouch(Vouch.Kind.RECORD_MISCONFIGURED, misconfigured.reason(), null, misconfigured.dnssec());
		}
		if (result instanceof DnsPinResolver.Authoritative authoritative
				&& authoritative.signingFingerprint() != null) {
			return new Vouch(Vouch.Kind.CA, null, authoritative.signingFingerprint(), authoritative.dnssec());
		}
		return Vouch.of(Vouch.Kind.CA);
	}

	private static CompletableFuture<Vouch> record(X509Certificate certificate, String originHost) {
		return DnsPinResolver.resolvePinAsync(originHost).thenApply(result -> recordVouch(certificate, result));
	}

	private static Vouch recordVouch(X509Certificate certificate, DnsPinResolver.LookupResult result) {
		if (result instanceof DnsPinResolver.Misconfigured misconfigured) {
			return new Vouch(Vouch.Kind.RECORD_MISCONFIGURED, misconfigured.reason(), null, misconfigured.dnssec());
		}
		if (!(result instanceof DnsPinResolver.Authoritative authoritative)) return Vouch.of(Vouch.Kind.NONE);
		String signingPin = authoritative.signingFingerprint();
		// Unsigned DNS only supplies the amp2 signing pin and never vouches for a TLS leaf.
		if (!authoritative.dnssec()) {
			return new Vouch(Vouch.Kind.NONE, null, signingPin, false);
		}
		// An amp2-only record names the signing key and says nothing about the certificate.
		if (authoritative.fingerprint() == null) {
			return new Vouch(Vouch.Kind.NONE, null, signingPin, true);
		}
		try {
			return new Vouch(
					authoritative.fingerprint().equals(getFingerprint(certificate)) ? Vouch.Kind.RECORD
							: Vouch.Kind.RECORD_MISMATCH,
					null, signingPin, true);
		} catch (CertificateEncodingException e) {
			return new Vouch(Vouch.Kind.RECORD_MISMATCH, null, signingPin, true);
		}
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
			if (nameType == 7 && value instanceof String address && addressCoversOrigin(address, originHost)) {
				return true;
			}
		}
		return false;
	}

	/** IP origins match as addresses, since a short IPv6 form never textually equals a SAN's full form; no DNS here. */
	private static boolean addressCoversOrigin(String address, String originHost) {
		byte[] origin = parseAddress(originHost);
		if (origin == null) return false;
		byte[] san = parseAddress(address);
		return san != null && Arrays.equals(san, origin);
	}

	/** Parses a strict IPv4/IPv6 literal into bytes; anything else, including a hostname, fails without DNS. */
	private static byte[] parseAddress(String host) {
		if (host == null) return null;
		String literal = host;
		if (literal.startsWith("[") || literal.endsWith("]")) {
			if (literal.length() < 2 || !literal.startsWith("[") || !literal.endsWith("]")) return null;
			literal = literal.substring(1, literal.length() - 1);
		}
		if (literal.isEmpty()) return null;
		return literal.indexOf(':') < 0 ? parseIpv4(literal) : parseIpv6(literal);
	}

	private static byte[] parseIpv4(String literal) {
		String[] octets = literal.split("\\.", -1);
		if (octets.length != 4) return null;
		byte[] address = new byte[4];
		for (int index = 0; index < octets.length; index++) {
			String octet = octets[index];
			if (octet.isEmpty() || octet.length() > 3) return null;
			int value = 0;
			for (int digit = 0; digit < octet.length(); digit++) {
				char c = octet.charAt(digit);
				if (c < '0' || c > '9') return null;
				value = value * 10 + (c - '0');
			}
			if (value > 255) return null;
			address[index] = (byte) value;
		}
		return address;
	}

	private static byte[] parseIpv6(String literal) {
		for (int index = 0; index < literal.length(); index++) {
			char c = literal.charAt(index);
			if (!isHexDigit(c) && c != ':' && c != '.') return null;
		}

		String hexText = literal;
		byte[] ipv4 = null;
		int lastColon = literal.lastIndexOf(':');
		if (literal.indexOf('.') >= 0) {
			// A dotted quad is legal only as the trailing 32 bits.
			ipv4 = parseIpv4(literal.substring(lastColon + 1));
			if (ipv4 == null) return null;
			String beforeIpv4 = literal.substring(0, lastColon + 1);
			boolean followsCompression = beforeIpv4.length() >= 2 && beforeIpv4.charAt(beforeIpv4.length() - 2) == ':';
			if (!beforeIpv4.isEmpty() && beforeIpv4.endsWith(":") && !followsCompression) {
				beforeIpv4 = beforeIpv4.substring(0, beforeIpv4.length() - 1);
			}
			hexText = beforeIpv4;
		}
		if (hexText.isEmpty()) return null;
		for (int index = 0; index < hexText.length(); index++) {
			char c = hexText.charAt(index);
			if (!isHexDigit(c) && c != ':') return null;
		}

		int compression = hexText.indexOf("::");
		if (compression != hexText.lastIndexOf("::")) return null;
		String[] headParts;
		String[] tailParts;
		if (compression >= 0) {
			String headText = hexText.substring(0, compression);
			String tailText = hexText.substring(compression + 2);
			headParts = headText.isEmpty() ? new String[0] : headText.split(":", -1);
			tailParts = tailText.isEmpty() ? new String[0] : tailText.split(":", -1);
		} else {
			headParts = hexText.split(":", -1);
			tailParts = new String[0];
		}

		int units = ipv4 == null ? 0 : 2;
		for (String part : headParts) {
			if (!isHexGroup(part)) return null;
			units++;
		}
		for (String part : tailParts) {
			if (!isHexGroup(part)) return null;
			units++;
		}
		// "::" stands for at least one zero group, so it may not sit beside eight explicit groups.
		if (compression >= 0 ? units >= 8 : units != 8) return null;

		byte[] address = new byte[16];
		int position = 0;
		for (String part : headParts) position = writeGroup(address, position, Integer.parseInt(part, 16));
		if (compression >= 0) position += (8 - units) * 2;
		for (String part : tailParts) position = writeGroup(address, position, Integer.parseInt(part, 16));
		if (ipv4 != null) System.arraycopy(ipv4, 0, address, position, ipv4.length);
		return address;
	}

	private static int writeGroup(byte[] address, int position, int value) {
		address[position++] = (byte) (value >>> 8);
		address[position++] = (byte) value;
		return position;
	}

	private static boolean isHexGroup(String group) {
		if (group.isEmpty() || group.length() > 4) return false;
		for (int index = 0; index < group.length(); index++) {
			if (!isHexDigit(group.charAt(index))) return false;
		}
		return true;
	}

	private static boolean isHexDigit(char c) {
		return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
	}

	/** RFC 6125 identity matching: the whole name, or a wildcard in its leftmost label covering exactly one label. */
	private static boolean nameCoversOrigin(String name, String originHost) {
		String san = name.toLowerCase(Locale.ROOT);
		String origin = originHost.toLowerCase(Locale.ROOT);
		if (!san.startsWith("*.")) return san.equals(origin);
		String remainder = san.substring(1); // ".example.com"
		return origin.endsWith(remainder) && origin.indexOf('.') == origin.length() - remainder.length()
				&& origin.length() > remainder.length();
	}

	private static X509Certificate[] peerChain(Candidate candidate) {
		try {
			Certificate[] peers = candidate.socket().getSession().getPeerCertificates();
			return peers instanceof X509Certificate[] certificates ? certificates : null;
		} catch (Throwable e) {
			return null;
		}
	}

	private static <T> CompletableFuture<T> reject(Candidate candidate, Throwable error) {
		// The condemned session dies with the verdict, so no later lane can resume past the ladder.
		candidate.socket().getSession().invalidate();
		closeQuietly(candidate.socket());
		return CompletableFuture.failedFuture(error);
	}
}
