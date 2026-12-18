package pl.skidam.automodpack.networking.packet;

import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.networking.ModPackets;
import pl.skidam.automodpack.networking.client.ClientLoginDisconnect;
import pl.skidam.automodpack.networking.client.JoinListener;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.client.JoinOutcome;
import pl.skidam.automodpack_core.client.JoinPrompts;
import pl.skidam.automodpack_core.client.JoinSession;
import pl.skidam.automodpack_core.client.ModpackUpdater;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.update.ClientStorage;

/** The thin Minecraft adapter over the core join ladder; only screens, disconnects and the wire enum live here. */
public final class JoinAdapter {
	private static final Logger LOGGER = LogManager.getLogger(JoinAdapter.class);

	private JoinAdapter() {}

	static CompletableFuture<JoinOutcome> reconcile(
			JoinListener handler,
			ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret,
			ClientStorage storage,
			boolean requireAutoModpack,
			Supplier<Boolean> versionSync) {
		return new JoinSession(storage, LoaderServices.modpackLoader(), new McPrompts(handler))
				.reconcile(connectionInfo, secret, requireAutoModpack, versionSync);
	}

	/** Starts the standard join update ladder after the client has already left the world (<=1.20.1 live-sync fallback). */
	public static CompletableFuture<JoinOutcome> reconcileDisconnected(
			ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret,
			ClientStorage storage,
			boolean requireAutoModpack) {
		return new JoinSession(storage, LoaderServices.modpackLoader(), new McPrompts(null))
				.reconcile(connectionInfo, secret, requireAutoModpack, null);
	}

	/** Join-time fallback for AutoModpack server queries a proxy swallowed: the client self-checks against its stored connection to this origin. */
	public static void selfCheck(JoinListener handler) {
		ModPackets.ConnectionAttempt attempt = ModPackets.getConnectionAttempt();
		if (attempt == null) return;
		ModpackUpdater.executor().execute(() -> {
			try {
				ClientStorage storage = ClientStorage.open(GameDirectory.current());
				new JoinSession(storage, LoaderServices.modpackLoader(), new McPrompts(handler))
						.selfCheck(
								attempt.origin(), attempt.expectedFingerprint(), attempt.expectedSigningFingerprint())
						.whenComplete((outcome, error) -> {
							if (error != null) LOGGER.warn("AutoModpack self-check failed", error);
							else LOGGER.info("AutoModpack self-check finished: {}", outcome);
						});
			} catch (Exception e) {
				LOGGER.warn("AutoModpack self-check skipped; cannot read the stored connection state", e);
			}
		});
	}

	private record McPrompts(JoinListener handler) implements JoinPrompts {
		@Override
		public void repairSelection(
				GenerationJsons.HeadDocumentFields fields,
				SelectionIntent savedSelection,
				Consumer<SelectionIntent> selectionAction,
				Runnable cancelAction) {
			ScreenImpl.repairSelection(fields, savedSelection, selectionAction, cancelAction);
		}

		@Override
		public void multiplayer() {
			ScreenImpl.multiplayer();
		}

		@Override
		public void disconnect() {
			if (handler != null) ClientLoginDisconnect.disconnect(handler);
		}
	}
}
