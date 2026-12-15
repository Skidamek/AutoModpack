package pl.skidam.automodpack_core.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.protocol.DnsPinResolver.Attempt;
import pl.skidam.automodpack_core.protocol.DnsPinResolver.Authoritative;
import pl.skidam.automodpack_core.protocol.DnsPinResolver.LookupResult;
import pl.skidam.automodpack_core.protocol.DnsPinResolver.Misconfigured;
import pl.skidam.automodpack_core.protocol.DnsPinResolver.NoPolicy;
import pl.skidam.automodpack_core.protocol.DnsPinResolver.NoPolicyReason;

/**
 * Pure quorum policy over the {@link Attempt}s the resolvers answered before the DoH deadline. Unreachable resolvers
 * are left out because one provider can withdraw from a whole country (Quad9 in France, Cloudflare in Belgium). A
 * DNSSEC-authenticated answer stands on its own, and DNSSEC contradictions or malformed records fail closed. Unsigned
 * answers require {@value #UNSIGNED_QUORUM} agreeing resolvers with zero disagreements; a lone dissenting or malformed
 * unsigned resolver falls back to unavailable rather than vetoing first joins. Every resolver that answered before the
 * deadline takes part, so a slow fourth answer can still fail a three-of-four agreement closed.
 */
public final class PinQuorumPolicy {
	private static final Logger LOGGER = LogManager.getLogger(PinQuorumPolicy.class);

	/** Minimum agreeing independent resolvers for an unsigned (AD=0) answer. */
	static final int UNSIGNED_QUORUM = 3;

	private PinQuorumPolicy() {}

	public static Attempt combine(String host, List<Attempt> results) {
		Authoritative pin = null;
		int pinCount = 0;
		boolean anyDnssecPin = false;
		boolean disagreement = false;
		boolean anyAbsent = false;
		Misconfigured firstUnsignedMisconfigured = null;
		int unsignedMisconfiguredCount = 0;
		List<Attempt> answers = new ArrayList<>(results.size());
		for (Attempt attempt : results) {
			LookupResult result = attempt.result();
			if (result instanceof Misconfigured misconfigured) {
				if (misconfigured.dnssec()) {
					LOGGER.error("DNSSEC AutoModpack fingerprint for {} is invalid: {}", host, misconfigured.reason());
					return new Attempt(misconfigured, 0);
				}
				if (firstUnsignedMisconfigured == null) firstUnsignedMisconfigured = misconfigured;
				unsignedMisconfiguredCount++;
			} else if (result instanceof Authoritative authoritative) {
				if (pin == null) {
					pin = authoritative;
				} else
					if (!Objects.equals(pin.fingerprint(), authoritative.fingerprint())
							|| !Objects.equals(pin.signingFingerprint(), authoritative.signingFingerprint())) {
								disagreement = true;
							}
				pinCount++;
				if (authoritative.dnssec()) anyDnssecPin = true;
				answers.add(attempt);
			} else if (result instanceof NoPolicy noPolicy) {
				if (noPolicy.reason() == NoPolicyReason.ABSENT) {
					anyAbsent = true;
					answers.add(attempt);
				}
			} else {
				// No lookup result is a policy statement here: a future variant fails closed instead of reading as absent.
				return DnsPinResolver.unavailable();
			}
		}

		if (disagreement) {
			if (anyDnssecPin) {
				LOGGER.error("DNSSEC resolvers disagree on the AutoModpack fingerprint for {}", host);
				return new Attempt(new Misconfigured("resolvers disagree on the fingerprint", true), 0);
			}
			LOGGER.warn("Unsigned DNS resolvers disagree on the AutoModpack fingerprint for {}", host);
			return DnsPinResolver.unavailable();
		}
		if (unsignedMisconfiguredCount > 0) {
			if (unsignedMisconfiguredCount >= 2 && pinCount == 0) {
				LOGGER.error(
						"DNS AutoModpack fingerprint for {} is invalid: {}", host, firstUnsignedMisconfigured.reason());
				return new Attempt(firstUnsignedMisconfigured, 0);
			}
			LOGGER.warn(
					"Ignoring lone malformed unsigned DNS fingerprint for {}: {}", host,
					firstUnsignedMisconfigured.reason());
			return DnsPinResolver.unavailable();
		}

		// A pin beside an absence is a record mid-propagation: neither side gets to decide.
		if (pinCount > 0 && anyAbsent) return DnsPinResolver.unavailable();
		if (pinCount > 0) {
			if (anyDnssecPin) {
				return new Attempt(
						new Authoritative(pin.fingerprint(), pin.signingFingerprint(), true), minimumTtl(answers));
			}
			if (pinCount >= UNSIGNED_QUORUM) {
				return new Attempt(
						new Authoritative(pin.fingerprint(), pin.signingFingerprint(), false), minimumTtl(answers));
			}
			return DnsPinResolver.unavailable();
		}
		if (anyAbsent) return new Attempt(new NoPolicy(NoPolicyReason.ABSENT), minimumTtl(answers));
		return DnsPinResolver.unavailable();
	}

	private static long minimumTtl(List<Attempt> answers) {
		long minimum = Long.MAX_VALUE;
		for (Attempt attempt : answers) {
			if (attempt.ttlSeconds() <= 0) return 0;
			minimum = Math.min(minimum, attempt.ttlSeconds());
		}
		return minimum == Long.MAX_VALUE ? 0 : minimum;
	}
}
