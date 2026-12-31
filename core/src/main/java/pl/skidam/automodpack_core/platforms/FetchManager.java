package pl.skidam.automodpack_core.platforms;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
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

import pl.skidam.automodpack_core.fs.Sha512Cache;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.protocol.DownloadClient;
import pl.skidam.automodpack_core.utils.HashUtils;

public class FetchManager {
	private static final Logger LOGGER = LogManager.getLogger(FetchManager.class);

	/** The third-party lookups, injectable so tests can serve the platform APIs locally; production calls the real APIs. Null from any lookup means the platform could not be asked. */
	public record Lookups(
			Function<List<String>, List<ModrinthAPI>> modrinthBySha1s,
			Function<Collection<String>, Map<String, String>> slugsByProjectIds,
			Function<Map<String, String>, List<CurseForgeAPI>> curseForgeByMurmurs) {
		public static Lookups production() {
			return new Lookups(
					ModrinthAPI::getModsInfosFromListOfSHA1, ModrinthAPI::getProjectSlugs,
					CurseForgeAPI::getModInfosFromFingerPrints);
		}
	}

	public record FetchData(String file, String sha1, String murmur, String fileType, String expectedSha512) {
		public FetchData(String file, String sha1, String murmur, String fileType) {
			this(file, sha1, murmur, fileType, null);
		}
	}
	private record DeadLink(String murmur, String fileType) {}

	/** One queued object's platform answers: the listing always, a source only when the platform serves the bytes itself. */
	private static final class Entry {
		final FetchData data;
		final List<DownloadSource> sources = Collections.synchronizedList(new ArrayList<>(2));
		final List<DownloadSource.Provider> listings = Collections.synchronizedList(new ArrayList<>(2));
		final List<String> mainPageUrls = Collections.synchronizedList(new ArrayList<>(2));
		final List<Long> servedSizes = Collections.synchronizedList(new ArrayList<>(2));
		volatile CurseForgeAPI curseForge; // only CurseForge's live answer; a cached one lacks the project ids
		volatile String browserDownloadUrl;
		volatile String curseForgeFileName;

		Entry(FetchData data) {
			this.data = data;
		}

		void apply(String downloadUrl, String mainPageUrl, DownloadSource.Provider provider, long servedSize) {
			listings.add(provider);
			if (downloadUrl != null) {
				sources.add(new DownloadSource(downloadUrl, provider));
				if (servedSize >= 0) servedSizes.add(servedSize);
			}
			if (mainPageUrl == null || mainPageUrl.isBlank()) return;
			synchronized (mainPageUrls) {
				if (mainPageUrls.contains(mainPageUrl)) return;
				mainPageUrls.add(provider == DownloadSource.Provider.MODRINTH ? 0 : mainPageUrls.size(), mainPageUrl);
			}
		}

		/** One list as of now; every list here is synchronized on itself. */
		static <T> List<T> snapshot(List<T> list) {
			synchronized (list) {
				return List.copyOf(list);
			}
		}

		void clearSources() {
			sources.clear();
			// A refetch re-answers every provider: the old listings must go with the old sources or the entry
			// would end up with each provider listed twice.
			listings.clear();
		}
	}

	private final Map<String, Entry> entries = new HashMap<>();
	private final PlatformCache platformCache;
	private final Lookups lookups;
	private final boolean readCache;
	private final Set<DownloadSource.Provider> unreachableProviders = ConcurrentHashMap.newKeySet();
	private final Map<String, String> modrinthSha512 = new ConcurrentHashMap<>();

	private final Object metadataRefetchLock = new Object();
	private final Map<String, CompletableFuture<Void>> inFlightBySha1 = new HashMap<>();
	private final Map<String, DeadLink> pendingMetadataRefetch = new HashMap<>();
	private final Set<String> refetchedSha1s = new HashSet<>();

	private volatile CompletableFuture<Void> completableFuture;
	private volatile boolean cancelled;

	public FetchManager(List<FetchData> fetchDatas, PlatformCache platformCache) {
		this(fetchDatas, platformCache, Lookups.production(), true);
	}

