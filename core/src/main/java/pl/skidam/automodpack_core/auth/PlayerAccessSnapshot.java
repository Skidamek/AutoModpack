package pl.skidam.automodpack_core.auth;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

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
		whitelistedIds = copyIds(whitelistedIds);
		whitelistedNames = copyNames(whitelistedNames);
		bannedIds = copyIds(bannedIds);
		bannedNames = copyNames(bannedNames);
		bannedIps = copyIps(bannedIps);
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

	private static Set<UUID> copyIds(Set<UUID> input) {
		if (input == null || input.isEmpty()) return Set.of();
		Set<UUID> copy = new HashSet<>();
		for (UUID id : input) {
			if (id != null) copy.add(id);
		}
		return Set.copyOf(copy);
	}

	private static Set<String> copyNames(Set<String> input) {
		if (input == null || input.isEmpty()) return Set.of();
		Set<String> copy = new HashSet<>();
		for (String name : input) {
			if (name != null && !name.isBlank()) copy.add(name);
		}
		return Set.copyOf(copy);
	}

	private static Set<String> copyIps(Set<String> input) {
		if (input == null || input.isEmpty()) return Set.of();
		Set<String> copy = new HashSet<>();
		for (String ip : input) {
			String normalized = normalizeIp(ip);
			if (normalized != null) copy.add(normalized);
		}
		return Set.copyOf(copy);
	}

	private static String normalizeIp(String raw) {
		if (raw == null) return null;
		String value = raw.trim();
		if (value.length() >= 2 && value.charAt(0) == '[' && value.charAt(value.length() - 1) == ']') {
			value = value.substring(1, value.length() - 1).trim();
		}
		int zone = value.indexOf('%');
		if (zone > 0) value = value.substring(0, zone);
		if (value.isEmpty()) return null;
		if (isNumericLiteral(value)) {
			try {
				return InetAddress.getByName(value).getHostAddress().toLowerCase(Locale.ROOT);
			} catch (UnknownHostException ignored) {
				// Not a valid literal after all; fall back to the lowercased text for hostname entries.
			}
		}
		return value.toLowerCase(Locale.ROOT);
	}

	private static boolean isNumericLiteral(String value) {
		if (value.indexOf(':') >= 0) {
			for (int i = 0; i < value.length(); i++) {
				char c = value.charAt(i);
				boolean hex = c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
				if (c != ':' && c != '.' && !hex) return false;
			}
			return true;
		}
		if (!value.matches("\\d{1,3}(\\.\\d{1,3}){3}")) return false;
		for (String octet : value.split("\\.")) {
			if (Integer.parseInt(octet) > 255) return false;
		}
		return true;
	}
}
