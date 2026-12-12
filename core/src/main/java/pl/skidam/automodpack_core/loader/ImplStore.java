package pl.skidam.automodpack_core.loader;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.airlift.compress.zstd.ZstdInputStream;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileLocks;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Selects this launch's game impl out of the one jar's solid blob ({@code impl/all.zst} + {@code
 * impl/manifest.json}) into the instance's impl-cache and hands back the real-file Path the loaders
 * mount. The hit path reads the cache stamp, the tiny {@code impl/header.json} resolution index and one
 * stat of the active impl, so it never parses the full manifest; any miss (version/loader switch or
 * outer-jar update) streams the content-addressed solid once, buffers only the requested target's
 * unique entry blobs, rebuilds and SHA-1-verifies its STORED jar into a content-keyed filename,
 * publishes it with one atomic move and then the stamp, and sweeps older impl jars best-effort - a jar
 * a sibling JVM still holds open costs a later launch's cleanup instead of failing this one.
 */
public final class ImplStore {
	private static final Logger LOGGER = LogManager.getLogger(ImplStore.class);

	private static final String MANIFEST_ENTRY = "impl/manifest.json";
	/** The tiny resolution index that lets a warm boot skip the manifest: format, digest and each impl's id, covers, SHA-1 and length. */
	private static final String HEADER_ENTRY = "impl/header.json";
	private static final String SOLID_ENTRY = "impl/all.zst";
	private static final String STAMP_FILE = "stamp.json";
	/** Legacy sibling staging directory of the old rename-the-whole-tree restage; cleaned best-effort. */
	private static final String LEGACY_STAGING_SUFFIX = ".staging";
	/** Cross-process lock file guarding the restage, derived from the cache directory name. */
	private static final String LOCK_SUFFIX = ".lock";
	private static final int DIGEST_PREFIX_LENGTH = 12;
	private static final int STREAM_BUFFER_BYTES = 64 * 1024;

	private ImplStore() {}

	/**
	 * Returns a real-file Path for this launch's impl: the running loader and Minecraft version are resolved
	 * against the manifest's covered versions ({@code TargetId} crashes on an unusable version, {@link
	 * ImplManifest#entryFor} on an uncovered one - both are broken launches and crash instead of guessing).
	 */
	public static Path select(Class<?> outerClass, String loader, String mcVersion, boolean client) throws IOException {
		// Crashes on an unusable loader/version shape before anything else runs; entryFor owns the coverage decision.
		TargetId.id(loader, mcVersion);
		Path outerJar = JarUtils.getJarPath(outerClass);
		Path cacheDir = GameDirectory.current()
				.resolve(client ? StoragePaths.CLIENT_IMPL_CACHE_DIR : StoragePaths.SERVER_IMPL_CACHE_DIR);
		return select(outerJar, loader, mcVersion, cacheDir);
	}

	static Path select(Path outerJar, String loader, String mcVersion, Path cacheDir) throws IOException {
		Path cached = warmHit(outerJar, loader, mcVersion, cacheDir);
		if (cached != null) return cached;
		Path lockFile = cacheDir.resolveSibling(cacheDir.getFileName() + LOCK_SUFFIX);
		// One lock file per cache directory serializes concurrent restages (a helper process could
		// race a game boot). Readers never take it: a reader sees either the old published stamp or
		// the new one, and a boot that already mounted a jar keeps its open file until it exits.
		return FileLocks.withLock(lockFile, () -> {
			Path lockedHit = warmHit(outerJar, loader, mcVersion, cacheDir);
			if (lockedHit != null) return lockedHit;
			return restage(outerJar, loader, mcVersion, cacheDir);
		});
	}

	/**
	 * Same, from the launch facts a loader generation captured into {@link EarlyLaunchEnvironment}:
	 * crashes before any mount when the launch never captured them ({@code TargetId} owns the
	 * unusable-version crash), so every loader's mount site is one call.
	 */
	public static Path select(Class<?> outerClass, String loader) throws IOException {
		Boolean client = EarlyLaunchEnvironment.IS_CLIENT;
		if (client == null) {
			throw new IllegalStateException("AutoModpack cannot tell client from server before mounting the impl jar");
		}
		return select(outerClass, loader, EarlyLaunchEnvironment.MC_VERSION, client);
	}

