package pl.skidam.automodpack_core.fs;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.PlatformUtils;

/**
 * A shared, path-keyed file hash cache backed by a single binary index file ({@code file-cache.bin}). Mutable worktree
 * reuse follows Git: {@code ce_match_stat} (size, mtime, ctime, inode) plus {@code is_racy_timestamp}. Rows the player
 * may edit in place add ctime to that racy rule, because a coarse Windows clock can restore the mtime on a same-size
 * rewrite. Named immutable objects use only size, mtime and inode, because {@code link()} and {@code chmod()} bump ctime
 * on every publication and a ctime-only disturb would force multi-gigabyte rehashes. Both are racy-guarded against a
 * record's {@code validatedAtNanos}, a stamp from the filesystem's own clock.
 */
public class FileCache extends BinaryRecordCache<FileCache.CachedFile> {
	private static final Logger LOGGER = LogManager.getLogger(FileCache.class);
	private static final int FORMAT_VERSION = 3;

	private static final long UNAVAILABLE_CHANGE_TIME_NANOS = Long.MIN_VALUE;
	/**
	 * The exact fields {@link #fusedSnapshot(Map)} consumes; the bare {@code unix:*} view also resolves owner and group
	 * names through NSS, which on a slow user database costs hundreds of microseconds per stat.
	 */
	private static final String FUSED_ATTRIBUTES = "unix:size,lastModifiedTime,creationTime,ctime,fileKey,isRegularFile,isSymbolicLink";
	/** The same fused read plus the permissions that answer the read-only policy, for callers that need both from one stat. */
	private static final String FUSED_ATTRIBUTES_WITH_PERMISSIONS = FUSED_ATTRIBUTES + ",permissions";
	static final String CLOCK_FILE = ".clock";
	private volatile long clockStamp = Long.MIN_VALUE;

	private static final AtomicLong COMPUTED_HASHES = new AtomicLong();

	public static long computedHashCount() {
		return COMPUTED_HASHES.get();
	}

	public static void resetComputedHashCount() {
		COMPUTED_HASHES.set(0);
	}

	public static final class CachedFile {
		private String path;
		private String contentHash;
		private String murmur;
		private long nonWhitespaceLength;
		private long lastModifiedNanos;
		private long creationTimeNanos;
		private long changeTimeNanos;
		private long size;
		private String fileKey;
		private long validatedAtNanos;

		public CachedFile() {}

		public CachedFile(String path, String contentHash, long lastModifiedNanos, long creationTimeNanos,
				long changeTimeNanos, long size, String fileKey, long validatedAtNanos, String murmur) {
			this(path, contentHash, lastModifiedNanos, creationTimeNanos, changeTimeNanos, size, fileKey,
					validatedAtNanos, murmur, -1L);
		}

		public CachedFile(String path, String contentHash, long lastModifiedNanos, long creationTimeNanos,
				long changeTimeNanos, long size, String fileKey, long validatedAtNanos, String murmur,
				long nonWhitespaceLength) {
			this.path = path;
			this.contentHash = contentHash;
			this.murmur = murmur;
			this.nonWhitespaceLength = nonWhitespaceLength;
			this.lastModifiedNanos = lastModifiedNanos;
			this.creationTimeNanos = creationTimeNanos;
			this.changeTimeNanos = changeTimeNanos;
			this.size = size;
			this.fileKey = fileKey;
			this.validatedAtNanos = validatedAtNanos;
		}

		public String path() {
			return path;
		}

		public String contentHash() {
			return contentHash;
		}

		public String murmur() {
			return murmur;
		}

		/** CurseForge non-whitespace byte count computed beside the hash, or -1 when unknown. */
		public long nonWhitespaceLength() {
			return nonWhitespaceLength;
		}

		public long lastModifiedNanos() {
			return lastModifiedNanos;
		}

		public long creationTimeNanos() {
			return creationTimeNanos;
		}

		public long changeTimeNanos() {
			return changeTimeNanos;
		}

		public long size() {
			return size;
		}

		public String fileKey() {
			return fileKey;
		}

		public long validatedAtNanos() {
			return validatedAtNanos;
		}
	}

	public record FileFingerprint(
			long lastModifiedNanos,
			long creationTimeNanos,
			long changeTimeNanos,
			long size,
			String fileKey) {}

