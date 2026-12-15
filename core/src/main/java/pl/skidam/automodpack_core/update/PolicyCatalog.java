package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.LegacyPolicyMigration;

/** Reads validated policy documents from one client CAS. */
final class PolicyCatalog {
	private PolicyCatalog() {}

	static GroupManifest read(ClientStorage storage, String policySha1) throws IOException {
		String hash = ClientObjectStore.normalizeHash(policySha1);
		Path object = storage.objectFile(hash);
		if (!Files.exists(object, LinkOption.NOFOLLOW_LINKS)) {
			throw new MissingGenerationContentException("Client policy document is missing: " + hash);
		}
		if (Files.isSymbolicLink(object) || !Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Client policy document is not a regular file: " + object);
		}
		try {
			ModpackJsons.CompleteModpackContentFields fields = ConfigTools.read(
					object, ModpackJsons.CompleteModpackContentFields.class, LegacyPolicyMigration::policyDocument)
					.orElseThrow(() -> new IOException("Client policy document is empty: " + object));
			return GroupManifestValidator.validate(fields);
		} catch (RuntimeException e) {
			if (e instanceof ConfigTools.ConfigException && e.getCause() instanceof IOException unreadable) {
				throw unreadable;
			}
			throw new IOException("Client policy document is invalid: " + object, e);
		}
	}
}
