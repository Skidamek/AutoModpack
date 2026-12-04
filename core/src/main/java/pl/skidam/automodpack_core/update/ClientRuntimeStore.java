package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonParseException;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.DurableFiles;

/**
 * Owns {@code automodpack/client/runtime.json}: all transient/rebuildable client runtime state in one file
 * (projection phase, projection relaunch guard, restart/stuck loop guards, and generated-copies index).
 */
public final class ClientRuntimeStore {
	private static final Logger LOGGER = LogManager.getLogger(ClientRuntimeStore.class);

	private ClientRuntimeStore() {}

	static Path file(Path gameDirectory) {
		return gameDirectory.resolve(StoragePaths.CLIENT_RUNTIME_FILE).normalize();
	}

	/** Lenient read for rebuildable guards/indexes: missing or corrupt content reads as empty. */
	static ClientStorageJsons.ClientRuntimeFields readLenient(Path runtimeFile) {
		try {
			ClientStorageJsons.ClientRuntimeFields fields = ConfigTools.COMPACT.fromJson(Files.readString(runtimeFile, StandardCharsets.UTF_8), ClientStorageJsons.ClientRuntimeFields.class);
			if (fields == null || fields.schemaVersion != 1) return new ClientStorageJsons.ClientRuntimeFields();
			if (fields.relaunchedTrees == null) fields.relaunchedTrees = List.of();
			if (fields.generatedCopies == null) fields.generatedCopies = List.of();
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
	 * two writers of different sections never drop each other's write. The read here is strict, unlike
	 * {@link #readLenient}: the file also carries the projection phase, and a lenient empty read written back would erase
	 * a converging phase, which reads as settled (ProjectionState P6, P7). Only a missing file is empty; unparseable
	 * contents stay for the projection repair to set aside, and a physical read failure propagates.
	 */
	static void update(Path runtimeFile, Consumer<ClientStorageJsons.ClientRuntimeFields> mutator) throws IOException {
		Objects.requireNonNull(runtimeFile, "runtime file");
		// Boot gates may write before ClientStorage initialized client/; the lock file lives there too.
		Files.createDirectories(runtimeFile.getParent());
		ClientStorageMutation.run(runtimeFile.resolveSibling(StoragePaths.CLIENT_MUTATION_LOCK_FILE.getFileName()), () -> {
			ClientStorageJsons.ClientRuntimeFields fields = readForUpdate(runtimeFile);
			mutator.accept(fields);
			fields.schemaVersion = 1;
			if (fields.relaunchedTrees == null) fields.relaunchedTrees = List.of();
			if (fields.generatedCopies == null) fields.generatedCopies = List.of();
			if (isEmpty(fields)) {
				Files.deleteIfExists(runtimeFile);
				return null;
			}
			Files.createDirectories(runtimeFile.getParent());
			DurableFiles.writeAtomic(runtimeFile, ConfigTools.COMPACT.toJson(fields).getBytes(StandardCharsets.UTF_8));
			return null;
		});
	}

	private static ClientStorageJsons.ClientRuntimeFields readForUpdate(Path runtimeFile) throws IOException {
		String text;
		try {
			text = Files.readString(runtimeFile, StandardCharsets.UTF_8);
		} catch (NoSuchFileException missing) {
			if (ProjectionState.interruptedReplace(runtimeFile))
				throw new ProjectionState.UnreadableException("Client runtime state is missing beside the temporary of an interrupted replace: " + runtimeFile, missing);
			return new ClientStorageJsons.ClientRuntimeFields();
		}
		ClientStorageJsons.ClientRuntimeFields fields;
		try {
			fields = ConfigTools.COMPACT.fromJson(text, ClientStorageJsons.ClientRuntimeFields.class);
		} catch (JsonParseException | IllegalStateException e) {
			throw new ProjectionState.UnreadableException("Client runtime state is unreadable: " + runtimeFile, e);
		}
		if (fields == null || fields.schemaVersion != 1) throw new ProjectionState.UnreadableException("Client runtime state is invalid: " + runtimeFile, null);
		if (fields.relaunchedTrees == null) fields.relaunchedTrees = List.of();
		if (fields.generatedCopies == null) fields.generatedCopies = List.of();
		return fields;
	}

	public static String readStandardModsFingerprint(ClientStorage storage) {
		String value = readLenient(storage.runtimeFile()).standardModsFingerprint;
		return value == null ? "" : value;
	}

	public static void writeStandardModsFingerprint(ClientStorage storage, String fingerprint) throws IOException {
		String value = fingerprint == null ? "" : fingerprint;
		if (value.equals(readStandardModsFingerprint(storage))) return;
		update(storage.runtimeFile(), runtime -> runtime.standardModsFingerprint = value);
	}

	private static boolean isEmpty(ClientStorageJsons.ClientRuntimeFields fields) {
		return fields.projection == null && (fields.relaunchedTrees == null || fields.relaunchedTrees.isEmpty()) && fields.restartLoop == null && fields.stuckTransactionLoop == null
				&& (fields.generatedCopies == null || fields.generatedCopies.isEmpty()) && (fields.standardModsFingerprint == null || fields.standardModsFingerprint.isEmpty());
	}

	/** One-shot migration of rc.1-rc.7 runtime/guard/temp files into {@code client/runtime.json} and cleanup. */
	static void migrateLegacy(ClientStorage storage) throws IOException {
		Path gameDir = storage.gameDirectory();
		Path runtimeFile = storage.runtimeFile();
		Path legacyProjection = gameDir.resolve(StoragePaths.LEGACY_CLIENT_PROJECTION_STATE_FILE).normalize();
		Path legacyRelaunch = gameDir.resolve(StoragePaths.LEGACY_CLIENT_PROJECTION_RELAUNCH_FILE).normalize();
		Path legacyRestart = gameDir.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE).normalize();
		Path legacyStuck = gameDir.resolve(StoragePaths.LEGACY_CLIENT_STUCK_TRANSACTION_STATE_FILE).normalize();
		Path legacyGenerated = gameDir.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_FILE).normalize();

		ClientStorageJsons.ClientRuntimeFields current;
		try {
			current = readForUpdate(runtimeFile);
		} catch (ProjectionState.UnreadableException unreadable) {
			LOGGER.warn("Deferring the rc.7 client runtime migration until the runtime state can be read: {}", unreadable.getMessage());
			return;
		}

		// Unusable sidecar content is set aside as evidence by readState; real IO trouble propagates so the next boot retries.
		ClientStorageJsons.ProjectionStateFields projection = current.projection == null
				? ConfigTools.readState(legacyProjection, ClientStorageJsons.ProjectionStateFields.class, "rc.7 projection state", fields -> {
					if (fields.schemaVersion != 1 || fields.phase == null) throw new IllegalArgumentException("Unsupported projection state");
					return fields;
				}).orElse(null)
				: null;
		List<String> relaunched = current.relaunchedTrees.isEmpty()
				? ConfigTools.readState(legacyRelaunch, ProjectionAvailability.GuardFields.class, "rc.7 projection relaunch guard",
						fields -> fields.relaunched == null ? List.<String>of() : fields.relaunched).orElse(null)
				: null;
		ClientStorageJsons.LoopGuardFields restartLoop = current.restartLoop == null ? readLegacyLoop(legacyRestart, "rc.7 restart loop guard") : null;
		ClientStorageJsons.LoopGuardFields stuckLoop = current.stuckTransactionLoop == null ? readLegacyLoop(legacyStuck, "rc.7 stuck transaction guard") : null;
		List<ClientStorageJsons.ClientGeneratedCopiesFields> generated = current.generatedCopies.isEmpty()
				? ConfigTools.readState(legacyGenerated, ClientStorageJsons.ClientGeneratedCopiesIndexFields.class, "rc.7 generated-copy state",
						fields -> fields.states == null ? List.<ClientStorageJsons.ClientGeneratedCopiesFields>of() : fields.states).orElse(null)
				: null;
		if (projection != null || relaunched != null && !relaunched.isEmpty() || restartLoop != null || stuckLoop != null || generated != null && !generated.isEmpty()) {
			// The strict update: a lenient empty read written back would erase a converging projection phase.
			update(runtimeFile, runtime -> {
				if (runtime.projection == null) runtime.projection = projection;
				if (runtime.relaunchedTrees.isEmpty() && relaunched != null) runtime.relaunchedTrees = List.copyOf(relaunched);
				if (runtime.restartLoop == null) runtime.restartLoop = restartLoop;
				if (runtime.stuckTransactionLoop == null) runtime.stuckTransactionLoop = stuckLoop;
				if (runtime.generatedCopies.isEmpty() && generated != null) runtime.generatedCopies = new ArrayList<>(generated);
			});
		}

		Files.deleteIfExists(legacyProjection);
		Files.deleteIfExists(legacyRelaunch);
		Files.deleteIfExists(legacyRestart);
		Files.deleteIfExists(legacyStuck);
		Files.deleteIfExists(legacyGenerated);
		Files.deleteIfExists(gameDir.resolve(StoragePaths.LEGACY_CLIENT_HOST_VALIDATORS_FILE));
		Files.deleteIfExists(gameDir.resolve(StoragePaths.LEGACY_CLIENT_CONTENT_TEMP_FILE));
		Files.deleteIfExists(gameDir.resolve(StoragePaths.LEGACY_CLIENT_JOURNAL_TEMP_FILE));
	}

	/** An exhausted or blank guard has nothing to carry over; an unknown schema is unusable content. */
	private static ClientStorageJsons.LoopGuardFields readLegacyLoop(Path file, String description) throws IOException {
		ClientStorageJsons.LoopGuardFields parsed = ConfigTools.readState(file, ClientStorageJsons.LoopGuardFields.class, description, fields -> {
			if (fields.schemaVersion != 1) throw new IllegalArgumentException("Unsupported loop guard schema " + fields.schemaVersion);
			return fields;
		}).orElse(null);
		return parsed != null && parsed.fingerprint != null && !parsed.fingerprint.isBlank() && parsed.allowedRestarts > 0 ? parsed : null;
	}
}
