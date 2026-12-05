package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.modpack.group.ModpackContentType;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.SourceCounts;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.DownloadSource;
import pl.skidam.automodpack_core.utils.JarUtils;
import pl.skidam.automodpack_core.utils.WorkStatus;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/** The update session's acquisition: owns the platform source lookup, copies the diff's verified local sources, then downloads only the objects it names missing. */
final class UpdateSession {
	private static final Logger LOGGER = LogManager.getLogger(UpdateSession.class);

	/** Supplies the updater's transfer session, opening the stored route on first need. */
	@FunctionalInterface
	interface TransferSession {
		PackTransport require() throws IOException;
	}

	private final ClientStorage storage;
	private final PlatformCache platformCache;
	private final Supplier<SelectedModpackTarget> selectedTarget;
	private final TransferSession transferSession;
	private final AtomicBoolean playerCancelled;
	private final Supplier<String> modpackName;
	private final Runnable onPlayerCancel;
	private final String waitingMusicSha1;
	private final Set<String> reservedObjectHashes = new TreeSet<>();
	private final Map<ModpackJsons.ModpackContentFields.ModpackContentItem, List<String>> failedDownloads = new ConcurrentHashMap<>();
	private final Map<ModpackJsons.ModpackContentFields.ModpackContentItem, DownloadManager.FailureCategory> failedDownloadCategories = new ConcurrentHashMap<>();
	private volatile FetchManager sourceFetchManager;
	private DownloadManager downloadManager;

	UpdateSession(ClientStorage storage, PlatformCache platformCache, Supplier<SelectedModpackTarget> selectedTarget, TransferSession transferSession, AtomicBoolean playerCancelled, Supplier<String> modpackName,
			Runnable onPlayerCancel, String waitingMusicSha1) {
		this.storage = storage;
		this.platformCache = platformCache;
		this.selectedTarget = selectedTarget;
		this.transferSession = transferSession;
		this.playerCancelled = playerCancelled;
		this.modpackName = modpackName;
		this.onPlayerCancel = onPlayerCancel;
		this.waitingMusicSha1 = waitingMusicSha1;
	}

	void interrupt() {
		DownloadManager manager = downloadManager;
		if (manager != null && manager.isRunning()) manager.cancelAllAndShutdown();
	}

	void release() {
		if (reservedObjectHashes.isEmpty()) return;
		reservedObjectHashes.clear();
		try {
			ClientObjectStore.publishOwnership(storage);
		} catch (IOException e) {
			LOGGER.warn("Could not release in-flight CAS ownership; the next startup will refresh it", e);
		}
	}

	/** The download queue needs a complete connection and its client; entry points that can run without a live handshake trip this. */
	void requireTransferSession() throws IOException {
		transferSession.require();
	}

	/** Remaining wire cost of the diff's missing objects, counting finished staging slices as already fetched. */
	long remainingBytes(ClientGenerationDiff.ObjectCensus objects) throws IOException {
		return remainingBytes(objects.fetchItems());
	}

	private long remainingBytes(Collection<ModpackJsons.ModpackContentFields.ModpackContentItem> items) throws IOException {
		long bytes = 0;
		for (var item : items) bytes += PartialResume.remainingBytes(storage.stagingDirectory(), item.sha1, item.size);
		return bytes;
	}

	/**
	 * Copies every verified local source the diff named, then downloads only the objects still missing. The diff's
	 * census is the only inventory; this method verifies the bytes it moves and leaves final validation to the commit.
	 */
	int acquire(ClientGenerationDiff.ObjectCensus objects, FileCache cache, boolean playerFacing) throws Exception {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		failedDownloads.clear();
		failedDownloadCategories.clear();
		reserveObjects(objects.targetHashes());
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> itemsByHash = objects.items();
		Set<ModpackJsons.ModpackContentFields.ModpackContentItem> missing = new LinkedHashSet<>();
		for (String hash : objects.unresolved()) {
			ModpackJsons.ModpackContentFields.ModpackContentItem item = itemsByHash.get(hash);
			if (item == null) continue;
			ClientObjectStore.Acquisition acquisition = ClientObjectStore.acquireVerified(storage.objectFile(hash), hash, item.size,
					objects.sources().getOrDefault(hash, List.of()), cache, ClientObjectStore.CorruptObjectPolicy.EVICT_AND_REPORT);
			if (acquisition.outcome() == ClientObjectStore.Acquisition.Outcome.EVICTION_FAILED)
				LOGGER.error("Failed to evict corrupt store object {}", hash, acquisition.evictionFailure());
			if (acquisition.missing()) missing.add(item);
		}
		if (missing.isEmpty()) {
			LOGGER.info("All {} selected modpack objects are already acquired locally", objects.targetHashes().size());
			WorkStatus.phase(WorkStatus.Phase.PREPARING);
			return 0;
		}

		PackTransport transport = transferSession.require();
		long start = System.currentTimeMillis();
		long totalBytes = remainingBytes(missing);
		if (playerFacing) WaitingMusic.start(transport, storage, waitingMusicSha1);
		FetchManager fetchManager = sourceFetch(missing);
		try {
			if (!downloadModpack(missing, transport, start, totalBytes, fetchManager, playerFacing))
				throw new IOException("One or more selected modpack objects could not be acquired");
		} catch (Exception | Error e) {
			if (downloadManager != null) {
				if (downloadManager.isCancelled()) playerCancelled.compareAndSet(false, true);
				else downloadManager.cancelAllAndShutdown();
			}
			throw e;
		}
		WorkStatus.phase(WorkStatus.Phase.PREPARING);
		return missing.size();
	}

