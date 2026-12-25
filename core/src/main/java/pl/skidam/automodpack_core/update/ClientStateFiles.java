package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonParseException;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileCache.StatSnapshot;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;

/**
 * Owns the two durable client documents and the one lock both are written under:
 * {@code automodpack/client/state.json} holds all unique client state (active pack pointer with its generated bundle,
 * group selections, relay consents, pending install, and editable overlay rows), and
 * {@code automodpack/client/runtime.json} holds rebuildable runtime state (loop guards and the standard-mods
 * fingerprint). Every runtime section is rebuilt or advisory, so a missing or unusable document reads as empty and a
 * guard write may replace it.
 */
public final class ClientStateFiles {
	private static final Logger LOGGER = LogManager.getLogger(ClientStateFiles.class);
	private static final String ACTIVE_POINTER_EVIDENCE_INFIX = ".active-pointer-";

	private final Path stateFile;
	private final Path runtimeFile;
	private final Path mutationLockFile;
	private final Durable.Unique<ClientStorageJsons.ClientStateFields> stateDocument;
	private volatile Cached cached;

	private record Cached(FileCache.FileFingerprint fingerprint, StateSnapshot snapshot) {}

	public ClientStateFiles(Path stateFile, Path runtimeFile, Path mutationLockFile) {
		this.stateFile = Objects.requireNonNull(stateFile, "state file").toAbsolutePath().normalize();
		this.runtimeFile = Objects.requireNonNull(runtimeFile, "runtime file").toAbsolutePath().normalize();
		this.mutationLockFile = Objects.requireNonNull(mutationLockFile, "mutation lock file")
				.toAbsolutePath()
				.normalize();
		this.stateDocument = stateDocument(
				this.stateFile, Durable.Options.defaults().withLockPath(this.mutationLockFile));
	}

	Path stateFile() {
		return stateFile;
	}

	/** Compatibility view: a fresh mutable DTO copy of the full state. */
	ClientStorageJsons.ClientStateFields read() throws IOException {
		return snapshot().toFields();
	}

	public StateSnapshot snapshot() throws IOException {
		StatSnapshot stats;
		try {
			stats = FileCache.statSnapshot(stateFile);
		} catch (NoSuchFileException missing) {
			cached = null;
			return StateSnapshot.EMPTY;
		}
		FileCache.FileFingerprint fingerprint = stats.fingerprint();
		Cached hit = cached;
		if (hit != null && hit.fingerprint.equals(fingerprint)) return hit.snapshot;
		StateSnapshot snapshot = stateDocument.readUnlocked().map(StateSnapshot::of).orElse(StateSnapshot.EMPTY);
		remember(stats, snapshot);
		return snapshot;
	}

	/** A file without an identity could be replaced unseen, so its content is never cached. */
	private void remember(StatSnapshot stats, StateSnapshot snapshot) {
		FileCache.FileFingerprint fingerprint = stats.fingerprint();
		boolean tracked = stats.isTrackedRegularFile() && fingerprint.fileKey() != null
				&& !fingerprint.fileKey().isEmpty();
		cached = tracked ? new Cached(fingerprint, snapshot) : null;
	}

	/**
	 * One read-modify-write under the mutation lock: every section shares this file, so an unlocked writer of one
	 * section (a selection saved from the UI) would otherwise drop a concurrent write of another (the active pointer).
	 */
	public void mutate(Consumer<MutableClientState> edit) throws IOException {
		ClientStorageMutation.run(mutationLockFile, () -> {
			StateSnapshot current = snapshot();
			MutableClientState state = new MutableClientState(current);
			edit.accept(state);
			StateSnapshot next = state.freeze();
			if (next.isEmpty()) {
				Files.deleteIfExists(stateFile);
				cached = null;
				return;
			}
			ClientStorageJsons.ClientStateFields fields = next.toFields();
			if (ConfigTools.COMPACT.toJson(fields).equals(ConfigTools.COMPACT.toJson(current.toFields()))) return;
			stateDocument.writeUnlocked(fields);
			remember(FileCache.statSnapshot(stateFile), next);
		});
	}

	/**
	 * Clears the active pointer under the mutation lock and writes the pointer it retired as its own JSON document
	 * next to the state file, so evidence of the pointer survives while every other section stays untouched. Returns
	 * the evidence file, or null when no pointer was active.
	 */
	Path retireActivePointerForEvidence() throws IOException {
		return ClientStorageMutation.run(mutationLockFile, () -> {
			ActivePointerView active = snapshot().active();
			if (active == null) return null;
			Path file = stateFile.resolveSibling(
					stateFile.getFileName() + ACTIVE_POINTER_EVIDENCE_INFIX + UUID.randomUUID() + ".json");
			DurableFiles.writeAtomic(file, ConfigTools.GSON.toJson(active.toFields()).getBytes(StandardCharsets.UTF_8));
			mutate(MutableClientState::clearActive);
			return file;
		});
	}

