package pl.skidam.automodpack_core.client;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.net.AddressHelpers;

/**
 * Whether a new address may serve an installed pack without the player's approval. A new address can be a sibling
 * server, a migration, a transfer target or an impostor, so every flow that would point an installed pack at another
 * address asks the player first.
 */
public final class OriginApproval {
	private OriginApproval() {}

	/** True when {@code stored} belongs to another address that was never approved to serve {@code origin}. */
	public static boolean needed(ConnectionJsons.ConnectionInfo stored, InetSocketAddress origin) {
		return stored != null && stored.origin != null && !stored.isApprovedOrigin(origin);
	}

	/** The addresses the player approved for {@code stored}, as the prompt lists them. */
	public static String approvedList(ConnectionJsons.ConnectionInfo stored) {
		List<String> approved = new ArrayList<>(stored.approvedOrigins());
		if (approved.isEmpty() && stored.origin != null) approved.add(AddressHelpers.formatAddress(stored.origin));
		return String.join(", ", approved);
	}
}