	/** Serves injected lookups to tests from any package; production uses {@link #FetchManager(List, PlatformCache)}. */
	public FetchManager(List<FetchData> fetchDatas, PlatformCache platformCache, Lookups lookups) {
		this(fetchDatas, platformCache, lookups, true);
	}

	private FetchManager(List<FetchData> fetchDatas, PlatformCache platformCache, Lookups lookups, boolean readCache) {
		this.platformCache = platformCache;
		this.lookups = lookups;
		this.readCache = readCache;
		for (FetchData fetchData : fetchDatas) {
			entries.put(fetchData.sha1.toLowerCase(Locale.ROOT), new Entry(fetchData));
		}
	}

	/**
	 * Live platform size check for {@link PlatformSourceLookup}: queries Modrinth and CurseForge fresh (never reading
	 * cached positives so unlisted files stay in mirrors), honors Modrinth downloadable-project filtering and
	 * CurseForge opt-out ({@code downloadUrl != null}), and writes fresh hits to {@code cache} when present.
	 */
	static Map<String, Long> resolvePlatformSizes(
			Collection<PlatformSourceLookup.Query> queries,
			PlatformCache cache,
			Sha512Cache sha512Cache,
			Lookups lookups) {
		Map<String, PlatformSourceLookup.Query> wanted = bySha1(queries);
		if (wanted.isEmpty()) return Map.of();
		FetchManager manager = askLive(wanted, cache, sha512Cache, lookups);
		Map<String, Long> served = new HashMap<>();
		wanted.forEach((sha1, query) -> {
			List<Long> sizes = Entry.snapshot(manager.entryFor(sha1).servedSizes);
			if (!sizes.isEmpty()) served.put(sha1, sizes.contains(query.size()) ? query.size() : sizes.get(0));
		});
		return served;
	}

	/**
	 * What {@link PlatformSourceLookup#availability} answers: asked live, and from the last known verdict in
	 * {@code cache} for a file the platforms that did not reply could still have.
	 */
	static PlatformSourceLookup.Availabilities resolveAvailability(
			Collection<PlatformSourceLookup.Query> queries,
			PlatformCache cache,
			Sha512Cache sha512Cache,
			Lookups lookups) {
		Map<String, PlatformSourceLookup.Query> wanted = bySha1(queries);
		if (wanted.isEmpty()) return new PlatformSourceLookup.Availabilities(Map.of(), Set.of());
		FetchManager manager = askLive(wanted, cache, sha512Cache, lookups);
		Map<String, PlatformSourceLookup.Availability> known = new HashMap<>();
		List<String> unanswered = new ArrayList<>();
		for (String sha1 : wanted.keySet()) {
			PlatformSourceLookup.Availability live = manager.liveAvailability(sha1);
			if (live != null) known.put(sha1, live);
			else unanswered.add(sha1);
		}
		Set<DownloadSource.Provider> unreachable = new HashSet<>(manager.unreachableProviders());
		// Modrinth always answers whole, so an open file it answered for waits on CurseForge.
		if (!unanswered.isEmpty() && unreachable.isEmpty()) unreachable.add(DownloadSource.Provider.CURSEFORGE);
		if (cache != null) {
			cache.putAvailability(known);
			known.putAll(cache.availability(unanswered));
		}
		return new PlatformSourceLookup.Availabilities(known, unreachable);
	}

	/** Null when a platform that did not answer could change the verdict. */
	private PlatformSourceLookup.Availability liveAvailability(String sha1) {
		Entry entry = entryFor(sha1);
		if (!Entry.snapshot(entry.sources).isEmpty()) return PlatformSourceLookup.Availability.DOWNLOAD;
		if (entry.browserDownloadUrl != null) return PlatformSourceLookup.Availability.BROWSER;
		CurseForgeAPI match = entry.curseForge;
		boolean asked = entry.data.murmur != null && !entry.data.murmur.isBlank();
		if (!asked || !unreachableProviders.isEmpty() || match != null && !match.describesProject()) return null;
		return match == null ? PlatformSourceLookup.Availability.UNLISTED : PlatformSourceLookup.Availability.WITHDRAWN;
	}