	/**
	 * Reads the active pack pointer directly for pre-preload loader gates, falling back to legacy active-state.json before
	 * first migration. A visited pack reads as none: the boot ends its visit before the game loads.
	 */
	static ClientStorageJsons.ClientGenerationStateFields readActiveForBootGate(Path gameDirectory) throws IOException {
		Path stateFile = gameDirectory.resolve(StoragePaths.CLIENT_STATE_FILE).normalize();
		if (Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
			ClientStorageJsons.ClientStateFields state = stateDocument(stateFile, Durable.Options.defaults())
					.readUnlocked()
					.orElse(null);
			if (state == null || state.active == null) return null;
			boolean visited = state.visit != null && state.active.modpackId.equals(state.visit.modpackId);
			return visited ? null : state.active;
		}
		return legacyActive(gameDirectory).orElse(null);
	}

	/** The rc.1-rc.7 {@code active-state.json}. */
	static Optional<ClientStorageJsons.ClientGenerationStateFields> legacyActive(Path gameDirectory)
			throws IOException {
		Path legacy = gameDirectory.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE).normalize();
		return Durable
				.unique(
						legacy, ClientStorageJsons.ClientGenerationStateFields.class, "Client active state",
						ClientStateFiles::validatedActive)
				.readUnlocked();
	}

	private static Durable.Unique<ClientStorageJsons.ClientStateFields> stateDocument(
			Path stateFile,
			Durable.Options options) {
		return Durable.unique(
				stateFile, ClientStorageJsons.ClientStateFields.class, "Client state", ClientStateFiles::validatedState,
				options);
	}

	static ClientStorageJsons.ClientStateFields validatedState(ClientStorageJsons.ClientStateFields state) {
		StateSnapshot.of(state);
		return state;
	}

	static ClientStorageJsons.ClientGenerationStateFields validatedActive(
			ClientStorageJsons.ClientGenerationStateFields state) {
		ActivePointerView.of(state);
		return state;
	}

	/** Lenient read for rebuildable guards/indexes: missing or corrupt content reads as empty. */
	ClientStorageJsons.ClientRuntimeFields readRuntimeLenient() {
		try {
			ClientStorageJsons.ClientRuntimeFields fields = ConfigTools.COMPACT.fromJson(
					Files.readString(runtimeFile, StandardCharsets.UTF_8),
					ClientStorageJsons.ClientRuntimeFields.class);
			if (fields == null || fields.schemaVersion != 1) {
				throw new JsonParseException("Client runtime state is invalid: " + runtimeFile);
			}
			return fields;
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
				return;
			}
			Files.createDirectories(runtimeFile.getParent());
			DurableFiles.writeAtomic(runtimeFile, ConfigTools.COMPACT.toJson(fields).getBytes(StandardCharsets.UTF_8));
		});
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
			for (ClientStorageJsons.LaunchedFileFields row : fields.launched) {
				String modpackId = row.modpackId == null || row.modpackId.isEmpty() ? fields.launchedModpackId
						: row.modpackId;
				launched.add(new SessionWrites.Base(modpackId, row.path, row.sha1, row.size));
			}
			Map<String, FileState> writes = new TreeMap<>();
			Set<String> merged = new HashSet<>();
			for (ClientStorageJsons.SessionWriteFields row : fields.writes) {
				writes.put(
						row.path,
						row.deleted ? ClientOverlaySnapshot.REMOVED : new FileState(row.sha1, row.size, true));
				if (row.merged) merged.add(PathFold.key(row.path));
			}
			return SessionWrites.launched(launched, fields.merges == null ? Map.of() : fields.merges)
					.plus(writes, merged);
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
		List<ClientStorageJsons.LaunchedFileFields> launched = new ArrayList<>();
		for (SessionWrites.Base base : new TreeMap<>(session.launched()).values()) {
			ClientStorageJsons.LaunchedFileFields row = new ClientStorageJsons.LaunchedFileFields();
			row.modpackId = base.pack();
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
			row.merged = entry.merged();
			writes.add(row);
		}
		fields.writes = writes;
		fields.merges = session.merges().isEmpty() ? null : session.merges();
		updateRuntime(runtime -> runtime.session = fields);
	}
}
