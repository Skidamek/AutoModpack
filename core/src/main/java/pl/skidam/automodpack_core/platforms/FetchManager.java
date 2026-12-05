package pl.skidam.automodpack_core.platforms;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.protocol.DownloadClient;
import pl.skidam.automodpack_core.utils.DownloadSource;

public class FetchManager {
	private static final Logger LOGGER = LogManager.getLogger(FetchManager.class);

	/** The third-party lookups, injectable so tests can serve the platform APIs locally; production calls the real APIs. */
	record Lookups(Function<List<String>, List<ModrinthAPI>> modrinthBySha1s, Function<Collection<String>, Map<String, String>> slugsByProjectIds,
			Function<Map<String, String>, List<CurseForgeAPI>> curseForgeByMurmurs) {
		static Lookups production() {
			return new Lookups(ModrinthAPI::getModsInfosFromListOfSHA1, ModrinthAPI::getProjectSlugs, CurseForgeAPI::getModInfosFromFingerPrints);
		}
	}

	public record FetchData(String file, String sha1, String murmur, String fileType) {}
	private record FetchedData(List<DownloadSource> sources, List<DownloadSource.Provider> listings, List<String> mainPageUrls) {}
	private record Datas(FetchData fetchData, FetchedData fetchedData) {}
	private record DeadLink(String murmur, String fileType) {}
	private record PlatformMatch(String sha1, String downloadUrl, String mainPageUrl, DownloadSource.Provider provider) {}
	private final Map<String, Datas> fetchDatas = new HashMap<>();
	private final PlatformCache platformCache;
	private final Lookups lookups;
	private final Set<DownloadSource.Provider> unreachableProviders = ConcurrentHashMap.newKeySet();

	private final Object metadataRefetchLock = new Object();
	private CompletableFuture<Map<String, List<DownloadSource>>> inFlightRefetch;
	private final Map<String, DeadLink> pendingMetadataRefetch = new HashMap<>();
	private final Map<String, List<DownloadSource>> resolvedMetadataRefetches = new HashMap<>();
	private final Set<String> refetchedSha1s = new HashSet<>();

	public FetchManager(List<FetchData> fetchDatas, PlatformCache platformCache) {
		this(fetchDatas, platformCache, Lookups.production());
	}

	FetchManager(List<FetchData> fetchDatas, PlatformCache platformCache, Lookups lookups) {
		this.platformCache = platformCache;
		this.lookups = lookups;
		for (FetchData fetchData : fetchDatas) {
			this.fetchDatas.put(fetchData.sha1,
					new Datas(fetchData, new FetchedData(Collections.synchronizedList(new ArrayList<>(2)), Collections.synchronizedList(new ArrayList<>(2)), Collections.synchronizedList(new ArrayList<>(2)))));
		}
	}

	private volatile CompletableFuture<Void> completableFuture;
	private volatile boolean complete;
	private volatile boolean cancelled;

	public void cancel() {
		cancelled = true;
		CompletableFuture<Void> future = completableFuture;
		if (future != null) future.cancel(true);
	}

	public CompletableFuture<Void> fetchAsync() {
		CompletableFuture<Void> existing = completableFuture;
		if (existing != null) return existing;
		synchronized (this) {
			if (completableFuture != null) return completableFuture;
			Map<String, String> cfHashes = new HashMap<>();
			List<String> moHashes = new ArrayList<>();

			for (Datas data : fetchDatas.values()) {
				if (data.fetchData.murmur != null && !data.fetchData.murmur.isBlank()) cfHashes.put(data.fetchData.sha1, data.fetchData.murmur);
				moHashes.add(data.fetchData.sha1);
			}

			CompletableFuture<Void> cfFuture = CompletableFuture.runAsync(() -> fetchByMurmur(cfHashes), DownloadClient.NET_EXECUTOR);
			CompletableFuture<Void> moFuture = CompletableFuture.runAsync(() -> fetchBySha1(moHashes), DownloadClient.NET_EXECUTOR);
			completableFuture = CompletableFuture.allOf(cfFuture, moFuture).whenComplete((ignored, failure) -> {
				if (failure == null && !cancelled) randomizeFinalOrder();
				complete = true;
			});
			return completableFuture;
		}
	}

