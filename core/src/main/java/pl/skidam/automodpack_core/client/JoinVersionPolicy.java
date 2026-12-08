package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.net.InetSocketAddress;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.update.ClientStorage;

/** What a joining client does about the server's AutoModpack version and wire contract. Every cell of the join-version table lives here; callers only execute the answer. */
public final class JoinVersionPolicy {
	private static final Logger LOGGER = LogManager.getLogger(JoinVersionPolicy.class);

	public enum Contract {
		MATCH, MISMATCH, LEGACY
	}

	public enum Action {
		/** Today's join flow. When the versions differ and the player accepts the optional offer, a version sync runs first. */
		JOIN,
		/** Version sync now; when none is possible, continue today's join flow (same contract, so the pack is still readable). */
		SYNC_VERSION_OR_JOIN,
		/** Version sync now; when none is possible, join without the pack. */
		SYNC_VERSION_OR_JOIN_WITHOUT,
		/** Version sync now; when none is possible, refuse with the install-version message. */
		SYNC_VERSION_OR_REFUSE,
		/** Short offer: Update and restart (only when a version sync is possible) / Join without / Back. */
		SHORT_OFFER,
		/** Answer like a client without AutoModpack; the server applies its own rule. */
		JOIN_WITHOUT
	}

	private JoinVersionPolicy() {}

	public static Action decide(Contract contract, boolean required, boolean syncedHere, boolean versionDiffers) {
		return switch (contract) {
			case LEGACY -> Action.JOIN_WITHOUT;
			case MATCH -> !versionDiffers || (!required && !syncedHere) ? Action.JOIN : Action.SYNC_VERSION_OR_JOIN;
			case MISMATCH -> {
				if (required) yield Action.SYNC_VERSION_OR_REFUSE;
				if (syncedHere) yield Action.SYNC_VERSION_OR_JOIN_WITHOUT;
				yield Action.SHORT_OFFER;
			}
		};
	}

	public static boolean versionDiffers(
			String serverAmVersion,
			String serverMcVersion,
			String ourAmVersion,
			String ourMcVersion) {
		if (serverAmVersion == null || serverAmVersion.isBlank() || serverMcVersion == null
				|| serverMcVersion.isBlank()) {
			return false;
		}
		if (!serverMcVersion.equals(ourMcVersion)) return false;
		return !serverAmVersion.equals(ourAmVersion);
	}

	/** Whether any installed pack's connection record names this joining origin; unreadable storage reads as never synced here, so the offer still shows. */
	public static boolean syncedFromOrigin(ClientStorage storage, InetSocketAddress origin) {
		try {
			return ConnectionStore.connectionForOrigin(storage, origin) != null;
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Cannot read the installed packs to compare connection origins; offering the modpack", e);
			return false;
		}
	}
}
