package pl.skidam.automodpack_core.modpack.candidate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.fs.OsPaths;
import pl.skidam.automodpack_core.fs.Sha512Cache;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModEnvironment;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;

public final class StableSourceSnapshotter {
	private static final Logger LOGGER = LogManager.getLogger(StableSourceSnapshotter.class);

	private final ContentStager contentStager;

	public StableSourceSnapshotter() {
		this(HashUtils::copyAndDigest);
	}

	StableSourceSnapshotter(ContentStager contentStager) {
		this.contentStager = Objects.requireNonNull(contentStager);
	}

	public Snapshot snapshot(
			CandidateSource source,
			boolean autoExcludeServerMods,
			Path stagingDirectory,
			FileCache fileCache,
			ModFileCache modFileCache,
			Path objectStoreDirectory,
			boolean materializeMissing) throws CandidateBuildException {
		Path staged = null;
		try {
			FileCache.StatSnapshot before = FileCache.statSnapshot(source.sourcePath());
			if (before.symbolicLink()) throw new IOException("Symbolic links are not allowed");
			if (!before.regularFile()) throw new IOException("Source is not a regular file");
			FileCache.FileFingerprint beforeFingerprint = before.fingerprint();
			Exclusion exclusion = expectedPathExclusion(source);
			if (exclusion != null) return new Snapshot(null, exclusion, null, null);

			String sha1;
			String sourceSha512 = null;
			boolean recordSourceSha512 = false;
			if (fileCache != null) {
				sha1 = fileCache.getOrComputeHash(source.sourcePath());
				if (fileCache.sha512Cache() != null) {
					sourceSha512 = fileCache.sha512Cache().getSha512ImmutableCachedOnly(source.sourcePath(), sha1);
					if (sourceSha512 == null) {
						HashUtils.ContentDigests digests = HashUtils.digestBoth(source.sourcePath());
						if (!sha1.equalsIgnoreCase(digests.sha1())) {
							throw new SourceChangedException(source.sourcePath());
						}
						sourceSha512 = digests.sha512();
						recordSourceSha512 = true;
					}
				}
			} else {
				HashUtils.ContentDigests digests = HashUtils.digestBoth(source.sourcePath());
				sha1 = digests.sha1();
				sourceSha512 = digests.sha512();
			}
			if (!beforeFingerprint.equals(FileCache.fingerprint(source.sourcePath()))) {
				throw new SourceChangedException(source.sourcePath());
			}
			if (recordSourceSha512) {
				fileCache.sha512Cache().recordImmutable(source.sourcePath(), beforeFingerprint, sha1, sourceSha512);
			}

			JarFacts inspection = modFileCache == null ? JarFacts.inspect(source.sourcePath(), fileCache)
					: modFileCache.inspect(source.sourcePath(), fileCache);
			if (isSelfFile(inspection)) return Snapshot.SKIPPED;
			exclusion = expectedContentExclusion(autoExcludeServerMods, inspection);
			if (exclusion != null) return new Snapshot(null, exclusion, null, inspection);
			boolean lookup = ModpackContentType.needsPlatformLookup(source.logicalPath());
			// A changed file is read once cold per need: the identity hash first, then the staging copy; the murmur
			// rides the staged bytes - page-warm and proven equal by the copy's own SHA-1 - instead of re-reading the source.
			if (!materializeMissing || trustedObject(
					objectStoreDirectory, sha1, sourceSha512, source.logicalPath(), before.size(), fileCache)) {
				return new Snapshot(
						groupFile(before, sha1, lookup ? sourceMurmur(source, fileCache) : null), null, null,
						inspection);
			}

			FileTrees.createManagedDirectory(stagingDirectory, "staging directory");
			staged = Files.createTempFile(stagingDirectory, "snapshot-", stagingSuffix(source.sourcePath()));
			HashUtils.CopiedContent copied = contentStager.copyAndDigest(source.sourcePath(), staged);
			FileTrees.forceFile(staged);
			if (!beforeFingerprint.equals(FileCache.fingerprint(source.sourcePath()))) {
				throw new SourceChangedException(source.sourcePath());
			}
			if (copied.size() != before.size() || Files.size(staged) != before.size()) {
				throw new IOException("Staged snapshot size does not match stable source size: " + source.sourcePath());
			}
			if (!sha1.equalsIgnoreCase(copied.sha1())) {
				throw new SourceChangedException(source.sourcePath());
			}
			long size = copied.size();
			String murmur = null;
			if (lookup) {
				murmur = fileCache != null ? fileCache.cachedMurmur(source.sourcePath(), sha1) : null;
				if (murmur == null) {
					murmur = fileCache != null ? fileCache.computeMurmur(staged, copied.nonWhitespaceLength())
							: HashUtils.getCurseforgeMurmurHash(staged, copied.nonWhitespaceLength());
					if (fileCache != null && murmur != null) {
						fileCache.publishMurmur(source.sourcePath(), sha1, copied.nonWhitespaceLength(), murmur);
					}
				}
			}
			return new Snapshot(
					groupFile(before, sha1, murmur), null, new StagedObject(sha1, size, staged, copied.sha512()),
					inspection);
		} catch (CandidateBuildException e) {
			delete(staged, e);
			throw e;
		} catch (Exception e) {
			CandidateBuildException failure = new CandidateBuildException(
					"Failed to snapshot stable source " + source.sourcePath(), e);
			delete(staged, failure);
			throw failure;
		}
	}