	/**
	 * Joins the lookup until it settles or is aborted. A cancelled lookup is an abort, not a completed miss: callers
	 * must not present an unverified verdict from it.
	 */
	public void fetch() throws InterruptedException {
		try {
			fetchAsync().join();
		} catch (CancellationException e) {
			Thread.currentThread().interrupt();
			throw new InterruptedException("Third-party source lookup was cancelled");
		} catch (CompletionException e) {
			if (cancelled) {
				Thread.currentThread().interrupt();
				throw new InterruptedException("Third-party source lookup was cancelled");
			}
			LOGGER.warn("Third-party source lookup failed", e.getCause() == null ? e : e.getCause());
		}
		if (cancelled) {
			Thread.currentThread().interrupt();
			throw new InterruptedException("Third-party source lookup was cancelled");
		}
	}

	public boolean isComplete() {
		return complete;
	}

	public boolean isCancelled() {
		return cancelled;
	}

	public int totalFiles() {
		return fetchDatas.size();
	}

	public int resolvedFiles() {
		int resolved = 0;
		for (Datas data : fetchDatas.values()) {
			synchronized (data.fetchedData.listings()) {
				if (!data.fetchedData.listings().isEmpty()) resolved++;
			}
		}
		return resolved;
	}

	private void randomizeFinalOrder() {
		ThreadLocalRandom rng = ThreadLocalRandom.current();
		for (Datas data : fetchDatas.values()) {
			List<DownloadSource> sources = data.fetchedData().sources();

			synchronized (sources) {
				if (sources.size() == 2 && rng.nextBoolean()) {
					DownloadSource first = sources.get(0);
					sources.set(0, sources.get(1));
					sources.set(1, first);
				}
			}
		}
	}

	private void fetchBySha1(List<String> sha1s) {
		Map<String, PlatformCache.Record> cached = platformCache.getAll(sha1s);
		List<String> missing = new ArrayList<>();
		for (String sha1 : sha1s) {
			PlatformCache.Record record = cached.get(sha1);
			if (record != null && record.modrinth() != null) apply(fetchDatas.get(sha1), record.modrinth().downloadUrl(), record.modrinth().mainPageUrl(), DownloadSource.Provider.MODRINTH);
			else missing.add(sha1);
		}
		if (missing.isEmpty()) return;
		Map<String, String> fileTypes = new HashMap<>();
		for (String sha1 : missing) {
			Datas datas = fetchDatas.get(sha1);
			if (datas != null) fileTypes.put(sha1.toLowerCase(Locale.ROOT), datas.fetchData.fileType);
		}
		List<PlatformMatch> matches = modrinthMatches(missing, fileTypes);
		if (matches == null) return;
		for (PlatformMatch match : matches) apply(fetchDatas.get(match.sha1()), match.downloadUrl(), match.mainPageUrl(), match.provider());
	}

	private void fetchByMurmur(Map<String, String> hashes) {
		Map<String, PlatformCache.Record> cached = platformCache.getAll(hashes.keySet());
		Map<String, String> missing = new LinkedHashMap<>();
		for (Map.Entry<String, String> hash : hashes.entrySet()) {
			PlatformCache.Record record = cached.get(hash.getKey());
			if (record != null && record.curseforge() != null) apply(fetchDatas.get(hash.getKey()), record.curseforge().downloadUrl(), record.curseforge().projectPageUrl(), DownloadSource.Provider.CURSEFORGE);
			else missing.put(hash.getKey(), hash.getValue());
		}
		if (missing.isEmpty()) return;
		List<PlatformMatch> matches = curseForgeMatches(missing);
		if (matches == null) return;
		for (PlatformMatch match : matches) apply(fetchDatas.get(match.sha1()), match.downloadUrl(), match.mainPageUrl(), match.provider());
	}

	/** One platform answer per hash: the listing always, a source only when the platform serves the bytes itself. Null means the platform could not be asked. */
	private List<PlatformMatch> modrinthMatches(Collection<String> sha1s, Map<String, String> fileTypeBySha1) {
		List<ModrinthAPI> results = lookups.modrinthBySha1s().apply(List.copyOf(sha1s));
		if (results == null) {
			unreachableProviders.add(DownloadSource.Provider.MODRINTH);
			return null;
		}
		Map<String, String> slugs = lookups.slugsByProjectIds().apply(results.stream().map(ModrinthAPI::modrinthID).collect(Collectors.toSet()));
		List<PlatformMatch> matches = new ArrayList<>();
		for (ModrinthAPI info : results) {
			String slug = slugs.get(info.modrinthID());
			String sha1 = info.SHA1Hash().toLowerCase(Locale.ROOT);
			if (slug == null || slug.isBlank() || !fileTypeBySha1.containsKey(sha1)) continue;
			String fileType = fileTypeBySha1.get(sha1);
			String mainPageUrl = fileType == null ? null : ModrinthAPI.getMainPageUrl(fileType, slug);
			platformCache.putModrinth(info.SHA1Hash(), info, mainPageUrl);
			matches.add(new PlatformMatch(info.SHA1Hash(), info.downloadUrl(), mainPageUrl, DownloadSource.Provider.MODRINTH));
		}
		return matches;
	}

