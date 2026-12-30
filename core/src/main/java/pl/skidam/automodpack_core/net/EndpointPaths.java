package pl.skidam.automodpack_core.net;

import java.util.regex.Pattern;

/**
 * Validated, normalized HTTP endpoint paths for subpath hosting and versioned document folders.
 *
 * <p>
 * Normalized paths are either {@code ""} (host root) or start with {@code '/'} with no trailing {@code '/'}, such as
 * {@code "/my-pack"} or {@code "/v/1.4.0-12"}.
 */
public final class EndpointPaths {
	/** Receipt: a versioned subpath like {@code /org/pack/v/1.21.4-build.1234} is ~35 chars; 256 is a tripwire. */
	private static final int MAX_PATH_LENGTH = 256;
	private static final Pattern SEGMENT = Pattern.compile("^[A-Za-z0-9._~-]+$");

	private EndpointPaths() {}

	/**
	 * Normalizes an optional HTTP path prefix. Blank or {@code "/"} becomes {@code ""}; otherwise returns
	 * {@code "/seg1/seg2"} with no trailing slash. Rejects traversal, empty segments, whitespace, query/fragment, and
	 * unsafe characters.
	 */
	public static String normalize(String raw) {
		if (raw == null) return "";
		String trimmed = raw.trim();
		if (trimmed.isEmpty() || trimmed.equals("/")) return "";
		if (trimmed.length() > MAX_PATH_LENGTH) {
			throw new IllegalArgumentException("Endpoint path exceeds " + MAX_PATH_LENGTH + " characters");
		}
		if (trimmed.indexOf('\\') >= 0) {
			throw new IllegalArgumentException("Endpoint path must use '/' separators: " + raw);
		}
		String body = trimmed;
		if (body.startsWith("/")) body = body.substring(1);
		if (body.endsWith("/")) body = body.substring(0, body.length() - 1);
		if (body.isEmpty()) {
			throw new IllegalArgumentException("Endpoint path has empty segments: " + raw);
		}
		String[] segments = body.split("/", -1);
		StringBuilder normalized = new StringBuilder(body.length() + 1);
		for (String segment : segments) {
			if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
				throw new IllegalArgumentException("Invalid segment in endpoint path: " + raw);
			}
			if (!SEGMENT.matcher(segment).matches()) {
				throw new IllegalArgumentException("Unsupported character in endpoint path: " + raw);
			}
			normalized.append('/').append(segment);
		}
		if (normalized.length() > MAX_PATH_LENGTH) {
			throw new IllegalArgumentException("Endpoint path exceeds " + MAX_PATH_LENGTH + " characters");
		}
		return normalized.toString();
	}

	/** Like {@link #normalize(String)}, returning {@code null} for the root path so optional JSON fields omit it. */
	public static String normalizeOrNull(String raw) {
		String normalized = normalize(raw);
		return normalized.isEmpty() ? null : normalized;
	}

	/** Endpoint paths apply only to HTTP mode; rejects any non-empty path on HOLEPUNCH or MAGIC routes. */
	public static void requireHttpForPaths(ModpackConnectionMode mode, String basePath, String documentsPath) {
		boolean hasPath = (basePath != null && !basePath.isEmpty())
				|| (documentsPath != null && !documentsPath.isEmpty());
		if (hasPath && mode != ModpackConnectionMode.HTTP) {
			throw new IllegalArgumentException("Endpoint paths are only supported in HTTP connection mode");
		}
	}

	/** Combined prefix under which documents ({@code head}, {@code journal}, {@code head.sig}, {@code advertise}) live. */
	public static String documentPrefix(String basePath, String documentsPath) {
		String base = basePath == null ? "" : basePath;
		String docs = documentsPath == null ? "" : documentsPath;
		return base + docs;
	}

	/** Wire request path for a content-addressed object. */
	public static String objectRequestPath(String basePath, String sha1Hex) {
		String base = basePath == null ? "" : basePath;
		return base + "/objects/" + sha1Hex;
	}

	/** Wire request path for a reserved document ({@code head}, {@code head.sig}, {@code journal}, {@code advertise}). */
	public static String documentRequestPath(String basePath, String documentsPath, String key) {
		return documentPrefix(basePath, documentsPath) + "/" + key;
	}
}
