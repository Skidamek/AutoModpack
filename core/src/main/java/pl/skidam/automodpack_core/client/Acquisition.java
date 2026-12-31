package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.delta.DeltaBases;
import pl.skidam.automodpack_core.delta.ZipDelta;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.screen.ManualDownloadView;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;

/**
 * Gets a target's missing objects into the store: from verified local copies, then from the platforms and the host, then
 * from the player's browser. It owns the session's one download slot, the lease that keeps the objects from being pruned,
 * and the session's cancellation, so a run that starts after a cancel is refused instead of outliving it. It never
 * decides what the player sees; it tells the {@link AcquisitionView} it was given.
 */
final class Acquisition implements AutoCloseable {
	private static final Logger LOGGER = LogManager.getLogger(Acquisition.class);

	/** The running background download and the flag that tells it not to start fetching. */
	private record Background(Thread worker, AtomicBoolean stopped) {}

	private final ClientStorage storage;
	private final PackConnection connection;
	private final SourceLookup sources;
	private final AtomicBoolean cancelled = new AtomicBoolean();
	private volatile boolean closed;
	private volatile DownloadManager download;
	private volatile Background background;
	private ManualDownloadSession manualDownload;
	private SharedObjectOwnership.Lease lease;

	Acquisition(ClientStorage storage, PackConnection connection, SourceLookup sources) {
		this.storage = storage;
		this.connection = connection;
		this.sources = sources;
	}

	boolean isCancelled() {
		return cancelled.get();
	}

	/** The player's cancellation, for good; false when it already happened. It never waits, so it may run on the game's thread. */
	boolean cancel() {
		if (!cancelled.compareAndSet(false, true)) return false;
		stopEverything();
		return true;
	}

	long remainingBytes(SelectedModpackTarget target) throws IOException {
		return remainingBytes(ClientGenerationDiff.objects(storage, target).objects());
	}

	/** What is left to download: the missing objects without the slices that already arrived. */
	long remainingBytes(ClientGenerationDiff.ObjectCensus objects) throws IOException {
		return remainingBytes(objects.fetchItems());
	}

	private long remainingBytes(Collection<ModpackContentItem> items) throws IOException {
		long bytes = 0;
		for (var item : items) bytes += PartialResume.remainingBytes(storage.stagingDirectory(), item.sha1, item.size);
		return bytes;
	}

	void acquire(SelectedModpackTarget target, AcquisitionView view) throws Exception {
		acquire(ClientGenerationDiff.objects(storage, target).objects(), target.document()::expectedSha512, view);
	}

	void acquire(ClientGenerationDiff.ObjectCensus objects, AcquisitionView view) throws Exception {
		acquire(objects, sha1 -> null, view, cancelled);
	}

	void acquire(ClientGenerationDiff.ObjectCensus objects, UnaryOperator<String> expectedSha512, AcquisitionView view)
			throws Exception {
		acquire(objects, expectedSha512, view, cancelled);
	}

	void acquire(ClientGenerationDiff.ObjectCensus objects, AcquisitionView view, AtomicBoolean stopped)
			throws Exception {
		acquire(objects, sha1 -> null, view, stopped);
	}

	void acquire(
			ClientGenerationDiff.ObjectCensus objects,
			UnaryOperator<String> expectedSha512,
			AcquisitionView view,
			AtomicBoolean stopped) throws Exception {
		view.checking();
		reserve(objects.targetHashes());
		Set<ModpackContentItem> missing = adoptLocalCopies(objects, expectedSha512);
		if (missing.isEmpty()) {
			LOGGER.info("All {} selected modpack objects are already acquired locally", objects.targetHashes().size());
		} else {
			// Offline has to fail before the platforms are asked.
			connection.transport();
			FetchManager platforms = sources.settledFor(missing, expectedSha512);
			UnaryOperator<String> resolvedSha512 = sha1 -> {
				String known = expectedSha512.apply(sha1);
				return known != null ? known : platforms.modrinthSha512For(sha1);
			};
			download(missing, resolvedSha512, platforms, view, stopped);
		}
		view.acquired(!missing.isEmpty());
	}

