package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The one-shot rc.1-rc.7 import of generated bundles. A bundle now belongs to the active pointer, so only the record
 * answering the active generation is imported and the rebuildable legacy records are removed once imported.
 */
final class GeneratedCopyLegacyImport {
	private GeneratedCopyLegacyImport() {}

	static void migrate(ClientStorage storage) throws IOException {
		Path sidecar = storage.gameDirectory().resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_FILE).normalize();
		Path tree = storage.gameDirectory().resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).normalize();
		if (!Files.exists(sidecar, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(tree, LinkOption.NOFOLLOW_LINKS)) {
			return;
		}
		ClientStorageMutation.run(storage, () -> {
			ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
			if (active != null && !HashUtils.isSha1(active.bundleSha1)) {
				Candidate chosen = choose(storage, active, sidecar, tree);
				if (chosen != null) {
					storage.stateFiles().attachBundle(active.modpackId, active.contentToken, chosen.sha1, chosen.size);
				}
			}
			Files.deleteIfExists(sidecar);
			FileTrees.delete(tree);
			return null;
		});
	}

	private record Candidate(String sha1, long size) {}

	private record Entry(String modpackId, String contentToken, String selectionDigest, String sha1, long size) {}

	private static Candidate choose(
			ClientStorage storage,
			ClientStorageJsons.ClientGenerationStateFields active,
			Path sidecar,
			Path tree) throws IOException {
		List<Entry> entries = new ArrayList<>(sidecar(sidecar));
		try (Stream<Path> packs = Files.isDirectory(tree, LinkOption.NOFOLLOW_LINKS) ? Files.list(tree)
				: Stream.empty()) {
			for (Path pack : packs.toList()) entries.addAll(treeEntries(pack));
		}
		String applied = appliedDigest(storage, active);
		Entry fallback = null;
		for (Entry entry : entries) {
			if (!active.modpackId.equals(entry.modpackId) || !active.contentToken.equals(entry.contentToken)
					|| !HashUtils.isSha1(entry.sha1) || entry.size < 0) {
				continue;
			}
			if (applied != null && applied.equals(entry.selectionDigest)) return new Candidate(entry.sha1, entry.size);
			fallback = entry;
		}
		return fallback == null ? null : new Candidate(fallback.sha1, fallback.size);
	}

	private static String appliedDigest(ClientStorage storage, ClientStorageJsons.ClientGenerationStateFields active)
			throws IOException {
		SelectionIntent applied = new ClientGenerationStore(storage).appliedSelection(active.modpackId).orElse(null);
		return applied == null ? null : UpdateTransaction.digest(applied);
	}

	private static List<Entry> sidecar(Path file) throws IOException {
		List<Rc7GeneratedCopyFields> raw = Durable
				.rebuildable(
						file, Rc7GeneratedCopiesIndexFields.class, "rc.7 generated-copy state",
						GeneratedCopyLegacyImport::validatedIndex)
				.readUnlocked()
				.map(fields -> fields.states)
				.orElse(null);
		return raw == null ? List.of()
				: raw.stream().map(GeneratedCopyLegacyImport::entryOf).filter(entry -> entry != null).toList();
	}

	private static Rc7GeneratedCopiesIndexFields validatedIndex(Rc7GeneratedCopiesIndexFields fields) {
		if (fields == null || fields.schemaVersion != 1 || fields.states == null) {
			throw new IllegalArgumentException("Generated-copy index is incomplete");
		}
		for (Rc7GeneratedCopyFields state : fields.states) {
			if (state == null) continue;
			Entry entry = entryOf(state);
			if (entry != null && entry.sha1.isEmpty()) {
				throw new IllegalArgumentException("Generated-copy state is incomplete");
			}
		}
		return fields;
	}

	private static List<Entry> treeEntries(Path pack) throws IOException {
		if (!Files.isDirectory(pack, LinkOption.NOFOLLOW_LINKS) || !ModpackId.isValid(pack.getFileName().toString())) {
			return List.of();
		}
		List<Entry> entries = new ArrayList<>();
		try (Stream<Path> generations = Files.list(pack)) {
			for (Path generation : generations.toList()) {
				if (!Files.isDirectory(generation, LinkOption.NOFOLLOW_LINKS)
						|| !HashUtils.isCanonicalSha1(generation.getFileName().toString())) {
					continue;
				}
				try (Stream<Path> files = Files.list(generation)) {
					for (Path file : files.toList()) {
						String name = file.getFileName().toString();
						if (!name.endsWith(".json") || name.length() != HashUtils.SHA1_HEX_LENGTH + ".json".length()) {
							continue;
						}
						if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
								|| !HashUtils.isCanonicalSha1(name.substring(0, HashUtils.SHA1_HEX_LENGTH))) {
							continue;
						}
						Rc7GeneratedCopyFields fields = Durable
								.rebuildable(file, Rc7GeneratedCopyFields.class, "Generated-copy state", value -> {
									entryOf(value);
									return value;
								})
								.readUnlocked()
								.orElse(null);
						Entry entry = entryOf(fields);
						if (entry != null) entries.add(entry);
					}
				}
			}
		}
		return entries;
	}

	private static Entry entryOf(Rc7GeneratedCopyFields fields) {
		if (fields == null || fields.schemaVersion != 1 || fields.entries == null) return null;
		if (fields.entries.size() > 1) {
			throw new IllegalArgumentException("Legacy generated-copy state holds more than one copy");
		}
		// rc.7 records a generation that generated no copy with no entries; there is nothing to import.
		if (fields.entries.isEmpty()) return null;
		Rc7EntryFields entry = fields.entries.get(0);
		if (entry == null) throw new IllegalArgumentException("Generated-copy state contains a null entry");
		LogicalPath.requireCanonical(entry.logicalPath);
		if (!ModpackPathPolicy.isModPath(entry.logicalPath)) {
			throw new IllegalArgumentException("Generated-copy path is outside the mods directory");
		}
		return new Entry(fields.modpackId, fields.contentToken, fields.selectionDigest, entry.sha1, entry.size);
	}

	private static class Rc7GeneratedCopiesIndexFields {
		public int schemaVersion = 1;
		public List<Rc7GeneratedCopyFields> states = List.of();
	}

	private static class Rc7GeneratedCopyFields {
		public int schemaVersion = 1;
		public String modpackId = "";
		public String contentToken = "";
		public String selectionDigest = "";
		public List<Rc7EntryFields> entries = List.of();
	}

	private static class Rc7EntryFields {
		public String logicalPath = "";
		public String sha1 = "";
		public long size = -1;
	}
}
