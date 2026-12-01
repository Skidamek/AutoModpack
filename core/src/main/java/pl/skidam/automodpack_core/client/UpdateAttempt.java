package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.Objects;

import pl.skidam.automodpack_core.client.RestartDecision.ApplyResult;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateTransaction;

/**
 * One player-reviewed mutation of client pack state. Prepare and preview live on the adapter that knows the inputs;
 * this seam is the review and the one commit. Consent is captured exactly once, by the adapter action that carries
 * the player's decision: it calls {@link #approve}, and {@link #commit} refuses an unapproved plan. Boot recovery of a
 * pending transaction is {@link #pendingRebuild}, not a third owner: it rebuilds the transaction and hands it back for
 * the commit engine to apply.
 */
public interface UpdateAttempt {
	void approve();

	void cancel();

	boolean isApproved();

	ApplyResult commit() throws Exception;

	/** The config document this attempt's committed plan carries; refuses an attempt that has not committed. */
	ClientConfigJsons.ClientConfigFieldsV3 plannedClientConfig();

	/** Rebuilds a pending transaction from current mutable inputs, refusing when the outcome no longer matches what was approved. */
	static UpdateCommit.Built pendingRebuild(ClientStorage storage, UpdateTransaction pending, ModpackLoaderService modpackLoader, String loaderType)
			throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(pending, "pending");
		Objects.requireNonNull(modpackLoader, "modpack loader");
		Objects.requireNonNull(loaderType, "loader type");
		try {
			return switch (pending.purpose) {
				case MODPACK_UPDATE -> UpdateSession.rebuildPending(storage, pending, modpackLoader, loaderType);
				case MODPACK_REMOVAL, MODPACK_DEACTIVATION -> RemovalAttempt.rebuildPending(storage, pending, modpackLoader, loaderType);
				case TIMELINE_RESTORE -> UpdateCommit.Built.of(StateHistory.buildRestoreTransaction(storage, pending.restoreSeq));
			};
		} catch (IOException e) {
			throw e;
		} catch (Exception e) {
			throw new IOException("Pending modpack update could not be replanned", e);
		}
	}
}
