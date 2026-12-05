package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The one-shot rc.1-rc.7 imports of generated-copy state, kept apart from the record they feed. */
final class GeneratedCopyLegacyImport {
	private GeneratedCopyLegacyImport() {}

	/**
	 * The rc.1/rc.2 per-identity tree, imported into the runtime record once. It runs at storage initialization under the
	 * mutation lock, never from a reader: a read that rewrote durable state made every unlocked caller a writer, and two
	 * processes racing that index read-modify-write dropped each other's entries, which unpins installed bytes. Corrupt
	 * leftovers stay as evidence next to where they lived. Several selection files for one generation collapse to one
	 * record: the digest the active pointer committed under, otherwise the last file listed.
	 */
	static void tree(ClientStorage storage) throws IOException {
		Path root = storage.generatedCopiesDirectory();
		if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
		ClientStorageMutation.run(storage, () -> {
			List<GeneratedCopyState> states = new ArrayList<>(GeneratedCopyState.loadAll(storage));
			boolean changed = false;
			ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
			String preferredDigest = null;
			if (active != null) {
				SelectionIntent applied = new ClientGenerationStore(storage).appliedSelection(active.modpackId).orElse(null);
				if (applied != null) preferredDigest = UpdateTransaction.digest(applied);
			}
			try (Stream<Path> packs = Files.list(root)) {
				for (Path pack : packs.toList()) {
					if (!Files.isDirectory(pack, LinkOption.NOFOLLOW_LINKS) || !ModpackId.isValid(pack.getFileName().toString())) continue;
					String modpackId = pack.getFileName().toString();
					try (Stream<Path> generations = Files.list(pack)) {
						for (Path generation : generations.toList()) {
							if (!Files.isDirectory(generation, LinkOption.NOFOLLOW_LINKS)) continue;
							String contentToken = generation.getFileName().toString();
							if (!HashUtils.isCanonicalSha1(contentToken)) continue;
							List<GeneratedCopyState> candidates = new ArrayList<>();
							try (Stream<Path> files = Files.list(generation)) {
								for (Path file : files.toList()) {
									String name = file.getFileName().toString();
									if (name.endsWith(DurableFiles.TEMPORARY_SUFFIX) || name.contains(DurableFiles.CORRUPT_ASIDE_MARKER)) continue;
									if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || name.length() != HashUtils.SHA1_HEX_LENGTH + ".json".length() || !name.endsWith(".json")
											|| !HashUtils.isCanonicalSha1(name.substring(0, HashUtils.SHA1_HEX_LENGTH)))
										continue;
									GeneratedCopyState imported = ConfigTools.readState(file, Rc7GeneratedCopyFields.class, "Generated-copy state",
											fields -> answeringTo(storage, modpackId, contentToken, name.substring(0, HashUtils.SHA1_HEX_LENGTH), file, fields)).orElse(null);
									if (imported == null) continue;
									candidates.add(imported);
									Files.deleteIfExists(file);
								}
							}
							if (candidates.isEmpty() || GeneratedCopyState.find(states, modpackId, contentToken) != null) continue;
							String digest = active != null && active.modpackId.equals(modpackId) && contentToken.equals(active.contentToken) ? preferredDigest : null;
							states.add(chooseImported(candidates, digest));
							changed = true;
						}
					}
				}
			}
			if (changed) GeneratedCopyState.saveAll(storage, states);
			deleteEmptyLegacyDirectories(root);
			return null;
		});
	}

	/**
	 * The rc.7 sidecar index, converted to one record per generation. An index written before records were keyed per
	 * generation carries a record per selection, so the last one for a generation wins: no reader can observe which
	 * survived, because a reader only ever accepts an exact digest match.
	 */
	static List<ClientStorageJsons.ClientGeneratedCopyFields> rc7Sidecar(Path file) throws IOException {
		return ConfigTools.readState(file, Rc7GeneratedCopiesIndexFields.class, "rc.7 generated-copy state", GeneratedCopyLegacyImport::index).orElse(null);
	}

	private static List<ClientStorageJsons.ClientGeneratedCopyFields> index(Rc7GeneratedCopiesIndexFields fields) {
		if (fields == null || fields.schemaVersion != 1 || fields.states == null) throw new IllegalArgumentException("Generated-copy index is incomplete");
		Map<String, GeneratedCopyState> byGeneration = new LinkedHashMap<>();
		for (Rc7GeneratedCopyFields value : fields.states) {
			GeneratedCopyState state = fromLegacy(value);
			byGeneration.put(state.modpackId() + "/" + state.contentToken(), state);
		}
		return byGeneration.values().stream().map(GeneratedCopyState::toFields).toList();
	}

	/** The producer emitted at most one copy per selection, so the legacy entry list folds into the bundle scalars. */
	private static GeneratedCopyState fromLegacy(Rc7GeneratedCopyFields fields) {
		if (fields == null || fields.schemaVersion != 1 || fields.entries == null) throw new IllegalArgumentException("Generated-copy state fields are incomplete");
		if (fields.entries.size() > 1) throw new IllegalArgumentException("Legacy generated-copy state holds more than one copy");
		if (fields.entries.isEmpty()) return new GeneratedCopyState(fields.modpackId, fields.contentToken, fields.selectionDigest, "", -1);
		Rc7EntryFields entry = fields.entries.get(0);
		if (entry == null) throw new IllegalArgumentException("Generated-copy state contains a null entry");
		LogicalPath.requireCanonical(entry.logicalPath);
		if (!ModpackPathPolicy.isModPath(entry.logicalPath)) throw new IllegalArgumentException("Generated-copy path is outside the mods directory");
		return new GeneratedCopyState(fields.modpackId, fields.contentToken, fields.selectionDigest, entry.sha1, entry.size);
	}

	private static GeneratedCopyState chooseImported(List<GeneratedCopyState> candidates, String preferredDigest) {
		if (preferredDigest != null) {
			for (GeneratedCopyState candidate : candidates)
				if (candidate.selectionDigest().equals(preferredDigest)) return candidate;
		}
		return candidates.get(candidates.size() - 1);
	}

	private static GeneratedCopyState answeringTo(ClientStorage storage, String modpackId, String contentToken, String selectionDigest, Path path, Rc7GeneratedCopyFields fields) {
		GeneratedCopyState state = fromLegacy(fields);
		if (!state.modpackId().equals(ModpackId.requireValid(modpackId)) || !state.contentToken().equals(HashUtils.requireDigest(contentToken, "generation ID"))
				|| !state.selectionDigest().equals(HashUtils.requireDigest(selectionDigest, "generated-copy selection digest"))
				|| !path.equals(storage.legacyGeneratedCopiesFile(modpackId, contentToken, selectionDigest)))
			throw new IllegalArgumentException("Generated-copy state does not answer to its path: " + path);
		return state;
	}

	private static void deleteEmptyLegacyDirectories(Path root) throws IOException {
		if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
		try (Stream<Path> packs = Files.list(root)) {
			for (Path pack : packs.toList()) {
				if (!Files.isDirectory(pack, LinkOption.NOFOLLOW_LINKS)) continue;
				try (Stream<Path> generations = Files.list(pack)) {
					for (Path generation : generations.toList()) {
						if (Files.isDirectory(generation, LinkOption.NOFOLLOW_LINKS) && directoryIsEmpty(generation)) FileTrees.delete(generation);
					}
				}
				if (directoryIsEmpty(pack)) FileTrees.delete(pack);
			}
		}
		if (directoryIsEmpty(root)) FileTrees.delete(root);
	}

	private static boolean directoryIsEmpty(Path directory) throws IOException {
		try (Stream<Path> children = Files.list(directory)) {
			return children.findAny().isEmpty();
		}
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