	private Set<ModpackContentItem> adoptLocalCopies(
			ClientGenerationDiff.ObjectCensus objects,
			UnaryOperator<String> expectedSha512) throws IOException {
		Set<ModpackContentItem> missing = new LinkedHashSet<>();
		for (String hash : objects.unresolved()) {
			ModpackContentItem item = objects.items().get(hash);
			if (item == null) continue;
			ClientObjectStore.Acquisition local = ClientObjectStore.acquireVerified(
					storage.objectFile(hash), hash, expectedSha512.apply(hash), item.size,
					objects.sources().getOrDefault(hash, List.of()), storage.identity().files,
					storage.identity().sha512, item.file, ClientObjectStore.CorruptObjectPolicy.EVICT_AND_REPORT);
			if (local.outcome() == ClientObjectStore.Acquisition.Outcome.EVICTION_FAILED) {
				LOGGER.error("Failed to evict corrupt store object {}", hash, local.evictionFailure());
			}
			if (local.missing()) missing.add(item);
		}
		return missing;
	}

	/**
	 * Pins every target object for the whole session. The additive lease outlives a collection's receipt rewrite, so this
	 * instance's own prune cannot unpin a download in flight.
	 */
	private synchronized void reserve(Set<String> hashes) throws IOException {
		if (hashes.isEmpty()) return;
		if (lease == null) lease = ClientObjectStore.acquireLease(storage, hashes);
		else lease.add(hashes);
	}

	private void download(
			Set<ModpackContentItem> files,
			UnaryOperator<String> expectedSha512,
			FetchManager platforms,
			AcquisitionView view,
			AtomicBoolean stopped) throws IOException, InterruptedException {
		long start = System.currentTimeMillis();
		long totalBytes = remainingBytes(files);
		LOGGER.info(
				"Downloading {} files ({}); the platforms list {}", files.size(), ByteFormat.formatSize(totalBytes),
				platforms.resolvedFiles());
		DownloadManager run = new DownloadManager(
				totalBytes, storage.dataLocation(), storage.stagingDirectory(), platforms, storage.identity().files);
		try {
			if (!claimSlot(run, stopped)) {
				// A stopped background run leaves the lookup alone, because the approved update reads the same one.
				if (isOver()) platforms.cancel();
				throw downloadStopped();
			}
			show(view);
			run.attachTransport(connection.transport());
			Map<ModpackContentItem, DownloadManager.FailureCategory> failed = runToEnd(
					run, files, expectedSha512, platforms, view);
			LOGGER.info("Finished downloading files in {}ms", System.currentTimeMillis() - start);
			if (run.isCancelled()) throw downloadStopped();
			if (run.firstCollision() != null) throw withOwners(run.firstCollision());
			if (!failed.isEmpty()) downloadInBrowser(failed, platforms, view);
		} catch (Exception | Error e) {
			if (!run.isCancelled()) run.cancelAllAndShutdown();
			throw e;
		} finally {
			run.finish();
			// The next run writes the same slices, so the slot is not free while a worker of this one still can.
			run.awaitWorkers();
		}
	}

	private Sha1CollisionException withOwners(Sha1CollisionException collision) {
		List<String> owners = SharedObjectOwnership.ownersHolding(storage.dataLocation(), collision.sha1());
		String ownerText = owners.isEmpty() ? "" : " (also held by: " + String.join(", ", owners) + ")";
		return new Sha1CollisionException(
				collision.getMessage() + ownerText, collision.sha1(), collision.expectedSha512(),
				collision.actualSha512(), collision.fileName(), collision.storedObject());
	}

