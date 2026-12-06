package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonParseException;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.SelectionJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.Durable;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * Owns the two durable client documents and the one lock both are written under:
 * {@code automodpack/client/state.json} holds all unique client state (active pack pointer with its generated bundle,
 * group selections, relay consents, pending install, overlay refs and tombstones, and compaction receipts), and
 * {@code automodpack/client/runtime.json} holds rebuildable runtime state (loop guards and the standard-mods
 * fingerprint). Every runtime section is rebuilt or advisory, so a missing or unusable document reads as empty and a
 * guard write may replace it.
 */
public final class ClientStateFiles {
	private static final Logger LOGGER = LogManager.getLogger(ClientStateFiles.class);

	private final Path stateFile;
	private final Path runtimeFile;
	private final Path mutationLockFile;
	private final Durable.Unique<ClientStorageJsons.ClientStateFields> stateDocument;
	private volatile Cached cached;

	private record Cached(FileCache.FileFingerprint fingerprint, ClientStorageJsons.ClientStateFields state) {}

	ClientStateFiles(Path stateFile, Path runtimeFile, Path mutationLockFile) {
		this.stateFile = Objects.requireNonNull(stateFile, "state file");
		this.runtimeFile = Objects.requireNonNull(runtimeFile, "runtime file");
		this.mutationLockFile = Objects.requireNonNull(mutationLockFile, "mutation lock file");
		this.stateDocument = stateDocument(stateFile, Durable.Options.defaults().withLockPath(mutationLockFile));
	}

	Path stateFile() {
		return stateFile;
	}

	ClientStorageJsons.ClientStateFields read() throws IOException {
		return copy(readInternal());
	}

	/**
	 * One read-modify-write under the mutation lock: every section shares this file, so an unlocked writer of one
	 * section (a selection saved from the UI) would otherwise drop a concurrent write of another (the active pointer).
	 */
	void update(Consumer<ClientStorageJsons.ClientStateFields> mutator) throws IOException {
		ClientStorageMutation.run(mutationLockFile, () -> {
			ClientStorageJsons.ClientStateFields state = read();
			mutator.accept(state);
			normalize(state);
			cached = null;
			if (isEmpty(state)) {
				Files.deleteIfExists(stateFile);
				return null;
			}
			writeState(state);
			return null;
		});
	}

