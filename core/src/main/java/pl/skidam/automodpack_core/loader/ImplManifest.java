package pl.skidam.automodpack_core.loader;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * The content-addressed index of the one jar's solid impl blob ({@code impl/manifest.json}). The
 * digest is the SHA-1 of the UNCOMPRESSED solid, so a compressor bump cannot invalidate every
 * install's impl cache. The solid carries each unique entry payload exactly once: {@code blobs}
 * holds their lengths (offsets are prefix sums), {@code paths} is the deduplicated entry-path string
 * table, and each impl names its id, the Minecraft versions that target covers, the SHA-1 and length
 * of the STORED jar it reconstructs, and one {@code [pathIndex, blobIndex]} pair per path, sorted by
 * path. The only version is the schema's {@code format}: the manifest ships inside the same jar as
 * this parser, so reader and writer can never skew, and any malformed content is a broken outer jar
 * that crashes instead of answering a partial question.
 *
 * <p>
 * The same jar also carries a tiny {@code impl/header.json}: the format, the solid digest and each
 * impl's id, covers, jar SHA-1 and length, with none of the blob or entry tables. {@link #parseHeader}
 * reads it on warm boots so picking the impl and validating the cache stamp never parses the full
 * manifest; only a restage pays that cost.
 * </p>
 */
public final class ImplManifest {
	private static final Pattern SHA1_HEX = Pattern.compile("[0-9a-f]{40}");
	private static final Pattern COVER = Pattern.compile("~?\\d+(\\.\\d+){1,3}");
	private static final int FORMAT = 2;

	private final int format;
	private final String digest;
	private final int[] blobs;
	private final List<String> paths;
	private final List<Entry> entries;

	/**
	 * The build's cover declaration: each cover is either an exact Minecraft version ({@code 1.20.1},
	 * matching only that version) or a tilde patch line ({@code ~26.3}, matching the base and every
	 * later patch below the next minor - the author's claim that the whole line rides this one impl).
	 */
	public record Entry(String id, List<String> covers, String sha1, long length, List<EntryRef> entries) {}

	/** One path-to-blob link inside a target; the path and blob tables are shared by every impl. */
	public record EntryRef(int pathIndex, int blobIndex) {}

	private ImplManifest(int format, String digest, int[] blobs, List<String> paths, List<Entry> entries) {
		this.format = format;
		this.digest = digest;
		this.blobs = blobs;
		this.paths = paths;
		this.entries = entries;
	}

	/** Parses the manifest bytes; throws {@link IllegalStateException} on anything that is not exactly one well-formed manifest. */
	public static ImplManifest parse(byte[] bytes) {
		JsonObject root = root(bytes, "manifest");
		int format = integer(root.get("format"), "format");
		if (format != FORMAT) throw new IllegalStateException("Impl manifest format " + format + " is not " + FORMAT);
		String digest = string(root, "digest");
		if (!SHA1_HEX.matcher(digest).matches()) {
			throw new IllegalStateException("Impl manifest digest " + digest + " is not a SHA-1 hash");
		}
		int[] blobs = blobLengths(root);
		List<String> paths = pathTable(root);
		JsonArray impls = array(root, "impls");
		boolean[] usedPaths = new boolean[paths.size()];
		boolean[] usedBlobs = new boolean[blobs.length];
		Set<String> seenIds = new HashSet<>(impls.size() * 2);
		List<Entry> entries = new ArrayList<>(impls.size());
		for (JsonElement element : impls) {
			entries.add(entry(element, paths.size(), blobs.length, seenIds, usedPaths, usedBlobs));
		}
		for (int index = 0; index < usedPaths.length; index++) {
			if (!usedPaths[index]) {
				throw new IllegalStateException("Impl manifest path " + index + " is referenced by no impl");
			}
		}
		for (int index = 0; index < usedBlobs.length; index++) {
			if (!usedBlobs[index]) {
				throw new IllegalStateException("Impl manifest blob " + index + " is referenced by no impl");
			}
		}
		return new ImplManifest(format, digest, blobs, paths, List.copyOf(entries));
	}

