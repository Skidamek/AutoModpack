package pl.skidam.automodpack.networking.packet;

import java.nio.charset.StandardCharsets;
import java.util.Set;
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
import pl.skidam.automodpack.networking.server.ModdedClientFlag;
import pl.skidam.automodpack.networking.server.ServerLoginNetworkAddon;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.auth.SecretsStore;
import pl.skidam.automodpack_core.client.JoinOutcome;
import pl.skidam.automodpack_core.config.ConfigUtils;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.host.Hosting;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.HostAdvertisement;
import pl.skidam.automodpack_core.protocol.WireJsons;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.protocol.netty.ServerHolepunchBridge;
import pl.skidam.automodpack_core.utils.Threads;

public class ConnectS2CPacket {
	private static final Logger LOGGER = LogManager.getLogger(ConnectS2CPacket.class);
	// One thread: SecretsCache.save is synchronized and file-locked anyway, so more threads would only queue on it.
	private static final ExecutorService LOGIN_WORK = Executors
			.newSingleThreadExecutor(Threads.daemon("AutoModpack Login #%d"));

	public static ExecutorService loginExecutor() {
		return LOGIN_WORK;
	}

	/** Result of building a connect payload for login, configuration sync, or play live-sync. */
	public record PreparedConnect(WireJsons.ConnectFields fields, Component rejectReason) {
		public static PreparedConnect ok(WireJsons.ConnectFields fields) {
			return new PreparedConnect(fields, null);
		}

		public static PreparedConnect rejected(Component reason) {
			return new PreparedConnect(null, reason);
		}
	}

	/** Builds the server's {@link WireJsons.ConnectFields} for {@code profile}, issuing a fresh download secret when enabled. */
	public static PreparedConnect prepareConnect(GameProfile profile, String playerName) {
		boolean generating = Hosting.executor().isGenerating();
		// A required pack mid-publish would hand out the previous generation to a server whose mods may already differ.
		if (generating && ServerConfigStore.current().requireAutoModpack) {
			return PreparedConnect.rejected(
					VersionedText.literal("AutoModpack is generating modpack. Please wait a moment and try again."));
		}

		WireJsons.RouteFields route = null;
		Secrets.Secret secret = null;
		if (!generating && !nothingToServeHere()) {
			if (ServerConfigStore.current().connectionMode == ModpackConnectionMode.HOLEPUNCH
					&& !ServerHolepunchBridge.isRegistered()) {
				LOGGER.error(
						"Modpack hosting is unavailable; rejecting {} instead of advertising an unreachable endpoint",
						playerName);
				return PreparedConnect.rejected(
						VersionedText.literal(
								"AutoModpack modpack hosting is unavailable on the server. Ask the admin to check the server log and try again later."));
			}
			if (ServerConfigStore.current().validateSecrets) {
				secret = Secrets.generateSecret();
				SecretsStore.saveHostSecret(GameHelpers.getPlayerUUID(profile).toString(), secret, playerName);
			}
			route = WireJsons.RouteFields.fromServerConfig(ServerConfigStore.current());
		}

		WireJsons.ConnectFields connect = new WireJsons.ConnectFields();
		HostAdvertisement.describeConnect(connect);
		connect.route = route;
		connect.secret = secret;
		return PreparedConnect.ok(connect);
	}

	/** Evaluates a client's {@link JoinOutcome} for login or configuration sync; returns a disconnect reason or null to continue. */
	public static Component evaluateOutcome(String playerName, JoinOutcome outcome) {
		return switch (outcome) {
			case CONTINUE -> {
				LOGGER.debug("{} is joining", playerName);
				yield null;
			}
			case CONTRACT_MISMATCH -> {
				if (modpackRequired()) yield versionMismatchReason();
				LOGGER.info(
						"{} runs an AutoModpack version that cannot sync with this server; joining without the modpack",
						playerName);
				yield null;
			}
			case LOADER_MISMATCH -> VersionedText.literal(
					"This server does not accept your mod loader. Join with " + Environment.current().loader() + ".");
			case CLIENT_REJECTED -> {
				LOGGER.warn(
						"{} refused this server's certificate: it does not match the fingerprint pinned on their client. Current server certificate fingerprint: {}.",
						playerName, Hosting.server().getCertificateFingerprint());
				yield null;
			}
			case HOST_ERROR -> {
				LOGGER.warn(
						"{} could not sync from this server's AutoModpack endpoint. Verify advertisedEndpointHost and advertisedEndpointPort, including any proxy or external routing configuration.",
						playerName);
				yield null;
			}
			default -> {
				LOGGER.info("{} left the join: {}", playerName, outcome);
				yield null;
			}
		};
	}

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
		PreparedConnect prepared = prepareConnect(profile, playerName);
		if (prepared.rejectReason() != null) {
			disconnect(handler, prepared.rejectReason());
			return;
		}
		FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
		buf.writeUtf(prepared.fields().toJson(), Short.MAX_VALUE);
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
				// The legacy packet has no "any loader" form, so a loader-agnostic pack still names this server's loader.
				Set<String> accepted = ConfigUtils.acceptedLoaders(ServerConfigStore.current());
				HandshakePacket legacy = new HandshakePacket(
						accepted == null ? Set.of(Environment.current().loader()) : accepted,
						Environment.current().modVersion(), Environment.current().mcVersion());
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

			// The client ends every join it does not take itself, with its own screen; only the requireAutoModpack and loader gates kick here.
			JoinOutcome outcome = JoinOutcome.fromCode(buf.readByte());
			if (buf.isReadable()) {
				((ModdedClientFlag) ((ServerLoginNetworkHandlerAccessor) handler).getConnection())
						.automodpack$setServerScreenVersion(buf.readByte());
			}
			Component reason = evaluateOutcome(playerName, outcome);
			if (reason != null) disconnect(handler, reason);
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
		return ServerConfigStore.current().requireAutoModpack && !nothingToServeHere();
	}

	private static boolean nothingToServeHere() {
		PackAbsence absence = Hosting.role().absence();
		return absence != null && Hosting.server().endpointOwner() == NettyServer.EndpointOwner.BUILT_IN;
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
