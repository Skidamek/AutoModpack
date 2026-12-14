package pl.skidam.automodpack.networking.packet;

import java.net.InetSocketAddress;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.netty.buffer.Unpooled;
import net.minecraft.client.Minecraft;
import net.minecraft.network.FriendlyByteBuf;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.networking.ModPackets;
import pl.skidam.automodpack.networking.client.ClientLoginDisconnect;
import pl.skidam.automodpack.networking.client.JoinListener;
import pl.skidam.automodpack.networking.content.HandshakePacket;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.client.AdvertiseFetcher;
import pl.skidam.automodpack_core.client.JoinOutcome;
import pl.skidam.automodpack_core.client.JoinVersionPolicy;
import pl.skidam.automodpack_core.client.ModpackUpdater;
import pl.skidam.automodpack_core.client.SelfUpdater;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.platforms.ModrinthAPI;
import pl.skidam.automodpack_core.protocol.WireJsons;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.update.ClientStorage;

public class ConnectC2SPacket {
	private static final Logger LOGGER = LogManager.getLogger(ConnectC2SPacket.class);

	public static CompletableFuture<FriendlyByteBuf> receive(
			Minecraft client,
			JoinListener handler,
			FriendlyByteBuf buf) {
		String json;
		WireJsons.ConnectHeader header;
		try {
			json = buf.readUtf(Short.MAX_VALUE);
			header = WireJsons.ConnectHeader.read(json);
		} catch (Exception e) {
			ModPackets.markLoginQueryArrived();
			LOGGER.error("Error parsing AutoModpack connect packet", e);
			return leave(handler);
		}
		// A proxy's probe says nothing about the server, so the join still counts as one without a connect query.
		if (header.probe()) return respond(JoinOutcome.CONTINUE);
		ModPackets.markLoginQueryArrived();

		ModPackets.ConnectionAttempt attempt = ModPackets.getConnectionAttempt();
		return CompletableFuture
				.supplyAsync(() -> handleConnect(handler, json, header, attempt), ModpackUpdater.executor())
				.thenCompose(Function.identity());
	}

	private static CompletableFuture<FriendlyByteBuf> handleConnect(
			JoinListener handler,
			String json,
			WireJsons.ConnectHeader header,
			ModPackets.ConnectionAttempt attempt) {
		ClientStorage storage = ClientStorage.open(GameDirectory.current());
		JoinVersionPolicy.Contract contract = header.match() == WireJsons.Contract.MATCH
				? JoinVersionPolicy.Contract.MATCH
				: JoinVersionPolicy.Contract.MISMATCH;
		boolean required = header.required();
		boolean syncedHere = attempt != null && attempt.origin() != null
				&& JoinVersionPolicy.syncedFromOrigin(storage, attempt.origin());
		boolean versionDiffers = JoinVersionPolicy.versionDiffers(
				header.version(), header.mcVersion(), Environment.current().modVersion(),
				Environment.current().mcVersion());
		JoinVersionPolicy.Action action = JoinVersionPolicy.decide(contract, required, syncedHere, versionDiffers);

		if (contract == JoinVersionPolicy.Contract.MISMATCH) {
			if (required) {
				LOGGER.warn(
						"AutoModpack wire contract mismatch. Server: v{}, Client: v{}. Action: {}", header.contract(),
						WireJsons.WIRE_CONTRACT_VERSION, action);
			} else {
				LOGGER.warn(
						"This server runs AutoModpack {} (wire contract v{}), which cannot sync with this client (v{}). The modpack is optional there. Action: {}",
						header.version(), header.contract(), WireJsons.WIRE_CONTRACT_VERSION, action);
			}
		}

		switch (action) {
			case SHORT_OFFER -> {
				return shortOffer(handler, header);
			}
			case SYNC_VERSION_OR_REFUSE, SYNC_VERSION_OR_JOIN_WITHOUT -> {
				return respond(
						installIfFound(handler, header) ? JoinOutcome.UPDATE_REQUIRED : JoinOutcome.CONTRACT_MISMATCH);
			}
			case JOIN_WITHOUT -> {
				return respond(JoinOutcome.CONTRACT_MISMATCH);
			}
			case JOIN, SYNC_VERSION_OR_JOIN -> {
			}
		}

		WireJsons.ConnectFields connect;
		try {
			connect = WireJsons.ConnectFields.fromJson(json);
		} catch (Exception e) {
			LOGGER.error("Error parsing AutoModpack connect packet", e);
			return leave(handler);
		}

		String loader = Environment.current().loader();
		if (connect.loader != null && !connect.loader.equals(loader)) {
			LOGGER.warn("Loader mismatch. Server: {}; Client: {}", connect.loader, loader);
			if (!connect.required) return respond(JoinOutcome.CONTINUE);
			return loaderMismatchOffer(handler, connect, attempt);
		}

		if (action == JoinVersionPolicy.Action.SYNC_VERSION_OR_JOIN && installIfFound(handler, header)) {
			return respond(JoinOutcome.UPDATE_REQUIRED);
		}

		return continueConnect(
				handler, connect, attempt, storage, versionDiffers ? () -> installIfFound(handler, header) : null);
	}

