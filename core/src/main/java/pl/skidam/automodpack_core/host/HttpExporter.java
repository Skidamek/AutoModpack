package pl.skidam.automodpack_core.host;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.OsPaths;
import pl.skidam.automodpack_core.modpack.Refusal;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.net.EndpointPaths;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.protocol.ContractRoutes;
import pl.skidam.automodpack_core.signing.HeadSignature;
import pl.skidam.automodpack_core.signing.SigningKeyStore;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Writes the URL-contract tree (head, journal, head.sig, objects/&lt;sha1&gt;) as byte-for-byte copies of the hosted files
 * plus the host's signature over them (with no TLS leaf, since the mirror's TLS is not this host's), ready for
 * any static HTTPS host. Objects the platforms still serve themselves are pruned unless {@code includeAll} or
 * {@code exportHttpIncludeAll} keeps them as the host-side backstop; the returned receipt carries the counts. Nothing
 * already in the target directory is ever deleted, so stale objects from old generations may accumulate there; the
 * operator owns the directory. Orthogonal to hosting: works in every connection mode.
 */
public final class HttpExporter {
	private static final Logger LOGGER = LogManager.getLogger(HttpExporter.class);

	private final Path serverRoot;
	private final PlatformSourceLookup platformSourceLookup;
	private final SigningKeyStore signingKeys;

	public HttpExporter(Path serverRoot, PlatformSourceLookup platformSourceLookup, SigningKeyStore signingKeys) {
		this.serverRoot = serverRoot;
		this.platformSourceLookup = platformSourceLookup;
		this.signingKeys = signingKeys;
	}

	/** One export, over one hosting snapshot and one config snapshot; the caller holds the operation lease so the journal cannot be torn by a concurrent publish. */
	public Result export(
			Path targetDirectory,
			boolean includeAll,
			ServerConfigJsons.ServerConfigFieldsV3 config,
			GenerationHosting hosting) throws IOException {
		return export(targetDirectory, null, includeAll, config, hosting);
	}

	/**
	 * Same as {@link #export(Path, boolean, ServerConfigJsons.ServerConfigFieldsV3, GenerationHosting)}, writing
	 * {@code journal}, {@code head.sig}, and {@code head} into an optional subfolder under {@code targetDirectory}
	 * while keeping objects in {@code targetDirectory/objects/}.
	 */
	public Result export(
			Path targetDirectory,
			String documentsPathOverride,
			boolean includeAll,
			ServerConfigJsons.ServerConfigFieldsV3 config,
			GenerationHosting hosting) throws IOException {
		if (config != null && config.validateSecrets) {
			return new Result.Refused(
					new Refusal("The pack validates download secrets, which a public mirror cannot enforce", null));
		}
		String resolvedDocumentsPath;
		Path resolvedTarget = resolveTarget(targetDirectory);
		Path documentsTarget;
		try {
			resolvedDocumentsPath = EndpointPaths.normalize(documentsPathOverride);
			documentsTarget = resolveExportSubdirectory(resolvedTarget, resolvedDocumentsPath);
		} catch (IllegalArgumentException e) {
			return new Result.Refused(new Refusal("Invalid export documents path: " + e.getMessage(), e));
		}
		boolean exportEverything = includeAll || (config != null && config.exportHttpIncludeAll);
		Set<String> omitted = Set.of();
		if (!exportEverything && config != null && !config.fallbackDownloads) {
			FallbackPolicy policy = FallbackPolicy.resolve(hosting, platformSourceLookup);
			if (policy.problem() != null) {
				return new Result.Refused(new Refusal("Cannot export this pack: " + policy.problem(), null));
			}
			omitted = policy.omitted();
		} else if (!exportEverything) {
			omitted = platformServed(hosting);
		}
		return exportCopied(resolvedTarget, documentsTarget, resolvedDocumentsPath, exportEverything, omitted, hosting);
	}

	private Path resolveTarget(Path targetDirectory) {
		return (targetDirectory.isAbsolute() ? targetDirectory : serverRoot.resolve(targetDirectory)).normalize();
	}

