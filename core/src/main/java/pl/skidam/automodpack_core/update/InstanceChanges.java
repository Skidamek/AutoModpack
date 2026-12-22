package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.StateHistory.FileDiff;

/**
 * A set of file changes the way a player thinks of them: mods by name, so a jar whose file name carries a new version is
 * one updated mod, then the config files and every other file by path.
 */
public record InstanceChanges(
		List<String> modsAdded,
		List<String> modsUpdated,
		List<String> modsRemoved,
		List<String> configs,
		List<String> otherFiles) {
	private static final String MODS = ModpackPathPolicy.MODS_ROOT + "/";
	private static final String CONFIG = "config/";

	public InstanceChanges {
		modsAdded = List.copyOf(modsAdded);
		modsUpdated = List.copyOf(modsUpdated);
		modsRemoved = List.copyOf(modsRemoved);
		configs = List.copyOf(configs);
		otherFiles = List.copyOf(otherFiles);
	}

	public int mods() {
		return modsAdded.size() + modsUpdated.size() + modsRemoved.size();
	}

	public boolean isEmpty() {
		return mods() == 0 && configs.isEmpty() && otherFiles.isEmpty();
	}

	/** What the stored jar {@code sha1} says about itself, or null when its bytes are gone. */
	static JarFacts jarFacts(ClientStorage storage, String sha1) throws IOException {
		Path object = storage.objectFile(sha1);
		JarFacts facts = storage.identity().mods.getCachedFactsOrNull(sha1, object);
		if (facts != null || !Files.isRegularFile(object)) return facts;
		return storage.identity().mods.inspect(object, sha1, storage.identity().files);
	}

	/** Names jars from the copies the timeline keeps. One reader serves a whole timeline, so each jar is looked up once. */
	static final class Reader {
		private record Mod(String id, String name) {}

		private final ClientStorage storage;
		private final Map<String, Mod> known = new HashMap<>();

		Reader(ClientStorage storage) {
			this.storage = storage;
		}

		InstanceChanges read(Collection<FileDiff> diffs) throws IOException {
			Map<String, Mod> names = new LinkedHashMap<>();
			Map<String, TreeSet<String>> before = new HashMap<>();
			Map<String, TreeSet<String>> after = new HashMap<>();
			TreeSet<String> configs = new TreeSet<>();
			TreeSet<String> otherFiles = new TreeSet<>();
			for (FileDiff diff : diffs) {
				TrackedFile present = diff.after() == null ? diff.before() : diff.after();
				if (!isMod(present.path())) {
					(present.path().startsWith(CONFIG) ? configs : otherFiles).add(present.path());
					continue;
				}
				if (diff.before() != null) hold(diff.before(), before, names);
				if (diff.after() != null) hold(diff.after(), after, names);
			}
			List<String> added = new ArrayList<>();
			List<String> updated = new ArrayList<>();
			List<String> removed = new ArrayList<>();
			for (Mod mod : names.values()) {
				TreeSet<String> had = before.get(mod.id());
				TreeSet<String> has = after.get(mod.id());
				if (had == null) {
					added.add(mod.name());
				} else if (has == null) {
					removed.add(mod.name());
				} else if (!had.equals(has)) {
					// A mod the pack took over from the player with the same bytes only moved.
					updated.add(mod.name());
				}
			}
			for (List<String> mods : List.of(added, updated, removed)) mods.sort(String.CASE_INSENSITIVE_ORDER);
			return new InstanceChanges(added, updated, removed, List.copyOf(configs), List.copyOf(otherFiles));
		}

		private void hold(TrackedFile file, Map<String, TreeSet<String>> side, Map<String, Mod> names)
				throws IOException {
			Mod mod = known.get(file.sha1());
			if (mod == null) {
				mod = read(file);
				known.put(file.sha1(), mod);
			}
			side.computeIfAbsent(mod.id(), ignored -> new TreeSet<>()).add(file.sha1());
			names.put(mod.id(), mod);
		}

		/** A jar without metadata, or whose bytes are gone, goes by its file name. */
		private Mod read(TrackedFile file) throws IOException {
			JarFacts facts = jarFacts(storage, file.sha1());
			if (facts == null || !facts.hasMetadata()) {
				String leaf = file.path().substring(file.path().lastIndexOf('/') + 1);
				return new Mod(file.path(), leaf);
			}
			return new Mod(facts.id(), facts.displayName());
		}

		private static boolean isMod(String path) {
			return path.startsWith(MODS) && JarUtils.hasJarExtension(path);
		}
	}
}
