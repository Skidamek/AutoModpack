package pl.skidam.automodpack_core.platforms;

import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.protocol.DownloadClient;
import pl.skidam.automodpack_core.utils.HashUtils;

/** One best-effort round per platform; any failure leaves the object unresolvable instead of delaying or failing the lookup. */
public class ApiPlatformSourceLookup implements PlatformSourceLookup {
	private static final Logger LOGGER = LogManager.getLogger(ApiPlatformSourceLookup.class);

	/** Third-party lookups, injectable so tests can answer them without the network. */
	public record Lookups(
			Function<List<String>, List<ModrinthAPI>> modrinthBySha1s,
			Function<Map<String, String>, List<CurseForgeAPI>> curseForgeByMurmurs) {
		static Lookups production() {
			return new Lookups(ModrinthAPI::getModsInfosFromListOfSHA1, CurseForgeAPI::getModInfosFromFingerPrints);
		}
	}

	private final PlatformCache cache;
	private final Lookups lookups;

	public ApiPlatformSourceLookup() {
		this(null, Lookups.production());
	}

	public ApiPlatformSourceLookup(PlatformCache cache) {
		this(cache, Lookups.production());
	}

	public ApiPlatformSourceLookup(PlatformCache cache, Lookups lookups) {
		this.cache = cache;
		this.lookups = lookups;
	}

	@Override
	public Map<String, Long> platformSizes(Collection<Query> queries) {
		if (queries == null || queries.isEmpty()) return Map.of();
		Map<String, Query> wanted = new LinkedHashMap<>();
		for (Query query : queries) {
			if (query == null) continue;
			wanted.putIfAbsent(query.sha1().toLowerCase(Locale.ROOT), query);
		}
		if (wanted.isEmpty()) return Map.of();
		Map<String, String> curseForgeMurmurs = new LinkedHashMap<>();
		for (Map.Entry<String, Query> entry : wanted.entrySet()) {
			Query query = entry.getValue();
			String murmur = query.murmur();
			if (murmur == null || murmur.isBlank()) {
				try {
					murmur = HashUtils.getCurseforgeMurmurHash(query.objectPath());
				} catch (IOException e) {
					LOGGER.debug("Could not hash {} for CurseForge fingerprinting", query.objectPath(), e);
					murmur = null;
				}
			}
			if (murmur != null && !murmur.isBlank()) curseForgeMurmurs.put(entry.getKey(), murmur);
		}
		CompletableFuture<List<ModrinthAPI>> modrinthFuture = CompletableFuture.supplyAsync(() -> {
			try {
				return lookups.modrinthBySha1s().apply(List.copyOf(wanted.keySet()));
			} catch (RuntimeException e) {
				LOGGER.warn("Modrinth source lookup failed; exporting every unresolved object", e);
				return null;
			}
		}, DownloadClient.NET_EXECUTOR);
		CompletableFuture<List<CurseForgeAPI>> curseForgeFuture = curseForgeMurmurs.isEmpty()
				? CompletableFuture.completedFuture(List.of())
				: CompletableFuture.supplyAsync(() -> {
					try {
						return lookups.curseForgeByMurmurs().apply(Map.copyOf(curseForgeMurmurs));
					} catch (RuntimeException e) {
						LOGGER.warn("CurseForge source lookup failed; exporting every unresolved object", e);
						return null;
					}
				}, DownloadClient.NET_EXECUTOR);
		Map<String, Long> served = new HashMap<>();
		List<ModrinthAPI> modrinthInfos = join(modrinthFuture, "Modrinth");
		if (modrinthInfos != null) {
			for (ModrinthAPI info : modrinthInfos) {
				if (info == null || info.SHA1Hash() == null) continue;
				String sha1 = info.SHA1Hash().toLowerCase(Locale.ROOT);
				Query query = wanted.get(sha1);
				if (query == null) continue;
				if (cache != null) cache.putModrinth(info.SHA1Hash(), info, null);
				putServed(served, query, info.fileSize());
			}
		}
		List<CurseForgeAPI> curseForgeInfos = join(curseForgeFuture, "CurseForge");
		if (curseForgeInfos != null) {
			for (CurseForgeAPI info : curseForgeInfos) {
				if (info == null || info.sha1Hash() == null) continue;
				String sha1 = info.sha1Hash().toLowerCase(Locale.ROOT);
				Query query = wanted.get(sha1);
				if (query == null) continue;
				long size;
				try {
					size = Long.parseLong(info.fileSize());
				} catch (NumberFormatException e) {
					LOGGER.debug("CurseForge reported an unparsable file size for {}", info.sha1Hash());
					continue;
				}
				if (cache != null) cache.putCurseForge(info.sha1Hash(), info);
				putServed(served, query, size);
			}
		}
		return served;
	}

	private static void putServed(Map<String, Long> served, Query query, long size) {
		String sha1 = query.sha1().toLowerCase(Locale.ROOT);
		Long existing = served.get(sha1);
		if (existing != null && existing == query.size()) return;
		if (size == query.size()) served.put(sha1, size);
		else served.putIfAbsent(sha1, size);
	}

	private static <T> T join(CompletableFuture<T> future, String platform) {
		try {
			return future.join();
		} catch (RuntimeException e) {
			LOGGER.warn("{} source lookup failed; exporting every unresolved object", platform, e);
			return null;
		}
	}
}
