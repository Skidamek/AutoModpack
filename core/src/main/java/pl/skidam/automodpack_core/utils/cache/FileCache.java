package pl.skidam.automodpack_core.utils.cache;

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
import java.util.function.BiPredicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.PlatformUtils;

/**
 * A shared, path-keyed file hash cache backed by a single binary index file ({@code file-cache.bin}).
 *
 * <p>
 * Mutable worktree reuse follows Git: {@code ce_match_stat} (size, mtime, ctime, inode) plus
 * {@code is_racy_timestamp} (mtime not older than the record -> rehash). Rows the player may edit in
 * place (a detached pack's projection) add ctime to that racy rule, because on a coarse Windows clock
 * a same-size rewrite can restore the mtime and keep the change time at the same value. Named
 * immutable objects (CAS store) use a narrower tripwire of only size, mtime, and inode, because
 * {@code link()} and {@code chmod()} bump inode ctime on every publication and ctime-only disturb
 * would force full rehashes of multi-gigabyte objects. Both are racy-guarded against a record's
 * {@code validatedAtNanos}, a stamp from the filesystem's own clock, so a same-size rewrite within
 * one timestamp tick is rehashed.
 * </p>
 */
public class FileCache extends BinaryRecordCache<FileCache.CachedFile> {
	private static final Logger LOGGER = LogManager.getLogger(FileCache.class);
	private static final int FORMAT_VERSION = 2;

	private static final SharedCacheRegistry<FileCache> REGISTRY = new SharedCacheRegistry<>();
	private static final long UNAVAILABLE_CHANGE_TIME_NANOS = Long.MIN_VALUE;
	/**
	 * The exact fields {@link #fusedSnapshot(Map)} consumes. The bare {@code unix:*} view also resolves the owner
	 * and group names through NSS, which on a machine with a slow user database costs hundreds of microseconds per
	 * stat; naming the fields keeps it one stat without that lookup.
	 */
	private static final String FUSED_ATTRIBUTES = "unix:size,lastModifiedTime,creationTime,ctime,fileKey,isRegularFile,isSymbolicLink";
	/** The same fused read plus the permissions that answer the read-only policy, for callers that need both from one stat. */
	private static final String FUSED_ATTRIBUTES_WITH_PERMISSIONS = FUSED_ATTRIBUTES + ",permissions";
	/** Rewritten by every clock reading; its mtime is the records filesystem's current time. */
	static final String CLOCK_FILE = ".clock";
	private volatile long clockStamp = Long.MIN_VALUE;

	private static final AtomicLong COMPUTED_HASHES = new AtomicLong();

	/** Files whose bytes were read to compute a hash in this process; a warm no-op must not move it. */
	public static long computedHashCount() {
		return COMPUTED_HASHES.get();
	}

	/** Test and diagnostic receipt reset for {@link #computedHashCount()}. */
	public static void resetComputedHashCount() {
		COMPUTED_HASHES.set(0);
	}

	public static final class CachedFile {
		private String path;
		private String contentHash;
		private String murmur;
		private long lastModifiedNanos;
		private long creationTimeNanos;
		private long changeTimeNanos;
		private long size;
		private String fileKey;
		private long validatedAtNanos;

		public CachedFile() {}

