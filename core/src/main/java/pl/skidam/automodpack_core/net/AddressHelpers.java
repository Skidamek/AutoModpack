package pl.skidam.automodpack_core.net;

import java.net.IDN;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

public class AddressHelpers {
	private static final int MINECRAFT_DEFAULT_PORT = 25565;

	public static InetSocketAddress format(String host, int port) {
		if (port < 0 || port > 65535) throw new IllegalArgumentException("Port must be in 0..65535");
		return InetSocketAddress.createUnresolved(normalizeHost(host), port);
	}

	public static String formatAddress(InetSocketAddress address) {
		Objects.requireNonNull(address, "address");
		InetSocketAddress normalized = format(address.getHostString(), address.getPort());
		String host = normalized.getHostString();
		if (host.contains(":")) host = "[" + host + "]";
		return host + ":" + normalized.getPort();
	}

	/** Formats the resolved bytes, so a PTR hostname carried by the socket address cannot reappear in a diagnostic. */
	public static String formatAddressLiteral(InetSocketAddress address) {
		Objects.requireNonNull(address, "address");
		InetAddress inetAddress = address.getAddress();
		if (inetAddress == null) return formatAddress(address);
		String host = inetAddress.getHostAddress();
		if (host.contains(":")) host = "[" + host + "]";
		return host + ":" + address.getPort();
	}

	public static InetSocketAddress parseOrigin(String address) {
		return parseStrict(address, false);
	}

	public static InetSocketAddress parseEndpoint(String address) {
		return parseStrict(address, true);
	}

	private static InetSocketAddress parseStrict(String address, boolean requireExplicitPort) {
		if (address == null) throw new IllegalArgumentException("Address is required");
		String value = address.trim();
		if (value.isEmpty()) throw new IllegalArgumentException("Address is blank");

		String host;
		Integer port = null;
		if (value.startsWith("[")) {
			int closingBracket = value.indexOf(']');
			if (closingBracket < 0) throw new IllegalArgumentException("Bracketed IPv6 address is missing ']'");
			host = value.substring(1, closingBracket);
			if (!host.contains(":")) throw new IllegalArgumentException("Brackets are only valid for IPv6 addresses");
			String remainder = value.substring(closingBracket + 1);
			if (!remainder.isEmpty()) {
				if (!remainder.startsWith(":") || remainder.length() == 1) {
					throw new IllegalArgumentException("Invalid text after bracketed IPv6 address");
				}
				port = parsePort(remainder.substring(1));
			}
		} else {
			int firstColon = value.indexOf(':');
			int lastColon = value.lastIndexOf(':');
			if (firstColon >= 0 && firstColon == lastColon) {
				host = value.substring(0, firstColon);
				port = parsePort(value.substring(firstColon + 1));
			} else {
				host = value;
			}
		}

		if (requireExplicitPort && port == null) {
			throw new IllegalArgumentException("Endpoint must include an explicit port");
		}
		return InetSocketAddress.createUnresolved(normalizeHost(host), port == null ? MINECRAFT_DEFAULT_PORT : port);
	}

	private static int parsePort(String port) {
		if (port.isEmpty() || !port.chars().allMatch(Character::isDigit)) {
			throw new IllegalArgumentException("Port must be numeric");
		}
		try {
			int parsed = Integer.parseInt(port);
			if (parsed < 1 || parsed > 65535) throw new IllegalArgumentException("Port must be in 1..65535");
			return parsed;
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Port must be in 1..65535", e);
		}
	}

