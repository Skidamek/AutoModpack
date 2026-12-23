package pl.skidam.automodpack_core.protocol;

import static pl.skidam.automodpack_core.protocol.NetUtils.getFingerprint;
import static pl.skidam.automodpack_core.protocol.NetUtils.normalizeFingerprint;

import java.net.Socket;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;

public class CustomizableTrustManager extends X509ExtendedTrustManager {

	public static final class SessionTrust {
		private final String origin;
		private volatile String configuredFingerprint;
		private final AtomicReference<String> acceptedFingerprint = new AtomicReference<>();
		private final AtomicBoolean revoked = new AtomicBoolean();
		private volatile Runnable onRevoked;
		private volatile String signingPin;
		private volatile boolean persistAdoptedSigningPin;

		public SessionTrust(String origin, String configuredFingerprint) {
			this(origin, configuredFingerprint, null);
		}

		public SessionTrust(String origin, String configuredFingerprint, String signingPin) {
			this.origin = origin;
			this.configuredFingerprint = configuredFingerprint == null ? null
					: normalizeFingerprint(configuredFingerprint);
			this.signingPin = signingPin == null ? null : normalizeFingerprint(signingPin);
		}

		/** The Server fingerprint every {@code /head.sig} of this session must verify under, or null when none is known. */
		public String signingPin() {
			return signingPin;
		}

		/** A DNS {@code amp2} record supplies the signing pin only when the session has none; a known pin is law. */
		synchronized void adoptSigningPin(String pin) {
			adoptSigningPin(pin, false);
		}

		synchronized void adoptSigningPin(String pin, boolean persist) {
			if (signingPin == null && pin != null) {
				persistAdoptedSigningPin = persist;
				signingPin = normalizeFingerprint(pin);
			}
		}

		public boolean shouldPersistSigningPin() {
			return persistAdoptedSigningPin;
		}

		/** A lane is {@link LaneTrust#BOUND} exactly when its leaf is the one this session trusts and nothing revoked it. */
		LaneTrust trustOf(String leafFingerprint) {
			return !revoked.get() && leafFingerprint != null && leafFingerprint.equals(expectedFingerprint())
					? LaneTrust.BOUND
					: LaneTrust.UNBOUND;
		}

		/**
		 * Under a known signing pin, a leaf that a {@code /head.sig}, a CA chain or a DNS record vouched for becomes the
		 * session's pin, replacing a stale one, so every lane on it, resumed ones included, is {@link LaneTrust#BOUND}. An
		 * unbound leaf never enters the accepted set any other way.
		 */
		synchronized void rebind(String leafFingerprint) {
			String leaf = normalizeFingerprint(leafFingerprint);
			configuredFingerprint = leaf;
			acceptedFingerprint.set(leaf);
		}

		/** True when this leaf is exactly the pin this session trusts: the configured pin or one accepted earlier in the session. */
		boolean pinMatches(X509Certificate[] chain) throws CertificateEncodingException {
			String expected = expectedFingerprint();
			if (expected == null || chain == null || chain.length == 0) return false;
			return expected.equals(getFingerprint(chain[0]));
		}

		/** Whether this session has a certificate pin; without a signing pin, a leaf that differs from it is a mismatch only the player resolves, by revoking the pin or importing a new pinned join address. */
		boolean hasConfiguredPin() {
			return configuredFingerprint != null;
		}

		/** The mismatch a deferred certificate fails with; the ladder surfaces it, the handshake itself stays quiet. */
		CertificatePinMismatchException mismatch(X509Certificate leaf) throws CertificateEncodingException {
			return mismatch(expectedFingerprint(), leaf);
		}

		/** The mismatch against a fingerprint this session never pinned itself, such as a DNSSEC record's. */
		CertificatePinMismatchException mismatch(String expected, X509Certificate leaf)
				throws CertificateEncodingException {
			return new CertificatePinMismatchException(origin, expected, leaf == null ? null : getFingerprint(leaf));
		}

		void accept(X509Certificate certificate) throws CertificateException {
			String fingerprint = getFingerprint(certificate);
			String expected = configuredFingerprint;
			if (expected != null && !expected.equals(fingerprint)) {
				throw new CertificatePinMismatchException(origin, expected, fingerprint);
			}

			String previous = acceptedFingerprint.get();
			if (previous != null && !previous.equals(fingerprint)) {
				throw new CertificatePinMismatchException(origin, previous, fingerprint);
			}
			// Two lanes can pass the guard together; a CAS loser must not walk away accepted while the pin holds the other certificate.
			if (!acceptedFingerprint.compareAndSet(null, fingerprint)
					&& !fingerprint.equals(acceptedFingerprint.get())) {
				throw new CertificatePinMismatchException(origin, acceptedFingerprint.get(), fingerprint);
			}
		}