	private Map<ModpackContentItem, DownloadManager.FailureCategory> runToEnd(
			DownloadManager run,
			Set<ModpackContentItem> files,
			UnaryOperator<String> expectedSha512,
			FetchManager platforms,
			AcquisitionView view) throws InterruptedException {
		Map<ModpackContentItem, DownloadManager.FailureCategory> failed = new ConcurrentHashMap<>();
		Map<String, Path> deltaBases = deltaBases(files);
		AtomicInteger completed = new AtomicInteger();
		view.progress(0, files.size());
		for (var item : files) {
			run.enqueueOnly(
					item.file, item.sha1, expectedSha512.apply(item.sha1), item.murmur,
					ModpackContentType.platformProjectKind(item.file), platforms.sourcesFor(item.sha1), item.size,
					deltaBases.get(item.sha1), () -> view.progress(completed.incrementAndGet(), files.size()),
					category -> failed.put(item, category));
		}
		run.startQueued();
		run.joinAll();
		return failed;
	}

	/** Gets files no program may fetch through the player's browser, or fails with what the download could not do. */
	private void downloadInBrowser(
			Map<ModpackContentItem, DownloadManager.FailureCategory> failed,
			FetchManager platforms,
			AcquisitionView view) throws IOException, InterruptedException {
		if (failed.values().stream().anyMatch(category -> category != DownloadManager.FailureCategory.REMOTE_SOURCE)) {
			LOGGER.error("Object acquisition failed locally; regeneration is not allowed: {}", failed);
			throw notAcquired();
		}
		List<ManualDownloadView.Item> items = browserItems(failed.keySet(), platforms);
		if (items.isEmpty()) {
			LOGGER.error(
					"Remote object acquisition failed for {}; the advertised generation remains unchanged",
					failed.keySet());
			throw notAcquired();
		}
		if (!view.canAskForFiles()) throw new ManualDownloadRequiredException(items.size());
		ManualDownloadSession session = new ManualDownloadSession(items, storage, storage.identity().files);
		synchronized (this) {
			if (isOver()) throw downloadStopped();
			manualDownload = session;
		}
		LOGGER.info("Waiting for manual browser download of {} CurseForge opt-out file(s)", items.size());
		view.manualDownload(session, this::cancel);
		if (!session.awaitCompletion()) throw downloadStopped();
		view.manualDownloadDone(this::cancel);
	}

	/** The failed files as browser downloads, or nothing when any of them has no page to download it from. */
	private static List<ManualDownloadView.Item> browserItems(Set<ModpackContentItem> failed, FetchManager platforms) {
		List<ManualDownloadView.Item> items = new ArrayList<>();
		for (ModpackContentItem item : failed) {
			String url = platforms.manualDownloadUrlFor(item.sha1);
			if (url == null) return List.of();
			String cfName = platforms.curseForgeFileNameFor(item.sha1);
			String fileName = cfName != null ? cfName : item.file.substring(item.file.lastIndexOf('/') + 1);
			items.add(new ManualDownloadView.Item(item.file, fileName, item.sha1, item.size, url));
		}
		return items;
	}

	private static IOException notAcquired() {
		return new IOException("One or more selected modpack objects could not be acquired");
	}

	/** The player or a closing session stopped the download: nothing failed, so no failure screen may follow. */
	private static InterruptedException downloadStopped() {
		return new InterruptedException("Modpack download was stopped");
	}

	/** The installed object each missing archive most likely updates: the active pack's files still in the store. */
	private Map<String, Path> deltaBases(Set<ModpackContentItem> files) {
		Map<String, String> targets = new HashMap<>();
		for (var item : files) {
			if (ZipDelta.eligible(item.file, item.size)) targets.put(item.file, item.sha1);
		}
		if (targets.isEmpty()) return Map.of();
		Map<String, String> installed = new HashMap<>();
		try {
			Optional<PackDocument> active = new ClientGenerationStore(storage).activeDocument();
			if (active.isEmpty()) return Map.of();
			for (GroupManifest.Group group : active.get().manifest().groups().values()) {
				group.files().forEach((path, file) -> installed.put(path, file.sha1()));
			}
		} catch (IOException e) {
			LOGGER.warn("Could not read the installed pack, so every archive downloads whole", e);
			return Map.of();
		}
		Set<String> hashes = new HashSet<>(targets.values());
		hashes.addAll(installed.values());
		Map<String, Path> bases = new HashMap<>();
		DeltaBases.choose(targets, installed, sources.projectsOf(hashes)).forEach((target, base) -> {
			Path object = storage.objectFile(base);
			if (Files.isRegularFile(object)) bases.put(target, object);
		});
		return bases;
	}

