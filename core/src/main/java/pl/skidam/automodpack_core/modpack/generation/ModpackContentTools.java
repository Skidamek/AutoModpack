package pl.skidam.automodpack_core.modpack.generation;

import java.nio.file.Path;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.group.LegacyPolicyMigration;

public class ModpackContentTools {
	/** Reads one head document: a mirror holds the server's bytes verbatim behind its etag, so an rc.7 shape converts at read instead of converging on disk. */
	public static GenerationJsons.HeadDocumentFields readHeadDocument(Path path) {
		return ConfigTools.read(path, GenerationJsons.HeadDocumentFields.class, LegacyPolicyMigration::headDocument)
				.orElse(null);
	}
}