	/**
	 * Non-throwing normalization for consumers that want a pure DNS name: empty for null, blank, IP literals and hosts
	 * IDN rejects. Same trailing-dot strip and IDN flags ({@code USE_STD3_ASCII_RULES}, ROOT lowercase) as {@link #format}.
	 */
	public static Optional<String> normalizeDnsHost(String host) {
		if (host == null) return Optional.empty();
		String normalized = host.trim();
		if (normalized.isEmpty() || isIpLiteral(normalized)) return Optional.empty();
		if (normalized.endsWith(".")) normalized = normalized.substring(0, normalized.length() - 1);
		try {
			normalized = IDN.toASCII(normalized, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
		} catch (IllegalArgumentException e) {
			return Optional.empty();
		}
		return normalized.isBlank() ? Optional.empty() : Optional.of(normalized);
	}

	public static boolean isIpLiteral(String host) {
		if (host == null) return false;
		String value = stripIpv6Brackets(host.trim());
		if (value.contains(":")) return true;
		if (!value.matches("\\d{1,3}(\\.\\d{1,3}){3}")) return false;
		for (String octet : value.split("\\.")) {
			if (Integer.parseInt(octet) > 255) return false;
		}
		return true;
	}

	/** A loopback address written as a literal, so diagnostics can name a local tunnel without resolving a hostname. */
	public static boolean isLoopbackLiteral(String host) {
		if (!isIpLiteral(host)) return false;
		try {
			return InetAddress.getByName(host).isLoopbackAddress();
		} catch (UnknownHostException e) {
			return false;
		}
	}

	/**
	 * The host an unadvertised endpoint uses. A hostname-routed tunnel keeps the connected hostname; an IP-literal or
	 * loopback join keeps the literal address the game reached, because {@code getHostString()} can carry a PTR name
	 * that re-resolves to the other IP family.
	 */
	public static String endpointHost(InetSocketAddress connected, InetSocketAddress origin) {
		if (connected.getAddress() == null || origin == null) return connected.getHostString();
		if (isIpLiteral(origin.getHostString()) || connected.getAddress().isLoopbackAddress()) {
			return connected.getAddress().getHostAddress();
		}
		return connected.getHostString();
	}

	private static String stripIpv6Brackets(String host) {
		return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
	}

	private static String normalizeHost(String host) {
		if (host == null) throw new IllegalArgumentException("Host is required");
		String normalized = host.trim();
		if (normalized.isEmpty()) throw new IllegalArgumentException("Host is blank");

		if (normalized.contains(":")) return normalizeIpv6(normalized);
		if (normalized.matches("[0-9.]+")) {
			String ipv4 = tryNormalizeIpv4(normalized);
			if (ipv4 != null) return ipv4;
		}

		if (normalized.endsWith(".")) normalized = normalized.substring(0, normalized.length() - 1);
		if (normalized.isEmpty()) throw new IllegalArgumentException("Host is blank");
		try {
			return IDN.toASCII(normalized, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("Invalid DNS host: " + host, e);
		}
	}

	private static String tryNormalizeIpv4(String host) {
		String[] parts = host.split("\\.", -1);
		if (parts.length != 4) return null;
		StringBuilder normalized = new StringBuilder();
		for (String part : parts) {
			if (part.isEmpty() || !part.chars().allMatch(Character::isDigit)) return null;
			int value;
			try {
				value = Integer.parseInt(part);
			} catch (NumberFormatException e) {
				return null;
			}
			if (value > 255) return null;
			if (!normalized.isEmpty()) normalized.append('.');
			normalized.append(value);
		}
		return normalized.toString();
	}

	private static String normalizeIpv6(String host) {
		if (host.contains("%")) throw new IllegalArgumentException("Scoped IPv6 addresses are not supported: " + host);
		try {
			InetAddress parsed = InetAddress.getByName(host);
			if (!(parsed instanceof Inet6Address)) throw new IllegalArgumentException("Invalid IPv6 address: " + host);
			return formatIpv6(parsed.getAddress());
		} catch (UnknownHostException e) {
			throw new IllegalArgumentException("Invalid IPv6 address: " + host, e);
		}
	}

	private static String formatIpv6(byte[] bytes) {
		int[] groups = new int[8];
		for (int i = 0; i < groups.length; i++) {
			groups[i] = (Byte.toUnsignedInt(bytes[i * 2]) << 8) | Byte.toUnsignedInt(bytes[i * 2 + 1]);
		}

		int bestStart = -1;
		int bestLength = 0;
		for (int i = 0; i < groups.length;) {
			if (groups[i] != 0) {
				i++;
				continue;
			}
			int start = i;
			while (i < groups.length && groups[i] == 0) i++;
			int length = i - start;
			if (length > bestLength && length >= 2) {
				bestStart = start;
				bestLength = length;
			}
		}

		StringBuilder result = new StringBuilder();
		for (int i = 0; i < groups.length; i++) {
			if (i == bestStart) {
				result.append("::");
				i += bestLength - 1;
				continue;
			}
			if (!result.isEmpty() && result.charAt(result.length() - 1) != ':') result.append(':');
			result.append(Integer.toHexString(groups[i]));
		}
		return result.toString();
	}
}
