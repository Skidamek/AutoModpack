package pl.skidam.automodpack.networking.packet;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.mojang.authlib.GameProfile;

import io.netty.buffer.Unpooled;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;

import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.mixin.core.ServerLoginNetworkHandlerAccessor;
import pl.skidam.automodpack.modpack.GameHelpers;
import pl.skidam.automodpack.networking.LoginChannel;
import pl.skidam.automodpack.networking.content.HandshakePacket;
import pl.skidam.automodpack.networking.content.LoginUpdateResponse;
import pl.skidam.automodpack.networking.server.ModdedClientFlag;
import pl.skidam.automodpack.networking.server.ServerLoginNetworkAddon;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.auth.SecretsStore;
import pl.skidam.automodpack_core.config.ConfigUtils;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.host.Hosting;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.WireJsons;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.protocol.netty.ServerHolepunchBridge;
import pl.skidam.automodpack_core.utils.Threads;

public class ConnectS2CPacket {
	private static final Logger LOGGER = LogManager.getLogger(ConnectS2CPacket.class);
	// One thread: SecretsCache.save is synchronized and file-locked anyway, so more threads would only queue on it.
	private static final ExecutorService LOGIN_WORK = Executors
			.newSingleThreadExecutor(Threads.daemon("AutoModpack Login #%d"));

	public static void sendOnReady(
			ServerLoginPacketListenerImpl handler,
			MinecraftServer server,
			ServerLoginNetworkAddon addon) {
		Connection connection;
		GameProfile profile;
		String playerName;
		try {
			connection = ((ServerLoginNetworkHandlerAccessor) handler).getConnection();
			profile = resolveProfile(handler);
			playerName = GameHelpers.getPlayerName(profile);
		} catch (RuntimeException e) {
			LOGGER.error("Failed to resolve the joining player", e);
			disconnect(
					handler, VersionedText.literal(
							"[AutoModpack] The server failed to process your handshake. Ask the server administrator to check the server log."));
			return;
		}

		try {
			// Chain the player-list check without blocking a login worker: a lagging server delays the login until the
			// tripwire, instead of timing out after five seconds and falsely calling the player unauthorized.
			addon.waitFor(
					GameHelpers
							.isPlayerAuthorizedAsync(
									connection.getRemoteAddress(), GameHelpers.getPlayerUUID(profile), playerName)
							.thenAcceptAsync(authorized -> {
								if (!authorized) {
									disconnect(
											handler,
											VersionedText.literal("You are not authorized to join this server!"));
									return;
								}
								try {
									sendConnect(handler, server, addon, profile, playerName);
								} catch (Exception e) {
									LOGGER.error("Failed to build AutoModpack connect packet", e);
									disconnect(
											handler, VersionedText.literal(
													"[AutoModpack] The server failed to process your handshake. Ask the server administrator to check the server log."));
								}
							}, LOGIN_WORK));
		} catch (RuntimeException e) {
			LOGGER.error("Could not schedule the AutoModpack login check", e);
			disconnect(
					handler, VersionedText.literal(
							"[AutoModpack] The server failed to process your handshake. Ask the server administrator to check the server log."));
		}
	}

	private static void sendConnect(
			ServerLoginPacketListenerImpl handler,
			MinecraftServer server,
			ServerLoginNetworkAddon addon,
			GameProfile profile,
			String playerName) {
		warnUnknownAcceptedLoaders();
		boolean generating = Hosting.executor().isGenerating();
		boolean nothingToServeHere = nothingToServeHere();

		WireJsons.RouteFields route = null;
		Secrets.Secret secret = null;
		if (!generating && !nothingToServeHere) {
			if (ServerConfigStore.current().connectionMode == ModpackConnectionMode.HOLEPUNCH
					&& !ServerHolepunchBridge.isRegistered()) {
				LOGGER.error(
						"Modpack hosting is unavailable; rejecting {} instead of advertising an unreachable endpoint",
						playerName);
				disconnect(
						handler, VersionedText.literal(
								"AutoModpack modpack hosting is unavailable on the server. Ask the admin to check the server log and try again later."));
				return;
			}
			if (ServerConfigStore.current().validateSecrets) {
				secret = Secrets.generateSecret();
				SecretsStore.saveHostSecret(GameHelpers.getPlayerUUID(profile).toString(), secret, playerName);
			}
			route = WireJsons.RouteFields.fromServerConfig(ServerConfigStore.current());
		}

		WireJsons.ConnectDataFields connectData = new WireJsons.ConnectDataFields(
				Environment.current().modVersion(), Environment.current().mcVersion(),
				ConfigUtils.advertisedLoaders(ServerConfigStore.current()), ServerConfigStore.current().requireModpack,
				generating, route, secret);

		FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
		buf.writeUtf(connectData.toJson(), Short.MAX_VALUE);
		addon.sendQuery(LoginChannel.CONNECT, buf);
	}