	/**
	 * One stat for an identity question: every {@link FileFingerprint} field plus the regular-file, symlink and junction
	 * flags callers reject on. The junction flag exists because Java reports {@code isSymbolicLink} as false for a
	 * junction while opening the path follows its target.
	 */
	public record StatSnapshot(
			FileTime lastModifiedTime,
			FileTime creationTime,
			long changeTimeNanos,
			long size,
			String fileKey,
			boolean regularFile,
			boolean symbolicLink,
			boolean junction) {
		public boolean isTrackedRegularFile() {
			return regularFile && !symbolicLink;
		}

		public boolean isRedirectingLink() {
			return symbolicLink || junction;
		}

		public FileFingerprint fingerprint() {
			return new FileFingerprint(
					toNanos(lastModifiedTime), toNanos(creationTime), changeTimeNanos, size, fileKey);
		}
	}

	private record ComputedHash(String hash, FileFingerprint fingerprint, long nonWhitespaceLength) {}

	public FileCache(Path cacheFile) throws IOException {
		super(cacheFile, "file");
		Path parent = this.cacheFile.getParent();
		if (parent != null) Files.createDirectories(parent);
		syncFromDisk();
	}

	/** Git worktree identity. Named CAS objects use {@link #matchesImmutable}. */
	public String getOrComputeHash(Path file) throws IOException {
		return getOrComputeHash(file, statSnapshot(file));
	}

	public String getOrComputeHash(Path file, StatSnapshot snapshot) throws IOException {
		return requireStable(file, resolve(file, snapshot, Policy.WORKTREE));
	}

	/**
	 * Identity of a worktree row the player may edit in place; ctime is racy too, because a coarse Windows clock can
	 * restore mtime on a same-size rewrite. Deliberately not the default: link() and chmod() move ctime on files whose
	 * bytes cannot change.
	 */
	public String getOrComputeHashEditable(Path file) throws IOException {
		return getOrComputeHashEditable(file, statSnapshot(file));
	}

	public String getOrComputeHashEditable(Path file, StatSnapshot snapshot) throws IOException {
		return requireStable(file, resolve(file, snapshot, Policy.EDITABLE));
	}