	private List<PlatformMatch> curseForgeMatches(Map<String, String> murmurBySha1) {
		List<CurseForgeAPI> results = lookups.curseForgeByMurmurs().apply(murmurBySha1);
		if (results == null) {
			unreachableProviders.add(DownloadSource.Provider.CURSEFORGE);
			return null;
		}
		List<PlatformMatch> matches = new ArrayList<>(results.size());
		for (CurseForgeAPI info : results) {
			platformCache.putCurseForge(info.sha1Hash(), info);
			matches.add(new PlatformMatch(info.sha1Hash(), info.downloadUrl(), info.projectPageUrl(), DownloadSource.Provider.CURSEFORGE));
		}
		return matches;
	}

	/** Evicts the cached metadata of a dead platform link and schedules its refetch; reports whether this sha1 joined the pending batch. */
	public boolean markDeadPlatformLink(String sha1, String murmur, String fileType) {
		String normalizedSha1 = sha1.toLowerCase(Locale.ROOT);
		synchronized (metadataRefetchLock) {
			platformCache.evict(normalizedSha1);
			if (!refetchedSha1s.add(normalizedSha1)) return false;
			pendingMetadataRefetch.put(normalizedSha1, new DeadLink(murmur, fileType));
			return true;
		}
	}

	/**
	 * Waits for one batched refetch covering every sha1 whose platform link died, so concurrent dead links share the
	 * bulk calls. The batch's HTTP round trips run outside the lock, so one worker's refetch never serializes another's
	 * behind it, and workers joining a batch already being fetched wait for it instead of asking again.
	 */
	public List<DownloadSource> awaitMetadataRefetch(String sha1) {
		String normalizedSha1 = sha1.toLowerCase(Locale.ROOT);
		while (true) {
			CompletableFuture<Map<String, List<DownloadSource>>> inFlight;
			synchronized (metadataRefetchLock) {
				List<DownloadSource> resolved = resolvedMetadataRefetches.remove(normalizedSha1);
				if (resolved != null) return resolved;
				if (!pendingMetadataRefetch.containsKey(normalizedSha1)) return List.of();
				if (inFlightRefetch != null && inFlightRefetch.isDone()) inFlightRefetch = null;
				if (inFlightRefetch == null) {
					Map<String, DeadLink> batch = new LinkedHashMap<>(pendingMetadataRefetch);
					pendingMetadataRefetch.clear();
					inFlightRefetch = CompletableFuture.supplyAsync(() -> refetchPlatformMetadata(batch), DownloadClient.NET_EXECUTOR);
				}
				inFlight = inFlightRefetch;
			}
			Map<String, List<DownloadSource>> fresh = inFlight.join();
			synchronized (metadataRefetchLock) {
				for (Map.Entry<String, List<DownloadSource>> entry : fresh.entrySet())
					resolvedMetadataRefetches.put(entry.getKey(), entry.getValue());
			}
		}
	}

	/** Both platforms are asked in parallel and their answers merged; one API's failure stays one API's missing sources. */
	private Map<String, List<DownloadSource>> refetchPlatformMetadata(Map<String, DeadLink> batch) {
		CompletableFuture<Map<String, List<DownloadSource>>> modrinth = CompletableFuture.supplyAsync(() -> refetchedModrinthSources(batch), DownloadClient.NET_EXECUTOR);
		CompletableFuture<Map<String, List<DownloadSource>>> curseForge = CompletableFuture.supplyAsync(() -> refetchedCurseForgeSources(batch), DownloadClient.NET_EXECUTOR);
		Map<String, List<DownloadSource>> fresh = new HashMap<>(joinRefetchLeg(modrinth));
		for (Map.Entry<String, List<DownloadSource>> entry : joinRefetchLeg(curseForge).entrySet()) {
			fresh.computeIfAbsent(entry.getKey(), key -> new ArrayList<>()).addAll(entry.getValue());
		}
		return fresh;
	}

	private Map<String, List<DownloadSource>> refetchedModrinthSources(Map<String, DeadLink> batch) {
		Map<String, String> fileTypes = new HashMap<>();
		batch.forEach((sha1, deadLink) -> fileTypes.put(sha1, deadLink.fileType()));
		List<PlatformMatch> matches = modrinthMatches(batch.keySet(), fileTypes);
		if (matches == null) return Map.of();
		return sourcesBySha1(matches);
	}

