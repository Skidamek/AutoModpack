package pl.skidam.automodpack_core.utils.cache;

import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import pl.skidam.automodpack_core.utils.WindowsNatives;

/** Optional full Windows NTFS stat - timestamps, size, attributes, volume serial, file index, and reparse tag - from one native call. Any load or read failure returns null. */
final class WindowsFileStat {
	// raw[6] carries the Windows file attributes; raw[7] the reparse tag, zero without a reparse point.
	private static final int FILE_ATTRIBUTE_DEVICE = 0x40;
	private static final int FILE_ATTRIBUTE_DIRECTORY = 0x10;
	private static final int FILE_ATTRIBUTE_REPARSE_POINT = 0x400;
	private static final long IO_REPARSE_TAG_SYMLINK = 0xA000000CL;
	private static final long IO_REPARSE_TAG_DEDUP = 0x80000013L;
	private static final long IO_REPARSE_TAG_WOF = 0x80000017L;
	private static final long IO_REPARSE_TAG_CLOUD = 0x9000001AL;
	private static final long IO_REPARSE_TAG_CLOUD_MASK = 0x0000F000L;

	record Snapshot(long changeTimeNanos, String fileKey) {}

	record DirectoryEntry(Path path, boolean directory, FileCache.StatSnapshot snapshot) {}

	private WindowsFileStat() {}

	/** ChangeTime and file identity, the complement to attributes Java already read. */
	static Snapshot read(Path path) {
		long[] raw = stat(path);
		if (raw == null) return null;
		long changeTimeNanos = fileTimeToNanos(raw[0]);
		if (changeTimeNanos == Long.MIN_VALUE) return null;
		return new Snapshot(changeTimeNanos, raw[4] + ":" + raw[5]);
	}

	/**
	 * The whole {@link FileCache.StatSnapshot} from the one native stat, or null when the native is unavailable or the file cannot be answered. The classification mirrors
	 * OpenJDK's {@code WindowsFileAttributes}: a reparse point is a symlink only when its tag says so, and dedup, WOF-compressed and cloud-placeholder files stay regular files. A junction
	 * (mount point) is a redirect that Java does not report as a symbolic link, so it is flagged separately; any other non-benign reparse point is treated the same way,
	 * because following an unknown redirect is the unsafe default.
	 */
	static FileCache.StatSnapshot statSnapshot(Path path) {
		long[] raw = stat(path);
		if (raw == null) return null;
		long changeTimeNanos = fileTimeToNanos(raw[0]);
		FileTime lastModified = fileTime(raw[1]);
		FileTime creation = fileTime(raw[2]);
		if (changeTimeNanos == Long.MIN_VALUE || lastModified == null || creation == null) return null;
		boolean directory = (raw[6] & FILE_ATTRIBUTE_DIRECTORY) != 0;
		boolean reparse = (raw[6] & FILE_ATTRIBUTE_REPARSE_POINT) != 0;
		boolean symbolicLink = reparse && raw[7] == IO_REPARSE_TAG_SYMLINK;
		boolean benignReparse = isBenignReparseTag(raw[7]);
		boolean junction = reparse && !symbolicLink && !benignReparse;
		boolean regularFile = !symbolicLink && !directory && (raw[6] & FILE_ATTRIBUTE_DEVICE) == 0 && (!reparse || benignReparse);
		return new FileCache.StatSnapshot(lastModified, creation, changeTimeNanos, raw[3], raw[4] + ":" + raw[5], regularFile, symbolicLink, junction);
	}

	/**
	 * Reparse tags that carry compression or placeholder metadata without redirecting the path: dedup, Windows Overlay
	 * Filter (WOF, what {@code compact.exe} writes) and the cloud-family tags (OneDrive placeholders, identified by
	 * their masked high bits). Any other tag is treated as a redirect because following an unknown one is unsafe.
	 */
	static boolean isBenignReparseTag(long tag) {
		return tag == IO_REPARSE_TAG_DEDUP || tag == IO_REPARSE_TAG_WOF || (tag & ~IO_REPARSE_TAG_CLOUD_MASK) == IO_REPARSE_TAG_CLOUD;
	}