	private boolean isOver() {
		return cancelled.get() || closed;
	}

	/** Under the lock {@link #stopDownload} takes, so a cancel either refuses the run here or finds it in the slot. */
	private synchronized boolean claimSlot(DownloadManager run, AtomicBoolean stopped) {
		if (isOver() || stopped.get()) return false;
		download = run;
		return true;
	}

	/** Shows the running download, and says whether one was running. */
	private boolean show(AcquisitionView view) {
		DownloadManager run = download;
		if (run == null || !run.isRunning() || cancelled.get()) return false;
		view.downloading(run, this::cancel);
		return true;
	}

	/**
	 * Downloads an installed pack's missing objects while its update preview is open. The player sees nothing until they
	 * approve the update and {@link #finishBackground} shows them the running download.
	 */
	void startBackground(SelectedModpackTarget target) {
		if (isOver()) return;
		stopBackground();
		AtomicBoolean stopped = new AtomicBoolean();
		Thread worker = new Thread(() -> {
			try {
				acquire(
						ClientGenerationDiff.plan(storage, target).objects(), target.document()::expectedSha512,
						AcquisitionView.SILENT, stopped);
			} catch (Exception e) {
				LOGGER.debug("Background update download stopped; the approved update downloads what is left", e);
			}
		}, "AutoModpack-Prefetch");
		worker.setDaemon(true);
		background = new Background(worker, stopped);
		worker.start();
	}

	/** Stops the background download without waiting, so the player's Cancel never blocks the game. */
	void stopBackground() {
		Background running = background;
		background = null;
		if (running != null) stop(running);
	}

	/**
	 * Hands the background download to the player who now waits for it, and returns once it ended: one that has not begun
	 * downloading is stopped instead. The two runs never share the download slot.
	 */
	void finishBackground(AcquisitionView view) {
		Background running = background;
		background = null;
		if (running == null) return;
		if (!show(view)) stop(running);
		boolean interrupted = false;
		while (running.worker().isAlive()) {
			try {
				running.worker().join();
			} catch (InterruptedException e) {
				interrupted = true;
			}
		}
		if (interrupted) Thread.currentThread().interrupt();
	}

	/**
	 * Never interrupts the thread: one interrupted while it loads a class closes the mod's jar for the whole game on
	 * Forge 1.18.2 to 1.20.1.
	 */
	private void stop(Background running) {
		running.stopped().set(true);
		stopDownload();
	}

	private synchronized void stopDownload() {
		if (download != null && download.isRunning()) download.cancelAllAndShutdown();
	}

	private void stopEverything() {
		stopBackground();
		sources.cancel();
		stopDownload();
		synchronized (this) {
			if (manualDownload != null) manualDownload.cancel();
		}
	}

	/** Drops the slices of files {@code target} does not have; an acquired object already deleted its own. */
	void dropUnneededSlices(SelectedModpackTarget target) {
		try {
			Set<String> needed = new HashSet<>();
			if (target != null && target.flatTarget().list != null) {
				for (var item : target.flatTarget().list) {
					if (item.sha1 != null && !item.sha1.isBlank()) needed.add(HashUtils.normalizeSha1(item.sha1));
				}
			}
			PartialResume.keepOnly(storage.stagingDirectory(), needed);
		} catch (IOException e) {
			LOGGER.warn("Could not drop unneeded download slices after the update", e);
		}
	}

	@Override
	public void close() {
		// Before the stops, so a download or a browser wait that starts meanwhile is refused instead of missed.
		closed = true;
		stopEverything();
		synchronized (this) {
			SharedObjectOwnership.Lease held = lease;
			lease = null;
			if (held == null) return;
			try {
				held.close();
			} catch (IOException e) {
				LOGGER.warn(
						"Could not release in-flight CAS ownership; its objects stay pinned until the process exits or the next receipt refresh",
						e);
			}
		}
	}
}