	public static void receive(
			MinecraftServer server,
			ServerLoginPacketListenerImpl handler,
			boolean understood,
			FriendlyByteBuf buf,
			ServerLoginNetworkAddon addon) {
		addon.waitFor(server.submit(() -> handleConnectResponse(handler, understood, buf, addon)));
	}

	public static void receiveLegacyHandshake(
			MinecraftServer server,
			ServerLoginPacketListenerImpl handler,
			boolean understood,
			FriendlyByteBuf buf,
			ServerLoginNetworkAddon addon) {
		addon.waitFor(LOGIN_WORK.submit(() -> handleLegacyHandshakeResponse(handler, understood)));
	}

	private static void handleConnectResponse(
			ServerLoginPacketListenerImpl handler,
			boolean understood,
			FriendlyByteBuf buf,
			ServerLoginNetworkAddon addon) {
		try {
			GameProfile profile = resolveProfile(handler);
			String playerName = GameHelpers.getPlayerName(profile);

			if (!understood) {
				// Could be a vanilla client or a <v5.0.0-rc.8 AutoModpack client; send legacy HANDSHAKE so older clients trigger SelfUpdater.
				FriendlyByteBuf legacyBuf = new FriendlyByteBuf(Unpooled.buffer());
				HandshakePacket legacy = new HandshakePacket(
						ConfigUtils.advertisedLoaders(ServerConfigStore.current()), Environment.current().modVersion(),
						Environment.current().mcVersion());
				legacyBuf.writeUtf(legacy.toJson(), Short.MAX_VALUE);
				addon.sendQuery(LoginChannel.HANDSHAKE, legacyBuf);
				return;
			}

			markModded(handler, true);

			if (buf.readableBytes() == 0) {
				markModded(handler, false);
				LOGGER.warn("{} never answered the modpack verification query.", playerName);
				if (modpackRequired()) {
					disconnect(handler, VersionedText.literal("[AutoModpack] Install/Update modpack to join"));
				}
				return;
			}

			LoginUpdateResponse clientResponse = LoginUpdateResponse.fromCode(buf.readByte());
			switch (clientResponse) {
				case CONTINUE -> LOGGER.debug("{} has installed whole modpack", playerName);
				case UPDATE_REQUIRED -> {
					String fingerprint = Hosting.server().getCertificateFingerprint();
					if (fingerprint == null) LOGGER.warn("{} has not installed modpack", playerName);
					else {
						LOGGER.warn(
								"{} has not installed modpack. Certificate fingerprint: {}", playerName, fingerprint);
					}
					disconnect(handler, VersionedText.literal("[AutoModpack] Install/Update modpack to join"));
				}
				case CLIENT_REJECTED -> {
					String fingerprint = Hosting.server().getCertificateFingerprint();
					if (fingerprint == null) {
						LOGGER.warn(
								"{} refused this server's certificate: it does not match the fingerprint pinned on their client.",
								playerName);
					} else {
						LOGGER.warn(
								"{} refused this server's certificate: it does not match the fingerprint pinned on their client. Current server certificate fingerprint: {}.",
								playerName, fingerprint);
					}
					disconnect(
							handler, VersionedText.literal(
									"[AutoModpack] Your client stopped this connection: the server's certificate does not match the certificate saved for this server."));
				}
				case CLIENT_DECLINED -> {
					LOGGER.warn("{} dismissed the certificate verification prompt", playerName);
					disconnect(
							handler, VersionedText.literal(
									"[AutoModpack] Certificate verification was dismissed. Reconnect and verify the certificate to join."));
				}
				case JOIN_CANCELLED -> {
					LOGGER.info("{} cancelled the join during the optional modpack offer", playerName);
					disconnect(handler, VersionedText.literal("[AutoModpack] Join cancelled."));
				}
				case CONTRACT_MISMATCH -> {
					if (modpackRequired()) disconnect(handler, versionMismatchReason());
					else {
						LOGGER.info(
								"{} runs an AutoModpack version that cannot sync with this server; joining without the modpack",
								playerName);
					}
				}
				case LOADER_MISMATCH -> disconnect(
						handler,
						VersionedText.literal(
								"This server does not accept your mod loader. Join with "
										+ Environment.current().loader() + "."));
				case GENERATING -> disconnect(
						handler, VersionedText
								.literal("AutoModpack is generating modpack. Please wait a moment and try again."));
				default -> {
					disconnect(
							handler, VersionedText.literal(
									"[AutoModpack] Host server error. Please contact server administrator to check the server logs!"));
					LOGGER.error(
							"AutoModpack connection failed. Check the advertised endpoint and server configuration.");
					if (ServerConfigStore.current().disableInternalTLS) {
						LOGGER.warn(
								"Internal TLS termination is disabled; clients still use TLS and a compatible terminator must forward decrypted traffic to AutoModpack.");
					}
					LOGGER.warn(
							"Verify advertisedEndpointHost and advertisedEndpointPort, including any proxy or external routing configuration.");
					String fingerprint = Hosting.server().getCertificateFingerprint();
					if (fingerprint != null) LOGGER.warn("Server certificate fingerprint: {}", fingerprint);
				}
			}
		} catch (Exception e) {
			LOGGER.error("Error while handling AutoModpack connect response", e);
			disconnect(
					handler, VersionedText.literal(
							"[AutoModpack] Your modpack verification response was unreadable. Reconnect, and if it repeats ask the server administrator to check the server log."));
		}
	}

