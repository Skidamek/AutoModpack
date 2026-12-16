package pl.skidam.automodpack_core.storage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import pl.skidam.automodpack_core.storage.DataRootResolver.Location;
import pl.skidam.automodpack_core.utils.HashUtils;

final class OwnershipFixtures {
	private OwnershipFixtures() {}

	static Set<String> snapshotSeenBy(Location location) throws Exception {
		Set<String> seen = new HashSet<>();
		SharedObjectOwnership.withGlobalReferences(location, "client", Set.of(), snapshot -> {
			seen.addAll(snapshot);
			return null;
		});
		return seen;
	}

	static Location location(Path temporaryDirectory, String instance) {
		Path root = temporaryDirectory.resolve("data");
		Path instancePath = temporaryDirectory.resolve(instance);
		return new Location(
				root, HashUtils.sha1(instancePath.toString().getBytes(StandardCharsets.UTF_8)), instancePath);
	}

	static String hash(String value) {
		return HashUtils.sha1(value.getBytes(StandardCharsets.UTF_8));
	}
}
