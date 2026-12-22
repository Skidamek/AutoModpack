package pl.skidam.automodpack_core.modpack.candidate;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;

import pl.skidam.automodpack_core.modpack.boot.ShippedMods;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;

public record ModpackCandidate(
		GroupManifest manifest,
		NavigableMap<String, StagedObject> objects,
		List<ExcludedCandidate> exclusions,
		ShippedMods shippedMods) implements AutoCloseable {
	public ModpackCandidate(GroupManifest manifest, NavigableMap<String, StagedObject> objects,
			List<ExcludedCandidate> exclusions) {
		this(manifest, objects, exclusions, ShippedMods.NONE);
	}

	public ModpackCandidate {
		TreeMap<String, StagedObject> stagedObjects = new TreeMap<>();
		if (objects != null) {
			for (var entry : objects.entrySet()) {
				String sha1 = entry.getKey().toLowerCase(Locale.ROOT);
				if (stagedObjects.containsKey(sha1)) {
					throw new IllegalArgumentException("Duplicate staged object SHA-1: " + sha1);
				}
				StagedObject object = Objects.requireNonNull(entry.getValue());
				if (!sha1.equals(object.sha1())) {
					throw new IllegalArgumentException("Staged object key does not match SHA-1");
				}
				stagedObjects.put(sha1, object);
			}
		}
		objects = Collections.unmodifiableNavigableMap(stagedObjects);
		exclusions = exclusions == null ? List.of() : exclusions.stream().sorted().toList();
	}

	@Override
	public void close() throws IOException {
		IOException failure = null;
		for (StagedObject object : objects.values()) {
			try {
				object.delete();
			} catch (IOException e) {
				if (failure == null) failure = e;
				else failure.addSuppressed(e);
			}
		}
		if (failure != null) throw failure;
	}
}
