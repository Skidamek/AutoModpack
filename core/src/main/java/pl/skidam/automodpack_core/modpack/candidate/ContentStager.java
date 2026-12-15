package pl.skidam.automodpack_core.modpack.candidate;

import java.io.IOException;
import java.nio.file.Path;

import pl.skidam.automodpack_core.utils.HashUtils;

/** Copies a source into staging while proving its SHA-1 and CurseForge whitespace-stripped length in one pass. */
@FunctionalInterface
public interface ContentStager {
	HashUtils.CopiedContent copyAndDigest(Path source, Path staged) throws IOException;
}