	/**
	 * What {@link PlatformSourceLookup#publicFiles} answers. Asked live like {@link #resolvePlatformSizes}, since a link
	 * written into a file cannot be refetched once it dies; only a platform that could not be asked answers from
	 * {@code cache}, with the URL it last gave.
	 */
	static Map<String, PlatformSourceLookup.PublicFile> resolvePublicFiles(
			Collection<PlatformSourceLookup.Query> queries,
			PlatformCache cache,
			Sha512Cache sha512Cache,
			Lookups lookups) {
		Map<String, PlatformSourceLookup.Query> wanted = bySha1(queries);
		if (wanted.isEmpty()) return Map.of();
		FetchManager manager = askLive(wanted, cache, sha512Cache, lookups);
		Set<DownloadSource.Provider> unreachable = manager.unreachableProviders();
		Map<String, PlatformCache.Record> cached = cache == null || unreachable.isEmpty() ? Map.of()
				: cache.getAll(wanted.keySet());
		Map<String, PlatformSourceLookup.PublicFile> files = new HashMap<>();
		for (String sha1 : wanted.keySet()) {
			String url = null;
			// Modrinth answers last, so its URL wins.
			for (DownloadSource.Provider provider : List
					.of(DownloadSource.Provider.CURSEFORGE, DownloadSource.Provider.MODRINTH)) {
				String found = unreachable.contains(provider) ? cachedUrl(cached.get(sha1), provider)
						: manager.liveUrl(sha1, provider);
				if (isPublicUrl(found)) url = found;
			}
			PlatformSourceLookup.CurseForgeFile curseForge = curseForgeFile(manager.entryFor(sha1).curseForge);
			if (url != null || curseForge != null) {
				files.put(sha1, new PlatformSourceLookup.PublicFile(url, curseForge));
			}
		}
		return files;
	}

	/** Null for a file other programs cannot name: one CurseForge withdrew, or a project it did not describe. */
	private static PlatformSourceLookup.CurseForgeFile curseForgeFile(CurseForgeAPI match) {
		if (match == null || match.modId() <= 0 || match.fileId() <= 0 || match.classId() <= 0) return null;
		return new PlatformSourceLookup.CurseForgeFile(
				match.modId(), match.fileId(), match.classId(), match.fileName());
	}

	private String liveUrl(String sha1, DownloadSource.Provider provider) {
		for (DownloadSource source : sourcesFor(sha1)) {
			if (source.provider() == provider) return source.url();
		}
		return null;
	}

	private static String cachedUrl(PlatformCache.Record record, DownloadSource.Provider provider) {
		if (record == null) return null;
		if (provider == DownloadSource.Provider.MODRINTH) {
			return record.modrinth() == null ? null : record.modrinth().downloadUrl();
		}
		return record.curseforge() == null ? null : record.curseforge().downloadUrl();
	}

	/** Other programs read these URLs, so one that is not a well-formed HTTPS address counts as no download. */
	private static boolean isPublicUrl(String url) {
		if (url == null) return false;
		try {
			URI uri = new URI(url);
			return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null;
		} catch (URISyntaxException e) {
			LOGGER.warn("Ignoring a malformed platform download URL: {}", url);
			return false;
		}
	}

	private static Map<String, PlatformSourceLookup.Query> bySha1(Collection<PlatformSourceLookup.Query> queries) {
		Map<String, PlatformSourceLookup.Query> wanted = new LinkedHashMap<>();
		if (queries == null) return wanted;
		for (PlatformSourceLookup.Query query : queries) {
			if (query != null) wanted.putIfAbsent(query.sha1().toLowerCase(Locale.ROOT), query);
		}
		return wanted;
	}