	private static long[] stat(Path path) {
		if (!WindowsNatives.ensureLoaded() || path == null) return null;
		try {
			long[] raw = RAW.get();
			if (!read0(path.toAbsolutePath().normalize().toString(), raw)) return null;
			return raw;
		} catch (Throwable t) {
			return null;
		}
	}

	/**
	 * Bulk NTFS directory listing via {@code FileIdBothDirectoryInfo}: one directory handle open, zero per-file
	 * {@code CreateFileW} opens, returning full {@link FileCache.StatSnapshot} (including {@code fileKey} and
	 * {@code changeTime}) for every non-reparse entry. Returns {@code null} when the native is unavailable or the
	 * volume does not support bulk file-ID queries so callers fall back to {@code Files.walkFileTree}.
	 */
	static List<DirectoryEntry> listDirectory(Path directory) {
		if (!WindowsNatives.ensureLoaded() || directory == null) return null;
		Object[] pair;
		try {
			pair = listDirectory0(directory.toAbsolutePath().normalize().toString());
		} catch (Throwable t) {
			return null;
		}
		if (pair == null || pair.length != 2 || !(pair[0] instanceof String[] names) || !(pair[1] instanceof long[] stats)) return null;
		if (stats.length < names.length * 7) return null;
		List<DirectoryEntry> entries = new ArrayList<>(names.length);
		for (int i = 0; i < names.length; i++) {
			String name = names[i];
			if (name == null || name.isEmpty()) continue;
			Path child = directory.resolve(name);
			int base = i * 7;
			long attrs = stats[base + 6];
			boolean reparse = (attrs & FILE_ATTRIBUTE_REPARSE_POINT) != 0;
			if (reparse) {
				// Reparse points are rare; query the exact tag via single-file stat and never descend into them.
				FileCache.StatSnapshot snapshot = statSnapshot(child);
				if (snapshot != null) entries.add(new DirectoryEntry(child, false, snapshot));
				continue;
			}
			boolean directoryEntry = (attrs & FILE_ATTRIBUTE_DIRECTORY) != 0;
			if (directoryEntry) {
				entries.add(new DirectoryEntry(child, true, null));
				continue;
			}
			long changeTimeNanos = fileTimeToNanos(stats[base]);
			FileTime lastModified = fileTime(stats[base + 1]);
			FileTime creation = fileTime(stats[base + 2]);
			if (changeTimeNanos == Long.MIN_VALUE || lastModified == null || creation == null) {
				FileCache.StatSnapshot snapshot = statSnapshot(child);
				if (snapshot != null) entries.add(new DirectoryEntry(child, false, snapshot));
				continue;
			}
			boolean regularFile = (attrs & FILE_ATTRIBUTE_DEVICE) == 0;
			String fileKey = stats[base + 4] + ":" + stats[base + 5];
			entries.add(new DirectoryEntry(child, false,
					new FileCache.StatSnapshot(lastModified, creation, changeTimeNanos, stats[base + 3], fileKey, regularFile, false, false)));
		}
		return entries;
	}

	private static native boolean read0(String path, long[] out);

	private static native Object[] listDirectory0(String path);

	private static final ThreadLocal<long[]> RAW = ThreadLocal.withInitial(() -> new long[8]);

	private static FileTime fileTime(long time100ns) {
		long nanos = fileTimeToNanos(time100ns);
		return nanos == Long.MIN_VALUE ? null : FileTime.from(nanos, TimeUnit.NANOSECONDS);
	}

	private static long fileTimeToNanos(long time100ns) {
		try {
			return Math.multiplyExact(Math.addExact(time100ns, WINDOWS_EPOCH_IN_100NS), 100L);
		} catch (ArithmeticException e) {
			return Long.MIN_VALUE;
		}
	}

	static String loadError() {
		return WindowsNatives.loadError();
	}

	private static final long WINDOWS_EPOCH_IN_100NS = -116444736000000000L;
}
