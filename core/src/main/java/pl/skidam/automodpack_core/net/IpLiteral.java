package pl.skidam.automodpack_core.net;

/** Strict IP literals with no DNS: a hostname, a zone id or a non-RFC form (an octet over 3 digits, a group over 4) parses to null. */
public final class IpLiteral {
	private static final byte[] IPV4_MAPPED_PREFIX = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff};

	private IpLiteral() {}

	/** Parses a strict IPv4/IPv6 literal into bytes; anything else, including a hostname, fails without DNS. */
	public static byte[] parse(String host) {
		if (host == null) return null;
		String literal = host;
		if (literal.startsWith("[") || literal.endsWith("]")) {
			if (literal.length() < 2 || !literal.startsWith("[") || !literal.endsWith("]")) return null;
			literal = literal.substring(1, literal.length() - 1);
		}
		if (literal.isEmpty()) return null;
		return literal.indexOf(':') < 0 ? parseIpv4(literal) : parseIpv6(literal);
	}

	private static byte[] parseIpv4(String literal) {
		String[] octets = literal.split("\\.", -1);
		if (octets.length != 4) return null;
		byte[] address = new byte[4];
		for (int index = 0; index < octets.length; index++) {
			String octet = octets[index];
			if (octet.isEmpty() || octet.length() > 3) return null;
			int value = 0;
			for (int digit = 0; digit < octet.length(); digit++) {
				char c = octet.charAt(digit);
				if (c < '0' || c > '9') return null;
				value = value * 10 + (c - '0');
			}
			if (value > 255) return null;
			address[index] = (byte) value;
		}
		return address;
	}

	private static byte[] parseIpv6(String literal) {
		for (int index = 0; index < literal.length(); index++) {
			char c = literal.charAt(index);
			if (!isHexDigit(c) && c != ':' && c != '.') return null;
		}

		String hexText = literal;
		byte[] ipv4 = null;
		int lastColon = literal.lastIndexOf(':');
		if (literal.indexOf('.') >= 0) {
			// A dotted quad is legal only as the trailing 32 bits.
			ipv4 = parseIpv4(literal.substring(lastColon + 1));
			if (ipv4 == null) return null;
			String beforeIpv4 = literal.substring(0, lastColon + 1);
			boolean followsCompression = beforeIpv4.length() >= 2 && beforeIpv4.charAt(beforeIpv4.length() - 2) == ':';
			if (!beforeIpv4.isEmpty() && beforeIpv4.endsWith(":") && !followsCompression) {
				beforeIpv4 = beforeIpv4.substring(0, beforeIpv4.length() - 1);
			}
			hexText = beforeIpv4;
		}
		if (hexText.isEmpty()) return null;
		for (int index = 0; index < hexText.length(); index++) {
			char c = hexText.charAt(index);
			if (!isHexDigit(c) && c != ':') return null;
		}

		int compression = hexText.indexOf("::");
		if (compression != hexText.lastIndexOf("::")) return null;
		String[] headParts;
		String[] tailParts;
		if (compression >= 0) {
			String headText = hexText.substring(0, compression);
			String tailText = hexText.substring(compression + 2);
			headParts = headText.isEmpty() ? new String[0] : headText.split(":", -1);
			tailParts = tailText.isEmpty() ? new String[0] : tailText.split(":", -1);
		} else {
			headParts = hexText.split(":", -1);
			tailParts = new String[0];
		}

		int units = ipv4 == null ? 0 : 2;
		for (String part : headParts) {
			if (!isHexGroup(part)) return null;
			units++;
		}
		for (String part : tailParts) {
			if (!isHexGroup(part)) return null;
			units++;
		}
		// "::" stands for at least one zero group, so it may not sit beside eight explicit groups.
		if (compression >= 0 ? units >= 8 : units != 8) return null;

		byte[] address = new byte[16];
		int position = 0;
		for (String part : headParts) position = writeGroup(address, position, Integer.parseInt(part, 16));
		if (compression >= 0) position += (8 - units) * 2;
		for (String part : tailParts) position = writeGroup(address, position, Integer.parseInt(part, 16));
		if (ipv4 != null) System.arraycopy(ipv4, 0, address, position, ipv4.length);
		return address;
	}

	private static int writeGroup(byte[] address, int position, int value) {
		address[position++] = (byte) (value >>> 8);
		address[position++] = (byte) value;
		return position;
	}

	private static boolean isHexGroup(String group) {
		if (group.isEmpty() || group.length() > 4) return false;
		for (int index = 0; index < group.length(); index++) {
			if (!isHexDigit(group.charAt(index))) return false;
		}
		return true;
	}

	private static boolean isHexDigit(char c) {
		return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
	}

	/** The IPv4 address an IPv4-mapped IPv6 address ({@code ::ffff:a.b.c.d}) carries, or null for any other address. */
	public static byte[] mappedIpv4(byte[] address) {
		if (address.length != 16) return null;
		for (int index = 0; index < IPV4_MAPPED_PREFIX.length; index++) {
			if (address[index] != IPV4_MAPPED_PREFIX[index]) return null;
		}
		return new byte[]{address[12], address[13], address[14], address[15]};
	}

	/** Dotted IPv4, or lowercase IPv6 with its longest run of two or more zero groups compressed to {@code ::}. */
	public static String format(byte[] address) {
		if (address.length == 4) {
			return Byte.toUnsignedInt(address[0]) + "." + Byte.toUnsignedInt(address[1]) + "."
					+ Byte.toUnsignedInt(address[2]) + "." + Byte.toUnsignedInt(address[3]);
		}
		int[] groups = new int[8];
		for (int i = 0; i < groups.length; i++) {
			groups[i] = (Byte.toUnsignedInt(address[i * 2]) << 8) | Byte.toUnsignedInt(address[i * 2 + 1]);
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