	private void reserveObjects(Set<String> hashes) throws IOException {
		reservedObjectHashes.addAll(hashes.stream().map(hash -> hash.toLowerCase(Locale.ROOT)).toList());
		ClientObjectStore.publishOwnership(storage, Set.copyOf(reservedObjectHashes));
	}

	private boolean downloadModpack(Set<ModpackJsons.ModpackContentFields.ModpackContentItem> files, PackTransport transport, long startFetching, long totalBytes, FetchManager fetchManager,
			boolean playerFacing) throws InterruptedException {
		if (files.isEmpty()) {
			LOGGER.info("No files to download.");
			return true;
		}

		LOGGER.info("In queue left {} files to download ({})", files.size(), ByteFormat.formatSize(totalBytes));
		if (fetchManager.totalFiles() > 0) {
			if (fetchManager.isComplete()) LOGGER.info("Third-party sources ready ({} of {} files matched)", fetchManager.resolvedFiles(), fetchManager.totalFiles());
			else LOGGER.info("Downloading from the AutoModpack host without waiting for CurseForge/Modrinth lookup");
		}

		downloadManager = new DownloadManager(totalBytes, storage.dataLocation().layout(), storage.stagingDirectory(), fetchManager);
		try {
			WorkStatus.phase(WorkStatus.Phase.DOWNLOADING);
			if (playerFacing) ScreenManager.download(downloadManager, modpackName.get(), onPlayerCancel);
			downloadManager.attachTransport(transport);
			for (var serverItem : files) {
				List<DownloadSource> sources = fetchManager.sourcesFor(serverItem.sha1);
				Consumer<DownloadManager.FailureCategory> failureCallback = category -> {
					if (category == DownloadManager.FailureCategory.CANCELLED) return;
					failedDownloads.put(serverItem, sources.stream().map(DownloadSource::url).toList());
					failedDownloadCategories.put(serverItem, category);
				};
				downloadManager.enqueueOnly(serverItem.file, serverItem.sha1, serverItem.murmur, ModpackContentType.platformProjectKind(serverItem.file), sources, serverItem.size, () -> {}, failureCallback);
			}
			downloadManager.startQueued();

			downloadManager.joinAll();
			LOGGER.info("Finished downloading files in {}ms", System.currentTimeMillis() - startFetching);
			if (downloadManager.isCancelled()) {
				LOGGER.info("Download canceled");
				return false;
			}
			if (failedDownloads.isEmpty()) return true;
			if (failedDownloadCategories.values().stream().anyMatch(category -> category != DownloadManager.FailureCategory.REMOTE_SOURCE)) {
				LOGGER.error("Object acquisition failed locally; regeneration is not allowed: {}", failedDownloadCategories);
				return false;
			}
			LOGGER.error("Remote object acquisition failed for {}; the advertised generation remains unchanged", failedDownloads.keySet());
			return false;
		} finally {
			downloadManager.finish();
		}
	}

	SourceAvailability sourceAvailability() {
		FetchManager manager = sourceFetchManager;
		if (manager == null) return new SourceAvailability(0, 0, true, false);
		return new SourceAvailability(manager.totalFiles(), manager.resolvedFiles(), manager.isComplete(), manager.isCancelled());
	}