	/** Resolves a validated documents path as a portable subdirectory under {@code root}, refusing Windows-unsafe names. */
	private static Path resolveExportSubdirectory(Path root, String normalizedPath) {
		if (normalizedPath == null || normalizedPath.isEmpty()) return root;
		Path current = root;
		for (String segment : normalizedPath.substring(1).split("/")) {
			if (segment.endsWith(".") || OsPaths.isReservedWindowsDeviceName(segment)) {
				throw new IllegalArgumentException("Unsafe directory segment for filesystem export: " + segment);
			}
			current = current.resolve(segment);
		}
		return current.normalize();
	}

	/** Builds platform lookup queries for every hosted object whose path is eligible for Modrinth/CurseForge lookup. */
	static List<PlatformSourceLookup.Query> platformQueries(GenerationHosting hosting) throws IOException {
		Map<String, Path> objects = new TreeMap<>();
		for (String key : hosting.asMap().keySet()) {
			if (isReservedDocument(key)) continue;
			if (!HashUtils.isSha1(key)) throw new IOException("Unexpected hosting key in the generation store: " + key);
			objects.put(HashUtils.normalizeSha1(key), hosting.get(key));
		}
		if (objects.isEmpty() || hosting.catalogue() == null) return List.of();
		// Only objects a client asks the platforms for may leave the mirror, which is the client's own path rule; the
		// staging pass already put each such file's murmur in the manifest, so no object is read again here.
		Map<String, String> murmurs = new TreeMap<>();
		for (GroupManifest.Group group : hosting.catalogue().manifest().groups().values()) {
			for (Map.Entry<String, GroupManifest.GroupFile> file : group.files().entrySet()) {
				String sha1 = HashUtils.normalizeSha1(file.getValue().sha1());
				if (!objects.containsKey(sha1) || !ModpackContentType.needsPlatformLookup(file.getKey())) continue;
				if (murmurs.get(sha1) == null) murmurs.put(sha1, file.getValue().murmur());
			}
		}
		List<PlatformSourceLookup.Query> queries = new ArrayList<>();
		for (Map.Entry<String, String> wanted : murmurs.entrySet()) {
			Path object = objects.get(wanted.getKey());
			queries.add(new PlatformSourceLookup.Query(wanted.getKey(), Files.size(object), object, wanted.getValue()));
		}
		return queries;
	}

	/** The objects a platform serves at their exact size; a failed round-trip exports every object. */
	private Set<String> platformServed(GenerationHosting hosting) throws IOException {
		List<PlatformSourceLookup.Query> queries = platformQueries(hosting);
		if (queries.isEmpty()) return Set.of();
		try {
			Map<String, Long> sizes = platformSourceLookup.platformSizes(queries);
			Set<String> served = new HashSet<>();
			for (PlatformSourceLookup.Query query : queries) {
				Long size = sizes.get(query.sha1());
				if (size != null && size == query.size()) served.add(query.sha1());
			}
			return served;
		} catch (RuntimeException e) {
			LOGGER.warn("Platform source resolution failed; exporting every object", e);
			return Set.of();
		}
	}