	/**
	 * Whether the running jar would mount an impl for this loader and Minecraft version, asked before a launcher switch
	 * writes versions the next boot would crash on in {@link ImplManifest#entryFor}. A development run boots only its
	 * own target.
	 */
	public static boolean runningJarCovers(String loader, String mcVersion) throws IOException {
		Environment environment = Environment.current();
		if (environment.development()) {
			return loader.equals(environment.loader()) && mcVersion.equals(environment.mcVersion());
		}
		return readHeader(environment.thisModJar()).covers(loader, mcVersion);
	}

	/** Whether {@link #select} would mount an impl; a mount site that gets false reports through its loader's own error. */
	public static boolean covers(Class<?> outerClass, String loader, String mcVersion) throws IOException {
		return readHeader(JarUtils.getJarPath(outerClass)).covers(loader, mcVersion);
	}

	/**
	 * The warm-boot path: only a present stamp pays for reading the tiny header, and a hit never touches the manifest.
	 * The header owns version resolution even here, so a version this jar does not cover still crashes instead of
	 * silently reusing a stale stamp.
	 */
	private static Path warmHit(Path outerJar, String loader, String mcVersion, Path cacheDir) throws IOException {
		StampFields stamp = stamp(cacheDir).readUnlocked().orElse(null);
		if (stamp == null) return null;
		ImplManifest header = readHeader(outerJar);
		ImplManifest.Entry entry = header.entryFor(loader, mcVersion);
		if (!stampHits(cacheDir, stamp, header.digest(), entry)) return null;
		LOGGER.debug("AutoModpack impl cache hit for {} ({})", entry.id(), header.digest());
		return jarPath(cacheDir, header.digest(), entry.id());
	}

	private static ImplManifest readHeader(Path outerJar) throws IOException {
		try (ZipFile zip = new ZipFile(outerJar.toFile())) {
			return ImplManifest.parseHeader(readEntry(zip, outerJar, HEADER_ENTRY));
		}
	}

	private static byte[] readEntry(ZipFile zip, Path outerJar, String name) throws IOException {
		ZipEntry entry = zip.getEntry(name);
		if (entry == null) throw new IllegalStateException("Outer jar " + outerJar + " carries no " + name);
		return zip.getInputStream(entry).readAllBytes();
	}

	/** Whether the stamp and the content-keyed jar it names both describe this header digest and impl entry. */
	private static boolean stampHits(Path cacheDir, StampFields stamp, String digest, ImplManifest.Entry entry)
			throws IOException {
		if (!digest.equalsIgnoreCase(stamp.digest) || !entry.id().equals(stamp.entryId)
				|| !entry.sha1().equalsIgnoreCase(stamp.sha1) || stamp.length != entry.length()
				|| stamp.lastModifiedNanos == Long.MIN_VALUE) {
			return false;
		}
		Path jar = jarPath(cacheDir, digest, entry.id());
		if (!Files.exists(jar, LinkOption.NOFOLLOW_LINKS)) return false;
		BasicFileAttributes attrs = Files.readAttributes(jar, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		return attrs.isRegularFile() && !attrs.isSymbolicLink() && attrs.size() == entry.length()
				&& attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS) == stamp.lastModifiedNanos;
	}

	/** Content-keyed published jar name: a new solid or impl never collides with the file a sibling JVM may hold open. */
	private static Path jarPath(Path cacheDir, String digest, String entryId) {
		return cacheDir.resolve(digest.substring(0, DIGEST_PREFIX_LENGTH) + "-" + entryId + ".jar");
	}

	/** The cache stamp document: regenerable, so unusable bytes are set aside and cost one restage. */
	private static Durable.Rebuildable<StampFields> stamp(Path directory) {
		return Durable.rebuildable(directory.resolve(STAMP_FILE), StampFields.class, "Impl cache stamp", fields -> {
			if (fields.digest == null || fields.digest.isBlank()) {
				throw new IllegalArgumentException("Impl cache stamp carries no digest");
			}
			return fields;
		});
	}

