package pl.skidam.automodpack_core.platforms;

import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;

/** The file size each platform reports for the hosted objects it serves itself; absent objects stay in an export. */
public interface PlatformSourceLookup {

	Map<String, Long> platformSizes(Collection<Query> queries);

	/**
	 * sha1 is normalized lowercase hex, size is the hosted object's byte size, and objectPath points at its bytes in the
	 * store. murmur comes from the manifest that published the object, null when it carries none.
	 */
	record Query(String sha1, long size, Path objectPath, String murmur) {
		public Query {
			Objects.requireNonNull(sha1, "sha1");
			if (size < 0) throw new IllegalArgumentException("Negative object size");
			Objects.requireNonNull(objectPath, "objectPath");
		}

		public Query(String sha1, long size, Path objectPath) {
			this(sha1, size, objectPath, null);
		}
	}

	/** Everything unresolvable; keeps exports offline and deterministic. */
	static PlatformSourceLookup none() {
		return queries -> Map.of();
	}

	/** Resolves through Modrinth and CurseForge on every export and records their answers in the shared platform cache. */
	static PlatformSourceLookup resolving(PlatformCache cache) {
		return resolving(cache, FetchManager.Lookups.production());
	}

	/** Resolves through injected lookups, sharing FetchManager's downloadable-project and opt-out rules. */
	static PlatformSourceLookup resolving(PlatformCache cache, FetchManager.Lookups lookups) {
		return queries -> FetchManager.resolvePlatformSizes(queries, cache, lookups);
	}

	/** Resolves through the real APIs without a cache; production wires the shared cache through {@link #resolving(PlatformCache)}. */
	static PlatformSourceLookup resolving() {
		return resolving(null, FetchManager.Lookups.production());
	}
}
