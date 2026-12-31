package pl.skidam.automodpack_core.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StorageLeftoversTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void v4LeftoversAndMigrationBackupsAreFlaggedWhileTheOwnedLayoutStaysSilent() throws IOException {
		Path automodpack = Files.createDirectories(temporaryDirectory.resolve("automodpack"));
		Files.createDirectories(automodpack.resolve("modpacks").resolve("My Pack"));
		Files.createDirectories(automodpack.resolve(".private"));
		Files.createFile(automodpack.resolve("automodpack-client.json"));
		Files.createFile(automodpack.resolve("automodpack-client.json.backup"));
		Files.createFile(automodpack.resolve("automodpack-content.json.temp"));
		Files.createFile(automodpack.resolve("automodpack-dummy-files.json"));
		Files.createFile(automodpack.resolve("automodpack-server.json.backup-2"));
		Files.createDirectories(automodpack.resolve("client").resolve("active"));
		Files.createFile(automodpack.resolve("client.toml"));
		Files.createFile(automodpack.resolve("self-update.json.corrupt-1d2e3f"));

		assertEquals(
				List.of(
						".private", "automodpack-client.json", "automodpack-client.json.backup",
						"automodpack-content.json.temp", "automodpack-dummy-files.json",
						"automodpack-server.json.backup-2", "modpacks"),
				StorageLeftovers.leftovers(automodpack, null));
	}

	@Test
	void corruptAsideRenamesStaySilent() throws IOException {
		Path automodpack = Files.createDirectories(temporaryDirectory.resolve("corrupt"));
		Files.createDirectories(automodpack.resolve("recovered"));
		Files.createFile(automodpack.resolve("self-update.json.corrupt-1d2e3f"));
		Files.createDirectories(automodpack.resolve("modpacks"));
		assertEquals(List.of("modpacks"), StorageLeftovers.leftovers(automodpack, null));
	}

	@Test
	void missingDirectoryHasNoLeftovers(@TempDir Path empty) throws IOException {
		assertEquals(List.of(), StorageLeftovers.leftovers(empty.resolve("automodpack"), null));
	}

	@Test
	void colocatedDataRootEntriesStaySilentWhileOtherDataRootsStillFlagThem() throws IOException {
		Path automodpack = Files.createDirectories(temporaryDirectory.resolve("colocated"));
		Files.createDirectories(automodpack.resolve("objects"));
		Files.createDirectories(automodpack.resolve("packs"));
		Files.createFile(automodpack.resolve("file-cache.bin"));
		Files.createFile(automodpack.resolve("sha512-cache.bin"));
		Files.createFile(automodpack.resolve("sha512-cache.bin.lock"));
		Files.createFile(automodpack.resolve("modrinth-sha512-cache.bin"));
		Files.createFile(automodpack.resolve("modrinth-sha512-cache.bin.lock"));
		Files.createFile(automodpack.resolve("known-hosts.json"));
		Files.createFile(automodpack.resolve("accepted-heads.json"));
		Files.createFile(automodpack.resolve("accepted-heads.json.lock"));
		Files.createFile(automodpack.resolve("automodpack-client.json"));

		assertEquals(List.of("automodpack-client.json"), StorageLeftovers.leftovers(automodpack, automodpack));
		assertEquals(
				List.of(
						"accepted-heads.json", "accepted-heads.json.lock", "automodpack-client.json", "file-cache.bin",
						"known-hosts.json", "modrinth-sha512-cache.bin", "modrinth-sha512-cache.bin.lock", "objects",
						"packs", "sha512-cache.bin", "sha512-cache.bin.lock"),
				StorageLeftovers.leftovers(automodpack, temporaryDirectory.resolve("other-data-root")));
	}
}
