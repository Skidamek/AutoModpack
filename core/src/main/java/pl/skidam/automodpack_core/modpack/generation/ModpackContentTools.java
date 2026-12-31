package pl.skidam.automodpack_core.modpack.generation;

import java.io.IOException;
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
	 * Reads one fetched head with its policy bytes. They come from the parsed tree, before any rc.7 conversion, because
	 * writing the bound classes back would drop a newer server's fields and change the hash. Null when the file is absent.
	 */
	public static FetchedHead readFetchedHead(Path path) throws IOException {
		AtomicReference<byte[]> policy = new AtomicReference<>();
		FetchedHead fetched = ConfigTools.read(path, GenerationJsons.HeadDocumentFields.class, document -> {
			JsonElement served = document.get("policy");
			if (served != null) policy.set(ConfigTools.GSON.toJson(served).getBytes(StandardCharsets.UTF_8));
			LegacyPolicyMigration.headDocument(document);
		}).map(head -> new FetchedHead(head, policy.get())).orElse(null);
		if (fetched != null) HeadSha512.validateMap(fetched.head());
		return fetched;
	}
}