	/** Copies the snapshot's tree into the target: objects first, then journal, then the head - the commit pointer lands last. */
	private Result exportCopied(
			Path target,
			Path documentsTarget,
			String resolvedDocumentsPath,
			boolean exportEverything,
			Set<String> omittedObjects,
			GenerationHosting hosting) throws IOException {
		Path journalSource = hosting.get(GenerationHosting.JOURNAL_KEY);
		Path headSource = hosting.get(GenerationHosting.HEAD_DOCUMENT_KEY);
		byte[] journal = journalSource == null ? null : Files.readAllBytes(journalSource);
		byte[] head = headSource == null ? null : Files.readAllBytes(headSource);

		Files.createDirectories(target);
		int written = 0, omitted = 0, unresolvable = 0;
		for (Map.Entry<String, Path> entry : hosting.asMap().entrySet()) {
			String key = entry.getKey();
			// The reserved documents are written after every object, in Phase-A order below: a tree published by a
			// copy tool (aws s3 sync, rclone) serves its keys in write order, and the head is the commit pointer.
			if (isReservedDocument(key)) continue;
			Path destination;
			{
				String sha1 = HashUtils.normalizeSha1(key);
				if (omittedObjects.contains(sha1)) {
					omitted++;
					continue;
				}
				if (!exportEverything) unresolvable++;
				destination = target.resolve("objects").resolve(sha1);
			}
			Files.createDirectories(destination.getParent());
			// Objects are immutable and named by their hash, so an already-present file of any size is the same
			// bytes and the copy is skipped.
			if (Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)
					&& Files.size(destination) == Files.size(entry.getValue())) {
				written++;
				continue;
			}
			publish(
					destination,
					temporary -> Files.copy(entry.getValue(), temporary, StandardCopyOption.REPLACE_EXISTING));
			written++;
		}
		// Documents land after every object, journal before head. They are the opposite of objects: fixed-shape
		// bodies whose bytes change while their size stays, the one file whose freshness the mirror exists to
		// serve, so they are re-exported unconditionally - and a bucket synced with aws s3 sync or rclone serves
		// its keys in write order, so a client can never see the new head beside the old journal - the head is
		// the commit pointer of the whole tree and lands last.
		// The signature lands between them: it hashes the exact bytes written here, and the head still lands last.
		if (journal != null || head != null) Files.createDirectories(documentsTarget);
		if (journal != null) {
			publish(
					documentsTarget.resolve(GenerationHosting.JOURNAL_KEY),
					temporary -> Files.write(temporary, journal));
			written++;
		}
		if (journal != null && head != null) {
			byte[] signature = sign(head, journal);
			publish(
					documentsTarget.resolve(ContractRoutes.HEAD_SIGNATURE_KEY),
					temporary -> Files.write(temporary, signature));
			written++;
		}
		if (head != null) {
			publish(
					documentsTarget.resolve(GenerationHosting.HEAD_DOCUMENT_KEY),
					temporary -> Files.write(temporary, head));
			written++;
		}
		return new Result.Exported(written, omitted, unresolvable, resolvedDocumentsPath);
	}

	private byte[] sign(byte[] head, byte[] journal) throws IOException {
		try {
			return HeadSignature.sign(signingKeys.signer(), head, journal, "");
		} catch (GeneralSecurityException e) {
			throw new IOException("Cannot sign the exported head and journal", e);
		}
	}

	/** Publishes one exported file through a same-directory temporary and an atomic move, so a static host never serves a half-written copy. */
	private static void publish(Path destination, DurableFiles.TemporaryWriter writer) throws IOException {
		Path temporary = Files.createTempFile(destination.getParent(), ".export-", null);
		try {
			writer.write(temporary);
			DurableFiles.replace(temporary, destination);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	/** head/journal: served beside the content-addressed objects, exported to the target root or documents subfolder, never pruned. The waiting track is an object like any other. */
	private static boolean isReservedDocument(String key) {
		return key.equals(GenerationHosting.HEAD_DOCUMENT_KEY) || key.equals(GenerationHosting.JOURNAL_KEY);
	}

	public sealed interface Result permits Result.Exported, Result.Refused {

		record Exported(int exportedCount, int omittedCount, int unresolvableCount, String documentsPath)
				implements Result {
			public Exported {
				if (exportedCount < 0 || omittedCount < 0 || unresolvableCount < 0) {
					throw new IllegalArgumentException("Negative export count");
				}
				documentsPath = documentsPath == null ? "" : documentsPath;
			}

			public String receipt(String directory) {
				String docs = documentsPath.isEmpty() ? "" : " (documents in " + documentsPath + ")";
				String breakdown = omittedCount == 0 && unresolvableCount == 0 ? ""
						: " (" + omittedCount + " objects omitted: served by Modrinth/CurseForge; " + unresolvableCount
								+ " unresolvable → included)";
				return "Exported " + exportedCount + " files to " + directory + docs + breakdown;
			}
		}

		/** The export produced no tree; the refusal explains why. */
		record Refused(Refusal refusal) implements Result {
			public Refused {
				Objects.requireNonNull(refusal, "refusal");
			}
		}
	}
}