	/** Reads the active pack pointer directly for pre-preload loader gates, falling back to legacy active-state.json before first migration. */
	static ClientStorageJsons.ClientGenerationStateFields readActiveForBootGate(Path gameDirectory) throws IOException {
		Path stateFile = gameDirectory.resolve(StoragePaths.CLIENT_STATE_FILE).normalize();
		if (Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
			ClientStorageJsons.ClientStateFields state = stateDocument(stateFile, Durable.Options.defaults()).readUnlocked().orElse(null);
			return state == null ? null : state.active;
		}
		Path legacy = gameDirectory.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE).normalize();
		return Durable.unique(legacy, ClientStorageJsons.ClientGenerationStateFields.class, "Client active state", ClientStateFiles::validatedActive).readUnlocked().orElse(null);
	}

	private static Durable.Unique<ClientStorageJsons.ClientStateFields> stateDocument(Path stateFile, Durable.Options options) {
		return Durable.unique(stateFile, ClientStorageJsons.ClientStateFields.class, "Client state", ClientStateFiles::validatedState, options);
	}

	private ClientStorageJsons.ClientStateFields readInternal() throws IOException {
		FileCache.FileFingerprint fingerprint;
		try {
			FileCache.StatSnapshot stats = FileCache.statSnapshot(stateFile);
			if (!stats.isTrackedRegularFile()) return readFromDisk();
			fingerprint = stats.fingerprint();
		} catch (NoSuchFileException e) {
			cached = null;
			return empty();
		}
		if (fingerprint.fileKey() == null || fingerprint.fileKey().isEmpty()) return readFromDisk();
		Cached hit = cached;
		if (hit != null && hit.fingerprint().equals(fingerprint)) return hit.state();
		ClientStorageJsons.ClientStateFields state = readFromDisk();
		cached = new Cached(fingerprint, state);
		return state;
	}

	private ClientStorageJsons.ClientStateFields readFromDisk() throws IOException {
		return stateDocument.readUnlocked().orElseGet(ClientStateFiles::empty);
	}

	static ClientStorageJsons.ClientStateFields validatedState(ClientStorageJsons.ClientStateFields state) {
		if (state == null || state.schemaVersion != 1) throw new IllegalArgumentException("Client state schema version is not supported");
		if (state.active != null) validatedActive(state.active);
		if (state.selections == null) state.selections = new LinkedHashMap<>();
		for (var entry : state.selections.entrySet()) {
			ModpackId.requireValid(entry.getKey());
			SelectionJsons.SelectionFields value = entry.getValue();
			if (value == null || value.enabled == null || value.disabled == null)
				throw new IllegalArgumentException("Selection entry for " + entry.getKey() + " is incomplete");
			value.toIntent();
		}
		if (state.relayedPacks == null) state.relayedPacks = new TreeSet<>();
		for (String id : state.relayedPacks) ModpackId.requireValid(id);
		if (state.pendingInstall == null) state.pendingInstall = "";
		if (state.overlayFiles == null) state.overlayFiles = new LinkedHashMap<>();
		for (var pack : state.overlayFiles.entrySet()) {
			ModpackId.requireValid(pack.getKey());
			if (pack.getValue() == null) throw new IllegalArgumentException("Overlay files for " + pack.getKey() + " are null");
			for (var entry : pack.getValue().entrySet()) {
				LogicalPath.requireCanonical(entry.getKey());
				validateFileRef(entry.getValue(), "Overlay file " + entry.getKey());
			}
		}
		if (state.overlayTombstones == null) state.overlayTombstones = new LinkedHashMap<>();
		for (var entry : state.overlayTombstones.entrySet()) {
			ModpackId.requireValid(entry.getKey());
			if (entry.getValue() == null) throw new IllegalArgumentException("Overlay tombstones for " + entry.getKey() + " are null");
			for (String path : entry.getValue()) LogicalPath.requireCanonical(path);
		}
		if (state.compactionReceipts == null) state.compactionReceipts = new LinkedHashMap<>();
		for (var entry : state.compactionReceipts.entrySet()) {
			ModpackId.requireValid(entry.getKey());
			if (entry.getValue() == null) throw new IllegalArgumentException("Compaction receipt for " + entry.getKey() + " is null");
		}
		return state;
	}

	private static void validateFileRef(ClientStorageJsons.ClientFileRefFields ref, String description) {
		if (ref == null || !HashUtils.isSha1(ref.sha1) || ref.size < 0) throw new IllegalArgumentException(description + " reference is invalid");
	}

	static void normalize(ClientStorageJsons.ClientStateFields state) {
		state.schemaVersion = 1;
		state.selections = state.selections == null ? new LinkedHashMap<>() : new LinkedHashMap<>(new TreeMap<>(state.selections));
		state.relayedPacks = state.relayedPacks == null ? new TreeSet<>() : new TreeSet<>(state.relayedPacks);
		state.pendingInstall = state.pendingInstall == null ? "" : state.pendingInstall;
		if (state.overlayFiles == null) {
			state.overlayFiles = new LinkedHashMap<>();
		} else {
			Map<String, Map<String, ClientStorageJsons.ClientFileRefFields>> sorted = new LinkedHashMap<>();
			for (var pack : new TreeMap<>(state.overlayFiles).entrySet()) {
				if (pack.getValue() == null || pack.getValue().isEmpty()) continue;
				Map<String, ClientStorageJsons.ClientFileRefFields> files = new TreeMap<>();
				for (var entry : pack.getValue().entrySet()) {
					ClientStorageJsons.ClientFileRefFields ref = entry.getValue();
					if (ref == null || !HashUtils.isSha1(ref.sha1)) continue;
					files.put(LogicalPath.requireCanonical(entry.getKey()), ref);
				}
				if (!files.isEmpty()) sorted.put(pack.getKey(), files);
			}
			state.overlayFiles = sorted;
		}
		if (state.overlayTombstones == null) {
			state.overlayTombstones = new LinkedHashMap<>();
		} else {
			Map<String, List<String>> sorted = new LinkedHashMap<>();
			for (var entry : new TreeMap<>(state.overlayTombstones).entrySet()) {
				if (entry.getValue() == null || entry.getValue().isEmpty()) continue;
				sorted.put(entry.getKey(), entry.getValue().stream().map(LogicalPath::requireCanonical).distinct().sorted().toList());
			}
			state.overlayTombstones = sorted;
		}
		state.compactionReceipts = state.compactionReceipts == null ? new LinkedHashMap<>() : new LinkedHashMap<>(new TreeMap<>(state.compactionReceipts));
	}

	private static boolean isEmpty(ClientStorageJsons.ClientStateFields state) {
		return state.active == null && (state.selections == null || state.selections.isEmpty()) && (state.relayedPacks == null || state.relayedPacks.isEmpty())
				&& (state.pendingInstall == null || state.pendingInstall.isBlank()) && (state.overlayFiles == null || state.overlayFiles.isEmpty())
				&& (state.overlayTombstones == null || state.overlayTombstones.isEmpty()) && (state.compactionReceipts == null || state.compactionReceipts.isEmpty());
	}

	private static ClientStorageJsons.ClientStateFields empty() {
		return new ClientStorageJsons.ClientStateFields();
	}

	private static ClientStorageJsons.ClientStateFields copy(ClientStorageJsons.ClientStateFields source) {
		ClientStorageJsons.ClientStateFields copy = new ClientStorageJsons.ClientStateFields();
		copy.schemaVersion = source.schemaVersion;
		copy.active = copyActive(source.active);
		copy.selections = new LinkedHashMap<>();
		if (source.selections != null) for (var entry : source.selections.entrySet()) copy.selections.put(entry.getKey(), entry.getValue().copy());
		copy.relayedPacks = source.relayedPacks == null ? new TreeSet<>() : new TreeSet<>(source.relayedPacks);
		copy.pendingInstall = source.pendingInstall == null ? "" : source.pendingInstall;
		copy.overlayFiles = new LinkedHashMap<>();
		if (source.overlayFiles != null) for (var pack : source.overlayFiles.entrySet()) {
			Map<String, ClientStorageJsons.ClientFileRefFields> files = new LinkedHashMap<>();
			for (var entry : pack.getValue().entrySet()) {
				ClientStorageJsons.ClientFileRefFields ref = new ClientStorageJsons.ClientFileRefFields();
				ref.sha1 = entry.getValue().sha1;
				ref.size = entry.getValue().size;
				files.put(entry.getKey(), ref);
			}
			copy.overlayFiles.put(pack.getKey(), files);
		}
		copy.overlayTombstones = new LinkedHashMap<>();
		if (source.overlayTombstones != null) for (var entry : source.overlayTombstones.entrySet()) copy.overlayTombstones.put(entry.getKey(), List.copyOf(entry.getValue()));
		copy.compactionReceipts = new LinkedHashMap<>();
		if (source.compactionReceipts != null) copy.compactionReceipts.putAll(source.compactionReceipts);
		return copy;
	}

	void writeState(ClientStorageJsons.ClientStateFields state) throws IOException {
		stateDocument.writeUnlocked(state);
		cached = null;
	}

	Optional<SelectionIntent> selection(String modpackId) throws IOException {
		ModpackId.requireValid(modpackId);
		SelectionJsons.SelectionFields fields = readInternal().selections.get(modpackId);
		return fields == null ? Optional.empty() : Optional.of(fields.toIntent());
	}

	void putSelection(String modpackId, SelectionIntent target) throws IOException {
		ModpackId.requireValid(modpackId);
		Objects.requireNonNull(target);
		update(state -> state.selections.put(modpackId, SelectionJsons.SelectionFields.from(target)));
	}

	void removeSelection(String modpackId) throws IOException {
		ModpackId.requireValid(modpackId);
		if (!readInternal().selections.containsKey(modpackId)) return;
		update(state -> state.selections.remove(modpackId));
	}

	ClientStorageJsons.ClientGenerationStateFields readActive() throws IOException {
		return copyActive(read().active);
	}

	static ClientStorageJsons.ClientGenerationStateFields validatedActive(ClientStorageJsons.ClientGenerationStateFields state) {
		if (!ModpackId.isValid(state.modpackId) || !HashUtils.isSha1(state.contentToken) || !"ACTIVE".equals(state.status))
			throw new IllegalArgumentException("Client active state identity is invalid");
		OwnershipLedger.fromFields(state.ownershipLedger);
		if (!state.modpackId.equals(state.ownershipLedger.modpackId)) throw new IllegalArgumentException("Client active state and its ledger belong to different modpacks");
		if (state.bundleSha1 == null) state.bundleSha1 = "";
		if (state.bundleSha1.isEmpty()) {
			if (state.bundleSize != -1) throw new IllegalArgumentException("A generation without a generated bundle has no bundle size");
		} else {
			if (!HashUtils.isSha1(state.bundleSha1) || state.bundleSize < 0) throw new IllegalArgumentException("Client active state bundle is invalid");
			state.bundleSha1 = HashUtils.normalizeSha1(state.bundleSha1);
		}
		// A carried manifest has to be the generation this pointer names, or the pointer would describe something it does not run.
		if (state.manifest != null && !ContentTree.fromManifest(GroupManifestValidator.validate(state.manifest)).token().equals(state.contentToken))
			throw new IllegalArgumentException("Client active state carries a manifest that is not its own generation");
		// An absent timestamp reads through the mirror; an unreadable one is corruption of the pointer, never silent absence.
		if (state.createdAt != null && !state.createdAt.isBlank()) Instant.parse(state.createdAt);
		return state;
	}

	/** Publishes the pointer for what the client now runs, keeping the pack's current detachment. */
	void writeActive(PackDocument document, SelectionIntent applied) throws IOException {
		writeActive(document, applied, List.of());
	}

	/** Publishes the pointer with the generated bundle this generation runs, keeping the pack's current detachment. */
	void writeActive(PackDocument document, SelectionIntent applied, List<UpdatePlan.NestedCopy> generatedCopies) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = activeBase(document);
		state.selection = SelectionJsons.SelectionFields.from(Objects.requireNonNull(applied, "applied selection"));
		setBundle(state, generatedCopies);
		update(fields -> fields.active = state);
	}

	/** Publishes a generation with the detachment chosen by an explicit state transition. */
	void writeActive(PackDocument document, SelectionIntent applied, boolean detached) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = activeBase(document);
		state.detached = detached;
		state.selection = SelectionJsons.SelectionFields.from(Objects.requireNonNull(applied, "applied selection"));
		update(fields -> fields.active = state);
	}

	/** Publishes a restored generation with its detachment and the bundle its tree ran. */
	void writeActive(PackDocument document, SelectionIntent applied, boolean detached, UpdatePlan.NestedCopy bundle) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = activeBase(document);
		state.detached = detached;
		state.selection = SelectionJsons.SelectionFields.from(Objects.requireNonNull(applied, "applied selection"));
		setBundle(state, bundle == null ? List.of() : List.of(bundle));
		update(fields -> fields.active = state);
	}

	private static void setBundle(ClientStorageJsons.ClientGenerationStateFields state, List<UpdatePlan.NestedCopy> copies) {
		if (copies.size() > 1) throw new IllegalArgumentException("A generation holds at most one generated bundle");
		if (copies.isEmpty()) {
			state.bundleSha1 = "";
			state.bundleSize = -1;
			return;
		}
		state.bundleSha1 = copies.get(0).sha1();
		state.bundleSize = copies.get(0).size();
	}

	/** Attaches a bundle a legacy record named to the pointer that already names the same generation. */
	void attachBundle(String modpackId, String contentToken, String bundleSha1, long bundleSize) throws IOException {
		String pack = ModpackId.requireValid(modpackId);
		String token = HashUtils.requireDigest(contentToken, "generation ID");
		String hash = HashUtils.normalizeSha1(bundleSha1);
		if (bundleSize < 0) throw new IllegalArgumentException("Generated bundle size is invalid");
		update(fields -> {
			ClientStorageJsons.ClientGenerationStateFields active = fields.active;
			if (active == null || !pack.equals(active.modpackId) || !token.equals(active.contentToken)) return;
			if (!active.bundleSha1.isEmpty() && !active.bundleSha1.equalsIgnoreCase(hash)) return;
			active.bundleSha1 = hash;
			active.bundleSize = bundleSize;
		});
	}

	/** Stages a pointer with no recorded selection: the pre-split shape, whose applied answer falls back to the store. */
	void writeActive(PackDocument document) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = activeBase(document);
		update(fields -> fields.active = state);
	}

	void clearActive() throws IOException {
		update(fields -> fields.active = null);
	}

	/** Whether the active pack runs detached: local sovereignty over server enforcement. Packs without the pointer never are. */
	boolean isDetached(String modpackId) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = readActive();
		return state != null && state.modpackId.equals(ModpackId.requireValid(modpackId)) && state.detached;
	}

	/** Sets the detachment flag; a no-op for packs without the pointer, since the flag lives there. */
	void setDetached(String modpackId, boolean detached) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		update(fields -> {
			ClientStorageJsons.ClientGenerationStateFields state = fields.active;
			if (state == null || !state.modpackId.equals(normalizedModpackId) || state.detached == detached) return;
			state.detached = detached;
		});
	}

	private ClientStorageJsons.ClientGenerationStateFields activeBase(PackDocument document) throws IOException {
		Objects.requireNonNull(document, "installed document");
		ClientStorageJsons.ClientGenerationStateFields state = new ClientStorageJsons.ClientGenerationStateFields();
		state.modpackId = ModpackId.requireValid(document.manifest().modpackId());
		state.contentToken = HashUtils.requireDigest(document.contentToken(), "generation ID");
		state.ownershipLedger = document.ownershipLedger().toFields();
		state.manifest = document.manifest().toFields();
		state.manifestSha1 = document.policySha1();
		state.createdAt = document.createdAt().toString();
		state.detached = currentDetachmentFor(state.modpackId);
		return state;
	}

	/** What one read hands out: a top-level copy of the cached document, so no reader can edit another's answer. */
	private static ClientStorageJsons.ClientGenerationStateFields copyActive(ClientStorageJsons.ClientGenerationStateFields state) {
		if (state == null) return null;
		ClientStorageJsons.ClientGenerationStateFields copy = new ClientStorageJsons.ClientGenerationStateFields();
		copy.modpackId = state.modpackId;
		copy.contentToken = state.contentToken;
		copy.status = state.status;
		copy.ownershipLedger = state.ownershipLedger;
		copy.manifest = state.manifest;
		copy.manifestSha1 = state.manifestSha1;
		copy.createdAt = state.createdAt;
		copy.selection = state.selection == null ? null : state.selection.copy();
		copy.bundleSha1 = state.bundleSha1 == null ? "" : state.bundleSha1;
		copy.bundleSize = state.bundleSize;
		copy.detached = state.detached;
		return copy;
	}

	/**
	 * The persistent detachment flag of the active pack: commits republish the same pack's sovereignty, so only an
	 * explicit attach or a cleared state may end it. An unreadable pointer fails the write instead of clearing the flag.
	 */
	private boolean currentDetachmentFor(String modpackId) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields current = readActive();
		return current != null && current.modpackId.equals(modpackId) && current.detached;
	}

	/** Lenient read for rebuildable guards/indexes: missing or corrupt content reads as empty. */
	ClientStorageJsons.ClientRuntimeFields readRuntimeLenient() {
		try {
			return parseRuntime(Files.readString(runtimeFile, StandardCharsets.UTF_8));
		} catch (NoSuchFileException missing) {
			return new ClientStorageJsons.ClientRuntimeFields();
		} catch (IOException | JsonParseException | IllegalStateException e) {
			LOGGER.debug("Runtime state {} could not be read leniently: {}", runtimeFile, e.toString());
			return new ClientStorageJsons.ClientRuntimeFields();
		}
	}

	/**
	 * Updates one section of {@code runtime.json} atomically, preserving all other sections, under the mutation lock so
	 * two writers of different sections never drop each other's write. Every section is rebuildable or advisory, so an
	 * unusable document reads as empty and the write replaces it.
	 */
	void updateRuntime(Consumer<ClientStorageJsons.ClientRuntimeFields> mutator) throws IOException {
		// Boot gates may write before ClientStorage initialized client/; the lock file lives there too.
		Files.createDirectories(runtimeFile.getParent());
		ClientStorageMutation.run(mutationLockFile, () -> {
			ClientStorageJsons.ClientRuntimeFields fields = readRuntimeLenient();
			mutator.accept(fields);
			fields.schemaVersion = 1;
			if (isEmpty(fields)) {
				Files.deleteIfExists(runtimeFile);
				return null;
			}
			Files.createDirectories(runtimeFile.getParent());
			DurableFiles.writeAtomic(runtimeFile, ConfigTools.COMPACT.toJson(fields).getBytes(StandardCharsets.UTF_8));
			return null;
		});
	}

	ClientStorageJsons.ClientRuntimeFields readForUpdate() {
		return readRuntimeLenient();
	}

	private ClientStorageJsons.ClientRuntimeFields parseRuntime(String text) throws JsonParseException {
		ClientStorageJsons.ClientRuntimeFields fields = ConfigTools.COMPACT.fromJson(text, ClientStorageJsons.ClientRuntimeFields.class);
		if (fields == null || fields.schemaVersion != 1) throw new JsonParseException("Client runtime state is invalid: " + runtimeFile);
		return fields;
	}

	String readStandardModsFingerprint() {
		String value = readRuntimeLenient().standardModsFingerprint;
		return value == null ? "" : value;
	}

	void writeStandardModsFingerprint(String fingerprint) throws IOException {
		String value = fingerprint == null ? "" : fingerprint;
		if (value.equals(readStandardModsFingerprint())) return;
		updateRuntime(runtime -> runtime.standardModsFingerprint = value);
	}

	private static boolean isEmpty(ClientStorageJsons.ClientRuntimeFields fields) {
		return fields.restartLoop == null && fields.stuckTransactionLoop == null && (fields.standardModsFingerprint == null || fields.standardModsFingerprint.isEmpty());
	}
}
