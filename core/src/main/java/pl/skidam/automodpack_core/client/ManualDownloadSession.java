package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.net.UriOpener;
import pl.skidam.automodpack_core.screen.ManualDownloadView;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Watches the player's Downloads folder, and files they drop on the game, for CurseForge opt-out files the server does
 * not host; verifies each candidate by size then SHA-1, and ingests verified files straight into the client CAS.
 */
public final class ManualDownloadSession implements ManualDownloadView {
	private static final Logger LOGGER = LogManager.getLogger(ManualDownloadSession.class);
	private static final long POLL_INTERVAL_MILLIS = 1000L;

	private final List<Item> items;
	private final ClientStorage storage;
	private final FileCache fileCache;
	private final Path watchDirectory;
	private final Function<String, CompletableFuture<Boolean>> urlOpener;
	private final Consumer<Path> folderOpener;
	private final Set<String> resolved = ConcurrentHashMap.newKeySet();
	private final AtomicBoolean cancelled = new AtomicBoolean();
	private final CountDownLatch cancelSignal = new CountDownLatch(1);
	private final Object scanLock = new Object();
	private final Queue<Path> offered = new ConcurrentLinkedQueue<>();
	/** Where dropped files came from: a browser that saves elsewhere puts the rest there too. */
	private final Set<Path> dropDirectories = ConcurrentHashMap.newKeySet();
	private volatile boolean watchReadable = true;
	/** Counts the player's requests to open links, so an opener that ends late never speaks for a newer one. */
	private final AtomicInteger openRequests = new AtomicInteger();
	private volatile int failedRequest;

	public ManualDownloadSession(List<Item> items, ClientStorage storage, FileCache fileCache) {
		this(items, storage, fileCache, DownloadsFolder.resolve(), UriOpener::openUri,
				path -> UriOpener.openUri(path.toUri()));
	}

	ManualDownloadSession(List<Item> items, ClientStorage storage, FileCache fileCache, Path watchDirectory,
			Function<String, CompletableFuture<Boolean>> urlOpener, Consumer<Path> folderOpener) {
		this.items = List.copyOf(Objects.requireNonNull(items, "items"));
		this.storage = Objects.requireNonNull(storage, "storage");
		this.fileCache = Objects.requireNonNull(fileCache, "fileCache");
		this.watchDirectory = Objects.requireNonNull(watchDirectory, "watchDirectory").toAbsolutePath().normalize();
		this.urlOpener = Objects.requireNonNull(urlOpener, "urlOpener");
		this.folderOpener = Objects.requireNonNull(folderOpener, "folderOpener");
	}

	@Override
	public List<Item> items() {
		return items;
	}

	@Override
	public boolean isResolved(String sha1) {
		return sha1 != null && resolved.contains(HashUtils.normalizeSha1(sha1));
	}

	@Override
	public int resolvedCount() {
		return resolved.size();
	}

	@Override
	public int totalCount() {
		return items.size();
	}

	@Override
	public Path watchDirectory() {
		return watchDirectory;
	}

	@Override
	public boolean watchReadable() {
		return watchReadable;
	}

	@Override
	public void offer(Collection<Path> files) {
		for (Path file : files) {
			Path directory = Files.isDirectory(file) ? file : file.toAbsolutePath().getParent();
			if (directory != null) dropDirectories.add(directory);
			offered.add(file);
		}
	}

	@Override
	public void openItemUrl(Item item) {
		if (item == null || cancelled.get()) return;
		openLink(item, openRequests.incrementAndGet());
	}

	@Override
	public void openAllUrls() {
		if (cancelled.get()) return;
		int request = openRequests.incrementAndGet();
		for (Item item : items) {
			if (!isResolved(item.sha1())) openLink(item, request);
		}
	}

	private void openLink(Item item, int request) {
		urlOpener.apply(item.downloadUrl()).thenAccept(opened -> { if (!opened) failedRequest = request; });
	}

	@Override
	public boolean linksFailed() {
		int request = openRequests.get();
		return request > 0 && failedRequest == request;
	}