	private static Path restage(Path outerJar, String loader, String mcVersion, Path cacheDir) throws IOException {
		Files.createDirectories(cacheDir);
		deleteQuietly(
				cacheDir.resolveSibling(cacheDir.getFileName() + LEGACY_STAGING_SUFFIX), "legacy impl staging tree");
		try (ZipFile zip = new ZipFile(outerJar.toFile())) {
			ImplManifest header = ImplManifest.parseHeader(readEntry(zip, outerJar, HEADER_ENTRY));
			ImplManifest manifest = ImplManifest.parse(readEntry(zip, outerJar, MANIFEST_ENTRY));
			requireSameIndex(header, manifest);
			ImplManifest.Entry entry = manifest.entryFor(loader, mcVersion);
			Path target = jarPath(cacheDir, manifest.digest(), entry.id());
			LOGGER.debug("AutoModpack impl cache miss - staging {} for digest {}", entry.id(), manifest.digest());
			if (!reusable(target, entry)) reconstruct(outerJar, zip, manifest, entry, cacheDir, target);
			publishStamp(cacheDir, manifest.digest(), entry, target);
			sweep(cacheDir, target);
			return target;
		}
	}

	/**
	 * The header is the warm-boot view of the manifest. Both ship in one jar and are written from the same entries, so a
	 * jar where they disagree is corrupt and crashes instead of letting the hit path and the restage path answer differently.
	 */
	private static void requireSameIndex(ImplManifest header, ImplManifest manifest) {
		if (!header.digest().equalsIgnoreCase(manifest.digest())) {
			throw new IllegalStateException(
					"Impl header digest " + header.digest() + " disagrees with impl/manifest.json digest "
							+ manifest.digest() + " - the outer jar is corrupt");
		}
		if (header.entries().size() != manifest.entries().size()) {
			throw new IllegalStateException(
					"Impl header carries " + header.entries().size() + " impls but impl/manifest.json carries "
							+ manifest.entries().size() + " - the outer jar is corrupt");
		}
		Map<String, ImplManifest.Entry> fullById = new HashMap<>(manifest.entries().size() * 2);
		for (ImplManifest.Entry entry : manifest.entries()) fullById.put(entry.id(), entry);
		for (ImplManifest.Entry head : header.entries()) {
			ImplManifest.Entry full = fullById.get(head.id());
			if (full == null || !full.covers().equals(head.covers()) || !full.sha1().equalsIgnoreCase(head.sha1())
					|| full.length() != head.length()) {
				throw new IllegalStateException(
						"Impl header entry " + head.id()
								+ " disagrees with impl/manifest.json - the outer jar is corrupt");
			}
		}
	}

	/** A complete published jar is reusable even when the stamp was lost before publication; its content-keyed name promises these bytes. */
	private static boolean reusable(Path target, ImplManifest.Entry entry) throws IOException {
		if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return false;
		BasicFileAttributes attrs = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		return attrs.isRegularFile() && !attrs.isSymbolicLink() && attrs.size() == entry.length()
				&& HashUtils.hashFile(target).equalsIgnoreCase(entry.sha1());
	}