	private static CompletableFuture<FriendlyByteBuf> leave(JoinListener handler) {
		ClientLoginDisconnect.disconnect(
				handler, VersionedText.literal(
						"[AutoModpack] This server sent unusable modpack connection details. Ask the server administrator to check its AutoModpack setup."));
		return respond(JoinOutcome.HOST_ERROR);
	}

	private static CompletableFuture<FriendlyByteBuf> respond(JoinOutcome response) {
		return CompletableFuture.completedFuture(buildResponse(response));
	}

	private static CompletableFuture<FriendlyByteBuf> continueConnect(
			JoinListener handler,
			WireJsons.ConnectFields connect,
			ModPackets.ConnectionAttempt connectionAttempt,
			ClientStorage storage,
			Supplier<Boolean> versionSync) {
		if (connect.route == null) {
			return respond(JoinOutcome.CONTINUE);
		}

		if (connect.route.mode == null) {
			LOGGER.error("Server did not provide an AutoModpack connection mode");
			return leave(handler);
		}

		if (connectionAttempt == null) {
			LOGGER.error(
					"Server address is null! Something gone very wrong! Please report this issue! https://github.com/Skidamek/AutoModpack/issues");
			return leave(handler);
		}

		if (AdvertiseFetcher.isEssentialRelayHost(connectionAttempt.origin())
				&& (connect.route.host == null || connect.route.host.isBlank())) {
			LOGGER.warn(
					"Essential world hosting relay ({}) does not expose a reachable AutoModpack endpoint; ask the host for an external endpoint or use e4mc/World Host",
					connectionAttempt.origin().getHostString());
			ClientLoginDisconnect.disconnect(handler);
			ScreenManager.failure(
					FailureRequest.of(
							new IllegalStateException(
									"Essential world hosting relay does not expose a reachable AutoModpack endpoint"),
							"automodpack.error.essentialRelay", FailureCategory.CONNECTION,
							FailureDestination.MULTIPLAYER, null));
			return respond(JoinOutcome.HOST_ERROR);
		}

		ConnectionJsons.ConnectionInfo connectionInfo;
		try {
			connectionInfo = resolveConnection(handler, connect.route, connectionAttempt);
			LOGGER.debug(
					"AutoModpack endpoint: {}:{}", connectionInfo.endpoint.getHostString(),
					connectionInfo.endpoint.getPort());
		} catch (Exception e) {
			LOGGER.error("Error preparing AutoModpack endpoint from connect packet", e);
			return leave(handler);
		}

		return JoinAdapter.reconcile(handler, connectionInfo, connect.secret, storage, connect.required, versionSync)
				.thenApply(ConnectC2SPacket::buildResponse);
	}

	private static ConnectionJsons.ConnectionInfo resolveConnection(
			JoinListener handler,
			WireJsons.RouteFields route,
			ModPackets.ConnectionAttempt connectionAttempt) throws Exception {
		var remoteAddress = handler.automodpack$connection().getRemoteAddress();
		InetSocketAddress connectedAddress = remoteAddress instanceof InetSocketAddress inetAddress ? inetAddress
				: connectionAttempt.origin();
		return AdvertiseFetcher.resolveAdvertisedConnection(
				connectionAttempt.origin(), connectedAddress, connectionAttempt.expectedFingerprint(),
				connectionAttempt.expectedSigningFingerprint(), route);
	}

	/**
	 * A required pack built for another loader on this Minecraft version: the login is cancelled and the player is
	 * offered the switch, or a manual install through the secret this login already issued.
	 */
	private static CompletableFuture<FriendlyByteBuf> loaderMismatchOffer(
			JoinListener handler,
			WireJsons.ConnectFields connect,
			ModPackets.ConnectionAttempt attempt) {
		if (attempt == null || !ScreenManager.hasScreen()) return respond(JoinOutcome.LOADER_MISMATCH);
		ConnectionJsons.ConnectionInfo connectionInfo = offerConnection(handler, connect, attempt);
		// The offer replaces the connecting screen, so the join ends here without a disconnect screen.
		ClientLoginDisconnect.closeKeepingScreen(handler);
		ScreenManager.waiting();
		ModpackUpdater.executor()
				.execute(() -> CrossVersionProbe.presentLoaderMismatchOffer(attempt, connect.secret, connectionInfo));
		return respond(JoinOutcome.JOIN_CANCELLED);
	}

