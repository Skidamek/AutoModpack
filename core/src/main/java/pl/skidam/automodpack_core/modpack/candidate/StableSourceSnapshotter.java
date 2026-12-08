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
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModEnvironment;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.utils.HashUtils;

public final class StableSourceSnapshotter {
	private static final Logger LOGGER = LogManager.getLogger(StableSourceSnapshotter.class);

	private final CopyOperation copyOperation;

	public StableSourceSnapshotter() {
		this(HashUtils::copyAndSha1);
	}

	StableSourceSnapshotter(CopyOperation copyOperation) {
		this.copyOperation = Objects.requireNonNull(copyOperation);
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
			if (exclusion != null) return new Snapshot(null, exclusion, null, null, true, false);

			String sha1 = fileCache != null ? fileCache.getOrComputeHash(source.sourcePath())
					: HashUtils.hashFile(source.sourcePath());
			if (!beforeFingerprint.equals(FileCache.fingerprint(source.sourcePath()))) {
				throw new CandidateBuildException("Source changed while being snapshotted: " + source.sourcePath());
			}

			JarFacts inspection = modFileCache == null ? JarFacts.inspect(source.sourcePath(), fileCache)
					: modFileCache.inspect(source.sourcePath(), fileCache);
			if (isSelfFile(inspection)) return Snapshot.SKIPPED;
			ModEnvironment environment = inspection.environment();
			boolean clientMayBeAbsent = inspection.clientMayBeAbsent();
			exclusion = expectedContentExclusion(autoExcludeServerMods, inspection);
			if (exclusion != null) {
				return new Snapshot(null, exclusion, null, environment, clientMayBeAbsent, inspection.mod());
			}
			boolean lookup = ModpackContentType.needsPlatformLookup(source.logicalPath());
			// A changed file is read once cold per need: the identity hash first, then the staging copy; the murmur
			// rides the staged bytes - page-warm and proven equal by the copy's own SHA-1 - instead of re-reading the source.
			if (!materializeMissing) {
				return new Snapshot(
						groupFile(source, before, sha1, lookup ? sourceMurmur(source, fileCache) : null, fileCache),
						null, null, environment, clientMayBeAbsent, inspection.mod());
			}
			if (trustedObject(objectStoreDirectory, sha1, before.size(), fileCache)) {
				return new Snapshot(
						groupFile(source, before, sha1, lookup ? sourceMurmur(source, fileCache) : null, fileCache),
						null, null, environment, clientMayBeAbsent, inspection.mod());
			}

			FileTrees.createManagedDirectory(stagingDirectory, "staging directory");
			staged = Files.createTempFile(stagingDirectory, "snapshot-", stagingSuffix(source.sourcePath()));
			String copiedSha1 = copyOperation.copy(source.sourcePath(), staged);
			FileTrees.forceFile(staged);
			if (!beforeFingerprint.equals(FileCache.fingerprint(source.sourcePath()))) {
				throw new CandidateBuildException("Source changed while being snapshotted: " + source.sourcePath());
			}
			long size = Files.size(staged);
			if (size != before.size()) {
				throw new IOException("Staged snapshot size does not match stable source size: " + source.sourcePath());
			}
			if (copiedSha1 == null || !sha1.equalsIgnoreCase(copiedSha1)) {
				throw new IOException("Staged snapshot SHA-1 does not match source identity: " + source.sourcePath());
			}
			String murmur = null;
			if (lookup) {
				murmur = HashUtils.getCurseforgeMurmurHash(staged);
				if (fileCache != null && murmur != null) fileCache.publishMurmur(source.sourcePath(), murmur);
			}
			return new Snapshot(
					groupFile(source, before, sha1, murmur, fileCache), null, new StagedObject(sha1, size, staged),
					environment, clientMayBeAbsent, inspection.mod());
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

	private static GroupManifest.GroupFile groupFile(
			CandidateSource source,
			FileCache.StatSnapshot before,
			String sha1,
			String murmur,
			FileCache fileCache) throws IOException {
		if (murmur == null && ModpackContentType.needsPlatformLookup(source.logicalPath()) && fileCache != null) {
			murmur = sourceMurmur(source, fileCache);
		}
		return new GroupManifest.GroupFile(before.size(), false, sha1, murmur);
	}

	private static String sourceMurmur(CandidateSource source, FileCache fileCache) throws IOException {
		return fileCache != null ? fileCache.getOrComputeMurmur(source.sourcePath())
				: HashUtils.getCurseforgeMurmurHash(source.sourcePath());
	}

	private static boolean trustedObject(Path objectStoreDirectory, String sha1, long size, FileCache cache) {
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
	 * Best-effort drop of jars a joining client must not run: Fabric {@code environment: server}, or Forge
	 * {@code IGNORE_SERVER_VERSION}. A minecraft/forge/neoforge dependency {@code side} is not a signal, because those jars still
	 * load on the client. A Forge jar on MATCH_VERSION stays even when another signal looks server-only.
	 */
	private static Exclusion expectedContentExclusion(boolean autoExcludeServerMods, JarFacts inspection) {
		if (!autoExcludeServerMods) return null;
		if (!inspection.clientMayBeAbsent()) return null;
		if (inspection.environment() != ModEnvironment.SERVER && !inspection.declaresServerOnly()) return null;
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

	@FunctionalInterface
	interface CopyOperation {
		String copy(Path source, Path staged) throws IOException;
	}

	public record Snapshot(
			GroupManifest.GroupFile file,
			Exclusion exclusion,
			StagedObject object,
			ModEnvironment environment,
			boolean clientMayBeAbsent,
			boolean mod) {
		/** The source is neither a candidate nor an exclusion event; it never reaches any report. */
		public static final Snapshot SKIPPED = new Snapshot(null, null, null, null, true, false);
	}

	public record Exclusion(ExcludedCandidate.Reason reason, String message) {}
}
