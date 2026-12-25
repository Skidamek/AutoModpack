package pl.skidam.automodpack_core.auth;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import pl.skidam.automodpack_core.net.IpLiteral;

/**
 * Immutable, tick-published view of the game server's whitelist and bans. Checking it is pure and lock-free, so the
 * HTTP event loop answers authorization without touching the game thread, the filesystem, or any cache with a TTL.
 */
public record PlayerAccessSnapshot(
		boolean serverRunning,
		boolean whitelistEnabled,
		Set<UUID> whitelistedIds,
		Set<String> whitelistedNames,
		Set<UUID> bannedIds,
		Set<String> bannedNames,
		Set<String> bannedIps) {
	public PlayerAccessSnapshot {
		whitelistedIds = copy(whitelistedIds, id -> id);
		whitelistedNames = copy(whitelistedNames, PlayerAccessSnapshot::presentName);
		bannedIds = copy(bannedIds, id -> id);
		bannedNames = copy(bannedNames, PlayerAccessSnapshot::presentName);
		bannedIps = copy(bannedIps, PlayerAccessSnapshot::normalizeIp);
	}

	public static PlayerAccessSnapshot unavailable() {
		return new PlayerAccessSnapshot(false, false, Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
	}

	public AccessVerdict check(UUID id, String name, SocketAddress remote) {
		if (!serverRunning) return AccessVerdict.UNAVAILABLE;
		// Minecraft's UserBanList and UserWhiteList key entries by UUID; fall back to names only when no UUID exists
		// so a player who adopts a banned player's old username is never falsely denied.
		if (id != null) {
			if (bannedIds.contains(id)) return AccessVerdict.DENIED;
			if (whitelistEnabled && !whitelistedIds.contains(id)) return AccessVerdict.DENIED;
		} else {
			if (name != null && bannedNames.contains(name)) return AccessVerdict.DENIED;
			if (whitelistEnabled && (name == null || !whitelistedNames.contains(name))) return AccessVerdict.DENIED;
		}
		if (isIpBanned(remote)) return AccessVerdict.DENIED;
		return AccessVerdict.ALLOWED;
	}

	private boolean isIpBanned(SocketAddress remote) {
		if (bannedIps.isEmpty() || !(remote instanceof InetSocketAddress address)) return false;
		InetAddress resolved = address.getAddress();
		String candidate = resolved != null ? resolved.getHostAddress() : address.getHostString();
		String normalized = normalizeIp(candidate);
		return normalized != null && bannedIps.contains(normalized);
	}

	/** Drops null entries and those {@code normalize} answers null for; Minecraft's lists are not ours to trust. */
	private static <T> Set<T> copy(Set<T> input, UnaryOperator<T> normalize) {
		if (input == null) return Set.of();
		return input.stream()
				.filter(Objects::nonNull)
				.map(normalize)
				.filter(Objects::nonNull)
				.collect(Collectors.toUnmodifiableSet());
	}

	private static String presentName(String name) {
		return name.isBlank() ? null : name;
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
