package pl.skidam.automodpack_core.platforms;

import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Asks Modrinth on every scan whether clients run the leftover universal mod jars, since an author can re-tag a version
 * at any time. The cache keeps the last answer for a scan that cannot reach Modrinth.
 */
public final class PlatformSideVerdicts {
	private static final Logger LOGGER = LogManager.getLogger(PlatformSideVerdicts.class);

	private final PlatformCache cache;
	private final Function<List<String>, List<ModrinthAPI>> modrinth;

	public PlatformSideVerdicts(PlatformCache cache) {
		this(cache, ModrinthAPI::getModsInfosFromListOfSHA1);
	}

	/** {@code modrinth} answers a hash batch with the listed versions, or null when it could not be asked. */
	public PlatformSideVerdicts(PlatformCache cache, Function<List<String>, List<ModrinthAPI>> modrinth) {
		this.cache = Objects.requireNonNull(cache, "platform cache");
		this.modrinth = Objects.requireNonNull(modrinth, "modrinth");
	}

	/** The lowercase Modrinth version environment of each given mod jar, keyed by the same normalized sha1s; an absent key has none. */
	public Map<String, String> modrinthEnvironments(Set<String> modJars) {
		if (modJars.isEmpty()) return Map.of();
		try {
			Map<String, String> environments = new HashMap<>();
			cache.getAll(answered(modJars)).forEach((sha1, record) -> {
				String environment = record.modrinth() == null ? null : record.modrinth().environment();
				if (environment != null && !environment.isBlank()) {
					environments.put(sha1, environment.trim().toLowerCase(Locale.ROOT));
				}
			});
			return environments;
		} catch (UncheckedIOException e) {
			LOGGER.error(
					"The platform cache could not be read, so no mod jar among {} carries a client-side verdict",
					modJars.size(), e);
			return Map.of();
		}
	}

	/** The jars whose cached verdict counts: those Modrinth lists now, or all of them when it cannot be asked. */
	private Set<String> answered(Set<String> modJars) {
		List<ModrinthAPI> hits = modrinth.apply(List.copyOf(modJars));
		if (hits == null) {
			LOGGER.warn(
					"Modrinth could not be asked about {} mod hashes; their last known verdicts apply", modJars.size());
			return modJars;
		}
		Set<String> listed = new HashSet<>();
		for (ModrinthAPI hit : hits) {
			if (hit == null || !HashUtils.isSha1(hit.SHA1Hash())) continue;
			String normalized = HashUtils.normalizeSha1(hit.SHA1Hash());
			cache.putModrinth(normalized, hit, null);
			listed.add(normalized);
		}
		return listed;
	}
}
