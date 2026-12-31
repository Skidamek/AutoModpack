package pl.skidam.automodpack_core.platforms;

import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import pl.skidam.automodpack_core.fs.Sha512Cache;
import pl.skidam.automodpack_core.net.DownloadSource;

/** What Modrinth and CurseForge serve themselves, for exports that leave those bytes to them. */
public interface PlatformSourceLookup {

	/** The file size each platform reports for the objects it serves itself; absent objects stay in an export. */
	Map<String, Long> platformSizes(Collection<Query> queries);

	/** Where players can get each queried object without this host. */
	default Availabilities availability(Collection<Query> queries) {
		Map<String, Long> sizes = platformSizes(queries);
		Map<String, Availability> bySha1 = new HashMap<>();
		for (Query query : queries) {
			bySha1.put(query.sha1(), sizes.containsKey(query.sha1()) ? Availability.DOWNLOAD : Availability.UNLISTED);
		}
		return new Availabilities(bySha1, Set.of());
	}

	/** What the platforms publicly say about each object by sha1; absent objects are on neither. */
	default Map<String, PublicFile> publicFiles(Collection<Query> queries) {
		return Map.of();
	}

	enum Availability {
		/** A platform lets programs download it. */
		DOWNLOAD,
		/** Only a browser may download it, from its CurseForge page. */
		BROWSER,
		/** CurseForge knows the file but no longer offers it to anyone. */
		WITHDRAWN,
		/** It is on neither platform. */
		UNLISTED
	}

	/** Objects missing from {@code bySha1} were never answered for, because {@code unreachable} platforms did not reply. */
	record Availabilities(Map<String, Availability> bySha1, Set<DownloadSource.Provider> unreachable) {
		public Availabilities {
			bySha1 = Map.copyOf(bySha1);
			unreachable = Set.copyOf(unreachable);
		}
	}

	/**
	 * One object as other programs can refer to it. {@code url} is its public download, Modrinth's when there is one,
	 * and null when neither platform lets other apps download it. {@code curseForge} is null when CurseForge does not
	 * have it; its author may still keep it out of other apps, so it can stand without a {@code url}.
	 */
	record PublicFile(String url, CurseForgeFile curseForge) {
		public static final PublicFile NONE = new PublicFile(null, null);
	}

	/** An available CurseForge file, by the ids its modpack format names; {@code projectClass} is CurseForge's {@code classId}. */
	record CurseForgeFile(int projectId, int fileId, int projectClass, String fileName) {}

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
		return resolving(cache, null, FetchManager.Lookups.production());
	}

	static PlatformSourceLookup resolving(PlatformCache cache, Sha512Cache sha512Cache) {
		return resolving(cache, sha512Cache, FetchManager.Lookups.production());
	}

	/** Resolves through injected lookups, sharing FetchManager's downloadable-project and opt-out rules. */
	static PlatformSourceLookup resolving(PlatformCache cache, FetchManager.Lookups lookups) {
		return resolving(cache, null, lookups);
	}

	static PlatformSourceLookup resolving(PlatformCache cache, Sha512Cache sha512Cache, FetchManager.Lookups lookups) {
		return new PlatformSourceLookup() {
			@Override
			public Map<String, Long> platformSizes(Collection<Query> queries) {
				return FetchManager.resolvePlatformSizes(queries, cache, sha512Cache, lookups);
			}

			@Override
			public Availabilities availability(Collection<Query> queries) {
				return FetchManager.resolveAvailability(queries, cache, sha512Cache, lookups);
			}

			@Override
			public Map<String, PublicFile> publicFiles(Collection<Query> queries) {
				return FetchManager.resolvePublicFiles(queries, cache, sha512Cache, lookups);
			}
		};
	}
}