	private static void reconstruct(
			Path outerJar,
			ZipFile zip,
			ImplManifest manifest,
			ImplManifest.Entry entry,
			Path cacheDir,
			Path target) throws IOException {
		ZipEntry solidEntry = zip.getEntry(SOLID_ENTRY);
		if (solidEntry == null) {
			throw new IllegalStateException("Outer jar " + outerJar + " carries no solid impl blob at " + SOLID_ENTRY);
		}
		Path temporary = target
				.resolveSibling("." + target.getFileName() + "." + UUID.randomUUID() + DurableFiles.TEMPORARY_SUFFIX);
		try {
			try (InputStream zstd = new ZstdInputStream(zip.getInputStream(solidEntry))) {
				String sha1 = reconstructJar(zstd, manifest, entry, temporary);
				if (!sha1.equalsIgnoreCase(entry.sha1())) {
					throw new IllegalStateException(
							"Impl " + entry.id() + " in " + outerJar.getFileName()
									+ " does not match its manifest SHA-1 - the outer jar is corrupt");
				}
			}
			FileTrees.forceFile(temporary);
			DurableFiles.replace(temporary, target);
			FileTrees.forceDirectory(cacheDir);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	private static void publishStamp(Path cacheDir, String digest, ImplManifest.Entry entry, Path jar)
			throws IOException {
		BasicFileAttributes attrs = Files.readAttributes(jar, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		StampFields stamp = new StampFields();
		stamp.digest = digest;
		stamp.entryId = entry.id();
		stamp.sha1 = entry.sha1();
		stamp.length = entry.length();
		stamp.lastModifiedNanos = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS);
		// The stamp is regenerable and its write is the publish point; the jar lives under a content-keyed name, so a
		// sibling JVM holding an older jar open never blocks this launch.
		DurableFiles.writeVolatile(
				cacheDir.resolve(STAMP_FILE), ConfigTools.GSON.toJson(stamp).getBytes(StandardCharsets.UTF_8));
	}

	/** Deletes impl jars this launch did not publish; a jar a sibling JVM still has open is left for a later launch. */
	private static void sweep(Path cacheDir, Path activeJar) {
		String activeName = activeJar.getFileName().toString();
		try (Stream<Path> files = Files.list(cacheDir)) {
			for (Path path : (Iterable<Path>) files::iterator) {
				String name = path.getFileName().toString();
				if (name.equals(activeName)
						|| (!name.endsWith(".jar") && !name.endsWith(DurableFiles.TEMPORARY_SUFFIX))) {
					continue;
				}
				try {
					Files.deleteIfExists(path);
				} catch (IOException locked) {
					LOGGER.debug(
							"Keeping {} until a later launch; a sibling JVM still holds it ({})", name,
							locked.toString());
				}
			}
		} catch (IOException unreadable) {
			LOGGER.debug(
					"Could not sweep old impl jars in {}; a later launch will retry ({})", cacheDir,
					unreadable.toString());
		}
	}

	private static void deleteQuietly(Path path, String description) {
		try {
			FileTrees.delete(path);
		} catch (IOException locked) {
			LOGGER.debug("Keeping the {} at {} until a later launch ({})", description, path, locked.toString());
		}
	}

	/**
	 * Streams the solid once, buffering only the blobs this target needs, then rebuilds the target's STORED jar
	 * byte-for-byte as the build's TightZipWriter wrote it. The jar length and SHA-1 are checked against the manifest,
	 * so a wrong blob, a truncated solid or a writer drift fails the launch instead of mounting a broken impl.
	 */
	private static String reconstructJar(
			InputStream solid,
			ImplManifest manifest,
			ImplManifest.Entry entry,
			Path stagedJar) throws IOException {
		int[] blobLengths = manifest.blobs();
		List<String> paths = manifest.paths();
		List<ImplManifest.EntryRef> refs = entry.entries();
		boolean[] needed = new boolean[blobLengths.length];
		for (ImplManifest.EntryRef ref : refs) needed[ref.blobIndex()] = true;

		byte[][] payloads = new byte[blobLengths.length][];
		byte[] skipBuffer = new byte[STREAM_BUFFER_BYTES];
		for (int index = 0; index < blobLengths.length; index++) {
			int length = blobLengths[index];
			if (needed[index]) {
				byte[] payload = new byte[length];
				readFully(solid, payload, "blob " + index + " of impl " + entry.id());
				payloads[index] = payload;
			} else {
				skipFully(solid, length, skipBuffer, "blob " + index + " of impl " + entry.id());
			}
		}
		if (solid.read() != -1) {
			throw new IllegalStateException(
					"Solid impl blob carries trailing bytes after " + blobLengths.length + " blobs");
		}

		MessageDigest digest = HashUtils.newSha1Digest();
		try (OutputStream out = new DigestOutputStream(
				new BufferedOutputStream(Files.newOutputStream(stagedJar)), digest)) {
			writeStoredJar(out, paths, refs, payloads, entry.id());
		}
		long length = Files.size(stagedJar);
		if (length != entry.length()) {
			throw new IllegalStateException(
					"Impl " + entry.id() + " reconstructed to " + length + " bytes but the manifest says "
							+ entry.length());
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	private static void writeStoredJar(
			OutputStream out,
			List<String> paths,
			List<ImplManifest.EntryRef> refs,
			byte[][] payloads,
			String implId) throws IOException {
		if (refs.size() > 0xFFFF) {
			throw new IllegalStateException(
					"Impl " + implId + " carries " + refs.size() + " entries, too many for a non-ZIP64 jar");
		}
		List<StoredRecord> records = new ArrayList<>(refs.size());
		long offset = 0L;
		for (ImplManifest.EntryRef ref : refs) {
			String path = paths.get(ref.pathIndex());
			byte[] payload = payloads[ref.blobIndex()];
			if (payload == null) {
				throw new IllegalStateException(
						"Impl " + implId + " references blob " + ref.blobIndex() + " it did not buffer");
			}
			byte[] name = path.getBytes(StandardCharsets.UTF_8);
			int flags = name.length != path.length() ? 0x0800 : 0;
			long crc = crc32(payload);
			ByteBuffer local = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
			local.putInt(0x04034B50);
			local.putShort((short) 20);
			local.putShort((short) flags);
			local.putShort((short) ZipEntry.STORED);
			local.putShort((short) 0);
			local.putShort((short) 0x0021);
			local.putInt((int) crc);
			local.putInt(payload.length);
			local.putInt(payload.length);
			local.putShort((short) name.length);
			local.putShort((short) 0);
			out.write(local.array());
			out.write(name);
			out.write(payload);
			records.add(new StoredRecord(name, flags, crc, payload.length, offset));
			offset += 30L + name.length + payload.length;
		}
		long centralStart = offset;
		long centralSize = 0L;
		for (StoredRecord record : records) {
			ByteBuffer central = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN);
			central.putInt(0x02014B50);
			central.putShort((short) 20);
			central.putShort((short) 20);
			central.putShort((short) record.flags());
			central.putShort((short) ZipEntry.STORED);
			central.putShort((short) 0);
			central.putShort((short) 0x0021);
			central.putInt((int) record.crc());
			central.putInt(record.size());
			central.putInt(record.size());
			central.putShort((short) record.name().length);
			central.putShort((short) 0);
			central.putShort((short) 0);
			central.putShort((short) 0);
			central.putShort((short) 0);
			central.putInt(0);
			central.putInt((int) record.localHeaderOffset());
			out.write(central.array());
			out.write(record.name());
			centralSize += 46L + record.name().length;
		}
		ByteBuffer eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
		eocd.putInt(0x06054B50);
		eocd.putShort((short) 0);
		eocd.putShort((short) 0);
		eocd.putShort((short) records.size());
		eocd.putShort((short) records.size());
		eocd.putInt((int) centralSize);
		eocd.putInt((int) centralStart);
		eocd.putShort((short) 0);
		out.write(eocd.array());
	}

	private static long crc32(byte[] payload) {
		CRC32 crc = new CRC32();
		crc.update(payload, 0, payload.length);
		return crc.getValue();
	}

	private static void readFully(InputStream in, byte[] target, String what) throws IOException {
		int offset = 0;
		while (offset < target.length) {
			int read = in.read(target, offset, target.length - offset);
			if (read < 0) throw new IllegalStateException("Solid impl blob ended early while reading " + what);
			offset += read;
		}
	}

	private static void skipFully(InputStream in, int length, byte[] buffer, String what) throws IOException {
		int remaining = length;
		while (remaining > 0) {
			int read = in.read(buffer, 0, Math.min(buffer.length, remaining));
			if (read < 0) throw new IllegalStateException("Solid impl blob ended early while skipping " + what);
			remaining -= read;
		}
	}

	private record StoredRecord(byte[] name, int flags, long crc, int size, long localHeaderOffset) {}

	/**
	 * The persisted cache stamp: the manifest digest and single impl id this tree was staged for. Regenerable, so a corrupt one is set aside and costs one restage. Document class, not record: this graph lands on disk
	 * where the game's Gson
	 * cannot read records.
	 */
	public static class StampFields {
		public String digest = "";
		public String entryId = "";
		public String sha1 = "";
		public long length = -1L;
		public long lastModifiedNanos = Long.MIN_VALUE;
	}
}