		public CachedFile(String path, String contentHash, long lastModifiedNanos, long creationTimeNanos, long changeTimeNanos, long size, String fileKey, long validatedAtNanos, String murmur) {
			this.path = path;
			this.contentHash = contentHash;
			this.murmur = murmur;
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

	public record FileFingerprint(long lastModifiedNanos, long creationTimeNanos, long changeTimeNanos, long size, String fileKey) {}

	/**
	 * One stat for an identity question: every field {@link FileFingerprint} needs plus the regular-file, symlink
	 * and Windows-junction flags the callers reject on. The junction flag exists because Java reports
	 * {@code Files.isSymbolicLink} as false for a junction while opening the path still follows its target.
	 * OpenJDK Unix filesystems (macOS included) answer the rest from a single fused {@code "unix:*"} read;
	 * filesystems without that view fall back to the split reads, producing identical values for an unchanged file.
	 */
	public record StatSnapshot(FileTime lastModifiedTime, FileTime creationTime, long changeTimeNanos, long size, String fileKey, boolean regularFile, boolean symbolicLink, boolean junction) {
		/** Whether this is the only kind the cache tracks: a regular file that is not a symbolic link. */
		public boolean isTrackedRegularFile() {
			return regularFile && !symbolicLink;
		}

		/** Whether the path itself is a link-like redirect: a symbolic link everywhere, or a Windows junction/reparse redirect. */
		public boolean isRedirectingLink() {
			return symbolicLink || junction;
		}

		public FileFingerprint fingerprint() {
			return new FileFingerprint(toNanos(lastModifiedTime), toNanos(creationTime), changeTimeNanos, size, fileKey);
		}
	}

	private record ComputedHash(String hash, FileFingerprint fingerprint) {}

	public static FileCache open(Path path) throws IOException {
		return REGISTRY.acquire(path, FileCache::new, FileCache::syncFromDisk);
	}

	private FileCache(Path cacheFile) {
		super(cacheFile, "file");
	}

	/** Git worktree identity. Named CAS objects use {@link #matchesImmutable}. */
	public String getOrComputeHash(Path file) throws IOException {
		return getOrComputeHash(file, statSnapshot(file));
	}

	/** Snapshot-carrying variant of {@link #getOrComputeHash(Path)} so directory walkers never re-stat a file. */
	public String getOrComputeHash(Path file, StatSnapshot snapshot) throws IOException {
		return getOrComputeHashWithFingerprint(file.toAbsolutePath().normalize(), snapshot.fingerprint(), false);
	}

	/**
	 * Identity of a worktree row the player may edit in place, such as a detached pack's projection. It uses the same
	 * stat tripwire as {@link #getOrComputeHash(Path)} but also treats the change time as racy: on a coarse Windows
	 * clock a same-size rewrite that restores the mtime can keep the whole fingerprint, and only ctime can tell that the
	 * proof predates the write. This is deliberately not the default: {@code link()}/{@code chmod()} move ctime on files
	 * whose bytes cannot change, and charging every such row a rehash would undo the named tripwire.
	 */
	public String getOrComputeHashEditable(Path file) throws IOException {
		return getOrComputeHashEditable(file, statSnapshot(file));
	}

	/** Snapshot-carrying variant of {@link #getOrComputeHashEditable(Path)} so directory walkers never re-stat a file. */
	public String getOrComputeHashEditable(Path file, StatSnapshot snapshot) throws IOException {
		return getOrComputeHashWithFingerprint(file.toAbsolutePath().normalize(), snapshot.fingerprint(), true);
	}

	/** Full-read identity for explicit fsck. Hot paths use {@link #getOrComputeHash(Path)}. */
	public String hash(Path file) throws IOException {
		Path absPath = file.toAbsolutePath().normalize();
		StatSnapshot snapshot = statSnapshot(absPath);
		if (!snapshot.isTrackedRegularFile()) throw new IOException("Cannot hash a non-regular file without following links: " + absPath);
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			ComputedHash computed = computeStableHash(absPath, snapshot.fingerprint());
			if (computed == null) throw new IOException("Cannot obtain a stable hash for file: " + absPath);
			return computed.hash();
		}
	}

	/**
	 * Identity of a managed pack row: the hash of this path while its size, mtime and file key still name the record.
	 * Unlike {@link #getOrComputeHash(Path)} a ctime-only disturbance does not force a rehash or a record rewrite:
	 * {@code link()} and {@code chmod()} bump ctime on every publication of an immutable file, which is exactly what the
	 * named tripwire exists to ignore. A content write changes size or mtime (and usually the inode), and still rehashes.
	 */
	public String getOrComputeHashImmutable(Path file) throws IOException {
		Path absPath = file.toAbsolutePath().normalize();
		StatSnapshot snapshot = statSnapshot(absPath);
		if (!snapshot.isTrackedRegularFile()) throw new IOException("Cannot hash a non-regular file without following links: " + absPath);
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			FileFingerprint fingerprint = snapshot.fingerprint();
			CachedFile cached = readRecord(pathKey);
			if (immutableStatsMatch(cached, fingerprint) && !isRacyTimestamp(cached, fingerprint)) return cached.contentHash();
			ComputedHash computed = computeStableHash(absPath, fingerprint);
			if (computed == null) throw new IOException("Cannot obtain a stable hash for file: " + absPath);
			return publishComputed(pathKey, computed, FileCache::immutableStatsMatch, false);
		}
	}

