package pl.skidam.automodpack_core.modpack.generation;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonElement;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.group.LegacyPolicyMigration;

public class ModpackContentTools {
	/** Reads one head document: a mirror holds the server's bytes verbatim behind its etag, so an rc.7 shape converts at read instead of converging on disk. */
	public static GenerationJsons.HeadDocumentFields readHeadDocument(Path path) {
		return ConfigTools.read(path, GenerationJsons.HeadDocumentFields.class, LegacyPolicyMigration::headDocument)
				.orElse(null);
	}

	/** A head as the server sent it: {@code policy} is the document {@code policySha1} names, fields this build does not know included. */
	public record FetchedHead(GenerationJsons.HeadDocumentFields head, byte[] policy) {}

	/**
	 * Reads one fetched head with its policy bytes. Checks {@code requires} on the raw JSON tree before binding any
	 * class (so a new enum value cannot fail binding first), and reads policy bytes before any rc.7 conversion.
	 * Null when the file is absent.
	 */
	public static FetchedHead readFetchedHead(Path path) throws IOException {
		AtomicReference<byte[]> policy = new AtomicReference<>();
		FetchedHead fetched;
		try {
			fetched = ConfigTools.read(path, GenerationJsons.HeadDocumentFields.class, document -> {
				try {
					HeadRequires.check(document);
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
				JsonElement served = document.get("policy");
				if (served != null) policy.set(ConfigTools.GSON.toJson(served).getBytes(StandardCharsets.UTF_8));
				LegacyPolicyMigration.headDocument(document);
			}).map(head -> new FetchedHead(head, policy.get())).orElse(null);
		} catch (UncheckedIOException wrapped) {
			throw wrapped.getCause();
		}
		if (fetched != null) HeadSha512.validateMap(fetched.head());
		return fetched;
	}
}