	@Override
	public void openWatchDirectory() {
		if (cancelled.get()) return;
		try {
			Files.createDirectories(watchDirectory);
		} catch (IOException e) {
			LOGGER.warn("Could not create watch directory {}", watchDirectory, e);
		}
		folderOpener.accept(watchDirectory);
	}

	/** Ends the wait for files still missing; a session that already has them all stays complete. */
	void cancel() {
		if (resolved.size() >= items.size()) return;
		if (cancelled.compareAndSet(false, true)) cancelSignal.countDown();
	}

	@Override
	public boolean isCancelled() {
		return cancelled.get();
	}

	/** Polls the watch directory until every item is verified in CAS or the session is cancelled/interrupted. */
	public boolean awaitCompletion() throws InterruptedException {
		scanNow();
		while (!cancelled.get() && resolved.size() < items.size()) {
			if (cancelSignal.await(POLL_INTERVAL_MILLIS, TimeUnit.MILLISECONDS)) break;
			scanNow();
		}
		return !cancelled.get() && resolved.size() >= items.size();
	}

	void scanNow() {
		synchronized (scanLock) {
			if (cancelled.get() || resolved.size() >= items.size()) return;
			Map<Long, List<Item>> pending = new HashMap<>();
			for (Item item : items) {
				String hash = HashUtils.normalizeSha1(item.sha1());
				if (resolved.contains(hash)) continue;
				if (tryAdopt(item, hash, List.of())) resolved.add(hash);
				else pending.computeIfAbsent(item.size(), ignored -> new ArrayList<>()).add(item);
			}
			for (Path file; (file = offered.poll()) != null;) adoptMatching(file, pending);
			for (Path file : watchedFiles()) adoptMatching(file, pending);
			for (Path directory : dropDirectories) {
				try {
					for (Path file : filesIn(directory)) adoptMatching(file, pending);
				} catch (IOException | UncheckedIOException e) {
					LOGGER.debug("Could not read the folder of a dropped file {}", directory, e);
				}
			}
		}
	}

	private List<Path> watchedFiles() {
		if (!Files.isDirectory(watchDirectory)) {
			// The browser creates a missing folder with its first download.
			watchReadable = true;
			return List.of();
		}
		try {
			List<Path> files = filesIn(watchDirectory);
			watchReadable = true;
			return files;
		} catch (IOException | UncheckedIOException e) {
			if (watchReadable) LOGGER.warn("Could not read the watched folder {}", watchDirectory, e);
			watchReadable = false;
			return List.of();
		}
	}

	private static List<Path> filesIn(Path directory) throws IOException {
		try (Stream<Path> entries = Files.list(directory)) {
			return entries.toList();
		}
	}

	private void adoptMatching(Path candidate, Map<Long, List<Item>> pending) {
		if (cancelled.get() || !Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) return;
		if (isPartialBrowserFile(candidate.getFileName().toString().toLowerCase(Locale.ROOT))) return;
		long size;
		try {
			size = Files.size(candidate);
		} catch (IOException unreadable) {
			return;
		}
		for (Item item : pending.getOrDefault(size, List.of())) {
			String hash = HashUtils.normalizeSha1(item.sha1());
			if (resolved.contains(hash) || !tryAdopt(item, hash, List.of(candidate))) continue;
			resolved.add(hash);
			LOGGER.info("Verified manual download {} from {}", item.fileName(), candidate);
			return;
		}
	}

	private boolean tryAdopt(Item item, String hash, List<Path> candidates) {
		try {
			ClientObjectStore.Acquisition acquisition = ClientObjectStore.acquireVerified(
					storage.objectFile(hash), hash, item.size(), candidates, fileCache,
					ClientObjectStore.CorruptObjectPolicy.KEEP);
			return !acquisition.missing();
		} catch (IOException e) {
			LOGGER.debug("Could not verify manual download candidate for {}", item.fileName(), e);
			return false;
		}
	}

	private static boolean isPartialBrowserFile(String lowerName) {
		return lowerName.endsWith(".crdownload") || lowerName.endsWith(".part") || lowerName.endsWith(".tmp")
				|| lowerName.endsWith(".download");
	}
}