	/**
	 * Parses the tiny {@code impl/header.json} resolution index: the format, the solid digest and each impl's id,
	 * covers, jar SHA-1 and length, with no blob or entry tables. A warm boot picks its impl and validates its cache
	 * stamp from this alone; only a restage reads the full manifest. Malformed content is a broken outer jar and crashes.
	 */
	public static ImplManifest parseHeader(byte[] bytes) {
		JsonObject root = root(bytes, "header");
		int format = integer(root.get("format"), "format");
		if (format != FORMAT) throw new IllegalStateException("Impl header format " + format + " is not " + FORMAT);
		String digest = string(root, "digest");
		if (!SHA1_HEX.matcher(digest).matches()) {
			throw new IllegalStateException("Impl header digest " + digest + " is not a SHA-1 hash");
		}
		JsonArray impls = array(root, "impls");
		Set<String> seenIds = new HashSet<>(impls.size() * 2);
		List<Entry> entries = new ArrayList<>(impls.size());
		for (JsonElement element : impls) entries.add(headerEntry(element, seenIds));
		return new ImplManifest(format, digest, new int[0], List.of(), List.copyOf(entries));
	}

	/** The manifest schema this jar was packed with. */
	public int format() {
		return format;
	}

	/** The SHA-1 of the uncompressed solid as lowercase hex - the impl-cache digest key. */
	public String digest() {
		return digest;
	}

	/** The length of every unique entry payload in solid order; offsets are prefix sums. */
	public int[] blobs() {
		return blobs.clone();
	}

	/** The deduplicated entry-path string table every impl's refs index into. */
	public List<String> paths() {
		return paths;
	}

	public List<Entry> entries() {
		return entries;
	}

	/**
	 * The entry whose id names this launch's loader and whose covers name this launch's Minecraft
	 * version - a patch release like {@code 26.1.2} resolves to the {@code 26.1-fabric} target that
	 * covers {@code ~26.1}. A version no cover names is a broken launch and crashes with the covered
	 * versions instead of silently mounting a wrong impl; a version two targets cover is a broken
	 * manifest and crashes the same way.
	 */
	public Entry entryFor(String loader, String mcVersion) {
		List<Entry> matches = matching(loader, mcVersion);
		if (matches.isEmpty()) {
			throw new IllegalStateException(
					"This AutoModpack jar carries no impl for Minecraft " + mcVersion + " on " + loader + "; covered: "
							+ coverage());
		}
		if (matches.size() > 1) {
			throw new IllegalStateException(
					"Minecraft " + mcVersion + " on " + loader + " is covered by "
							+ matches.stream().map(Entry::id).sorted().collect(Collectors.joining(" and "))
							+ " - ambiguous impl selection; covered: " + coverage());
		}
		return matches.get(0);
	}

	/** Whether {@link #entryFor} would mount an impl for this loader and Minecraft version instead of crashing. */
	public boolean covers(String loader, String mcVersion) {
		return TargetId.usableMcVersion(mcVersion) && matching(loader, mcVersion).size() == 1;
	}

	private List<Entry> matching(String loader, String mcVersion) {
		List<String> version = components(mcVersion);
		return entries.stream()
				.filter(entry -> entry.id().endsWith("-" + loader))
				.filter(entry -> entry.covers().stream().anyMatch(cover -> coverMatches(cover, version)))
				.toList();
	}

	/** The dot-separated numeric prefix of {@code version} - the {@code -suffix} of a pre-release is dropped. */
	private static List<String> components(String version) {
		String numeric = version;
		int suffix = numeric.indexOf('-');
		if (suffix >= 0) numeric = numeric.substring(0, suffix);
		return List.of(numeric.split("\\."));
	}

	/** Whether one cover names the version components: an exact as equality, a tilde as its patch line - from the base up to its bumped minor. */
	private static boolean coverMatches(String cover, List<String> version) {
		if (!cover.startsWith("~")) return compare(version, components(cover)) == 0;
		String base = cover.substring(1);
		return compare(version, components(base)) >= 0 && compare(version, upperBound(base)) < 0;
	}

