package pl.skidam.automodpack_core.utils;

import java.nio.file.Path;

import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.GenerationJsons;
import pl.skidam.automodpack_core.config.Rc7DocumentMigration;

public class ModpackContentTools {
	/** Reads one head document: a mirror holds the server's bytes verbatim behind its etag, so an rc.7 shape converts at read instead of converging on disk. */
	public static GenerationJsons.HeadDocumentFields readHeadDocument(Path path) {
		return ConfigTools.read(path, GenerationJsons.HeadDocumentFields.class, Rc7DocumentMigration::headDocument).orElse(null);
	}
}
