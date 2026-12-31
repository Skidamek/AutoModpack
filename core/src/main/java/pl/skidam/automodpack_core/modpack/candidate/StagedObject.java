package pl.skidam.automodpack_core.modpack.candidate;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.utils.HashUtils;

/** A verified temporary snapshot that is owned by a {@link ModpackCandidate} until promotion. */
public record StagedObject(String sha1, long size, Path stagedPath, String sha512) {
	public StagedObject(String sha1, long size, Path stagedPath) {
		this(sha1, size, stagedPath, null);
	}

	public StagedObject {
		if (!HashUtils.isSha1(sha1)) throw new IllegalArgumentException("Invalid staged object SHA-1");
		if (size < 0) throw new IllegalArgumentException("Staged object size cannot be negative");
		if (sha512 != null && !HashUtils.isSha512(sha512)) {
			throw new IllegalArgumentException("Invalid staged object SHA-512");
		}
		sha1 = HashUtils.normalizeSha1(sha1);
		sha512 = sha512 == null ? null : HashUtils.normalizeSha512(sha512);
		stagedPath = Objects.requireNonNull(stagedPath).toAbsolutePath().normalize();
	}

	public void delete() throws IOException {
		ImmutableFiles.deleteIfExists(stagedPath);
	}
}