		/** True when this exact leaf is the one the session already accepted, by record, CA chain, or the player - the only certificate a resumed handshake may present. */
		boolean acceptedMatches(X509Certificate[] chain) throws CertificateEncodingException {
			String accepted = acceptedFingerprint.get();
			return accepted != null && chain != null && chain.length > 0 && accepted.equals(getFingerprint(chain[0]));
		}

		/** A revocation learned after the handshake: the live lanes stop and no later handshake may pass. */
		public void revoke() {
			if (!revoked.compareAndSet(false, true)) return;
			Runnable action = onRevoked;
			if (action != null) action.run();
		}

		public boolean isRevoked() {
			return revoked.get();
		}

		void onRevoked(Runnable action) {
			onRevoked = action;
		}

		private String expectedFingerprint() {
			return configuredFingerprint != null ? configuredFingerprint : acceptedFingerprint.get();
		}
	}

	private final X509ExtendedTrustManager defaultTrustManager;
	private final SessionTrust sessionTrust;
	private final Consumer<X509Certificate[]> onValidating;
	// Keyed per peer (Socket, SSLEngine, or null for the bare check), so concurrent lanes defer into their own slots;
	// CandidateTrustValidation spends an entry once the ladder has judged its socket. Weak keys free the entry of a
	// socket whose handshake failed before the ladder ran, so an abandoned peer is collected instead of pinned here.
	private final Map<Object, Deferred> deferred = Collections.synchronizedMap(new WeakHashMap<>());

	public CustomizableTrustManager(SessionTrust sessionTrust, Consumer<X509Certificate[]> onValidating)
			throws KeyStoreException {
		this(sessionTrust, onValidating, null);
	}

	/** The production CA set is the JDK's; tests inject a keystore whose CA the deferral gate can judge as trusted. */
	CustomizableTrustManager(SessionTrust sessionTrust, Consumer<X509Certificate[]> onValidating, KeyStore trustStore)
			throws KeyStoreException {
		this.defaultTrustManager = Trust.trustManager(trustStore);
		this.sessionTrust = sessionTrust;
		this.onValidating = onValidating;
	}

	private record Deferred(X509Certificate certificate, CertificateException failure, boolean pinMatched) {}

	public synchronized X509Certificate getDeferredCertificate(Socket socket) {
		Deferred entry = deferred.get(socket);
		return entry == null ? null : entry.certificate();
	}

	/** True when this socket's handshake matched the session pin outright: the ladder accepts it without judging. */
	public synchronized boolean isPinMatched(Socket socket) {
		Deferred entry = deferred.get(socket);
		return entry != null && entry.pinMatched();
	}

	public synchronized CertificateException getDeferredFailure(Socket socket) {
		Deferred entry = deferred.get(socket);
		return entry == null ? null : entry.failure();
	}

	/** The ladder is done with this socket's deferral, pass or fail: its entry is spent and freed. */
	public synchronized void forget(Socket socket) {
		deferred.remove(socket);
	}

	@Override
	public X509Certificate[] getAcceptedIssuers() {
		return defaultTrustManager.getAcceptedIssuers();
	}

	@Override
	public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
		validateServer(null, chain, () -> defaultTrustManager.checkServerTrusted(chain, authType));
	}

	@Override
	public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
			throws CertificateException {
		validateServer(socket, chain, () -> defaultTrustManager.checkServerTrusted(chain, authType, socket));
	}

	@Override
	public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
			throws CertificateException {
		validateServer(engine, chain, () -> defaultTrustManager.checkServerTrusted(chain, authType, engine));
	}

	private void validateServer(Object peer, X509Certificate[] chain, TrustCheck defaultCheck)
			throws CertificateException {
		if (onValidating != null) onValidating.accept(chain);
		if (chain == null || chain.length == 0) throw new CertificateException("Server did not present a certificate");
		if (sessionTrust.pinMatches(chain)) {
			// The pin is law; the marker lets the ladder accept this socket without judging.
			synchronized (this) {
				deferred.put(peer, new Deferred(chain[0], null, true));
			}
			return;
		}

		try {
			defaultCheck.check();
		} catch (CertificateException e) {
			// A rejected chain defers with its failure: a matching record can still speak for it, and a pin mismatch is final.
			synchronized (this) {
				deferred.put(peer, new Deferred(chain[0], e, false));
			}
			return;
		}
		// No pin matched: a record or an origin-covering CA decides, and whatever remains is the player's.
		synchronized (this) {
			deferred.put(peer, new Deferred(chain[0], null, false));
		}
	}

	@Override
	public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
		defaultTrustManager.checkClientTrusted(chain, authType);
	}

	@Override
	public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
			throws CertificateException {
		defaultTrustManager.checkClientTrusted(chain, authType, socket);
	}

	@Override
	public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
			throws CertificateException {
		defaultTrustManager.checkClientTrusted(chain, authType, engine);
	}

	@FunctionalInterface
	private interface TrustCheck {
		void check() throws CertificateException;
	}
}