	/** One settled lookup that never reads cached positives; a failed one simply holds no sources. */
	private static FetchManager askLive(
			Map<String, PlatformSourceLookup.Query> wanted,
			PlatformCache cache,
			Sha512Cache sha512Cache,
			Lookups lookups) {
		List<FetchData> fetchDatas = new ArrayList<>(wanted.size());
		for (Map.Entry<String, PlatformSourceLookup.Query> item : wanted.entrySet()) {
			PlatformSourceLookup.Query query = item.getValue();
			String murmur = query.murmur();
			if (murmur == null || murmur.isBlank()) {
				try {
					murmur = HashUtils.getCurseforgeMurmurHash(query.objectPath());
				} catch (IOException e) {
					LOGGER.debug("Could not hash {} for CurseForge fingerprinting", query.objectPath(), e);
					murmur = null;
				}
			}
			String expectedSha512 = null;
			try {
				expectedSha512 = sha512Cache != null ? sha512Cache.getOrComputeSha512Immutable(query.objectPath())
						: HashUtils.sha512File(query.objectPath());
			} catch (IOException e) {
				LOGGER.debug("Could not compute SHA-512 of {} for platform check", query.objectPath(), e);
			}
			fetchDatas.add(new FetchData(query.objectPath().toString(), item.getKey(), murmur, null, expectedSha512));
		}
		FetchManager manager = new FetchManager(fetchDatas, cache, lookups, false);
		try {
			manager.fetchAsync().join();
		} catch (RuntimeException e) {
			LOGGER.warn("Platform source lookup failed", e);
			manager.unreachableProviders.addAll(List.of(DownloadSource.Provider.values()));
		}
		return manager;
	}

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
			for (Entry entry : entries.values()) {
				if (entry.data.murmur != null && !entry.data.murmur.isBlank()) {
					cfHashes.put(entry.data.sha1, entry.data.murmur);
				}
				moHashes.add(entry.data.sha1);
			}
			CompletableFuture<Void> cfFuture = CompletableFuture
					.runAsync(() -> fetchByMurmur(cfHashes), DownloadClient.NET_EXECUTOR);
			CompletableFuture<Void> moFuture = CompletableFuture
					.runAsync(() -> fetchBySha1(moHashes), DownloadClient.NET_EXECUTOR);
			completableFuture = CompletableFuture.allOf(cfFuture, moFuture).whenComplete((ignored, failure) -> {
				if (failure == null && !cancelled) randomizeFinalOrder();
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
			throw cancelledLookup();
		} catch (CompletionException e) {
			if (cancelled) throw cancelledLookup();
			LOGGER.warn("Third-party source lookup failed", e.getCause() == null ? e : e.getCause());
		}
		if (cancelled) throw cancelledLookup();
	}

	private static InterruptedException cancelledLookup() {
		return new InterruptedException("Third-party source lookup was cancelled");
	}

	public boolean isComplete() {
		CompletableFuture<Void> future = completableFuture;
		return future != null && future.isDone() && !future.isCancelled();
	}

	public boolean isCancelled() {
		return cancelled;
	}

	public int totalFiles() {
		return entries.size();
	}

	public int resolvedFiles() {
		int resolved = 0;
		for (Entry entry : entries.values()) {
			if (!Entry.snapshot(entry.listings).isEmpty()) resolved++;
		}
		return resolved;
	}

	private void randomizeFinalOrder() {
		ThreadLocalRandom rng = ThreadLocalRandom.current();
		for (Entry entry : entries.values()) {
			List<DownloadSource> sources = entry.sources;
			synchronized (sources) {
				if (sources.size() == 2 && rng.nextBoolean()) Collections.swap(sources, 0, 1);
			}
		}
	}

	private void fetchBySha1(List<String> sha1s) {
		Map<String, PlatformCache.Record> cached = cachedRecords(sha1s);
		List<String> missing = new ArrayList<>();
		Map<String, PlatformCache.ModrinthEntry> unverifiedHits = new HashMap<>();
		for (String sha1 : sha1s) {
			String normalized = sha1.toLowerCase(Locale.ROOT);
			Entry entry = entryFor(normalized);
			if (entry == null) continue; // untracked, nothing to apply an answer to
			PlatformCache.Record record = cached.get(normalized);
			PlatformCache.ModrinthEntry hit = record == null ? null : record.modrinth();
			if (hit == null) {
				missing.add(normalized);
				continue;
			}
			String expected = entry.data.expectedSha512;
			if (expected == null) {
				entry.apply(hit.downloadUrl(), hit.mainPageUrl(), DownloadSource.Provider.MODRINTH, hit.fileSize());
				continue;
			}
			String savedSha512 = modrinthSha512.get(normalized);
			if (savedSha512 == null && platformCache != null) savedSha512 = platformCache.modrinthSha512(normalized);
			if (savedSha512 != null) {
				if (expected.equalsIgnoreCase(savedSha512)) {
					modrinthSha512.put(normalized, savedSha512);
					entry.apply(hit.downloadUrl(), hit.mainPageUrl(), DownloadSource.Provider.MODRINTH, hit.fileSize());
				} else {
					LOGGER.error(
							"Cached Modrinth listing for {} matches SHA-1 {} but has a different SHA-512; treating it as unlisted",
							entry.data.file, normalized);
				}
				continue;
			}
			// No SHA-512 saved yet (for example after upgrading from rc.12): ask Modrinth, keeping the saved source if unreachable.
			unverifiedHits.put(normalized, hit);
			missing.add(normalized);
		}
		if (!missing.isEmpty()) modrinthMatches(missing);
		if (!unverifiedHits.isEmpty() && unreachableProviders.contains(DownloadSource.Provider.MODRINTH)) {
			unverifiedHits.forEach((normalized, hit) -> {
				Entry entry = entryFor(normalized);
				if (entry != null) {
					entry.apply(hit.downloadUrl(), hit.mainPageUrl(), DownloadSource.Provider.MODRINTH, hit.fileSize());
				}
			});
		}
	}

