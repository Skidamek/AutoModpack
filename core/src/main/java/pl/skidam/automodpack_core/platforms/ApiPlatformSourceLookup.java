package pl.skidam.automodpack_core.platforms;

import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.protocol.DownloadClient;
import pl.skidam.automodpack_core.utils.HashUtils;

/** One best-effort round per platform; any failure leaves the object unresolvable instead of delaying or failing the lookup. */
public class ApiPlatformSourceLookup implements PlatformSourceLookup {
	private static final Logger LOGGER = LogManager.getLogger(ApiPlatformSourceLookup.class);

	@Override
	public Map<String, Long> platformSizes(Collection<Query> queries) {
		if (queries == null || queries.isEmpty()) return Map.of();
		Set<String> wanted = Set.copyOf(queries.stream().map(Query::sha1).toList());
		List<String> sha1s = queries.stream().map(Query::sha1).toList();
		CompletableFuture<List<ModrinthAPI>> modrinthFuture = CompletableFuture.supplyAsync(() -> ModrinthAPI.getModsInfosFromListOfSHA1(sha1s), DownloadClient.NET_EXECUTOR);
		CompletableFuture<List<CurseForgeAPI>> curseForgeFuture = CompletableFuture.supplyAsync(() -> {
			Map<String, String> murmurs = new LinkedHashMap<>();
			for (Query query : queries) {
				try {
					String murmur = HashUtils.getCurseforgeMurmurHash(query.objectPath());
					if (murmur != null) murmurs.put(query.sha1(), murmur);
				} catch (IOException e) {
					LOGGER.debug("Could not hash {} for CurseForge fingerprinting", query.objectPath(), e);
				}
			}
			return murmurs.isEmpty() ? List.of() : CurseForgeAPI.getModInfosFromFingerPrints(murmurs);
		}, DownloadClient.NET_EXECUTOR);
		Map<String, Long> served = new HashMap<>();
		List<ModrinthAPI> modrinthInfos = modrinthFuture.join();
		if (modrinthInfos != null) for (ModrinthAPI info : modrinthInfos) putServed(served, wanted, info.SHA1Hash(), info.fileSize());
		List<CurseForgeAPI> curseForgeInfos = curseForgeFuture.join();
		if (curseForgeInfos != null) for (CurseForgeAPI info : curseForgeInfos) {
			try {
				putServed(served, wanted, info.sha1Hash(), Long.parseLong(info.fileSize()));
			} catch (NumberFormatException e) {
				LOGGER.debug("CurseForge reported an unparsable file size for {}", info.sha1Hash());
			}
		}
		return served;
	}

	private static void putServed(Map<String, Long> served, Set<String> wanted, String sha1, long size) {
		if (sha1 == null) return;
		String normalized = sha1.toLowerCase(Locale.ROOT);
		if (wanted.contains(normalized)) served.put(normalized, size);
	}
}
