package pl.skidam.automodpack_core.modpack.generation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import pl.skidam.automodpack_core.fs.Sha512Cache;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.GroupFileFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.ModpackGroupFields;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Validation and construction of the head document's top-level {@code sha512} map. */
public final class HeadSha512 {
	private HeadSha512() {}

	/** Every canonical SHA-1 object the head names: files, merges, and the waiting track when present. */
	public static Set<String> requiredObjects(GenerationJsons.HeadDocumentFields head) {
		Set<String> required = new TreeSet<>();
		if (head == null) return required;
		if (head.policy != null && head.policy.groups != null) {
			for (ModpackGroupFields group : head.policy.groups.values()) {
				if (group == null) continue;
				collectGroupFiles(required, group.files);
				collectGroupFiles(required, group.merges);
			}
		}
		if (HashUtils.isSha1(head.waitingMusicSha1)) {
			required.add(HashUtils.normalizeSha1(head.waitingMusicSha1));
		}
		return required;
	}

	private static void collectGroupFiles(Set<String> out, Map<String, GroupFileFields> files) {
		if (files == null) return;
		for (GroupFileFields file : files.values()) {
			if (file != null && HashUtils.isSha1(file.sha1)) {
				out.add(HashUtils.normalizeSha1(file.sha1));
			}
		}
	}

	/**
	 * Validates a head's {@code sha512} map. Returns null when the head omits the map (rc.12 or older server).
	 * A present map must contain valid hex pairs and cover every object the head names, or an {@link IOException} is thrown.
	 */
	public static Map<String, String> validateMap(GenerationJsons.HeadDocumentFields head) throws IOException {
		if (head == null || head.sha512 == null) return null;
		Map<String, String> normalized = new LinkedHashMap<>();
		for (Map.Entry<String, String> entry : head.sha512.entrySet()) {
			String rawSha1 = entry.getKey();
			String rawSha512 = entry.getValue();
			if (!HashUtils.isSha1(rawSha1)) {
				throw new IOException("Head sha512 map contains an invalid SHA-1 key: " + rawSha1);
			}
			if (!HashUtils.isSha512(rawSha512)) {
				throw new IOException("Head sha512 map contains an invalid SHA-512 value for " + rawSha1);
			}
			String sha1 = HashUtils.normalizeSha1(rawSha1);
			String sha512 = HashUtils.normalizeSha512(rawSha512);
			String previous = normalized.putIfAbsent(sha1, sha512);
			if (previous != null && !previous.equals(sha512)) {
				throw new IOException("Head sha512 map gives conflicting SHA-512 values for " + sha1);
			}
		}
		for (String required : requiredObjects(head)) {
			if (!normalized.containsKey(required)) {
				throw new IOException("Head sha512 map is missing an entry for " + required);
			}
		}
		return normalized;
	}

	/** True when {@code head} carries a valid map covering every object it names. */
	public static boolean hasCompleteMap(GenerationJsons.HeadDocumentFields head) {
		if (head == null || head.sha512 == null) return false;
		try {
			return validateMap(head) != null;
		} catch (IOException invalid) {
			return false;
		}
	}

	/** Builds a deterministic sorted {@code sha512} map from the object store through {@code sha512Cache}. */
	public static Map<String, String> fromStore(
			Set<String> requiredObjects,
			Path objectsDirectory,
			Sha512Cache sha512Cache) throws IOException {
		TreeMap<String, String> map = new TreeMap<>();
		for (String rawSha1 : requiredObjects) {
			String sha1 = HashUtils.normalizeSha1(rawSha1);
			Path object = DataRootResolver.objectFile(objectsDirectory, sha1);
			if (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException("Cannot build head sha512 map; object is missing: " + sha1);
			}
			String sha512 = sha512Cache != null ? sha512Cache.getOrComputeSha512Immutable(object)
					: HashUtils.sha512File(object);
			map.put(sha1, sha512);
		}
		return map;
	}
}