	private Map<String, PlatformCache.Record> cachedRecords(Collection<String> sha1s) {
		return readCache && platformCache != null ? platformCache.getAll(sha1s) : Map.of();
	}

	private void fetchByMurmur(Map<String, String> hashes) {
		Map<String, PlatformCache.Record> cached = cachedRecords(hashes.keySet());
		Map<String, String> missing = new LinkedHashMap<>();
		Map<String, PlatformCache.CurseForgeEntry> halfAnswered = new HashMap<>();
		for (Map.Entry<String, String> hash : hashes.entrySet()) {
			String normalized = hash.getKey().toLowerCase(Locale.ROOT);
			if (entryFor(normalized) == null) continue; // untracked, nothing to apply an answer to
			PlatformCache.Record record = cached.get(normalized);
			PlatformCache.CurseForgeEntry hit = record == null ? null : record.curseforge();
			if (hit != null && (hit.downloadUrl() != null || hit.projectPageUrl() != null)) {
				applyCurseForge(normalized, hit);
				continue;
			}
			missing.put(normalized, hash.getValue());
			if (hit != null) halfAnswered.put(normalized, hit);
		}
		if (missing.isEmpty()) return;
		// A cached match with neither a download nor a page may come from a half-answered lookup, so it only stands in for no answer.
		if (!curseForgeMatches(missing)) halfAnswered.forEach(this::applyCurseForge);
	}

	private void applyCurseForge(String sha1, PlatformCache.CurseForgeEntry hit) {
		Entry entry = entryFor(sha1);
		entry.browserDownloadUrl = hit.browserDownloadUrl();
		entry.curseForgeFileName = hit.fileName();
		entry.apply(
				hit.downloadUrl(), hit.projectPageUrl(), DownloadSource.Provider.CURSEFORGE, parseSize(hit.fileSize()));
	}

	private static long parseSize(String value) {
		if (value == null || value.isBlank()) return -1;
		try {
			return Long.parseLong(value.trim());
		} catch (NumberFormatException ignored) {
			return -1;
		}
	}

	/** One platform answer per hash: the listing always, a source only when the platform serves the bytes itself. */
	private void modrinthMatches(List<String> sha1s) {
		List<ModrinthAPI> results = ask(DownloadSource.Provider.MODRINTH, lookups.modrinthBySha1s(), sha1s);
		if (results == null) return;
		// A slug lookup that could not run is not an answer that the files are absent: it flags the platform instead of
		// letting every Modrinth file look unverified.
		Map<String, String> slugs = ask(
				DownloadSource.Provider.MODRINTH, lookups.slugsByProjectIds(),
				results.stream().map(ModrinthAPI::modrinthID).collect(Collectors.toSet()));
		if (slugs == null) return;
		for (ModrinthAPI info : results) {
			if (info == null || info.SHA1Hash() == null) continue;
			String slug = slugs.get(info.modrinthID());
			Entry entry = entryFor(info.SHA1Hash());
			if (slug == null || slug.isBlank() || entry == null) continue;
			if (info.sha512() != null && platformCache != null) {
				platformCache.putModrinthSha512(info.SHA1Hash(), info.sha512());
			}
			if (entry.data.expectedSha512 != null && info.sha512() != null
					&& !entry.data.expectedSha512.equalsIgnoreCase(info.sha512())) {
				LOGGER.error(
						"Modrinth listing for {} matches SHA-1 {} but has a different SHA-512; treating it as unlisted",
						entry.data.file, info.SHA1Hash());
				continue;
			}
			if (info.sha512() != null) {
				modrinthSha512.put(info.SHA1Hash().toLowerCase(Locale.ROOT), info.sha512());
			}
			String fileType = entry.data.fileType;
			String mainPageUrl = fileType == null ? null : ModrinthAPI.getMainPageUrl(fileType, slug);
			if (platformCache != null) platformCache.putModrinth(info.SHA1Hash(), info, mainPageUrl);
			entry.apply(info.downloadUrl(), mainPageUrl, DownloadSource.Provider.MODRINTH, info.fileSize());
		}
	}