	private static GroupManifest.GroupFile groupFile(FileCache.StatSnapshot before, String sha1, String murmur) {
		return new GroupManifest.GroupFile(before.size(), false, sha1, murmur);
	}

	private static String sourceMurmur(CandidateSource source, FileCache fileCache) throws IOException {
		return fileCache != null ? fileCache.getOrComputeMurmur(source.sourcePath())
				: HashUtils.getCurseforgeMurmurHash(source.sourcePath());
	}

	private static boolean trustedObject(
			Path objectStoreDirectory,
			String sha1,
			String expectedSha512,
			String logicalPath,
			long size,
			FileCache cache) throws Sha1CollisionException {
		if (objectStoreDirectory == null) return false;
		Path object;
		try {
			object = DataRootResolver.objectFile(objectStoreDirectory, sha1);
		} catch (IllegalArgumentException e) {
			return false;
		}
		if (!FileIntegrity.matchesNamed(object, size, sha1, cache)) {
			if (Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
				LOGGER.warn(
						"Immutable object {} no longer matches its Git-stat tripwire; restaging from source", object);
			}
			return false;
		}
		if (expectedSha512 != null) {
			try {
				Sha512Cache sha512 = cache == null ? null : cache.sha512Cache();
				String storedSha512 = sha512 != null ? sha512.getOrComputeSha512Immutable(object)
						: HashUtils.sha512File(object);
				if (!expectedSha512.equalsIgnoreCase(storedSha512)) {
					throw new Sha1CollisionException(
							"File " + logicalPath + " shares SHA-1 " + sha1
									+ " with a different file already in the object store",
							sha1, expectedSha512, storedSha512, logicalPath, object);
				}
			} catch (Sha1CollisionException collision) {
				throw collision;
			} catch (IOException unreadable) {
				LOGGER.warn("Could not read SHA-512 of stored object {}; restaging from source", object, unreadable);
				return false;
			}
		}
		return true;
	}

	private static Exclusion expectedPathExclusion(CandidateSource source) {
		String logicalPath = source.logicalPath();
		// Correctness tier, always enforced and not expressible as admin rules: Windows clients cannot create these names,
		// and the AutoModpack namespace belongs to the mod's own update flow.
		if (logicalPath.equals("automodpack") || logicalPath.startsWith("automodpack/")) {
			return new Exclusion(
					ExcludedCandidate.Reason.INTERNAL_FILE, "AutoModpack internal content is never published");
		}
		for (Path component : Path.of(logicalPath)) {
			if (OsPaths.isReservedWindowsDeviceName(component.toString())) {
				return new Exclusion(
						ExcludedCandidate.Reason.RESERVED_WINDOWS_NAME,
						"'" + component + "' cannot be created on Windows clients");
			}
		}
		return null;
	}

	/**
	 * The AutoModpack jar itself never becomes a candidate; clients receive it through the bootstrap flow, so it is not an
	 * exclusion event either. A file the inspection already answered carries its own ids, so this reopens nothing.
	 */
	private static boolean isSelfFile(JarFacts inspection) {
		return inspection.hasMetadata() && ModpackPathPolicy.isSelfMod(inspection.ids());
	}

	/**
	 * Drops Fabric {@code environment: server}, which Fabric never loads on a client. Forge {@code IGNORE_SERVER_VERSION} and a
	 * dependency {@code side} are not signals: those jars still load on the client, and libraries and client mods declare them.
	 */
	private static Exclusion expectedContentExclusion(boolean autoExcludeServerMods, JarFacts inspection) {
		if (!autoExcludeServerMods) return null;
		if (inspection.environment() != ModEnvironment.SERVER) return null;
		return new Exclusion(ExcludedCandidate.Reason.SERVER_SIDE_MOD, "detected as a server-side mod");
	}

	private static String stagingSuffix(Path source) {
		String name = source.getFileName().toString();
		return JarUtils.hasJarExtension(name) ? ".jar" : ".staged";
	}

	private static void delete(Path path, CandidateBuildException failure) {
		if (path == null) return;
		try {
			Files.deleteIfExists(path);
		} catch (IOException e) {
			failure.addSuppressed(e);
		}
	}

	public record Snapshot(GroupManifest.GroupFile file, Exclusion exclusion, StagedObject object, JarFacts facts) {
		/** The source is neither a candidate nor an exclusion event; it never reaches any report. */
		public static final Snapshot SKIPPED = new Snapshot(null, null, null, null);
	}

	public record Exclusion(ExcludedCandidate.Reason reason, String message) {}
}
