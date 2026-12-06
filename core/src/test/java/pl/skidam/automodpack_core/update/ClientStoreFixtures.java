package pl.skidam.automodpack_core.update;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The client store fixtures shared by the split store tests; helpers here must stay behavior-identical for every user. */
final class ClientStoreFixtures {
	static final String FIRST_PACK = "abc1234";
	static final String SECOND_PACK = "def5678";

	private ClientStoreFixtures() {}

	static ClientStorage storage(Path temporaryDirectory) throws Exception {
		return storage(temporaryDirectory, "game", temporaryDirectory.resolve("data"));
	}

	static ClientStorage storage(Path temporaryDirectory, String gameName, Path dataDirectory) throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve(gameName), dataDirectory);
		Files.createDirectories(storage.modsDirectory());
		return storage;
	}

	static String sha1(String content) {
		return HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8));
	}

	static String store(ClientStorage storage, String content) throws Exception {
		return store(storage, content.getBytes(StandardCharsets.UTF_8));
	}

	static String store(ClientStorage storage, byte[] bytes) throws Exception {
		Path temporary = Files.createTempFile(storage.stagingDirectory(), "object-", ".tmp");
		Files.write(temporary, bytes);
		String hash = HashUtils.getHash(temporary);
		Path destination = storage.objectFile(hash);
		Files.createDirectories(destination.getParent());
		if (Files.exists(destination)) Files.delete(temporary);
		else Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
		return hash;
	}
}
