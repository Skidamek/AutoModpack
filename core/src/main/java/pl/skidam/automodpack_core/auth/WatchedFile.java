package pl.skidam.automodpack_core.auth;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.utils.Threads;

/**
 * One small secrets file kept in memory. {@link #value()} is a snapshot a request reads without any IO; a daemon tick
 * republishes it when the file's stamp changes. A file that cannot be read or parsed publishes the empty value, so a
 * failure revokes instead of keeping an old secret alive.
 *
 * <p>The monitor guards every change. A subclass takes its file lock inside the monitor, never the other way round.
 */
abstract class WatchedFile<T> {
	private static final Logger LOGGER = LogManager.getLogger(WatchedFile.class);
	// Receipt: one stat per second over a tiny secrets file; rotation and creation land well inside a login while the IO is negligible.
	private static final long REFRESH_INTERVAL_MILLIS = TimeUnit.SECONDS.toMillis(1);

	/** The identity of the file as last read, so an unchanged file is never read again. */
	private record Stamp(FileTime lastModified, long size, Object fileKey) {
		static final Stamp ABSENT = new Stamp(null, -1L, null);
	}

	private final Path file;
	private final String description;
	private final String threadNameFormat;
	private final T empty;
	private volatile T value;
	private Stamp stamp = Stamp.ABSENT;
	private boolean ioFailing;
	private ScheduledExecutorService refresher;

	protected WatchedFile(Path file, String description, String threadNameFormat, T empty) {
		this.file = file;
		this.description = description;
		this.threadNameFormat = threadNameFormat;
		this.empty = empty;
		this.value = empty;
	}

	/** The present file's content; an IOException is retried every tick, any other failure once the file changes. */
	protected abstract T read() throws IOException;

	final T value() {
		return value;
	}

	/** Reads the file now and lets every failure reach the caller. */
	final synchronized void load() throws IOException {
		adopt(stat());
	}

	/** One refresh pass: stat first, and only read the file when its stamp actually changed. Deletions revoke; creations appear. */
	synchronized void refresh() {
		Stamp current = Stamp.ABSENT;
		try {
			current = stat();
			if (current.equals(stamp)) ioFailing = false;
			else adopt(current);
		} catch (IOException e) {
			// The stamp goes stale so the next tick retries an unreadable file instead of latching on its failed read.
			set(empty, Stamp.ABSENT);
			if (ioFailing) return;
			ioFailing = true;
			LOGGER.error("Failed to read {}; every secret in it stays rejected until it is readable", description, e);
		} catch (RuntimeException e) {
			// A bad rotation must revoke, not keep the previous secret alive; the next file change retries the read.
			set(empty, current);
			ioFailing = false;
			LOGGER.error(
					"Failed to refresh {}; every secret in it stays rejected until the file is fixed", description, e);
		}
	}

	/** Publishes what the caller just wrote to the file. */
	protected final synchronized void publish(T written) {
		try {
			set(written, stat());
		} catch (IOException e) {
			set(written, Stamp.ABSENT);
		}
		ioFailing = false;
	}

	/** Publishes a value the file does not hold. */
	final synchronized void override(T replacement) {
		set(replacement, Stamp.ABSENT);
		ioFailing = false;
	}

	/** Starts the one daemon that keeps the snapshot current; hosting starts it before any listener answers. */
	final synchronized void startRefresher() {
		if (refresher != null) return;
		refresher = Executors.newSingleThreadScheduledExecutor(Threads.daemon(threadNameFormat));
		refresher.scheduleWithFixedDelay(
				this::tick, REFRESH_INTERVAL_MILLIS, REFRESH_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
	}

	/** Stops the daemon; a tick already waiting for the monitor publishes nothing. */
	final synchronized void stopRefresher() {
		if (refresher != null) refresher.shutdownNow();
		refresher = null;
	}

	private synchronized void tick() {
		if (refresher == null) return; // stopped while this tick waited for the monitor
		try {
			refresh();
		} catch (Throwable thrown) {
			LOGGER.error("Refreshing {} threw; the loop keeps running", description, thrown);
		}
	}

	/** The stamp is the one taken before the read, so a write that races the read is picked up by the next tick. */
	private void adopt(Stamp current) throws IOException {
		set(current.equals(Stamp.ABSENT) ? empty : read(), current);
		ioFailing = false;
	}

	private void set(T next, Stamp nextStamp) {
		value = next;
		stamp = nextStamp;
	}

	/** Neither store reads through a symbolic link, so the link itself is what gets watched. */
	private Stamp stat() throws IOException {
		try {
			BasicFileAttributes attributes = Files
					.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
			return new Stamp(attributes.lastModifiedTime(), attributes.size(), attributes.fileKey());
		} catch (NoSuchFileException e) {
			return Stamp.ABSENT;
		}
	}
}
