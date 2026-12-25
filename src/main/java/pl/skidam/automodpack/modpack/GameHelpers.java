package pl.skidam.automodpack.modpack;

import com.mojang.authlib.GameProfile;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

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
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.StoredUserList;

import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.mixin.core.StoredUserEntryAccessor;
import pl.skidam.automodpack_core.auth.PlayerAccessSnapshot;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.host.Hosting;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;

/*? if >=1.21.5 {*/
import java.net.URI;
/*?}*/

import static pl.skidam.automodpack.init.Common.server;

public class GameHelpers {
	private static final Logger LOGGER = LogManager.getLogger(GameHelpers.class);

	/** 1 s beats the 30 s revocation SLA while staying off every tick; wall time, because tickCount stops while a 1.21.2+ server pauses when empty. */
	private static final long ACCESS_SNAPSHOT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);
	private static NettyServer lastPublishedHost;
	private static long lastPublishedNanos;

	/** Captures the live whitelist, operator, ban and IP-ban lists and publishes them when they changed. */
	public static void publishPlayerAccessSnapshot(MinecraftServer minecraftServer) {
		NettyServer host = Hosting.serverOrNull();
		if (host == null) {
			lastPublishedHost = null;
			return;
		}
		lastPublishedHost = host;
		lastPublishedNanos = System.nanoTime();
		host.publishPlayerAccess(capturePlayerAccess(minecraftServer));
	}

	/** Refreshes the snapshot every second of server ticks, paused ones included, or immediately for a newly started host. */
	public static void tickPlayerAccessSnapshot(MinecraftServer minecraftServer) {
		NettyServer host = Hosting.serverOrNull();
		if (host == null) {
			lastPublishedHost = null;
			return;
		}
		long now = System.nanoTime();
		if (host == lastPublishedHost && now - lastPublishedNanos < ACCESS_SNAPSHOT_INTERVAL_NANOS) return;
		lastPublishedHost = host;
		lastPublishedNanos = now;
		host.publishPlayerAccess(capturePlayerAccess(minecraftServer));
	}

	/** Marks the server stopped so HTTP download requests answer 503 Retry-After until the next tick publishes. */
	public static void markPlayerAccessUnavailable() {
		lastPublishedHost = null;
		NettyServer host = Hosting.serverOrNull();
		if (host != null) host.publishPlayerAccess(PlayerAccessSnapshot.unavailable());
	}

	private static PlayerAccessSnapshot capturePlayerAccess(MinecraftServer minecraftServer) {
		if (minecraftServer == null || minecraftServer.isStopped()) return PlayerAccessSnapshot.unavailable();
		var playerManager = minecraftServer.getPlayerList();
		if (playerManager == null) return PlayerAccessSnapshot.unavailable();
		Set<UUID> whitelistedIds = new HashSet<>();
		Set<String> whitelistedNames = new HashSet<>();
		Set<UUID> bannedIds = new HashSet<>();
		Set<String> bannedNames = new HashSet<>();
		Set<String> bannedIps = new HashSet<>();
		collectUsers(playerManager.getWhiteList(), whitelistedIds, whitelistedNames);
		// PlayerList.isWhiteListed lets operators join even when the whitelist is on; fold them into the allowed set.
		collectUsers(playerManager.getOps(), whitelistedIds, whitelistedNames);
		collectUsers(playerManager.getBans(), bannedIds, bannedNames);
		collectIpBans(playerManager.getIpBans(), bannedIps);
		return new PlayerAccessSnapshot(
				true, playerManager.isUsingWhitelist(), whitelistedIds, whitelistedNames, bannedIds, bannedNames,
				bannedIps);
	}

	private static void collectUsers(StoredUserList<?, ?> list, Set<UUID> ids, Set<String> names) {
		for (Object user : activeUsers(list)) {
			/*? if >= 1.21.9 {*/
			if (user instanceof NameAndId nameAndId) {
				if (nameAndId.id() != null) ids.add(nameAndId.id());
				if (nameAndId.name() != null && !nameAndId.name().isBlank()) names.add(nameAndId.name());
			}
			/*?} else {*/
			/*if (user instanceof GameProfile profile) {
				UUID id = getPlayerUUID(profile);
				if (id != null) ids.add(id);
				String name = getPlayerName(profile);
				if (name != null && !name.isBlank()) names.add(name);
			}
			*//*?}*/
		}
	}

	/** Whom the list's unexpired entries name. */
	private static List<Object> activeUsers(StoredUserList<?, ?> list) {
		List<Object> users = new ArrayList<>();
		if (list == null) return users;
		for (Object entry : list.getEntries()) {
			StoredUserEntryAccessor accessor = (StoredUserEntryAccessor) (Object) entry;
			Object user = accessor.automodpack$hasExpired() ? null : accessor.automodpack$getUser();
			if (user != null) users.add(user);
		}
		return users;
	}

	private static void collectIpBans(StoredUserList<?, ?> list, Set<String> bannedIps) {
		for (Object user : activeUsers(list)) {
			if (user instanceof String ip && !ip.isBlank()) bannedIps.add(ip);
		}
	}

	/**
	 * The non-blocking login check: the future completes when the server thread answers, so a lagging server delays the
	 * login instead of being misreported as an unauthorized player. The login tripwire owns the upper bound.
	 */
	public static CompletableFuture<Boolean> isPlayerAuthorizedAsync(
			SocketAddress address,
			UUID playerUuid,
			String playerName) {
		if (server == null || server.isStopped()) return CompletableFuture.completedFuture(false);
		return server.submit(() -> checkPlayerAuthorizedInternal(address, playerUuid, playerName));
	}

	// Simpler version of `PlayerManager.checkCanJoin`; always runs against the exact identity the login presented.
	private static boolean checkPlayerAuthorizedInternal(
			SocketAddress address,
			UUID playerUuid,
			String playerName) {
		var playerManager = server.getPlayerList();
		var playerId = /*? if >= 1.21.9 {*/new NameAndId(playerUuid, playerName);/*?} else {*//*new GameProfile(playerUuid, playerName);*//*?}*/
		if (playerManager.getBans().isBanned(playerId)) return false;
		if (!playerManager.isWhiteListed(playerId)) return false;
		if (playerManager.getIpBans().isBanned(address)) return false;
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

	/** Whether the player is the one whose singleplayer or LAN world this is. */
	public static boolean ownsWorld(ServerPlayer player) {
		MinecraftServer server = player.createCommandSourceStack().getServer();
		/*? if >= 1.21.9 {*/
		return server.isSingleplayerOwner(player.nameAndId());
		/*?} else {*/
		/*return server.isSingleplayerOwner(player.getGameProfile());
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
