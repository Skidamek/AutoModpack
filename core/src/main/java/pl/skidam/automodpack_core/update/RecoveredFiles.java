package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.UUID;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.OsPaths;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Human-facing recovered copies at {@code automodpack/recovered/{dir}/{stem}-{claim8}{ext}}: original folders stay, and
 * the claim is part of the file name so two preserved files that shared a live path never collide.
 */
public final class RecoveredFiles {
	private static final Logger LOGGER = LogManager.getLogger(RecoveredFiles.class);
	private static final int CLAIM_NAME = 8;
	private RecoveredFiles() {}

	public static Path directory(ClientStorage storage) {
		return Objects.requireNonNull(storage, "storage").recoveredDirectory();
	}

	public static Path path(ClientStorage storage, String originalPath, String claimId) {
		Path root = directory(storage);
		Path destination = LogicalPath.resolve(root, claimed(originalPath, claimId)).normalize();
		if (!destination.startsWith(root)) {
			throw new IllegalArgumentException("Recovered copy escaped the recovered folder: " + originalPath);
		}
		return destination;
	}

	/** {@code originalPath} with the claim in its file name, so two versions of one file get a path each. */
	static String claimed(String originalPath, String claimId) {
		String canonical = LogicalPath.requireCanonical(originalPath);
		String claim = "-" + HashUtils.normalizeSha1(claimId).substring(0, CLAIM_NAME);
		int name = canonical.lastIndexOf('/') + 1;
		int dot = canonical.lastIndexOf('.');
		return dot <= name ? canonical + claim : canonical.substring(0, dot) + claim + canonical.substring(dot);
	}

	public static Path destination(ClientStorage storage, String originalPath, String claimId) throws IOException {
		Path destination = path(storage, originalPath, claimId);
		FileTrees.requireNoSymbolicLinkDescendants(
				storage.gameDirectory(), destination, "recovered copy", FileTrees.RootTrust.PLAYER_CONFIGURED,
				storage.playerRedirects());
		OsPaths.requirePublishableFile(destination);
		return destination;
	}

	/** Keeps one deleted file under {@code recovered/} for the player, whether or not the store also holds its bytes. */
	public static Path keepFile(ClientStorage storage, Path source, String logicalPath, String sha1, long size)
			throws IOException {
		Path kept = destination(storage, logicalPath, sha1);
		if (FileIntegrity.matchesSize(kept, size)) return kept;
		copy(source, kept);
		LOGGER.warn("Archived {} as {}", source, kept);
		return kept;
	}

	private static void copy(Path source, Path destination) throws IOException {
		Files.createDirectories(destination.getParent());
		Path temporary = destination.resolveSibling(
				"." + destination.getFileName() + "." + UUID.randomUUID() + DurableFiles.TEMPORARY_SUFFIX);
		try {
			Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
			FileTrees.forceFile(temporary);
			DurableFiles.replace(temporary, destination);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

}