	private static void handleLegacyHandshakeResponse(ServerLoginPacketListenerImpl handler, boolean understood) {
		try {
			GameProfile profile = resolveProfile(handler);
			String playerName = GameHelpers.getPlayerName(profile);

			if (!understood) {
				markModded(handler, false);
				if (ServerConfigStore.current().validateSecrets) {
					SecretsStore.removeHostSecret(GameHelpers.getPlayerUUID(profile).toString());
				}
				LOGGER.warn("{} has not installed AutoModpack.", playerName);
				if (modpackRequired()) {
					disconnect(handler, VersionedText.literal(ServerConfigStore.current().nagMessage));
				}
				return;
			}

			markModded(handler, true);
			if (modpackRequired()) disconnect(handler, versionMismatchReason());
			else {
				LOGGER.info(
						"{} runs an older AutoModpack that cannot sync with this server; joining without the modpack",
						playerName);
			}
		} catch (Exception e) {
			LOGGER.error("Error while handling legacy AutoModpack handshake", e);
			disconnect(
					handler, VersionedText.literal(
							"[AutoModpack] The server failed to process your handshake. Ask the server administrator to check the server log."));
		}
	}

	private static Component versionMismatchReason() {
		String message = "AutoModpack version mismatch. This server runs " + Environment.current().modVersion()
				+ ", so install that version of AutoModpack for " + Environment.current().loader() + " to join.";
		String link = ServerConfigStore.current().nagClickableLink;
		if (link != null && !link.isBlank()) message += "\n\n" + link.trim();
		return VersionedText.literal(message);
	}

	private static GameProfile resolveProfile(ServerLoginPacketListenerImpl handler) {
		GameProfile profile = ((ServerLoginNetworkHandlerAccessor) handler).getGameProfile();
		String playerName = GameHelpers.getPlayerName(profile);
		if (playerName == null) throw new IllegalStateException("Player name is null");
		if (GameHelpers.getPlayerUUID(profile) == null) {
			UUID offlineUUID = UUID.nameUUIDFromBytes(("OfflinePlayer:" + playerName).getBytes(StandardCharsets.UTF_8));
			return new GameProfile(offlineUUID, playerName);
		}
		return profile;
	}

	private static boolean modpackRequired() {
		return ServerConfigStore.current().requireModpack && !nothingToServeHere();
	}

	private static boolean nothingToServeHere() {
		PackAbsence absence = Hosting.role().absence();
		return absence != null && Hosting.server().endpointOwner() == NettyServer.EndpointOwner.BUILT_IN;
	}

	private static void warnUnknownAcceptedLoaders() {
		if (ServerConfigStore.current().acceptedLoaders == null) return;
		for (String loader : ServerConfigStore.current().acceptedLoaders) {
			if (loader == null || loader.isBlank() || knownLoader(loader)) continue;
			LOGGER.warn("Unknown accepted-loader '{}'; it will never match", loader);
		}
	}

	private static boolean knownLoader(String loader) {
		for (ModPlatform type : ModPlatform.values()) {
			if (type.name().toLowerCase(Locale.ROOT).equals(loader.toLowerCase(Locale.ROOT))) return true;
		}
		return Environment.current().loader() != null && Environment.current().loader().equalsIgnoreCase(loader);
	}

	private static void markModded(ServerLoginPacketListenerImpl handler, boolean hasAutoModpack) {
		((ModdedClientFlag) ((ServerLoginNetworkHandlerAccessor) handler).getConnection())
				.automodpack$setHasAutoModpack(hasAutoModpack);
	}

	private static void disconnect(ServerLoginPacketListenerImpl handler, Component reason) {
		Connection connection = ((ServerLoginNetworkHandlerAccessor) handler).getConnection();
		connection.send(new ClientboundLoginDisconnectPacket(reason));
		connection.disconnect(reason);
	}
}