	List<String> mainPageUrlsForCatalogue(String location, String path) {
		FetchManager manager = sourceFetchManager;
		SelectedModpackTarget target = selectedTarget.get();
		if (manager == null || target == null || path == null || path.isBlank()) return List.of();
		String sha1 = null;
		var items = target.completeTarget().list;
		if (items != null) for (var item : items) if (path.equals(item.file)) {
			sha1 = item.sha1;
			break;
		}
		if (sha1 == null || sha1.isBlank()) return List.of();
		return manager.mainPageUrlsFor(sha1);
	}

	void startSourceFetch() throws IOException, InterruptedException {
		if (sourceFetchManager != null && sourceFetchManager.isCancelled()) sourceFetchManager = null;
		if (sourceFetchManager == null) {
			Map<String, FetchManager.FetchData> unique = new LinkedHashMap<>();
			SelectedModpackTarget target = selectedTarget.get();
			if (target != null) {
				ModpackJsons.ModpackContentFields catalogue = target.completeTarget();
				if (catalogue.list != null)
					for (var item : catalogue.list)
						addSourceFetchData(unique, item.file, item.sha1, item.murmur);
			}
			if (!unique.isEmpty()) beginSourceFetch(new ArrayList<>(unique.values()));
		}
		if (sourceFetchManager != null) sourceFetchManager.fetch();
	}

	/**
	 * Joins an in-flight Modrinth/CurseForge lookup, so a review presented afterwards carries the final unverified
	 * verdict instead of a late arrival flipping it. Bounded by the platform APIs' own HTTP timeouts. A cancelled
	 * lookup aborts; it is not a settled miss.
	 */
	void awaitSourceLookup() throws InterruptedException {
		FetchManager manager = sourceFetchManager;
		if (manager == null || (manager.isComplete() && !manager.isCancelled())) return;
		if (manager.isCancelled()) throw new InterruptedException("Third-party source lookup was cancelled");
		manager.fetch();
	}

	private static boolean gatedJar(String path) {
		return JarUtils.hasJarExtension(path);
	}

	/** A sha1 counts as first-party when the running lookup confirmed it on a platform, downloadable or not, or a previous resolution is persisted in the platform cache. */
	private boolean firstPartyHit(String sha1) {
		if (sha1 == null || sha1.isBlank()) return false;
		FetchManager manager = sourceFetchManager;
		if (manager != null && manager.hasListing(sha1)) return true;
		PlatformCache.Record record = platformCache.getAll(List.of(sha1)).get(sha1);
		return record != null && (record.modrinth() != null || record.curseforge() != null);
	}

	List<String> unverifiedSelectedJarPaths() {
		SelectedModpackTarget target = selectedTarget.get();
		if (target == null || target.flatTarget().list == null || !lookupSettled()) return List.of();
		List<String> unverified = new ArrayList<>();
		for (var item : target.flatTarget().list) {
			if (!gatedJar(item.file)) continue;
			if (!firstPartyHit(item.sha1)) unverified.add(item.file);
		}
		return List.copyOf(unverified);
	}

	/** True when the platform lookup finished without being aborted, so a miss is a real miss. */
	private boolean lookupSettled() {
		FetchManager manager = sourceFetchManager;
		return manager == null || (manager.isComplete() && !manager.isCancelled());
	}

	/** Jar counts by lookup source over the target's selected files; the server-only count equals the unverified set. */
	SourceCounts selectedJarSourceCounts() {
		SelectedModpackTarget target = selectedTarget.get();
		if (target == null || target.flatTarget().list == null) return new SourceCounts(0, 0, 0);
		FetchManager manager = sourceFetchManager;
		if (manager != null && (manager.isCancelled() || !manager.isComplete())) return new SourceCounts(0, 0, 0);
		Set<String> hashes = new LinkedHashSet<>();
		for (var item : target.flatTarget().list) if (gatedJar(item.file) && item.sha1 != null && !item.sha1.isBlank()) hashes.add(item.sha1);
		Map<String, PlatformCache.Record> records = hashes.isEmpty() ? Map.of() : platformCache.getAll(hashes);
		int modrinth = 0, curseforge = 0, serverOnly = 0;
		for (var item : target.flatTarget().list) {
			if (!gatedJar(item.file)) continue;
			boolean modrinthHit = platformHit(item.sha1, records, DownloadSource.Provider.MODRINTH);
			boolean curseforgeHit = platformHit(item.sha1, records, DownloadSource.Provider.CURSEFORGE);
			if (modrinthHit) modrinth++;
			if (curseforgeHit) curseforge++;
			if (!modrinthHit && !curseforgeHit) serverOnly++;
		}
		return new SourceCounts(modrinth, curseforge, serverOnly);
	}

