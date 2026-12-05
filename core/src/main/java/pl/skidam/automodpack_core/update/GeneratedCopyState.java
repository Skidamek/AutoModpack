package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The generated dependency bundle of one client generation. The producer emits at most one bundle per generation, so a
 * record is that bundle's hash and size; an empty hash means the generation has no bundle. The document holds one record
 * per generation - {@code selectionDigest} is which selection produced it, not part of its identity - so applying a
 * selection supersedes the record it replaces instead of adding one.
 *
 * <p>
 * Everything here is rebuildable state: an index that fails to parse reads as empty, and {@link #rebuildActive}
 * re-derives the record the active generation needs from what is installed.
 */
public record GeneratedCopyState(String modpackId, String contentToken, String selectionDigest, String bundleSha1, long bundleSize) {
	private static final Logger LOGGER = LogManager.getLogger(GeneratedCopyState.class);
	private static final Comparator<GeneratedCopyState> STATE_ORDER = Comparator.comparing(GeneratedCopyState::modpackId).thenComparing(GeneratedCopyState::contentToken);

	public GeneratedCopyState {
		modpackId = ModpackId.requireValid(modpackId);
		contentToken = HashUtils.requireDigest(contentToken, "generation ID");
		selectionDigest = HashUtils.requireDigest(selectionDigest, "generated-copy selection digest");
		Objects.requireNonNull(bundleSha1, "generated bundle SHA-1");
		if (bundleSha1.isEmpty()) {
			if (bundleSize != -1) throw new IllegalArgumentException("A generation without a generated bundle has no bundle size");
		} else {
			if (!HashUtils.isSha1(bundleSha1)) throw new IllegalArgumentException("Generated bundle SHA-1 is invalid");
			bundleSha1 = HashUtils.normalizeSha1(bundleSha1);
			if (bundleSize < 0) throw new IllegalArgumentException("Generated bundle size is invalid");
		}
	}

	public boolean hasBundle() {
		return !bundleSha1.isEmpty();
	}

	public static GeneratedCopyState fromCopies(String modpackId, String contentToken, String selectionDigest, List<UpdatePlan.NestedCopy> copies) {
		Objects.requireNonNull(copies, "generated copies");
		if (copies.size() > 1) throw new IllegalArgumentException("A generation holds at most one generated bundle");
		if (copies.isEmpty()) return new GeneratedCopyState(modpackId, contentToken, selectionDigest, "", -1);
		UpdatePlan.NestedCopy copy = Objects.requireNonNull(copies.get(0), "generated copy");
		return new GeneratedCopyState(modpackId, contentToken, selectionDigest, copy.sha1(), copy.size());
	}

	/**
	 * The state this selection produced for this generation, or an empty state when none was persisted: a superseded
	 * selection has no record left, and a generation no selection produced yet has none either. Every reader asks for the
	 * selection the active pointer committed under, which is the record the last apply wrote.
	 */
	public static GeneratedCopyState read(ClientStorage storage, String modpackId, String contentToken, String selectionDigest) throws IOException {
		String pack = ModpackId.requireValid(modpackId);
		String token = HashUtils.requireDigest(contentToken, "generation ID");
		String digest = HashUtils.requireDigest(selectionDigest, "generated-copy selection digest");
		GeneratedCopyState state = find(readIndex(storage), pack, token);
		return state != null && state.selectionDigest().equals(digest) ? state : new GeneratedCopyState(pack, token, digest, "", -1);
	}

	/** Every persisted generation's record. A pure read: a document that fails to parse reads as empty. */
	public static List<GeneratedCopyState> loadAll(ClientStorage storage) throws IOException {
		return readIndex(storage);
	}

	public void write(ClientStorage storage) throws IOException {
		List<GeneratedCopyState> states = new ArrayList<>(loadAll(storage));
		states.removeIf(this::sameGeneration);
		states.add(this);
		saveAll(storage, states);
	}

	public static void prune(ClientStorage storage, Predicate<GeneratedCopyState> doomed) throws IOException {
		List<GeneratedCopyState> states = new ArrayList<>(loadAll(storage));
		if (!states.removeIf(doomed)) return;
		saveAll(storage, states);
	}

	/** The one identity of a record: its generation. The selection digest is the version of that record. */
	private boolean sameGeneration(GeneratedCopyState other) {
		return modpackId.equals(other.modpackId) && contentToken.equals(other.contentToken);
	}

	static GeneratedCopyState find(List<GeneratedCopyState> states, String modpackId, String contentToken) {
		for (GeneratedCopyState state : states)
			if (state.modpackId().equals(modpackId) && state.contentToken().equals(contentToken)) return state;
		return null;
	}

	private static List<GeneratedCopyState> readIndex(ClientStorage storage) {
		List<ClientStorageJsons.ClientGeneratedCopyFields> raw = storage.stateFiles().readRuntimeLenient().generatedCopies;
		if (raw == null || raw.isEmpty()) return List.of();
		try {
			List<GeneratedCopyState> states = new ArrayList<>();
			for (ClientStorageJsons.ClientGeneratedCopyFields fields : raw)
				if (fields != null && fields.bundleSha1 != null) states.add(fromFields(fields));
			return List.copyOf(states);
		} catch (RuntimeException e) {
			LOGGER.debug("Ignoring invalid generated-copy state in {}: {}", storage.runtimeFile(), e.toString());
			return List.of();
		}
	}

	static void saveAll(ClientStorage storage, List<GeneratedCopyState> states) throws IOException {
		List<GeneratedCopyState> sorted = new ArrayList<>(states);
		sorted.sort(STATE_ORDER);
		List<ClientStorageJsons.ClientGeneratedCopyFields> serialized = sorted.stream().map(GeneratedCopyState::toFields).toList();
		storage.stateFiles().updateRuntime(runtime -> runtime.generatedCopies = serialized);
	}

	/**
	 * Re-derives the active generation's record from what is installed, so a set-aside index or a record under a
	 * superseded selection digest costs one boot of generated-copy knowledge instead of the whole instance's. The
	 * identity is the active pointer plus the selection it committed under; the bundle is the reserved bundle file,
	 * the one game-directory path no manifest can ship. A record that answers that selection is left alone - the apply
	 * that wrote it is the authority, and re-deriving from the live file would replace a planned identity with a drifted
	 * one.
	 */
	public static void rebuildActive(ClientStorage storage) throws IOException {
		ClientStorageMutation.run(storage, () -> {
			ClientStorageJsons.ClientGenerationStateFields state = storage.readActiveState();
			if (state == null) return null;
			String contentToken = HashUtils.requireDigest(state.contentToken, "generation ID");
			SelectionIntent applied = new ClientGenerationStore(storage).appliedSelection(state.modpackId).orElse(null);
			if (applied == null) return null;
			String selectionDigest = UpdateTransaction.digest(applied);
			// A record under another digest answers a selection no reader asks for any more - rc.7 hashed the selection
			// differently - so its generation is as unrecorded as a lost index and the installed bundle is all the
			// evidence left of what it holds.
			GeneratedCopyState existing = find(readIndex(storage), state.modpackId, contentToken);
			if (existing != null && existing.selectionDigest().equals(selectionDigest)) return null;
			String logicalPath = ModpackPathPolicy.generatedBundlePath();
			Path bundle = storage.gamePath(logicalPath);
			if (!Files.isRegularFile(bundle, LinkOption.NOFOLLOW_LINKS)) return null;
			try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
				String hash = FileIntegrity.identityHash(bundle, cache);
				if (hash == null) throw new IOException("Cannot hash the generated dependency bundle: " + bundle);
				GeneratedCopyState rebuilt = new GeneratedCopyState(state.modpackId, contentToken, selectionDigest, hash, Files.size(bundle));
				rebuilt.write(storage);
				LOGGER.warn("Rebuilt the generated-copy state of {} from the installed bundle; no record answered its applied selection", state.modpackId);
			}
			return null;
		});
	}

	public List<UpdatePlan.NestedCopy> nestedCopies() {
		return hasBundle() ? List.of(new UpdatePlan.NestedCopy(ModpackPathPolicy.generatedBundlePath(), bundleSha1, bundleSize)) : List.of();
	}

	ClientStorageJsons.ClientGeneratedCopyFields toFields() {
		ClientStorageJsons.ClientGeneratedCopyFields fields = new ClientStorageJsons.ClientGeneratedCopyFields();
		fields.modpackId = modpackId;
		fields.contentToken = contentToken;
		fields.selectionDigest = selectionDigest;
		fields.bundleSha1 = bundleSha1;
		fields.bundleSize = bundleSize;
		return fields;
	}

	static GeneratedCopyState fromFields(ClientStorageJsons.ClientGeneratedCopyFields fields) {
		if (fields == null || fields.schemaVersion != 1 || fields.bundleSha1 == null) throw new IllegalArgumentException("Generated-copy state fields are incomplete");
		return new GeneratedCopyState(fields.modpackId, fields.contentToken, fields.selectionDigest, fields.bundleSha1, fields.bundleSize);
	}
}