	private Map<String, List<DownloadSource>> refetchedCurseForgeSources(Map<String, DeadLink> batch) {
		Map<String, String> murmurs = new HashMap<>();
		for (Map.Entry<String, DeadLink> entry : batch.entrySet()) if (entry.getValue().murmur() != null && !entry.getValue().murmur().isBlank()) murmurs.put(entry.getKey(), entry.getValue().murmur());
		if (murmurs.isEmpty()) return Map.of();
		List<PlatformMatch> matches = curseForgeMatches(murmurs);
		if (matches == null) return Map.of();
		return sourcesBySha1(matches);
	}

	private static Map<String, List<DownloadSource>> sourcesBySha1(List<PlatformMatch> matches) {
		Map<String, List<DownloadSource>> fresh = new HashMap<>();
		for (PlatformMatch match : matches) {
			if (match.downloadUrl() == null) continue;
			fresh.computeIfAbsent(match.sha1().toLowerCase(Locale.ROOT), key -> new ArrayList<>()).add(new DownloadSource(match.downloadUrl(), match.provider()));
		}
		return fresh;
	}

	/** A failed leg is that platform's empty result, never the other's loss; cancellation still restores the interrupt. */
	private static Map<String, List<DownloadSource>> joinRefetchLeg(CompletableFuture<Map<String, List<DownloadSource>>> future) {
		try {
			return future.join();
		} catch (CompletionException | CancellationException e) {
			Throwable cause = e instanceof CompletionException completion && completion.getCause() != null ? completion.getCause() : e;
			if (cause instanceof InterruptedException) Thread.currentThread().interrupt();
			LOGGER.warn("Third-party metadata refetch leg failed", cause);
			return Map.of();
		}
	}

	private void apply(Datas datas, String downloadUrl, String mainPageUrl, DownloadSource.Provider provider) {
		if (datas == null) return;
		datas.fetchedData().listings().add(provider);
		if (downloadUrl != null) datas.fetchedData().sources().add(new DownloadSource(downloadUrl, provider));
		addMainPageUrl(datas, mainPageUrl, provider == DownloadSource.Provider.MODRINTH);
	}

	private static void addMainPageUrl(Datas datas, String url, boolean preferred) {
		if (url == null || url.isBlank()) return;
		List<String> urls = datas.fetchedData().mainPageUrls();
		synchronized (urls) {
			if (urls.contains(url)) return;
			if (preferred) urls.add(0, url);
			else urls.add(url);
		}
	}

	// Lookups accept the hash in any case because plan hashes and manifest hashes may differ in case
	private Datas dataFor(String sha1) {
		if (sha1 == null) return null;
		Datas data = fetchDatas.get(sha1);
		return data != null ? data : fetchDatas.get(sha1.toLowerCase(Locale.ROOT));
	}

	private static <T> List<T> snapshot(List<T> list) {
		synchronized (list) {
			return List.copyOf(list);
		}
	}

	/** Whether the third-party lookup confirmed this sha1 on a platform, downloadable from it or not. */
	public boolean hasListing(String sha1) {
		Datas data = dataFor(sha1);
		return data != null && !snapshot(data.fetchedData().listings()).isEmpty();
	}

	/** Whether this sha1 is confirmed on the given platform, downloadable from it or not. */
	public boolean listedOn(String sha1, DownloadSource.Provider provider) {
		Datas data = dataFor(sha1);
		return data != null && snapshot(data.fetchedData().listings()).contains(provider);
	}

	/** Platforms whose lookup returned no answer at all, as opposed to an answer that matched nothing. */
	public Set<DownloadSource.Provider> unreachableProviders() {
		return Set.copyOf(unreachableProviders);
	}

	/** Whether this sha1 takes part in the third-party lookup at all. */
	public boolean tracks(String sha1) {
		return dataFor(sha1) != null;
	}

	/** Snapshot of the lookup sources for this sha1; empty when unknown. */
	public List<DownloadSource> sourcesFor(String sha1) {
		Datas data = dataFor(sha1);
		return data == null ? List.of() : snapshot(data.fetchedData().sources());
	}

	/** Snapshot of the Modrinth/CurseForge page urls for this sha1; empty when unknown. */
	public List<String> mainPageUrlsFor(String sha1) {
		Datas data = dataFor(sha1);
		return data == null ? List.of() : snapshot(data.fetchedData().mainPageUrls());
	}
}
