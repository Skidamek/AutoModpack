package pl.skidam.automodpack.modpack;

import com.mojang.authlib.GameProfile;
import java.net.SocketAddress;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/*? if >= 1.21.9 {*/
import net.minecraft.server.players.NameAndId;
/*?}*/

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.TextColor;
import net.minecraft.server.level.ServerPlayer;

import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ServerConfigJsons;

/*? if >=1.21.5 {*/
import java.net.URI;
/*?}*/

import static pl.skidam.automodpack.init.Common.server;

public class GameHelpers {
	private static final Logger LOGGER = LogManager.getLogger(GameHelpers.class);
	private static final long AUTHORIZATION_TIMEOUT_SECONDS = 5;

	/**
	 * The non-blocking login check: the future completes when the server thread answers, so a lagging server delays the
	 * login instead of being misreported as an unauthorized player. The login tripwire owns the upper bound.
	 */
	public static CompletableFuture<Boolean> isPlayerAuthorizedAsync(SocketAddress address, UUID playerUuid, String playerName) {
		if (server.isStopped()) return CompletableFuture.completedFuture(false);
		return server.submit(() -> checkPlayerAuthorizedInternal(address, playerUuid, playerName));
	}

	// Simpler version of `PlayerManager.checkCanJoin`; always runs against the exact identity the login presented.
	// HTTP callers run off the server thread and keep this bounded so one wedged server cannot pin their worker. A
	// timeout or a stopping server is reported as unavailable so HTTP answers 503, never a permanent 401.
	public static boolean isPlayerAuthorized(SocketAddress address, UUID playerUuid, String playerName) {
		if (server.isStopped()) {
			throw new Secrets.AuthorizationUnavailableException("The game server is stopped, so the player authorization is unavailable", null);
		}

		if (server.isSameThread()) {
			return checkPlayerAuthorizedInternal(address, playerUuid, playerName);
		}

		try {
			return server.submit(() -> checkPlayerAuthorizedInternal(address, playerUuid, playerName)).get(AUTHORIZATION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new Secrets.AuthorizationUnavailableException("Interrupted while checking whether " + playerName + " is authorized", e);
		} catch (ExecutionException | TimeoutException | RuntimeException e) {
			// A stopping or wedged server must never pin the JVM-lifetime login worker forever.
			LOGGER.warn("Could not check whether {} is authorized to join; the server is stopping or busy", playerName, e);
			throw new Secrets.AuthorizationUnavailableException("The server tick thread did not answer whether " + playerName + " is authorized", e);
		}
	}

	private static boolean checkPlayerAuthorizedInternal(SocketAddress address, UUID playerUuid, String playerName) {
		var playerManager = server.getPlayerList();
		var playerId = /*? if >= 1.21.9 {*/new NameAndId(playerUuid, playerName);/*?} else {*//*new GameProfile(playerUuid, playerName);*//*?}*/
		if (playerManager.getBans().isBanned(playerId)) {
			return false;
		}
		if (!playerManager.isWhiteListed(playerId)) {
			return false;
		}
		if (playerManager.getIpBans().isBanned(address)) {
			return false;
		}

		return true;
	}

	public static String getPlayerName(GameProfile profile) {
		/*? if >= 1.21.9 {*/
		return profile.name();
		/*?} else {*/
		/*return profile.getName();
		*//*?}*/
	}

	public static UUID getPlayerUUID(GameProfile profile) {
		/*? if >= 1.21.9 {*/
		return profile.id();
		/*?} else {*/
		/*return profile.getId();
		*//*?}*/
	}

	/** Sends the post-join chat nag: the bold nag message plus the clickable download row. */
	public static void sendNag(ServerPlayer player, ServerConfigJsons.ServerConfigFieldsV3 config) {
		Component nagText = VersionedText.literal(config.nagMessage).withStyle(style -> style.withBold(true));
		MutableComponent nagClickableText = VersionedText.literal(config.nagClickableMessage).withStyle(style -> style.withUnderlined(true).withColor(TextColor.fromLegacyFormat(ChatFormatting.BLUE)));
		String link = config.nagClickableLink == null ? null : config.nagClickableLink.trim();
		if (link != null && !link.isBlank()) {
			try {
				/*? if >=1.21.5 {*/
				URI uri = URI.create(link);
				String scheme = uri.getScheme();
				if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
					throw new IllegalArgumentException("Unsupported link scheme: " + scheme);
				}
				nagClickableText = nagClickableText.withStyle(style -> style.withClickEvent(new ClickEvent.OpenUrl(uri)));
				/*?} else {*/
				/*nagClickableText = nagClickableText.withStyle(style -> style.withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, link)));
				*//*?}*/
			} catch (IllegalArgumentException e) {
				LOGGER.warn("Invalid nagClickableLink '{}'; sending the nag without a clickable link", link, e);
			}
		}
		/*? if >=26.1 {*/
		player.sendSystemMessage(nagText, false);
		player.sendSystemMessage(nagClickableText, false);
		/*?} else {*/
		/*player.displayClientMessage(nagText, false);
		player.displayClientMessage(nagClickableText, false);
		*//*?}*/
	}
}