	private String getOrComputeHashWithFingerprint(Path file, FileFingerprint fingerprint, boolean editable) {
		Path absPath = file.toAbsolutePath().normalize();
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			CachedFile cached = readRecord(pathKey);
			if (isCacheValid(cached, fingerprint, editable)) return cached.contentHash();

			ComputedHash computed = computeStableHash(absPath, fingerprint);
			if (computed == null) return null;

			return publishComputed(pathKey, computed, FileCache::statsMatch, editable);
		}
	}

	/**
	 * Records a stable hash. A re-proof that leaves the hash and everything {@code tripwire} compares unchanged only
	 * refreshes the warm record's stamp, unless the re-proof settles a record that was racy against its own stat: that one
	 * is persisted again, so bytes proven in the same tick they were written are not fully rehashed after every restart,
	 * while a proof that is still racy (a timestamp ahead of the records clock) never rewrites the record on every ask.
	 * A proof of an editable worktree row is racy against the newest of mtime and ctime; an immutable object is racy
	 * against mtime only, because publication itself (link/chmod) moves ctime without changing bytes.
	 */
	private String publishComputed(String pathKey, ComputedHash computed, BiPredicate<CachedFile, FileFingerprint> tripwire, boolean editable) {
		FileFingerprint stableFingerprint = computed.fingerprint();
		CachedFile previous = hotRecord(pathKey);
		boolean sameHash = previous != null && Objects.equals(previous.contentHash(), computed.hash());
		long racyReference = editable ? newestTimestampNanos(stableFingerprint) : stableFingerprint.lastModifiedNanos();
		CachedFile record = new CachedFile(pathKey, computed.hash(), stableFingerprint.lastModifiedNanos(), stableFingerprint.creationTimeNanos(), stableFingerprint.changeTimeNanos(), stableFingerprint.size(),
				stableFingerprint.fileKey(), validatedAt(racyReference), sameHash ? previous.murmur() : null);
		if (sameHash && tripwire.test(previous, stableFingerprint)
				&& (!isRacy(previous, stableFingerprint, editable) || isRacy(record, stableFingerprint, editable)))
			putHotOnly(pathKey, record);
		else
			writeRecord(pathKey, record);
		return computed.hash();
	}

	/**
	 * CurseForge murmur of stable bytes. Requires a valid SHA-1 record for {@code file}; computes and
	 * stores murmur only when that record has none.
	 */
	/** Records a murmur computed from other bytes the cache already hash-proved equal at this path, so a staged copy's page-warm reads can answer the source's record. */
	public void publishMurmur(Path file, String murmur) throws IOException {
		Path absPath = file.toAbsolutePath().normalize();
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			CachedFile cached = readRecord(pathKey);
			if (cached == null || !statsMatch(cached, statSnapshot(absPath).fingerprint())) throw new IOException("Cannot attach a computed murmur without a stable hash record: " + absPath);
			if (cached.murmur() != null) return;
			writeRecord(pathKey, new CachedFile(cached.path(), cached.contentHash(), cached.lastModifiedNanos(), cached.creationTimeNanos(), cached.changeTimeNanos(), cached.size(), cached.fileKey(),
					cached.validatedAtNanos(), murmur));
		}
	}

	public String getOrComputeMurmur(Path file) throws IOException {
		Path absPath = file.toAbsolutePath().normalize();
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			FileFingerprint fingerprint = statSnapshot(absPath).fingerprint();
			CachedFile cached = readRecord(pathKey);
			if (!statsMatch(cached, fingerprint)) {
				getOrComputeHashWithFingerprint(absPath, fingerprint, false);
				cached = readRecord(pathKey);
				if (!statsMatch(cached, statSnapshot(absPath).fingerprint()))
					throw new IOException("Cannot obtain a stable hash record for murmur: " + absPath);
			}
			if (cached.murmur() != null) return cached.murmur();
			String murmur = HashUtils.getCurseforgeMurmurHash(absPath);
			if (murmur == null) throw new IOException("CurseForge murmur calculation returned null: " + absPath);
			CachedFile updated = new CachedFile(cached.path(), cached.contentHash(), cached.lastModifiedNanos(), cached.creationTimeNanos(), cached.changeTimeNanos(), cached.size(), cached.fileKey(),
					cached.validatedAtNanos(), murmur);
			writeRecord(pathKey, updated);
			return murmur;
		}
	}

	/**
	 * Whether {@code file} is still the named immutable bytes. A matching record that is not racy is
	 * trusted without reading content; a missing or disturbed record forces one stable full read that is published
	 * either way, so every answer - true or false - reflects bytes seen at the current fingerprint
	 * and repeated asks of unchanged disturbed bytes are answered by stat alone. The tripwire
	 * compares only what a content write changes (size, mtime, inode): our own publication
	 * ({@code link()}, {@code chmod()}) bumps inode ctime by design, and treating that as disturb
	 * forced full rehashes of multi-gigabyte objects.
	 */
	public boolean matchesImmutable(Path file, long expectedSize, String expectedSha1) throws IOException {
		if (!HashUtils.isSha1(expectedSha1)) return false;
		return matchesImmutable(file, expectedSize, expectedSha1, statSnapshot(file));
	}

	/** Pure in-memory lookup against the full worktree tripwire (including ctime/changeTime) without touching disk on miss. */
	public String getWorktreeHashCachedOnly(Path file, StatSnapshot snapshot, boolean editable) {
		if (snapshot == null || !snapshot.isTrackedRegularFile()) return null;
		Path absPath = file.toAbsolutePath().normalize();
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			CachedFile cached = readRecord(pathKey);
			if (isCacheValid(cached, snapshot.fingerprint(), editable)) return cached.contentHash();
			return null;
		}
	}

	/** Pure in-memory lookup against the named-object tripwire without touching disk on miss. */
	public String getImmutableHashCachedOnly(Path file, StatSnapshot snapshot) {
		if (snapshot == null || !snapshot.isTrackedRegularFile()) return null;
		Path absPath = file.toAbsolutePath().normalize();
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			CachedFile cached = readRecord(pathKey);
			FileFingerprint fingerprint = snapshot.fingerprint();
			if (immutableStatsMatch(cached, fingerprint) && !isRacyTimestamp(cached, fingerprint)) return cached.contentHash();
			return null;
		}
	}

	/** Pure in-memory check against the named-object tripwire without reading the file on miss. */
	public boolean matchesImmutableCachedOnly(Path file, long expectedSize, String expectedSha1, StatSnapshot snapshot) {
		if (!HashUtils.isSha1(expectedSha1)) return false;
		if (snapshot == null || !snapshot.isTrackedRegularFile() || snapshot.size() != expectedSize) return false;
		String cached = getImmutableHashCachedOnly(file, snapshot);
		return cached != null && expectedSha1.equalsIgnoreCase(cached);
	}

	/** Seeds an immutable record from an already-verified snapshot (such as an inode match against CAS). */
	public void seedImmutable(Path file, StatSnapshot snapshot, String sha1) {
		if (!HashUtils.isSha1(sha1) || snapshot == null || !snapshot.isTrackedRegularFile()) return;
		Path absPath = file.toAbsolutePath().normalize();
		String pathKey = absPath.toString();
		FileFingerprint fp = snapshot.fingerprint();
		synchronized (lock(pathKey)) {
			writeRecord(pathKey, new CachedFile(pathKey, HashUtils.normalizeSha1(sha1), fp.lastModifiedNanos(), fp.creationTimeNanos(), fp.changeTimeNanos(), fp.size(), fp.fileKey(),
					validatedAt(fp.lastModifiedNanos()), null));
		}
	}

	@FunctionalInterface
	public interface FileVisitor {
		void visit(Path file, StatSnapshot snapshot) throws IOException;
	}

	/** Full tree visitor for callers (like {@code ProjectionConvergence}) that also need subdirectories and non-regular entries. */
	public interface TreeVisitor {
		default void directory(Path directory) throws IOException {}

		void regularFile(Path file, StatSnapshot snapshot) throws IOException;

		default void other(Path path, StatSnapshot snapshot) throws IOException {}
	}

	/**
	 * Walks every tracked regular file under {@code root} without following symlinks or junctions, delivering a full
	 * {@link StatSnapshot} per file. On Windows NTFS this uses bulk {@code FileIdBothDirectoryInfo} (one directory
	 * handle per directory, zero per-file {@code CreateFileW} opens); elsewhere it falls back to {@code Files.walkFileTree}.
	 */
	public static void walkRegularFiles(Path root, FileVisitor visitor) throws IOException {
		walkTree(root, visitor::visit);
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
			public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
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

	/** Snapshot-carrying variant so a caller holding one fused stat answers the whole question from it. */
	public boolean matchesImmutable(Path file, long expectedSize, String expectedSha1, StatSnapshot snapshot) {
		if (!HashUtils.isSha1(expectedSha1)) return false;
		if (!snapshot.isTrackedRegularFile() || snapshot.size() != expectedSize) return false;
		String sha1 = HashUtils.normalizeSha1(expectedSha1);
		Path absPath = file.toAbsolutePath().normalize();
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			CachedFile cached = readRecord(pathKey);
			FileFingerprint fingerprint = snapshot.fingerprint();
			if (immutableStatsMatch(cached, fingerprint) && !isRacyTimestamp(cached, fingerprint)) return sha1.equalsIgnoreCase(cached.contentHash());
			ComputedHash computed = computeStableHash(absPath, fingerprint);
			return computed != null && sha1.equalsIgnoreCase(publishComputed(pathKey, computed, FileCache::immutableStatsMatch, false));
		}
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
		long lastModifiedNanos = in.readLong();
		long creationTimeNanos = in.readLong();
		long changeTimeNanos = in.readLong();
		long size = in.readLong();
		String fileKey = readString(in);
		long validatedAtNanos = in.readLong();
		return new CachedFile(path, contentHash, lastModifiedNanos, creationTimeNanos, changeTimeNanos, size, fileKey, validatedAtNanos, murmur);
	}

	@Override
	protected boolean belongsTo(CachedFile record, String key) {
		return key.equals(record.path());
	}

	@Override
	protected boolean releaseFromRegistry() {
		return REGISTRY.release(cacheFile, this);
	}

	public static FileFingerprint fingerprint(Path path) throws IOException {
		return statSnapshot(path).fingerprint();
	}

	private static StatSnapshot snapshot(Path path, BasicFileAttributes attributes, WindowsFileStat.Snapshot nativeStat) {
		return new StatSnapshot(attributes.lastModifiedTime(), attributes.creationTime(), nativeStat != null ? nativeStat.changeTimeNanos() : unixChangeTimeNanos(path), attributes.size(),
				nativeStat != null ? nativeStat.fileKey() : keyString(attributes), attributes.isRegularFile(), attributes.isSymbolicLink(), false);
	}

	/**
	 * A single-stat {@link StatSnapshot} of {@code path}, never following symbolic links. Windows answers it
	 * from the one native stat and OpenJDK Unix filesystems from one fused read; if any needed field comes
	 * back missing or mistyped the split reads below produce the same fingerprint.
	 */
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
		return snapshot(path, Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS), WindowsFileStat.read(path));
	}

	/** A fingerprint and its read-only verdict from one stat. */
	public record SealedSnapshot(StatSnapshot snapshot, boolean sealed) {}

	/**
	 * One stat answering both the cache fingerprint and whether the file carries the per-inode read-only policy, for a
	 * caller that would otherwise pay a second stat to decide whether protection is still owed. Unix filesystems answer
	 * the fused view including permissions; everywhere else this returns null and the caller uses the two separate reads.
	 */
	public static SealedSnapshot statSnapshotAndSealed(Path path) {
		if (PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS) return null;
		try {
			Map<String, Object> attributes = Files.readAttributes(path, FUSED_ATTRIBUTES_WITH_PERMISSIONS, LinkOption.NOFOLLOW_LINKS);
			StatSnapshot snapshot = fusedSnapshot(attributes);
			if (snapshot == null || !(attributes.get("permissions") instanceof Set<?> permissions)) return null;
			boolean writable = permissions.contains(PosixFilePermission.OWNER_WRITE) || permissions.contains(PosixFilePermission.GROUP_WRITE)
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
		if (lastModifiedTime == null || creationTime == null || changeTime == null || !(attributes.get("size") instanceof Long size) || !(attributes.get("isRegularFile") instanceof Boolean regularFile)
				|| !(attributes.get("isSymbolicLink") instanceof Boolean symbolicLink))
			return null;
		Object key = attributes.get("fileKey");
		return new StatSnapshot(lastModifiedTime, creationTime, toNanos(changeTime), size, key == null ? null : key.toString(), regularFile, symbolicLink, false);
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
	 * The racy reference for a proof of a file last modified at {@code lastModifiedNanos}: a reading of the records
	 * filesystem's own clock taken no later than now. Filesystems stamp mtime from a coarse clock (a jiffy, an NTFS tick,
	 * FAT's two seconds), so a precise wall clock would run ahead of a write that lands after the proof in the same tick.
	 * The reading is the mtime of one persistent {@value #CLOCK_FILE} file rewritten in the records directory, so it is
	 * the records filesystem's clock: a file proven on another filesystem (a network share, another drive) gets roughly
	 * the wall-clock guarantee instead. An earlier reading stays valid, so the clock is only read again when the file is
	 * not older than the last one.
	 */
	private long validatedAt(long lastModifiedNanos) {
		long stamp = clockStamp;
		if (lastModifiedNanos < stamp) return stamp;
		try {
			Path parent = cacheFile.getParent();
			if (parent != null) Files.createDirectories(parent);
			// Overwritten in place, never truncated: ext4, XFS and btrfs flush a file closed after a truncate, which costs one
			// physical write per reading.
			Path clock = cacheFile.resolveSibling(CLOCK_FILE);
			try (OutputStream out = Files.newOutputStream(clock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
				out.write('0');
			}
			stamp = toNanos(Files.getLastModifiedTime(clock, LinkOption.NOFOLLOW_LINKS));
		} catch (IOException e) {
			// An earlier reading of the records clock is still a valid, conservative stamp (a shared data root on Windows can
			// refuse a concurrent open with a sharing violation); only a cache that never read it falls back to the wall clock.
			if (stamp != Long.MIN_VALUE) return stamp;
			Instant now = Instant.now();
			return now.getEpochSecond() * 1_000_000_000L + now.getNano();
		}
		clockStamp = stamp;
		return stamp;
	}

	private ComputedHash computeStableHash(Path file, FileFingerprint initialFingerprint) {
		COMPUTED_HASHES.incrementAndGet();
		FileFingerprint beforeFingerprint = initialFingerprint;
		for (int attempt = 0; attempt < 3; attempt++) {
			String hash = HashUtils.getHash(file);
			if (hash == null) return null;
			try {
				StatSnapshot after = statSnapshot(file);
				if (!after.isTrackedRegularFile()) return null;
				FileFingerprint afterFingerprint = after.fingerprint();
				if (beforeFingerprint.equals(afterFingerprint)) return new ComputedHash(hash, afterFingerprint);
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
		return statsMatch(cached, fingerprint) && !isRacy(cached, fingerprint, editable);
	}

	/** Git {@code ce_match_stat}: size, mtime, ctime, creation time, and inode/file key. An unknown key (null) matches only another unknown. */
	static boolean statsMatch(CachedFile cached, FileFingerprint fingerprint) {
		return cached != null && cached.contentHash() != null && cached.size() == fingerprint.size() && cached.lastModifiedNanos() == fingerprint.lastModifiedNanos()
				&& cached.creationTimeNanos() == fingerprint.creationTimeNanos() && cached.changeTimeNanos() == fingerprint.changeTimeNanos()
				&& Objects.equals(cached.fileKey(), fingerprint.fileKey());
	}

	/**
	 * Named-object tripwire: only what a content write changes. In-place corruption always changes mtime
	 * and usually the inode or size, while ctime also moves on {@code link()} and {@code chmod()}, which
	 * our immutable publication performs on every apply.
	 */
	static boolean immutableStatsMatch(CachedFile cached, FileFingerprint fingerprint) {
		return cached != null && cached.contentHash() != null && cached.size() == fingerprint.size() && cached.lastModifiedNanos() == fingerprint.lastModifiedNanos()
				&& Objects.equals(cached.fileKey(), fingerprint.fileKey());
	}

	/**
	 * Git {@code is_racy_timestamp} for the named-object tripwire: the file's mtime is not strictly older than the
	 * filesystem-clock stamp of its proof, so a same-size rewrite in the same tick could share every stat field.
	 * A racily-clean stat is not tamper; it just pays one rehash. This tripwire ignores ctime by design.
	 */
	private static boolean isRacyTimestamp(CachedFile cached, FileFingerprint fingerprint) {
		return fingerprint.lastModifiedNanos() >= cached.validatedAtNanos();
	}

	/**
	 * Git {@code is_racy_timestamp} for a worktree file, where the writer may restore the mtime: a same-tick rewrite can
	 * share the whole fingerprint only if both timestamps are unchanged, so the newest of mtime and ctime is compared
	 * with the proof's clock stamp. On coarse Windows clocks this is what closes the same-tick, same-size rewrite. A
	 * filesystem that cannot report a change time cannot disprove that rewrite, so it rehashes instead of trusting.
	 */
	private static boolean isRacyWorktree(CachedFile cached, FileFingerprint fingerprint) {
		if (fingerprint.changeTimeNanos() == UNAVAILABLE_CHANGE_TIME_NANOS) return true;
		return newestTimestampNanos(fingerprint) >= cached.validatedAtNanos();
	}

	private static long newestTimestampNanos(FileFingerprint fingerprint) {
		return Math.max(fingerprint.lastModifiedNanos(), fingerprint.changeTimeNanos());
	}

	private static boolean isRacy(CachedFile cached, FileFingerprint fingerprint, boolean worktree) {
		return worktree ? isRacyWorktree(cached, fingerprint) : isRacyTimestamp(cached, fingerprint);
	}

	public String getHashOrNull(Path path) {
		try {
			return getOrComputeHash(path);
		} catch (IOException e) {
			LOGGER.error("Failed to compute hash for path: {}", path, e);
			return null;
		}
	}

	/** Snapshot-carrying twin of {@link #getHashOrNull(Path)}: the identity question is answered from the snapshot's single stat. */
	public String getHashOrNull(Path path, StatSnapshot snapshot) {
		return getOrComputeHashWithFingerprint(path.toAbsolutePath().normalize(), snapshot.fingerprint(), false);
	}

	// Use only if you are SURE of the file state!
	public void overwriteCache(Path file, String hash) throws IOException {
		overwriteCache(file, hash, null);
	}

	public void overwriteCache(Path file, String hash, String murmur) throws IOException {
		Path absPath = file.toAbsolutePath().normalize();
		FileFingerprint fingerprint = statSnapshot(absPath).fingerprint();
		String pathKey = absPath.toString();
		synchronized (lock(pathKey)) {
			CachedFile previous = readRecord(pathKey);
			String storedMurmur = murmur != null ? murmur : previous != null && Objects.equals(previous.contentHash(), hash) ? previous.murmur() : null;
			CachedFile record = new CachedFile(pathKey, hash, fingerprint.lastModifiedNanos(), fingerprint.creationTimeNanos(), fingerprint.changeTimeNanos(), fingerprint.size(), fingerprint.fileKey(),
					validatedAt(fingerprint.lastModifiedNanos()), storedMurmur);
			writeRecord(pathKey, record);
		}
	}

	/**
	 * Publishes one batch of hash records. {@code knownFingerprints} carries the names whose immutable identity the
	 * caller has already proved: a hard link shares size, mtime and file key with its validated source, and {@code link()}
	 * moves only ctime, which the immutable tripwire ignores by design. Those names are not statted again.
	 * {@code noPreviousRecord} names paths that held nothing when the caller observed the tree; there is no earlier record
	 * whose murmur could be preserved, so the lookup that would only miss is skipped. Both are facts of the same run under
	 * the mutation lock, not durable assumptions; any path not named falls back to the stat and previous-record lookup.
	 */
	public void overwriteCacheBatch(Map<Path, String> files) throws IOException {
		overwriteCacheBatch(files, Map.of(), Set.of());
	}

	public void overwriteCacheBatch(Map<Path, String> files, Map<Path, FileFingerprint> knownFingerprints, Set<Path> noPreviousRecord) throws IOException {
		if (files.isEmpty()) return;
		Map<String, CachedFile> records = new LinkedHashMap<>(files.size());
		for (Map.Entry<Path, String> entry : files.entrySet()) {
			Path absPath = entry.getKey().toAbsolutePath().normalize();
			FileFingerprint known = knownFingerprints.get(absPath);
			FileFingerprint fingerprint = known != null ? known : statSnapshot(absPath).fingerprint();
			String pathKey = absPath.toString();
			synchronized (lock(pathKey)) {
				CachedFile previous = noPreviousRecord.contains(absPath) ? null : readRecord(pathKey);
				String storedMurmur = previous != null && Objects.equals(previous.contentHash(), entry.getValue()) ? previous.murmur() : null;
				records.put(pathKey, new CachedFile(pathKey, entry.getValue(), fingerprint.lastModifiedNanos(), fingerprint.creationTimeNanos(), fingerprint.changeTimeNanos(), fingerprint.size(),
						fingerprint.fileKey(), validatedAt(fingerprint.lastModifiedNanos()), storedMurmur));
			}
		}
		writeRecords(records);
	}

}
