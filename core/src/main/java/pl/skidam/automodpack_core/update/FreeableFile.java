package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;

/**
 * One stored file that freeing space would delete, under the path a pack version or a timeline point knows it by.
 * {@code modpackIds} names the packs that shipped it. A file nothing names any more sits under {@code unknown/}, by the id
 * of the mod it holds or else by its hash.
 */
public record FreeableFile(String path, String sha1, long size, Set<String> modpackIds) {
	private static final String UNKNOWN = "unknown/";
	private static final String PACK_RECORD = "modpack.json";

	public FreeableFile {
		modpackIds = Set.copyOf(modpackIds);
	}

	/** Names {@code objects}, the stored files about to go, sorted by path. */
	static List<FreeableFile> named(ClientStorage storage, Collection<Path> objects) throws IOException {
		Set<String> leaving = new HashSet<>();
		for (Path object : objects) leaving.add(DataRootResolver.objectHash(storage.objectsDirectory(), object));
		Map<String, String> paths = new HashMap<>();
		Map<String, Set<String>> packs = new HashMap<>();
		ClientGenerationCatalog catalog = new ClientGenerationCatalog(storage);
		for (String modpackId : catalog.allPackIds()) {
			for (var generation : catalog.retainedGenerations(modpackId)) {
				Map<String, String> shipped = new HashMap<>();
				ContentTree.fromManifest(generation.manifest()).files().forEach((path, files) -> {
					for (ContentRef file : files) shipped.putIfAbsent(file.sha1(), path);
				});
				shipped.putIfAbsent(generation.policySha1(), PACK_RECORD);
				shipped.forEach((sha1, path) -> {
					if (!leaving.contains(sha1)) return;
					paths.putIfAbsent(sha1, path);
					packs.computeIfAbsent(sha1, ignored -> new TreeSet<>()).add(modpackId);
				});
			}
		}
		for (var snapshot : ClientStateJournal.open(storage).entries()) {
			List<TrackedFile> known = new ArrayList<>(snapshot.tree().files());
			if (snapshot.replaced() != null) known.addAll(snapshot.replaced());
			for (TrackedFile file : known) {
				if (leaving.contains(file.sha1())) paths.putIfAbsent(file.sha1(), file.path());
			}
		}
		List<FreeableFile> files = new ArrayList<>();
		for (Path object : objects) {
			String sha1 = DataRootResolver.objectHash(storage.objectsDirectory(), object);
			String path = paths.get(sha1);
			files.add(
					new FreeableFile(
							path == null ? unknown(storage, object, sha1) : path, sha1, Files.size(object),
							packs.getOrDefault(sha1, Set.of())));
		}
		files.sort(Comparator.comparing(FreeableFile::path).thenComparing(FreeableFile::sha1));
		return List.copyOf(files);
	}

	private static String unknown(ClientStorage storage, Path object, String sha1) throws IOException {
		try (InputStream bytes = Files.newInputStream(object)) {
			if (bytes.read() != 'P' || bytes.read() != 'K') return UNKNOWN + sha1;
		}
		JarFacts facts = InstanceChanges.jarFacts(storage, sha1);
		return facts == null || !facts.hasMetadata() ? UNKNOWN + sha1 + ".zip" : UNKNOWN + facts.id() + ".jar";
	}

	/** Files by a path of their own each: versions of one file are told apart the way their saved copies are. */
	public static Map<String, FreeableFile> byOwnPath(List<FreeableFile> files) {
		Map<String, Integer> versions = new HashMap<>();
		for (FreeableFile file : files) versions.merge(file.path(), 1, Integer::sum);
		Map<String, FreeableFile> own = new HashMap<>();
		for (FreeableFile file : files) {
			own.put(
					versions.get(file.path()) == 1 ? file.path() : RecoveredFiles.claimed(file.path(), file.sha1()),
					file);
		}
		return Map.copyOf(own);
	}

	/** The files as the removals the file browser shows, filtered by pack where it filters by group elsewhere. */
	public static ChangeSet removals(Map<String, FreeableFile> files) {
		List<ChangeSet.Change> changes = new ArrayList<>();
		files.forEach(
				(path, file) -> changes.add(
						new ChangeSet.Change(
								path, ChangeSet.Kind.REMOVED,
								List.of(
										new ChangeSet.Occurrence(
												"cache", path, file.size(), file.size(), file.sha1(), null, null,
												List.copyOf(file.modpackIds()), List.of())))));
		return ChangeSet.of(changes);
	}
}