	/** Same hit semantics as {@link #firstPartyHit}, narrowed to one platform: the running lookup or a persisted cache record. */
	private boolean platformHit(String sha1, Map<String, PlatformCache.Record> records, DownloadSource.Provider provider) {
		if (sha1 == null || sha1.isBlank()) return false;
		FetchManager manager = sourceFetchManager;
		if (manager != null && manager.listedOn(sha1, provider)) return true;
		PlatformCache.Record record = records.get(sha1);
		return record != null && (provider == DownloadSource.Provider.MODRINTH ? record.modrinth() != null : record.curseforge() != null);
	}

	int planUnverifiedJarCount(UpdatePlan plan) {
		if (plan == null) return 0;
		int count = 0;
		for (UpdatePlan.Operation operation : plan.operations()) {
			if (operation.operation() != UpdatePlan.OperationType.INSTALL_OBJECT) continue;
			if (!gatedJar(operation.relativePath())) continue;
			if (!firstPartyHit(operation.expectedObjectHash())) count++;
		}
		return count;
	}

	boolean planWritesUnverifiedJar(UpdatePlan plan) {
		return planUnverifiedJarCount(plan) > 0;
	}

	/** Platforms the running lookup could not reach; empty when no lookup ran or both answered. */
	Set<DownloadSource.Provider> unreachableProviders() {
		FetchManager manager = sourceFetchManager;
		return manager == null ? Set.of() : manager.unreachableProviders();
	}

	FetchManager sourceFetch(Collection<ModpackJsons.ModpackContentFields.ModpackContentItem> items) {
		Map<String, FetchManager.FetchData> unique = new LinkedHashMap<>();
		for (var item : items) addSourceFetchData(unique, item.file, item.sha1, item.murmur);
		List<FetchManager.FetchData> fetchData = new ArrayList<>(unique.values());
		FetchManager current = sourceFetchManager;
		if (current != null && !current.isCancelled() && fetchData.stream().allMatch(item -> current.tracks(item.sha1()))) return current;
		if (current != null) current.cancel();
		return beginSourceFetch(fetchData);
	}

	private FetchManager beginSourceFetch(List<FetchManager.FetchData> fetchData) {
		sourceFetchManager = new FetchManager(fetchData, platformCache);
		sourceFetchManager.fetchAsync();
		return sourceFetchManager;
	}

	private static void addSourceFetchData(Map<String, FetchManager.FetchData> unique, String file, String sha1, String murmur) {
		if (!ModpackContentType.needsPlatformLookup(file) || sha1 == null || sha1.isBlank()) return;
		unique.putIfAbsent(sha1, new FetchManager.FetchData(file, sha1, murmur, ModpackContentType.platformProjectKind(file)));
	}

	ChangeSet.ReferenceProvider resolveMainPageReferences(ModpackApply.PreparedPlan prepared) {
		FetchManager manager = sourceFetchManager;
		if (manager == null) return (location, path) -> List.of();
		Map<UpdatePlan.FileKey, String> hashes = new LinkedHashMap<>();
		for (UpdatePlan.Operation operation : prepared.plan().operations()) {
			UpdatePlan.FileKey file = new UpdatePlan.FileKey(operation.root(), operation.relativePath());
			if (operation.operation() == UpdatePlan.OperationType.INSTALL_OBJECT && operation.expectedObjectHash() != null) {
				hashes.put(file, operation.expectedObjectHash());
			} else if (operation.operation() == UpdatePlan.OperationType.DELETE) {
				UpdatePlan.FileState original = prepared.originalFiles().get(file);
				if (original != null && original.sha1() != null) hashes.put(file, original.sha1());
			}
		}
		Map<UpdatePlan.FileKey, List<String>> resolved = new LinkedHashMap<>();
		for (var entry : hashes.entrySet()) {
			List<String> mainPageUrls = manager.mainPageUrlsFor(entry.getValue());
			if (mainPageUrls.isEmpty()) continue;
			resolved.put(entry.getKey(), mainPageUrls);
		}
		Map<UpdatePlan.FileKey, List<String>> references = Map.copyOf(resolved);
		return (location, path) -> {
			try {
				return references.getOrDefault(new UpdatePlan.FileKey(UpdatePlan.Root.valueOf(location), path), List.of());
			} catch (IllegalArgumentException e) {
				return List.of();
			}
		};
	}

	/** Stops an incomplete lookup so a cancelled or closing session leaves no network work behind. */
	void cancelIfRunning() {
		FetchManager sourceFetch = sourceFetchManager;
		if (sourceFetch != null && !sourceFetch.isComplete()) sourceFetch.cancel();
	}
}