	/** The tilde cover's exclusive end - the second-to-last component bumped and the last dropped ({@code 26.3.1} ends at {@code 26.4}), the base padded to three components first. */
	private static List<String> upperBound(String base) {
		List<String> parts = new ArrayList<>(components(base));
		while (parts.size() < 3) parts.add("0");
		parts.remove(parts.size() - 1);
		int bumped = parts.size() - 1;
		parts.set(bumped, Long.toString(Long.parseLong(parts.get(bumped)) + 1));
		return parts;
	}

	/** Numeric dotted compare, missing components zero. */
	private static int compare(List<String> a, List<String> b) {
		for (int i = 0; i < Math.max(a.size(), b.size()); i++) {
			long left = i < a.size() ? Long.parseLong(a.get(i)) : 0L;
			long right = i < b.size() ? Long.parseLong(b.get(i)) : 0L;
			if (left != right) return Long.compare(left, right);
		}
		return 0;
	}

	private static int[] blobLengths(JsonObject root) {
		JsonArray array = array(root, "blobs");
		int[] blobs = new int[array.size()];
		for (int index = 0; index < array.size(); index++) {
			blobs[index] = integer(array.get(index), "blobs[" + index + "]");
		}
		return blobs;
	}

	private static List<String> pathTable(JsonObject root) {
		JsonArray array = array(root, "paths");
		List<String> paths = new ArrayList<>(array.size());
		Set<String> seen = new HashSet<>(array.size() * 2);
		int index = 0;
		for (JsonElement element : array) {
			if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
				throw new IllegalStateException("Impl manifest path " + index + " is not a string");
			}
			String path = element.getAsString();
			if (path.isEmpty()) throw new IllegalStateException("Impl manifest path " + index + " is empty");
			if (!seen.add(path)) throw new IllegalStateException("Impl manifest path " + index + " duplicates " + path);
			paths.add(path);
			index++;
		}
		return List.copyOf(paths);
	}

	private static Entry headerEntry(JsonElement element, Set<String> seenIds) {
		JsonObject impl = object(element, "impl");
		String id = string(impl, "id");
		if (id.isEmpty()) throw new IllegalStateException("Impl manifest carries an empty impl id");
		if (!seenIds.add(id)) throw new IllegalStateException("Impl manifest id " + id + " is duplicated");
		return new Entry(id, coveredBy(impl), sha1(impl), nonNegativeLong(impl, "length"), List.of());
	}

	private static Entry entry(
			JsonElement element,
			int pathCount,
			int blobCount,
			Set<String> seenIds,
			boolean[] usedPaths,
			boolean[] usedBlobs) {
		JsonObject impl = object(element, "impl");
		String id = string(impl, "id");
		if (id.isEmpty()) throw new IllegalStateException("Impl manifest carries an empty impl id");
		if (!seenIds.add(id)) throw new IllegalStateException("Impl manifest id " + id + " is duplicated");
		EntryRef[] refs = refs(impl, id, pathCount, blobCount, usedPaths, usedBlobs);
		return new Entry(id, coveredBy(impl), sha1(impl), nonNegativeLong(impl, "length"), List.of(refs));
	}

	private static EntryRef[] refs(
			JsonObject impl,
			String id,
			int pathCount,
			int blobCount,
			boolean[] usedPaths,
			boolean[] usedBlobs) {
		JsonArray array = array(impl, "entries");
		EntryRef[] refs = new EntryRef[array.size()];
		int previousPathIndex = -1;
		for (int position = 0; position < array.size(); position++) {
			JsonElement element = array.get(position);
			if (!element.isJsonArray()) {
				throw new IllegalStateException(
						"Impl manifest entry " + position + " of " + id + " is not a [pathIndex, blobIndex] pair");
			}
			JsonArray pair = element.getAsJsonArray();
			if (pair.size() != 2) {
				throw new IllegalStateException(
						"Impl manifest entry " + position + " of " + id + " is not a [pathIndex, blobIndex] pair");
			}
			int pathIndex = integer(pair.get(0), "impl " + id + " entry " + position + " path index");
			int blobIndex = integer(pair.get(1), "impl " + id + " entry " + position + " blob index");
			if (pathIndex >= pathCount) {
				throw new IllegalStateException(
						"Impl manifest entry " + position + " of " + id + " path index " + pathIndex
								+ " is outside the " + pathCount + "-path table");
			}
			if (blobIndex >= blobCount) {
				throw new IllegalStateException(
						"Impl manifest entry " + position + " of " + id + " blob index " + blobIndex
								+ " is outside the " + blobCount + "-blob table");
			}
			if (pathIndex <= previousPathIndex) {
				throw new IllegalStateException("Impl manifest entries of " + id + " are not sorted by path");
			}
			previousPathIndex = pathIndex;
			usedPaths[pathIndex] = true;
			usedBlobs[blobIndex] = true;
			refs[position] = new EntryRef(pathIndex, blobIndex);
		}
		return refs;
	}

	private static List<String> coveredBy(JsonObject impl) {
		List<String> covers = strings(impl, "covers");
		for (String cover : covers) {
			if (!COVER.matcher(cover).matches()) {
				throw new IllegalStateException(
						"Impl manifest cover " + cover + " is neither an exact version nor a ~ dotted-prefix");
			}
		}
		return covers;
	}

	private static String string(JsonObject object, String field) {
		JsonElement element = object.get(field);
		if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
			throw new IllegalStateException("Impl manifest carries no usable " + field + " in " + object);
		}
		return element.getAsString();
	}

	private static String sha1(JsonObject impl) {
		String sha1 = string(impl, "sha1");
		if (!SHA1_HEX.matcher(sha1).matches()) {
			throw new IllegalStateException("Impl manifest slice digest " + sha1 + " is not a SHA-1 hex digest");
		}
		return sha1;
	}

	private static List<String> strings(JsonObject object, String field) {
		JsonArray array = array(object, field);
		List<String> values = new ArrayList<>(array.size());
		for (JsonElement element : array) {
			if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
				throw new IllegalStateException("Impl manifest " + field + " carries a non-string entry in " + object);
			}
			values.add(element.getAsString());
		}
		return values;
	}

	private static long nonNegativeLong(JsonObject object, String field) {
		JsonElement element = object.get(field);
		if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
			throw new IllegalStateException("Impl manifest carries no usable " + field + " in " + object);
		}
		try {
			long value = Long.parseLong(element.getAsString());
			if (value < 0) {
				throw new IllegalStateException("Impl manifest carries a negative " + field + " in " + object);
			}
			return value;
		} catch (NumberFormatException e) {
			throw new IllegalStateException("Impl manifest " + field + " is not an integer in " + object, e);
		}
	}

	private static int integer(JsonElement element, String what) {
		if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
			throw new IllegalStateException("Impl manifest " + what + " is not a number");
		}
		try {
			long value = Long.parseLong(element.getAsString());
			if (value < 0 || value > Integer.MAX_VALUE) {
				throw new IllegalStateException("Impl manifest " + what + " is outside 0.." + Integer.MAX_VALUE);
			}
			return (int) value;
		} catch (NumberFormatException e) {
			throw new IllegalStateException("Impl manifest " + what + " is not an integer", e);
		}
	}

	private static JsonArray array(JsonObject object, String field) {
		JsonElement element = object.get(field);
		if (element == null || !element.isJsonArray()) {
			throw new IllegalStateException("Impl manifest carries no " + field + " array in " + object);
		}
		return element.getAsJsonArray();
	}

	private static JsonObject object(JsonElement element, String what) {
		if (!element.isJsonObject()) {
			throw new IllegalStateException("Impl manifest " + what + " is not an object: " + element);
		}
		return element.getAsJsonObject();
	}

	private static JsonObject root(byte[] bytes, String what) {
		try {
			return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
		} catch (Exception e) {
			throw new IllegalStateException(
					"Impl " + what + " is not a JSON object: "
							+ (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()),
					e);
		}
	}

	private String coverage() {
		return entries.stream()
				.map(entry -> entry.id() + " [" + String.join(", ", entry.covers()) + "]")
				.sorted()
				.collect(Collectors.joining(", "));
	}
}
