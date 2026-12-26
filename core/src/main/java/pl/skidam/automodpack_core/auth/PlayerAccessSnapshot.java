package pl.skidam.automodpack_core.auth;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import pl.skidam.automodpack_core.net.IpLiteral;

/**
 * Immutable, tick-published answer of the game server to who may download. Checking it is pure and lock-free, so the
 * HTTP event loop answers authorization without touching the game thread, the filesystem, or any cache with a TTL.
 *
 * <p>{@code refusedPlayers} are the players with a download secret whom Minecraft itself would turn away. Their ids come
 * from asking its login check, never from comparing list entries: a mod may match the lists by name, and its entries
 * then carry another UUID. A player missing here was let in by that same check when their secret was issued.
 */
public record PlayerAccessSnapshot(boolean serverRunning, Set<UUID> refusedPlayers, Set<String> bannedIps) {
	public PlayerAccessSnapshot {
		refusedPlayers = Set.copyOf(refusedPlayers);
		bannedIps = bannedIps.stream()
				.filter(Objects::nonNull)
				.map(PlayerAccessSnapshot::normalizeIp)
				.filter(Objects::nonNull)
				.collect(Collectors.toUnmodifiableSet());
	}

	public static PlayerAccessSnapshot unavailable() {
		return new PlayerAccessSnapshot(false, Set.of(), Set.of());
	}

	public AccessVerdict check(UUID player, SocketAddress remote) {
		if (!serverRunning) return AccessVerdict.UNAVAILABLE;
		return refusedPlayers.contains(player) || isIpBanned(remote) ? AccessVerdict.DENIED : AccessVerdict.ALLOWED;
	}

	private boolean isIpBanned(SocketAddress remote) {
		if (bannedIps.isEmpty() || !(remote instanceof InetSocketAddress address)) return false;
		InetAddress resolved = address.getAddress();
		String candidate = resolved != null ? resolved.getHostAddress() : address.getHostString();
		String normalized = normalizeIp(candidate);
		return normalized != null && bannedIps.contains(normalized);
	}

	private static String normalizeIp(String raw) {
		String value = raw.trim();
		if (value.length() >= 2 && value.charAt(0) == '[' && value.charAt(value.length() - 1) == ']') {
			value = value.substring(1, value.length() - 1).trim();
		}
		int zone = value.indexOf('%');
		if (zone > 0) value = value.substring(0, zone);
		if (value.isEmpty()) return null;
		byte[] address = IpLiteral.parse(value);
		if (address == null) return value.toLowerCase(Locale.ROOT);
		byte[] ipv4 = IpLiteral.mappedIpv4(address);
		return IpLiteral.format(ipv4 != null ? ipv4 : address);
	}
}