	/** One platform question; null, with the platform flagged unreachable, when it could not be asked. */
	private <Q, A> A ask(DownloadSource.Provider provider, Function<Q, A> lookup, Q question) {
		A answer = null;
		try {
			answer = lookup.apply(question);
		} catch (RuntimeException e) {
			LOGGER.warn("{} source lookup failed", provider, e);
		}
		if (answer == null) unreachableProviders.add(provider);
		return answer;
	}

	/** Whether CurseForge answered at all. */
	private boolean curseForgeMatches(Map<String, String> murmurBySha1) {
		List<CurseForgeAPI> results = ask(
				DownloadSource.Provider.CURSEFORGE, lookups.curseForgeByMurmurs(), murmurBySha1);
		if (results == null) return false;
		for (CurseForgeAPI info : results) {
			if (info == null || info.sha1Hash() == null) continue;
			Entry entry = entryFor(info.sha1Hash());
			if (entry != null) entry.curseForge = info;
			// A withdrawn project vouches for nothing: its files are neither listed nor worth remembering.
			if (info.projectWithdrawn()) continue;
			if (platformCache != null) platformCache.putCurseForge(info.sha1Hash(), info);
			if (entry == null) continue;
			entry.browserDownloadUrl = info.browserDownloadUrl();
			entry.curseForgeFileName = info.fileName();
			entry.apply(
					info.downloadUrl(), info.projectPageUrl(), DownloadSource.Provider.CURSEFORGE,
					parseSize(info.fileSize()));
		}
		return true;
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
	 * behind it, and a worker whose sha1 the running batch already took out of the pending map joins that batch instead
	 * of reading the half-refreshed entry and returning.
	 */
	public List<DownloadSource> awaitMetadataRefetch(String sha1) {
		String normalizedSha1 = sha1.toLowerCase(Locale.ROOT);
		while (true) {
			CompletableFuture<Void> inFlight;
			synchronized (metadataRefetchLock) {
				inFlight = inFlightBySha1.get(normalizedSha1);
				if (inFlight != null && inFlight.isDone()) {
					inFlightBySha1.remove(normalizedSha1, inFlight);
					inFlight = null;
				}
				if (inFlight == null) {
					if (!pendingMetadataRefetch.containsKey(normalizedSha1)) return sourcesFor(normalizedSha1);
					Map<String, DeadLink> batch = new LinkedHashMap<>(pendingMetadataRefetch);
					pendingMetadataRefetch.clear();
					for (String dead : batch.keySet()) {
						Entry entry = entryFor(dead);
						if (entry != null) entry.clearSources();
					}
					CompletableFuture<Void> batchRefetch = CompletableFuture
							.runAsync(() -> refetchPlatformMetadata(batch), DownloadClient.NET_EXECUTOR);
					// Every sha1 keeps its own in-flight future: a later batch for other dead links can neither replace
					// this one in the waiters' view nor make them read the sources this batch just cleared.
					batch.keySet().forEach(dead -> inFlightBySha1.put(dead, batchRefetch));
					batchRefetch.whenComplete((ignored, failure) -> {
						synchronized (metadataRefetchLock) {
							batch.keySet().forEach(dead -> inFlightBySha1.remove(dead, batchRefetch));
						}
					});
					inFlight = batchRefetch;
				}
			}
			inFlight.join();
		}
	}

	/** Both platforms are asked in parallel through the first-lookup path; one API's failure stays one API's missing sources. */
	private void refetchPlatformMetadata(Map<String, DeadLink> batch) {
		Map<String, String> murmurs = new HashMap<>();
		for (Map.Entry<String, DeadLink> entry : batch.entrySet()) {
			if (entry.getValue().murmur() != null && !entry.getValue().murmur().isBlank()) {
				murmurs.put(entry.getKey(), entry.getValue().murmur());
			}
		}
		CompletableFuture<Void> modrinth = CompletableFuture
				.runAsync(() -> fetchBySha1(new ArrayList<>(batch.keySet())), DownloadClient.NET_EXECUTOR);
		CompletableFuture<Void> curseForge = murmurs.isEmpty() ? CompletableFuture.completedFuture(null)
				: CompletableFuture.runAsync(() -> fetchByMurmur(murmurs), DownloadClient.NET_EXECUTOR);
		try {
			CompletableFuture.allOf(modrinth, curseForge).join();
		} catch (CompletionException e) {
			// A failed leg is that platform's empty result, never the other's loss.
			LOGGER.warn("Third-party metadata refetch leg failed", e.getCause());
		}
	}

	// Lookups accept the hash in any case because plan hashes and manifest hashes may differ in case
	private Entry entryFor(String sha1) {
		if (sha1 == null) return null;
		Entry entry = entries.get(sha1);
		return entry != null ? entry : entries.get(sha1.toLowerCase(Locale.ROOT));
	}

	/** Whether the third-party lookup confirmed this sha1 on a platform, downloadable from it or not. */
	public boolean hasListing(String sha1) {
		Entry entry = entryFor(sha1);
		return entry != null && !Entry.snapshot(entry.listings).isEmpty();
	}

	/** Whether this sha1 is confirmed on the given platform, downloadable from it or not. */
	public boolean listedOn(String sha1, DownloadSource.Provider provider) {
		Entry entry = entryFor(sha1);
		return entry != null && Entry.snapshot(entry.listings).contains(provider);
	}

	/** Platforms whose lookup returned no answer at all, as opposed to an answer that matched nothing. */
	public Set<DownloadSource.Provider> unreachableProviders() {
		return Set.copyOf(unreachableProviders);
	}

	/** Whether this sha1 takes part in the third-party lookup at all. */
	public boolean tracks(String sha1) {
		return entryFor(sha1) != null;
	}

	/** Snapshot of the lookup sources for this sha1; empty when unknown. */
	public List<DownloadSource> sourcesFor(String sha1) {
		Entry entry = entryFor(sha1);
		return entry == null ? List.of() : Entry.snapshot(entry.sources);
	}

	/** Snapshot of the Modrinth/CurseForge page urls for this sha1; empty when unknown. */
	public List<String> mainPageUrlsFor(String sha1) {
		Entry entry = entryFor(sha1);
		return entry == null ? List.of() : Entry.snapshot(entry.mainPageUrls);
	}

	/** The CurseForge page that downloads this file in a browser, or null when a program may download it or nobody can. */
	public String manualDownloadUrlFor(String sha1) {
		Entry entry = entryFor(sha1);
		return entry == null || !Entry.snapshot(entry.sources).isEmpty() ? null : entry.browserDownloadUrl;
	}

	/** Modrinth's SHA-512 for {@code sha1} from this lookup or its cache, or null when Modrinth did not report one. */
	public String modrinthSha512For(String sha1) {
		if (sha1 == null) return null;
		String normalized = sha1.toLowerCase(Locale.ROOT);
		String inMemory = modrinthSha512.get(normalized);
		if (inMemory != null) return inMemory;
		return platformCache == null ? null : platformCache.modrinthSha512(normalized);
	}

	/** Original CurseForge filename when known, or null. */
	public String curseForgeFileNameFor(String sha1) {
		Entry entry = entryFor(sha1);
		if (entry == null || entry.curseForgeFileName == null || entry.curseForgeFileName.isBlank()) return null;
		return entry.curseForgeFileName;
	}
}
