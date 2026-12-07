package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;

class ClientConfigStoreTest {
	@TempDir
	Path dir;

	@Test
	void adoptingAMissingFileKeepsADocument() throws Exception {
		Path file = dir.resolve("client.toml");
		ClientConfigStore store = new ClientConfigStore(file);
		store.adopt(TomlConfigs.readOrCreate(file, ClientConfigFieldsV3.class, ClientConfigFieldsV3::new));
		Files.delete(file);
		store.adoptFromDisk();
		assertNotNull(store.current());
	}
}