	/** Full-read identity for explicit fsck. Hot paths use {@link #getOrComputeHash(Path)}. */
	public String hash(Path file) throws IOException {
		Path absPath = file.toAbsolutePath().normalize();
		StatSnapshot snapshot = statSnapshot(absPath);
		if (!snapshot.isTrackedRegularFile()) {
			throw new IOException("Cannot hash a non-regular file without following links: " + absPath);
		}
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			ComputedHash computed = computeStableHash(absPath, snapshot.fingerprint());
			if (computed == null) throw new IOException("Cannot obtain a stable hash for file: " + absPath);
			return computed.hash();
		}
	}

	public String getOrComputeHashImmutable(Path file) throws IOException {
		Path absPath = file.toAbsolutePath().normalize();
		StatSnapshot snapshot = statSnapshot(absPath);
		if (!snapshot.isTrackedRegularFile()) {
			throw new IOException("Cannot hash a non-regular file without following links: " + absPath);
		}
		return requireStable(absPath, resolve(absPath, snapshot, Policy.IMMUTABLE));
	}

	private static String requireStable(Path file, String hash) throws IOException {
		if (hash == null) {
			throw new IOException("Cannot obtain a stable hash for file: " + file.toAbsolutePath().normalize());
		}
		return hash;
	}

	private enum Policy {
		WORKTREE(false, false), EDITABLE(true, false), IMMUTABLE(false, true);

		private final boolean editable;
		private final boolean immutable;

		Policy(boolean editable, boolean immutable) {
			this.editable = editable;
			this.immutable = immutable;
		}

		boolean matches(CachedFile cached, FileFingerprint fingerprint) {
			return immutable ? immutableStatsMatch(cached, fingerprint) : statsMatch(cached, fingerprint);
		}

		boolean racy(CachedFile cached, FileFingerprint fingerprint) {
			return editable ? isRacyWorktree(cached, fingerprint) : isRacyTimestamp(cached, fingerprint);
		}
	}

	private String resolve(Path file, StatSnapshot snapshot, Policy policy) {
		Path absPath = file.toAbsolutePath().normalize();
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			FileFingerprint fingerprint = snapshot.fingerprint();
			CachedFile cached = validRecord(pathKey, fingerprint, policy);
			if (cached != null) return cached.contentHash();
			ComputedHash computed = computeStableHash(absPath, fingerprint);
			if (computed == null) return null;
			return publishComputed(pathKey, computed, policy);
		}
	}

	private CachedFile validRecord(String pathKey, FileFingerprint fingerprint, Policy policy) {
		CachedFile cached = readRecord(pathKey);
		return policy.matches(cached, fingerprint) && !policy.racy(cached, fingerprint) ? cached : null;
	}

	private static CachedFile withMurmur(CachedFile cached, String murmur, long nonWhitespaceLength) {
		return new CachedFile(
				cached.path(), cached.contentHash(), cached.lastModifiedNanos(), cached.creationTimeNanos(),
				cached.changeTimeNanos(), cached.size(), cached.fileKey(), cached.validatedAtNanos(), murmur,
				nonWhitespaceLength);
	}

	private CachedFile record(
			String pathKey,
			String hash,
			FileFingerprint fingerprint,
			long racyReference,
			String murmur,
			long nonWhitespaceLength) {
		return new CachedFile(
				pathKey, hash, fingerprint.lastModifiedNanos(), fingerprint.creationTimeNanos(),
				fingerprint.changeTimeNanos(), fingerprint.size(), fingerprint.fileKey(), validatedAt(racyReference),
				murmur, nonWhitespaceLength);
	}

	/**
	 * Records a stable hash. A re-proof that leaves the hash and the tripwire fields unchanged only refreshes the warm
	 * record's stamp, unless the record was racy against its own stat: that one is persisted again, so bytes proven in
	 * the tick they were written are not fully rehashed after every restart.
	 */
	private String publishComputed(String pathKey, ComputedHash computed, Policy policy) {
		FileFingerprint stableFingerprint = computed.fingerprint();
		CachedFile previous = hotRecord(pathKey);
		boolean sameHash = previous != null && Objects.equals(previous.contentHash(), computed.hash());
		long racyReference = policy.editable ? newestTimestampNanos(stableFingerprint)
				: stableFingerprint.lastModifiedNanos();
		CachedFile record = record(
				pathKey, computed.hash(), stableFingerprint, racyReference, sameHash ? previous.murmur() : null,
				computed.nonWhitespaceLength());
		if (sameHash && policy.matches(previous, stableFingerprint)
				&& (!policy.racy(previous, stableFingerprint) || policy.racy(record, stableFingerprint))) {
			putHotOnly(pathKey, record);
		} else {
			writeRecord(pathKey, record);
		}
		return computed.hash();
	}

	/** The murmur already stored for {@code expectedSha1} at {@code file}, so a publish can reuse a preview's proof without reading staged bytes again. */
	public String cachedMurmur(Path file, String expectedSha1) {
		if (!HashUtils.isSha1(expectedSha1)) return null;
		Path absPath = file.toAbsolutePath().normalize();
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			CachedFile cached = readRecord(pathKey);
			if (cached == null || cached.murmur() == null || cached.contentHash() == null
					|| !expectedSha1.equalsIgnoreCase(cached.contentHash())) {
				return null;
			}
			return cached.murmur();
		}
	}

	/** Single-pass murmur over {@code file} using a non-whitespace length already proved from the same bytes. */
	public String computeMurmur(Path file, long nonWhitespaceLength) throws IOException {
		return HashUtils.getCurseforgeMurmurHash(file, nonWhitespaceLength);
	}

	/** Records a murmur and its non-whitespace length for a file whose record still names {@code expectedSha1}; a record another writer moved to different bytes is left untouched. */
	public void publishMurmur(Path file, String expectedSha1, long nonWhitespaceLength, String murmur)
			throws IOException {
		if (murmur == null) return;
		if (!HashUtils.isSha1(expectedSha1)) throw new IllegalArgumentException("Invalid SHA-1 digest");
		Path absPath = file.toAbsolutePath().normalize();
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			CachedFile cached = readRecord(pathKey);
			if (cached == null || cached.contentHash() == null) {
				throw new IOException("Cannot attach a computed murmur without a stable hash record: " + absPath);
			}
			if (!expectedSha1.equalsIgnoreCase(cached.contentHash())) return;
			if (!statsMatch(cached, statSnapshot(absPath).fingerprint())) {
				throw new IOException("Cannot attach a computed murmur without a stable hash record: " + absPath);
			}
			long length = nonWhitespaceLength >= 0 ? nonWhitespaceLength : cached.nonWhitespaceLength();
			if (cached.murmur() != null && cached.nonWhitespaceLength() == length) return;
			writeRecord(pathKey, withMurmur(cached, murmur, length));
		}
	}

	public String getOrComputeMurmur(Path file) throws IOException {
		Path absPath = file.toAbsolutePath().normalize();
		StatSnapshot snapshot = statSnapshot(absPath);
		resolve(absPath, snapshot, Policy.WORKTREE);
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			FileFingerprint fingerprint = snapshot.fingerprint();
			CachedFile cached = readRecord(pathKey);
			if (!statsMatch(cached, fingerprint)) {
				throw new IOException("Cannot obtain a stable hash record for murmur: " + absPath);
			}
			if (cached.murmur() != null) return cached.murmur();
			String murmur;
			if (cached.nonWhitespaceLength() >= 0) {
				murmur = computeMurmur(absPath, cached.nonWhitespaceLength());
			} else {
				murmur = HashUtils.getCurseforgeMurmurHash(absPath);
			}
			if (murmur == null) throw new IOException("CurseForge murmur calculation returned null: " + absPath);
			writeRecord(pathKey, withMurmur(cached, murmur, cached.nonWhitespaceLength()));
			return murmur;
		}
	}

	/**
	 * Whether {@code file} is still the named immutable bytes; a matching record that is not racy is trusted without
	 * reading content, and a missing or disturbed record forces one stable full read that is published either way.
	 */
	public boolean matchesImmutable(Path file, long expectedSize, String expectedSha1) throws IOException {
		if (!HashUtils.isSha1(expectedSha1)) return false;
		return matchesImmutable(file, expectedSize, expectedSha1, statSnapshot(file));
	}

	public String getEditableHashCachedOnly(Path file, StatSnapshot snapshot) {
		return cachedOnly(file, snapshot, Policy.EDITABLE);
	}

	public String getImmutableHashCachedOnly(Path file, StatSnapshot snapshot) {
		return cachedOnly(file, snapshot, Policy.IMMUTABLE);
	}

	private String cachedOnly(Path file, StatSnapshot snapshot, Policy policy) {
		if (snapshot == null || !snapshot.isTrackedRegularFile()) return null;
		String pathKey = file.toAbsolutePath().normalize().toString();
		synchronized (lock(pathKey)) {
			CachedFile cached = validRecord(pathKey, snapshot.fingerprint(), policy);
			return cached == null ? null : cached.contentHash();
		}
	}

	public boolean matchesImmutableCachedOnly(
			Path file,
			long expectedSize,
			String expectedSha1,
			StatSnapshot snapshot) {
		if (!HashUtils.isSha1(expectedSha1)) return false;
		if (snapshot == null || !snapshot.isTrackedRegularFile() || snapshot.size() != expectedSize) return false;
		String cached = getImmutableHashCachedOnly(file, snapshot);
		return cached != null && expectedSha1.equalsIgnoreCase(cached);
	}

	public void seedImmutable(Path file, StatSnapshot snapshot, String sha1) {
		if (!HashUtils.isSha1(sha1) || snapshot == null || !snapshot.isTrackedRegularFile()) return;
		Path absPath = file.toAbsolutePath().normalize();
		String pathKey = absPath.toString();
		FileFingerprint fp = snapshot.fingerprint();
		synchronized (lock(pathKey)) {
			writeRecord(pathKey, record(pathKey, HashUtils.normalizeSha1(sha1), fp, fp.lastModifiedNanos(), null, -1L));
		}
	}

	@FunctionalInterface
	public interface FileVisitor {
		void visit(Path file, StatSnapshot snapshot) throws IOException;
	}

	public interface TreeVisitor {
		default void directory(Path directory) throws IOException {}

		void regularFile(Path file, StatSnapshot snapshot) throws IOException;

		default void other(Path path, StatSnapshot snapshot) throws IOException {}
	}

	/**
	 * Walks every tracked regular file under {@code root} without following links. On Windows NTFS this uses bulk
	 * {@code FileIdBothDirectoryInfo}; elsewhere it falls back to {@code Files.walkFileTree}.
	 */
	public static void walkRegularFiles(Path root, FileVisitor visitor) throws IOException {
		walkTree(root, visitor::visit);
	}

	/**
	 * Lists tracked regular files directly under {@code directory} (non-recursive). On Windows NTFS this uses one bulk
	 * {@code FileIdBothDirectoryInfo} call instead of opening each file individually.
	 */
	public static void listRegularFiles(Path directory, FileVisitor visitor) throws IOException {
		if (!Files.isDirectory(directory)) return;
		List<WindowsFileStat.DirectoryEntry> nativeEntries = WindowsFileStat.listDirectory(directory);
		if (nativeEntries != null) {
			for (WindowsFileStat.DirectoryEntry entry : nativeEntries) {
				if (!entry.directory() && entry.snapshot() != null && entry.snapshot().isTrackedRegularFile()) {
					visitor.visit(entry.path(), entry.snapshot());
				}
			}
			return;
		}
		try (Stream<Path> entries = Files.list(directory)) {
			for (Path path : entries.toList()) {
				StatSnapshot snapshot;
				try {
					snapshot = statSnapshot(path);
				} catch (IOException ignored) {
					continue;
				}
				if (snapshot.isTrackedRegularFile()) visitor.visit(path, snapshot);
			}
		}
	}

	/** Walks {@code root} delivering subdirectories, tracked regular files (with full {@link StatSnapshot}), and non-regular entries. */
	public static void walkTree(Path root, TreeVisitor visitor) throws IOException {
		if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
		ArrayDeque<Path> directories = new ArrayDeque<>();
		directories.push(root);
		while (!directories.isEmpty()) {
			Path dir = directories.pop();
			List<WindowsFileStat.DirectoryEntry> nativeEntries = WindowsFileStat.listDirectory(dir);
			if (nativeEntries == null) {
				walkTreeFallback(dir, visitor);
				continue;
			}
			for (WindowsFileStat.DirectoryEntry entry : nativeEntries) {
				if (entry.directory()) {
					visitor.directory(entry.path());
					directories.push(entry.path());
				} else if (entry.snapshot() != null && entry.snapshot().isTrackedRegularFile()) {
					visitor.regularFile(entry.path(), entry.snapshot());
				} else {
					visitor.other(entry.path(), entry.snapshot());
				}
			}
		}
	}

	private static void walkTreeFallback(Path root, TreeVisitor visitor) throws IOException {
		Files.walkFileTree(root, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
					throws IOException {
				if (!directory.equals(root)) {
					StatSnapshot snapshot = statSnapshot(directory);
					if (snapshot.isRedirectingLink()) {
						visitor.other(directory, snapshot);
						return FileVisitResult.SKIP_SUBTREE;
					}
					visitor.directory(directory);
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) throws IOException {
				if (!attributes.isRegularFile() || attributes.isSymbolicLink()) {
					visitor.other(path, null);
					return FileVisitResult.CONTINUE;
				}
				StatSnapshot snapshot = statSnapshot(path);
				if (snapshot.isTrackedRegularFile()) visitor.regularFile(path, snapshot);
				else visitor.other(path, snapshot);
				return FileVisitResult.CONTINUE;
			}
		});
	}

	public boolean matchesImmutable(Path file, long expectedSize, String expectedSha1, StatSnapshot snapshot) {
		if (!HashUtils.isSha1(expectedSha1)) return false;
		if (!snapshot.isTrackedRegularFile() || snapshot.size() != expectedSize) return false;
		String sha1 = HashUtils.normalizeSha1(expectedSha1);
		String observed = resolve(file, snapshot, Policy.IMMUTABLE);
		return observed != null && sha1.equalsIgnoreCase(observed);
	}

	@Override
	protected int formatVersion() {
		return FORMAT_VERSION;
	}

	@Override
	protected void writeValue(DataOutputStream out, CachedFile record) throws IOException {
		writeString(out, record.path());
		writeString(out, record.contentHash());
		writeString(out, record.murmur());
		out.writeLong(record.nonWhitespaceLength());
		out.writeLong(record.lastModifiedNanos());
		out.writeLong(record.creationTimeNanos());
		out.writeLong(record.changeTimeNanos());
		out.writeLong(record.size());
		writeString(out, record.fileKey());
		out.writeLong(record.validatedAtNanos());
	}

	@Override
	protected CachedFile readValue(DataInputStream in) throws IOException {
		String path = readString(in);
		String contentHash = readString(in);
		String murmur = readString(in);
		long nonWhitespaceLength = in.readLong();
		long lastModifiedNanos = in.readLong();
		long creationTimeNanos = in.readLong();
		long changeTimeNanos = in.readLong();
		long size = in.readLong();
		String fileKey = readString(in);
		long validatedAtNanos = in.readLong();
		return new CachedFile(
				path, contentHash, lastModifiedNanos, creationTimeNanos, changeTimeNanos, size, fileKey,
				validatedAtNanos, murmur, nonWhitespaceLength);
	}

	@Override
	protected boolean belongsTo(CachedFile record, String key) {
		return key.equals(record.path());
	}

	public static FileFingerprint fingerprint(Path path) throws IOException {
		return statSnapshot(path).fingerprint();
	}

	private static StatSnapshot snapshot(
			Path path,
			BasicFileAttributes attributes,
			WindowsFileStat.Snapshot nativeStat) {
		return new StatSnapshot(
				attributes.lastModifiedTime(), attributes.creationTime(),
				nativeStat != null ? nativeStat.changeTimeNanos() : unixChangeTimeNanos(path), attributes.size(),
				nativeStat != null ? nativeStat.fileKey() : keyString(attributes), attributes.isRegularFile(),
				attributes.isSymbolicLink(), isUntaggedWindowsRedirect(attributes));
	}

	/**
	 * Without the native's reparse tag, a Windows directory that is also a reparse point is treated as a junction: Java
	 * reports a junction as a directory that {@link BasicFileAttributes#isOther()} also flags, and following an unknown
	 * redirect is the unsafe default. This can refuse a benign reparse directory, but only where the native cannot load.
	 */
	private static boolean isUntaggedWindowsRedirect(BasicFileAttributes attributes) {
		return PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS && attributes.isDirectory()
				&& attributes.isOther();
	}

	/** A single-stat {@link StatSnapshot}, never following symbolic links; Windows uses one native read and Unix one fused read. */
	public static StatSnapshot statSnapshot(Path path) throws IOException {
		if (PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS) {
			// The native answers the whole question from one open; the split reads only speak for it when it cannot.
			StatSnapshot nativeStat = WindowsFileStat.statSnapshot(path);
			if (nativeStat != null) return nativeStat;
			return splitSnapshot(path);
		}
		try {
			StatSnapshot fused = fusedSnapshot(Files.readAttributes(path, FUSED_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS));
			if (fused != null) return fused;
		} catch (UnsupportedOperationException | IllegalArgumentException e) {
			// No fused unix view on this filesystem (foreign providers, odd mounts): the split reads answer identically.
		}
		return splitSnapshot(path);
	}

	static StatSnapshot splitSnapshot(Path path) throws IOException {
		return snapshot(
				path, Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS),
				WindowsFileStat.read(path));
	}

	/** A fingerprint and its read-only verdict from one stat. */
	public record SealedSnapshot(StatSnapshot snapshot, boolean sealed) {}

	/**
	 * One stat answering both the cache fingerprint and the per-inode read-only policy, for a caller that would otherwise
	 * pay a second stat. Unix filesystems answer the fused view including permissions and Windows the native stat with
	 * its DOS read-only attribute; everywhere else this returns null.
	 */
	public static SealedSnapshot statSnapshotAndSealed(Path path) {
		if (PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS) {
			return WindowsFileStat.sealedSnapshot(path);
		}
		try {
			Map<String, Object> attributes = Files
					.readAttributes(path, FUSED_ATTRIBUTES_WITH_PERMISSIONS, LinkOption.NOFOLLOW_LINKS);
			StatSnapshot snapshot = fusedSnapshot(attributes);
			if (snapshot == null || !(attributes.get("permissions") instanceof Set<?> permissions)) return null;
			boolean writable = permissions.contains(PosixFilePermission.OWNER_WRITE)
					|| permissions.contains(PosixFilePermission.GROUP_WRITE)
					|| permissions.contains(PosixFilePermission.OTHERS_WRITE);
			return new SealedSnapshot(snapshot, !writable);
		} catch (UnsupportedOperationException | IllegalArgumentException e) {
			// No fused unix view carrying permissions on this provider: the caller falls back to snapshot + isProtected.
			return null;
		} catch (IOException e) {
			return null;
		}
	}

	/** Parses the fused read; null whenever a field is missing or mistyped, so the caller falls back to the split reads. */
	private static StatSnapshot fusedSnapshot(Map<String, Object> attributes) {
		FileTime lastModifiedTime = fileTime(attributes, "lastModifiedTime");
		FileTime creationTime = fileTime(attributes, "creationTime");
		FileTime changeTime = fileTime(attributes, "ctime");
		if (lastModifiedTime == null || creationTime == null || changeTime == null
				|| !(attributes.get("size") instanceof Long size)
				|| !(attributes.get("isRegularFile") instanceof Boolean regularFile)
				|| !(attributes.get("isSymbolicLink") instanceof Boolean symbolicLink)) {
			return null;
		}
		Object key = attributes.get("fileKey");
		return new StatSnapshot(
				lastModifiedTime, creationTime, toNanos(changeTime), size, key == null ? null : key.toString(),
				regularFile, symbolicLink, false);
	}

	private static FileTime fileTime(Map<String, Object> attributes, String name) {
		return attributes.get(name) instanceof FileTime time ? time : null;
	}

	private static String keyString(BasicFileAttributes attrs) {
		return attrs.fileKey() == null ? null : attrs.fileKey().toString();
	}

	private static long unixChangeTimeNanos(Path path) {
		try {
			Object value = Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS);
			return value instanceof FileTime time ? toNanos(time) : UNAVAILABLE_CHANGE_TIME_NANOS;
		} catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
			return UNAVAILABLE_CHANGE_TIME_NANOS;
		}
	}

	private static long toNanos(FileTime time) {
		return time.to(TimeUnit.NANOSECONDS);
	}

	/**
	 * The racy reference for a proof of a file last modified at {@code lastModifiedNanos}: the mtime of one persistent
	 * {@value #CLOCK_FILE} file, so a coarse filesystem clock cannot run behind the write. An earlier reading stays valid.
	 * A file proven on another filesystem (a network share, another drive) gets roughly the wall-clock guarantee instead.
	 */
	private long validatedAt(long lastModifiedNanos) {
		long stamp = clockStamp;
		if (lastModifiedNanos < stamp) return stamp;
		try {
			stamp = rawClockStamp(cacheFile);
		} catch (IOException e) {
			// An earlier reading of the records clock is still a valid, conservative stamp (a shared data root on Windows can
			// refuse a concurrent open with a sharing violation); only a cache that never read it falls back to the wall clock.
			if (stamp != Long.MIN_VALUE) return stamp;
			return wallClockStamp();
		}
		clockStamp = stamp;
		return stamp;
	}

	/**
	 * A fresh filesystem clock reading beside {@code cacheFile}, using the same persistent {@value #CLOCK_FILE} marker
	 * as this cache's own rows. In-memory memos that record a file fingerprint call this after proving the bytes and
	 * refuse the memo while {@link #isRacyWorktree} says the stamp is still in the proof's tick. A failed write falls
	 * back to the wall clock instead of failing the read that needed the proof.
	 */
	public static long clockStamp(Path cacheFile) {
		try {
			return rawClockStamp(cacheFile.toAbsolutePath().normalize());
		} catch (IOException e) {
			return wallClockStamp();
		}
	}

	private static long rawClockStamp(Path cacheFile) throws IOException {
		Path parent = cacheFile.getParent();
		if (parent != null) Files.createDirectories(parent);
		// Overwritten in place, never truncated: ext4, XFS and btrfs flush a file closed after a truncate, which costs one
		// physical write per reading.
		Path clock = cacheFile.resolveSibling(CLOCK_FILE);
		try (OutputStream out = Files.newOutputStream(
				clock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
			out.write('0');
		}
		return toNanos(Files.getLastModifiedTime(clock, LinkOption.NOFOLLOW_LINKS));
	}

	private static long wallClockStamp() {
		Instant now = Instant.now();
		return now.getEpochSecond() * 1_000_000_000L + now.getNano();
	}

	private ComputedHash computeStableHash(Path file, FileFingerprint initialFingerprint) {
		COMPUTED_HASHES.incrementAndGet();
		FileFingerprint beforeFingerprint = initialFingerprint;
		for (int attempt = 0; attempt < 3; attempt++) {
			HashUtils.CopiedContent copied;
			try {
				copied = HashUtils.digestFile(file);
			} catch (IOException ignored) {
				// Missing or unreadable files answer null, matching the path-keyed identity contract.
				return null;
			} catch (Exception e) {
				LOGGER.error("Failed to hash path: {}", file, e);
				return null;
			}
			try {
				StatSnapshot after = statSnapshot(file);
				if (!after.isTrackedRegularFile()) return null;
				FileFingerprint afterFingerprint = after.fingerprint();
				if (beforeFingerprint.equals(afterFingerprint)) {
					return new ComputedHash(copied.sha1(), afterFingerprint, copied.nonWhitespaceLength());
				}
				beforeFingerprint = afterFingerprint;
			} catch (IOException e) {
				return null;
			}
		}
		LOGGER.warn("File changed while hashing; refusing to cache an unstable hash: {}", file);
		return null;
	}

	static boolean isCacheValid(CachedFile cached, FileFingerprint fingerprint) {
		return isCacheValid(cached, fingerprint, false);
	}

	static boolean isCacheValid(CachedFile cached, FileFingerprint fingerprint, boolean editable) {
		Policy policy = editable ? Policy.EDITABLE : Policy.WORKTREE;
		return policy.matches(cached, fingerprint) && !policy.racy(cached, fingerprint);
	}

	/** Git {@code ce_match_stat}: size, mtime, ctime, creation time, and inode/file key. An unknown key (null) matches only another unknown. */
	static boolean statsMatch(CachedFile cached, FileFingerprint fingerprint) {
		return cached != null && cached.contentHash() != null && cached.size() == fingerprint.size()
				&& cached.lastModifiedNanos() == fingerprint.lastModifiedNanos()
				&& cached.creationTimeNanos() == fingerprint.creationTimeNanos()
				&& cached.changeTimeNanos() == fingerprint.changeTimeNanos()
				&& Objects.equals(cached.fileKey(), fingerprint.fileKey());
	}

	/** Named-object tripwire: only what a content write changes; ctime moves on our own {@code link()} and {@code chmod()} publication. */
	static boolean immutableStatsMatch(CachedFile cached, FileFingerprint fingerprint) {
		return cached != null && cached.contentHash() != null && cached.size() == fingerprint.size()
				&& cached.lastModifiedNanos() == fingerprint.lastModifiedNanos()
				&& Objects.equals(cached.fileKey(), fingerprint.fileKey());
	}

	/** Git {@code is_racy_timestamp} for the named-object tripwire: a same-size rewrite in the proof's tick pays one rehash. */
	private static boolean isRacyTimestamp(FileFingerprint fingerprint, long validatedAtNanos) {
		return fingerprint.lastModifiedNanos() >= validatedAtNanos;
	}

	private static boolean isRacyTimestamp(CachedFile cached, FileFingerprint fingerprint) {
		return isRacyTimestamp(fingerprint, cached.validatedAtNanos());
	}

	/**
	 * Git {@code is_racy_timestamp} for a worktree file whose writer may restore the mtime: the newest of mtime and ctime
	 * is compared with the proof's clock stamp, and a filesystem that cannot report ctime rehashes instead of trusting.
	 */
	public static boolean isRacyWorktree(FileFingerprint fingerprint, long validatedAtNanos) {
		if (fingerprint.changeTimeNanos() == UNAVAILABLE_CHANGE_TIME_NANOS) return true;
		return newestTimestampNanos(fingerprint) >= validatedAtNanos;
	}

	private static boolean isRacyWorktree(CachedFile cached, FileFingerprint fingerprint) {
		return isRacyWorktree(fingerprint, cached.validatedAtNanos());
	}

	private static long newestTimestampNanos(FileFingerprint fingerprint) {
		return Math.max(fingerprint.lastModifiedNanos(), fingerprint.changeTimeNanos());
	}

	public String getHashOrNull(Path path) {
		try {
			return getOrComputeHash(path);
		} catch (IOException e) {
			LOGGER.error("Failed to compute hash for path: {}", path, e);
			return null;
		}
	}

	public String getHashOrNull(Path path, StatSnapshot snapshot) {
		return resolve(path, snapshot, Policy.WORKTREE);
	}

	// Use only if you are SURE of the file state!
	public void overwriteCache(Path file, String hash) throws IOException {
		Path absPath = file.toAbsolutePath().normalize();
		FileFingerprint fingerprint = statSnapshot(absPath).fingerprint();
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			CachedFile previous = readRecord(pathKey);
			boolean sameHash = previous != null && Objects.equals(previous.contentHash(), hash);
			String storedMurmur = sameHash ? previous.murmur() : null;
			long storedLength = sameHash ? previous.nonWhitespaceLength() : -1L;
			writeRecord(
					pathKey,
					record(pathKey, hash, fingerprint, fingerprint.lastModifiedNanos(), storedMurmur, storedLength));
		}
	}

	/**
	 * Publishes one batch of hash records. {@code knownFingerprints} names rows whose immutable identity the caller
	 * already proved; {@code noPreviousRecord} names paths that held nothing, so the murmur lookup is skipped. Both are
	 * facts of the same run, not durable assumptions.
	 */
	public void overwriteCacheBatch(Map<Path, String> files) throws IOException {
		overwriteCacheBatch(files, Map.of(), Set.of());
	}

	public void overwriteCacheBatch(
			Map<Path, String> files,
			Map<Path, FileFingerprint> knownFingerprints,
			Set<Path> noPreviousRecord) throws IOException {
		if (files.isEmpty()) return;
		Map<String, CachedFile> records = new LinkedHashMap<>(files.size());
		for (Map.Entry<Path, String> entry : files.entrySet()) {
			Path absPath = entry.getKey().toAbsolutePath().normalize();
			FileFingerprint known = knownFingerprints.get(absPath);
			FileFingerprint fingerprint = known != null ? known : statSnapshot(absPath).fingerprint();
			String pathKey = absPath.toString();
			synchronized (lock(pathKey)) {
				CachedFile previous = noPreviousRecord.contains(absPath) ? null : readRecord(pathKey);
				boolean sameHash = previous != null && Objects.equals(previous.contentHash(), entry.getValue());
				String storedMurmur = sameHash ? previous.murmur() : null;
				long storedLength = sameHash ? previous.nonWhitespaceLength() : -1L;
				records.put(
						pathKey,
						record(
								pathKey, entry.getValue(), fingerprint, fingerprint.lastModifiedNanos(), storedMurmur,
								storedLength));
			}
		}
		writeRecords(records);
	}

}