	private static ConnectionJsons.ConnectionInfo offerConnection(
			JoinListener handler,
			WireJsons.ConnectFields connect,
			ModPackets.ConnectionAttempt attempt) {
		if (connect.route == null || connect.route.mode == null) return null;
		if (AdvertiseFetcher.isEssentialRelayHost(attempt.origin())
				&& (connect.route.host == null || connect.route.host.isBlank())) {
			return null;
		}
		try {
			return resolveConnection(handler, connect.route, attempt);
		} catch (Exception e) {
			LOGGER.warn("Cannot resolve the AutoModpack endpoint for the loader mismatch offer", e);
			return null;
		}
	}

	private static Optional<ModrinthAPI> findServerBuild(
			String serverAMVersion,
			String serverMCVersion,
			boolean explicitOptIn) {
		if (!JoinVersionPolicy.versionDiffers(
				serverAMVersion, serverMCVersion, Environment.current().modVersion(),
				Environment.current().mcVersion())) {
			return Optional.empty();
		}
		ModpackJsons.ModpackContentFields advertised = new ModpackJsons.ModpackContentFields();
		advertised.automodpackVersion = serverAMVersion;
		advertised.mcVersion = serverMCVersion;
		return SelfUpdater.findUpdate(advertised, explicitOptIn);
	}

	private static void installServerBuild(JoinListener handler, ModrinthAPI build) {
		ScreenManager.waiting();
		ClientLoginDisconnect.disconnect(handler);
		SelfUpdater.installModVersion(build);
	}

	private static boolean installIfFound(JoinListener handler, WireJsons.ConnectHeader header) {
		Optional<ModrinthAPI> build = findServerBuild(header.version(), header.mcVersion(), false);
		if (build.isEmpty()) return false;
		installServerBuild(handler, build.get());
		return true;
	}

	private static CompletableFuture<FriendlyByteBuf> shortOffer(JoinListener handler, WireJsons.ConnectHeader header) {
		if (!ScreenManager.hasScreen()) {
			return respond(
					installIfFound(handler, header) ? JoinOutcome.UPDATE_REQUIRED : JoinOutcome.CONTRACT_MISMATCH);
		}
		Optional<ModrinthAPI> build = findServerBuild(header.version(), header.mcVersion(), true);
		CompletableFuture<FriendlyByteBuf> answered = new CompletableFuture<>();
		AtomicBoolean claimed = new AtomicBoolean();
		Runnable update = () -> {
			if (!claimed.compareAndSet(false, true)) return;
			ModpackUpdater.executor().execute(() -> {
				try {
					if (build.isEmpty()) {
						answered.complete(buildResponse(JoinOutcome.CONTRACT_MISMATCH));
						return;
					}
					installServerBuild(handler, build.get());
					answered.complete(buildResponse(JoinOutcome.UPDATE_REQUIRED));
				} catch (Throwable t) {
					answered.completeExceptionally(t);
				}
			});
		};
		Runnable joinWithout = () -> {
			if (!claimed.compareAndSet(false, true)) return;
			ModpackUpdater.executor().execute(() -> {
				LOGGER.info("Joining without the pack across the AutoModpack version mismatch");
				answered.complete(buildResponse(JoinOutcome.CONTRACT_MISMATCH));
			});
		};
		Runnable cancel = () -> {
			if (!claimed.compareAndSet(false, true)) return;
			ModpackUpdater.executor().execute(() -> {
				// The answer must flush before the channel closes, or the server never records the cancellation.
				answered.complete(buildResponse(JoinOutcome.JOIN_CANCELLED));
				ClientLoginDisconnect.disconnect(handler);
				ScreenImpl.multiplayer();
			});
		};
		ScreenManager.versionOffer(
				header.version(), Environment.current().modVersion(), build.isPresent(), update, joinWithout, cancel);
		return answered;
	}

	private static FriendlyByteBuf buildResponse(JoinOutcome result) {
		FriendlyByteBuf response = new FriendlyByteBuf(Unpooled.buffer(1));
		response.writeByte(result.code());
		return response;
	}

	/**
	 * A pre-v5.0.0-rc.8 server's HANDSHAKE: answered as "not understood", so that server applies its own require-modpack rule to us like a vanilla client and never sends a pack.
	 * This is the {@code LEGACY -> JOIN_WITHOUT} cell of {@link JoinVersionPolicy}.
	 */
	public static void declineLegacyHandshake(FriendlyByteBuf buf) {
		ModPackets.markLoginQueryArrived();
		String serverVersion = null;
		try {
			HandshakePacket legacy = HandshakePacket.fromJson(buf.readUtf(Short.MAX_VALUE));
			if (legacy != null && legacy.amVersion != null && !legacy.amVersion.isBlank()) {
				serverVersion = legacy.amVersion;
			}
		} catch (Exception e) {
			LOGGER.debug("Unreadable legacy AutoModpack handshake", e);
		}
		LOGGER.warn(
				"This server runs an older AutoModpack ({}) that cannot sync with this client; answering like a client without AutoModpack, so nothing is synced and the server decides whether you may join.",
				serverVersion == null ? "unknown version" : serverVersion);
	}
}
