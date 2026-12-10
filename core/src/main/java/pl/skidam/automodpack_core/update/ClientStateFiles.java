package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.SelectionJsons;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Owns the two durable client documents and the one lock both are written under:
 * {@code automodpack/client/state.json} holds all unique client state (active pack pointer with its generated bundle,
 * group selections, relay consents, pending install, editable overlay rows, and compaction receipts), and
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
			ClientStorageJsons.ClientStateFields state = stateDocument(stateFile, Durable.Options.defaults())
					.readUnlocked()
					.orElse(null);
			return state == null ? null : state.active;
		}
		Path legacy = gameDirectory.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE).normalize();
		return Durable
				.unique(
						legacy, ClientStorageJsons.ClientGenerationStateFields.class, "Client active state",
						ClientStateFiles::validatedActive)
				.readUnlocked()
				.orElse(null);
	}

	private static Durable.Unique<ClientStorageJsons.ClientStateFields> stateDocument(
			Path stateFile,
			Durable.Options options) {
		return Durable.unique(
				stateFile, ClientStorageJsons.ClientStateFields.class, "Client state", ClientStateFiles::validatedState,
				options);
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
		if (state == null || state.schemaVersion != 1) {
			throw new IllegalArgumentException("Client state schema version is not supported");
		}
		if (state.active != null) validatedActive(state.active);
		if (state.selections == null) state.selections = new LinkedHashMap<>();
		for (var entry : state.selections.entrySet()) {
			ModpackId.requireValid(entry.getKey());
			SelectionJsons.SelectionFields value = entry.getValue();
			if (value == null || value.enabled == null || value.disabled == null) {
				throw new IllegalArgumentException("Selection entry for " + entry.getKey() + " is incomplete");
			}
			value.toIntent();
		}
		if (state.relayedPacks == null) state.relayedPacks = new TreeSet<>();
		for (String id : state.relayedPacks) ModpackId.requireValid(id);
		if (state.pendingInstall == null) state.pendingInstall = "";
		if (state.overlays == null) state.overlays = new LinkedHashMap<>();
		for (var pack : state.overlays.entrySet()) {
			ModpackId.requireValid(pack.getKey());
			if (pack.getValue() == null) throw new IllegalArgumentException("Overlay of " + pack.getKey() + " is null");
			for (ClientStorageJsons.OverlayRowFields row : pack.getValue()) row(row);
		}
		if (state.compactionReceipts == null) state.compactionReceipts = new LinkedHashMap<>();
		for (var entry : state.compactionReceipts.entrySet()) {
			ModpackId.requireValid(entry.getKey());
			if (entry.getValue() == null) {
				throw new IllegalArgumentException("Compaction receipt for " + entry.getKey() + " is null");
			}
		}
		return state;
	}

	/** The one parse of a stored overlay row; unusable content fails this boot in place so an edit never silently vanishes. */
	static ClientOverlaySnapshot.Row row(ClientStorageJsons.OverlayRowFields row) {
		if (row == null) throw new IllegalArgumentException("Overlay row is null");
		UpdatePlan.FileState state = row.deleted ? ClientOverlaySnapshot.REMOVED
				: new UpdatePlan.FileState(row.sha1, row.size, true);
		return new ClientOverlaySnapshot.Row(
				row.path, row.baseSha1 == null || row.baseSha1.isEmpty() ? "" : row.baseSha1, row.baseSize, state);
	}

	static ClientStorageJsons.OverlayRowFields fields(ClientOverlaySnapshot.Row row) {
		ClientStorageJsons.OverlayRowFields fields = new ClientStorageJsons.OverlayRowFields();
		fields.path = row.path();
		fields.baseSha1 = row.baseSha1();
		fields.baseSize = row.baseSize();
		fields.deleted = row.removal();
		fields.sha1 = row.removal() ? "" : row.state().sha1();
		fields.size = row.removal() ? -1 : row.state().size();
		return fields;
	}

	private static ClientStorageJsons.OverlayRowFields copy(ClientStorageJsons.OverlayRowFields source) {
		ClientStorageJsons.OverlayRowFields copy = new ClientStorageJsons.OverlayRowFields();
		copy.path = source.path;
		copy.baseSha1 = source.baseSha1;
		copy.baseSize = source.baseSize;
		copy.deleted = source.deleted;
		copy.sha1 = source.sha1;
		copy.size = source.size;
		return copy;
	}

	static void normalize(ClientStorageJsons.ClientStateFields state) {
		state.schemaVersion = 1;
		state.selections = state.selections == null ? new LinkedHashMap<>()
				: new LinkedHashMap<>(new TreeMap<>(state.selections));
		state.relayedPacks = state.relayedPacks == null ? new TreeSet<>() : new TreeSet<>(state.relayedPacks);
		state.pendingInstall = state.pendingInstall == null ? "" : state.pendingInstall;
		Map<String, List<ClientStorageJsons.OverlayRowFields>> overlays = new LinkedHashMap<>();
		if (state.overlays != null) {
			for (var pack : new TreeMap<>(state.overlays).entrySet()) {
				if (pack.getValue() == null) continue;
				Map<ClientOverlaySnapshot.Key, ClientOverlaySnapshot.Row> rows = new TreeMap<>(
						ClientOverlaySnapshot.Key.ORDER);
				for (ClientStorageJsons.OverlayRowFields row : pack.getValue()) {
					ClientOverlaySnapshot.Row parsed = row(row);
					rows.put(parsed.key(), parsed);
				}
				if (!rows.isEmpty()) {
					overlays.put(pack.getKey(), rows.values().stream().map(ClientStateFiles::fields).toList());
				}
			}
		}
		state.overlays = overlays;
		state.compactionReceipts = state.compactionReceipts == null ? new LinkedHashMap<>()
				: new LinkedHashMap<>(new TreeMap<>(state.compactionReceipts));
	}

	private static boolean isEmpty(ClientStorageJsons.ClientStateFields state) {
		return state.active == null && (state.selections == null || state.selections.isEmpty())
				&& (state.relayedPacks == null || state.relayedPacks.isEmpty())
				&& (state.pendingInstall == null || state.pendingInstall.isBlank())
				&& (state.overlays == null || state.overlays.isEmpty())
				&& (state.compactionReceipts == null || state.compactionReceipts.isEmpty());
	}

	private static ClientStorageJsons.ClientStateFields empty() {
		return new ClientStorageJsons.ClientStateFields();
	}

	private static ClientStorageJsons.ClientStateFields copy(ClientStorageJsons.ClientStateFields source) {
		ClientStorageJsons.ClientStateFields copy = new ClientStorageJsons.ClientStateFields();
		copy.schemaVersion = source.schemaVersion;
		copy.active = copyActive(source.active);
		copy.selections = new LinkedHashMap<>();
		if (source.selections != null) {
			for (var entry : source.selections.entrySet()) copy.selections.put(entry.getKey(), entry.getValue().copy());
		}
		copy.relayedPacks = source.relayedPacks == null ? new TreeSet<>() : new TreeSet<>(source.relayedPacks);
		copy.pendingInstall = source.pendingInstall == null ? "" : source.pendingInstall;
		copy.overlays = new LinkedHashMap<>();
		if (source.overlays != null) {
			for (var pack : source.overlays.entrySet()) {
				copy.overlays.put(pack.getKey(), pack.getValue().stream().map(ClientStateFiles::copy).toList());
			}
		}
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
		// The active pointer is copied field by field, nested documents included, so the cached state is never handed out.
		return copyActive(readInternal().active);
	}

	static ClientStorageJsons.ClientGenerationStateFields validatedActive(
			ClientStorageJsons.ClientGenerationStateFields state) {
		if (!ModpackId.isValid(state.modpackId) || !HashUtils.isSha1(state.contentToken)
				|| !"ACTIVE".equals(state.status)) {
			throw new IllegalArgumentException("Client active state identity is invalid");
		}
		OwnershipLedger.fromFields(state.ownershipLedger);
		if (!state.modpackId.equals(state.ownershipLedger.modpackId)) {
			throw new IllegalArgumentException("Client active state and its ledger belong to different modpacks");
		}
		if (state.bundleSha1 == null) state.bundleSha1 = "";
		if (state.bundleSha1.isEmpty()) {
			if (state.bundleSize != -1) {
				throw new IllegalArgumentException("A generation without a generated bundle has no bundle size");
			}
		} else {
			if (!HashUtils.isSha1(state.bundleSha1) || state.bundleSize < 0) {
				throw new IllegalArgumentException("Client active state bundle is invalid");
			}
			state.bundleSha1 = HashUtils.normalizeSha1(state.bundleSha1);
		}
		// A carried manifest has to be the generation this pointer names, or the pointer would describe something it does not run.
		if (state.manifest != null && !ContentTree.fromManifest(GroupManifestValidator.validate(state.manifest))
				.token()
				.equals(state.contentToken)) {
			throw new IllegalArgumentException("Client active state carries a manifest that is not its own generation");
		}
		// An absent timestamp reads through the mirror; an unreadable one is corruption of the pointer, never silent absence.
		if (state.createdAt != null && !state.createdAt.isBlank()) Instant.parse(state.createdAt);
		return state;
	}

	/** Publishes the pointer. A KEEP detachment is read from the pointer being replaced inside the locked update, so a concurrent detach can never be lost. */
	void writeActive(ActivePointer pointer) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = activeBase(pointer.document());
		state.selection = pointer.applied() == null ? null : SelectionJsons.SelectionFields.from(pointer.applied());
		if (pointer.bundle() != null) {
			state.bundleSha1 = pointer.bundle().sha1();
			state.bundleSize = pointer.bundle().size();
		}
		update(fields -> {
			ClientStorageJsons.ClientGenerationStateFields replaced = fields.active;
			state.detached = pointer.detachment() == ActivePointer.Detachment.DETACHED
					|| replaced != null && replaced.modpackId.equals(state.modpackId) && replaced.detached;
			fields.active = state;
		});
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

	private static ClientStorageJsons.ClientGenerationStateFields activeBase(PackDocument document) {
		Objects.requireNonNull(document, "installed document");
		ClientStorageJsons.ClientGenerationStateFields state = new ClientStorageJsons.ClientGenerationStateFields();
		state.modpackId = ModpackId.requireValid(document.manifest().modpackId());
		state.contentToken = HashUtils.requireDigest(document.contentToken(), "generation ID");
		state.ownershipLedger = document.ownershipLedger().toFields();
		state.manifest = document.manifest().toFields();
		state.manifestSha1 = document.policySha1();
		state.createdAt = document.createdAt().toString();
		return state;
	}

	/** What one read hands out: a top-level copy of the cached document, so no reader can edit another's answer. */
	private static ClientStorageJsons.ClientGenerationStateFields copyActive(
			ClientStorageJsons.ClientGenerationStateFields state) {
		if (state == null) return null;
		ClientStorageJsons.ClientGenerationStateFields copy = new ClientStorageJsons.ClientGenerationStateFields();
		copy.modpackId = state.modpackId;
		copy.contentToken = state.contentToken;
		copy.status = state.status;
		// These two documents are deep mutable graphs aliased into the cached state; a structural copy keeps every
		// reader's edits out of what the next read serves without a JSON round trip on the read path.
		copy.ownershipLedger = copyLedger(state.ownershipLedger);
		copy.manifest = copyManifest(state.manifest);
		copy.manifestSha1 = state.manifestSha1;
		copy.createdAt = state.createdAt;
		copy.selection = state.selection == null ? null : state.selection.copy();
		copy.bundleSha1 = state.bundleSha1 == null ? "" : state.bundleSha1;
		copy.bundleSize = state.bundleSize;
		copy.detached = state.detached;
		return copy;
	}

	private static GenerationJsons.OwnershipLedgerFields copyLedger(GenerationJsons.OwnershipLedgerFields ledger) {
		if (ledger == null) return null;
		GenerationJsons.OwnershipLedgerFields copy = new GenerationJsons.OwnershipLedgerFields();
		copy.modpackId = ledger.modpackId;
		copy.digest = ledger.digest;
		List<GenerationJsons.OwnershipLedgerFields.EntryFields> entries = new ArrayList<>(
				ledger.entries == null ? 0 : ledger.entries.size());
		if (ledger.entries != null) {
			for (GenerationJsons.OwnershipLedgerFields.EntryFields entry : ledger.entries) {
				if (entry == null) continue;
				GenerationJsons.OwnershipLedgerFields.EntryFields entryCopy = new GenerationJsons.OwnershipLedgerFields.EntryFields();
				entryCopy.logicalPath = entry.logicalPath;
				entryCopy.currentStatus = entry.currentStatus;
				List<GenerationJsons.OwnershipLedgerFields.ContentFields> hashes = new ArrayList<>(
						entry.historicalHashes == null ? 0 : entry.historicalHashes.size());
				if (entry.historicalHashes != null) {
					for (GenerationJsons.OwnershipLedgerFields.ContentFields content : entry.historicalHashes) {
						hashes.add(
								content == null ? null
										: new GenerationJsons.OwnershipLedgerFields.ContentFields(
												content.sha1, content.size));
					}
				}
				entryCopy.historicalHashes = hashes;
				entryCopy.historicalGroupIds = entry.historicalGroupIds == null ? new LinkedHashSet<>()
						: new LinkedHashSet<>(entry.historicalGroupIds);
				entries.add(entryCopy);
			}
		}
		copy.entries = entries;
		return copy;
	}

	private static ModpackJsons.CompleteModpackContentFields copyManifest(
			ModpackJsons.CompleteModpackContentFields manifest) {
		if (manifest == null) return null;
		ModpackJsons.CompleteModpackContentFields copy = new ModpackJsons.CompleteModpackContentFields();
		copy.modpackId = manifest.modpackId;
		copy.modpackName = manifest.modpackName;
		copy.automodpackVersion = manifest.automodpackVersion;
		copy.loader = manifest.loader;
		copy.loaderVersion = manifest.loaderVersion;
		copy.mcVersion = manifest.mcVersion;
		Map<String, ModpackJsons.CompleteModpackContentFields.CategoryFields> categories = new LinkedHashMap<>();
		if (manifest.categories != null) {
			for (var entry : manifest.categories.entrySet()) {
				ModpackJsons.CompleteModpackContentFields.CategoryFields category = entry.getValue();
				if (category == null) continue;
				ModpackJsons.CompleteModpackContentFields.CategoryFields categoryCopy = new ModpackJsons.CompleteModpackContentFields.CategoryFields();
				categoryCopy.name = category.name;
				categoryCopy.description = category.description;
				categoryCopy.pick = category.pick;
				categories.put(entry.getKey(), categoryCopy);
			}
		}
		copy.categories = categories;
		Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> groups = new LinkedHashMap<>();
		if (manifest.groups != null) {
			for (var entry : manifest.groups.entrySet()) {
				ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = entry.getValue();
				if (group == null) continue;
				ModpackJsons.CompleteModpackContentFields.ModpackGroupFields groupCopy = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
				groupCopy.name = group.name;
				groupCopy.description = group.description;
				groupCopy.category = group.category;
				groupCopy.selection = group.selection;
				groupCopy.requires = group.requires == null ? new LinkedHashSet<>()
						: new LinkedHashSet<>(group.requires);
				groupCopy.conflicts = group.conflicts == null ? new LinkedHashSet<>()
						: new LinkedHashSet<>(group.conflicts);
				groupCopy.compatiblePlatforms = group.compatiblePlatforms == null ? new LinkedHashSet<>()
						: new LinkedHashSet<>(group.compatiblePlatforms);
				Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
				if (group.files != null) {
					for (var file : group.files.entrySet()) {
						ModpackJsons.CompleteModpackContentFields.GroupFileFields value = file.getValue();
						if (value == null) continue;
						files.put(
								file.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
										value.size, value.editable, value.sha1, value.murmur));
					}
				}
				groupCopy.files = files;
				groups.put(entry.getKey(), groupCopy);
			}
		}
		copy.groups = groups;
		return copy;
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
		ClientStorageJsons.ClientRuntimeFields fields = ConfigTools.COMPACT
				.fromJson(text, ClientStorageJsons.ClientRuntimeFields.class);
		if (fields == null || fields.schemaVersion != 1) {
			throw new JsonParseException("Client runtime state is invalid: " + runtimeFile);
		}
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
		return fields.restartLoop == null && fields.stuckTransactionLoop == null
				&& (fields.standardModsFingerprint == null || fields.standardModsFingerprint.isEmpty())
				&& fields.session == null;
	}

	/** The in-game session the next boot settles; an unusable record reads as none, as a lost one would. */
	SessionWrites readSessionWrites() {
		ClientStorageJsons.SessionFields fields = readRuntimeLenient().session;
		if (fields == null) return SessionWrites.NONE;
		try {
			List<SessionWrites.Base> launched = new ArrayList<>();
			for (ClientStorageJsons.ClientPathRefFields row : fields.launched) {
				launched.add(new SessionWrites.Base(row.path, row.sha1, row.size));
			}
			Map<String, UpdatePlan.FileState> writes = new TreeMap<>();
			for (ClientStorageJsons.SessionWriteFields row : fields.writes) {
				writes.put(
						row.path, row.deleted ? ClientOverlaySnapshot.REMOVED
								: new UpdatePlan.FileState(row.sha1, row.size, true));
			}
			return SessionWrites.launched(fields.launchedModpackId, launched).plus(writes);
		} catch (RuntimeException unusable) {
			LOGGER.warn("Ignoring an unusable record of files written in game in {}", runtimeFile, unusable);
			return SessionWrites.NONE;
		}
	}

	void writeSessionWrites(SessionWrites session) throws IOException {
		if (!session.started()) {
			updateRuntime(runtime -> runtime.session = null);
			return;
		}
		ClientStorageJsons.SessionFields fields = new ClientStorageJsons.SessionFields();
		fields.launchedModpackId = session.pack();
		List<ClientStorageJsons.ClientPathRefFields> launched = new ArrayList<>();
		for (SessionWrites.Base base : new TreeMap<>(session.launched()).values()) {
			ClientStorageJsons.ClientPathRefFields row = new ClientStorageJsons.ClientPathRefFields();
			row.path = base.path();
			row.sha1 = base.sha1();
			row.size = base.size();
			launched.add(row);
		}
		fields.launched = launched;
		List<ClientStorageJsons.SessionWriteFields> writes = new ArrayList<>();
		for (SessionWrites.Entry entry : new TreeMap<>(session.entries()).values()) {
			ClientStorageJsons.SessionWriteFields row = new ClientStorageJsons.SessionWriteFields();
			row.path = entry.path();
			row.deleted = !entry.written().regularFile();
			row.sha1 = row.deleted ? "" : entry.written().sha1();
			row.size = row.deleted ? -1 : entry.written().size();
			writes.add(row);
		}
		fields.writes = writes;
		updateRuntime(runtime -> runtime.session = fields);
	}
}
