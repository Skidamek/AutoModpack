package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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

	/** Updates one section of {@code runtime.json} atomically, preserving all other sections. */
	static void update(Path runtimeFile, Consumer<ClientStorageJsons.ClientRuntimeFields> mutator) throws IOException {
		Objects.requireNonNull(runtimeFile, "runtime file");
		ClientStorageJsons.ClientRuntimeFields fields = readLenient(runtimeFile);
		mutator.accept(fields);
		fields.schemaVersion = 1;
		if (fields.relaunchedTrees == null) fields.relaunchedTrees = List.of();
		if (fields.generatedCopies == null) fields.generatedCopies = List.of();
		if (isEmpty(fields)) {
			Files.deleteIfExists(runtimeFile);
			return;
		}
		Files.createDirectories(runtimeFile.getParent());
		DurableFiles.writeAtomic(runtimeFile, ConfigTools.COMPACT.toJson(fields).getBytes(StandardCharsets.UTF_8));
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

		boolean changed = false;
		ClientStorageJsons.ClientRuntimeFields runtime = readLenient(runtimeFile);

		if (Files.exists(legacyProjection, LinkOption.NOFOLLOW_LINKS) && runtime.projection == null) {
			try {
				ClientStorageJsons.ProjectionStateFields parsed = ConfigTools.COMPACT.fromJson(Files.readString(legacyProjection, StandardCharsets.UTF_8),
						ClientStorageJsons.ProjectionStateFields.class);
				if (parsed != null && parsed.schemaVersion == 1 && parsed.phase != null) {
					runtime.projection = parsed;
					changed = true;
				}
			} catch (IOException | RuntimeException e) {
				LOGGER.debug("Skipping unreadable legacy projection state {}", legacyProjection, e);
			}
		}
		if (Files.exists(legacyRelaunch, LinkOption.NOFOLLOW_LINKS) && runtime.relaunchedTrees.isEmpty()) {
			try {
				ProjectionAvailability.GuardFields parsed = ConfigTools.COMPACT.fromJson(Files.readString(legacyRelaunch, StandardCharsets.UTF_8), ProjectionAvailability.GuardFields.class);
				if (parsed != null && parsed.relaunched != null && !parsed.relaunched.isEmpty()) {
					runtime.relaunchedTrees = List.copyOf(parsed.relaunched);
					changed = true;
				}
			} catch (IOException | RuntimeException e) {
				LOGGER.debug("Skipping unreadable legacy projection relaunch guard {}", legacyRelaunch, e);
			}
		}
		if (Files.exists(legacyRestart, LinkOption.NOFOLLOW_LINKS) && runtime.restartLoop == null) {
			ClientStorageJsons.LoopGuardFields parsed = readLegacyLoop(legacyRestart);
			if (parsed != null) {
				runtime.restartLoop = parsed;
				changed = true;
			}
		}
		if (Files.exists(legacyStuck, LinkOption.NOFOLLOW_LINKS) && runtime.stuckTransactionLoop == null) {
			ClientStorageJsons.LoopGuardFields parsed = readLegacyLoop(legacyStuck);
			if (parsed != null) {
				runtime.stuckTransactionLoop = parsed;
				changed = true;
			}
		}
		if (Files.exists(legacyGenerated, LinkOption.NOFOLLOW_LINKS) && runtime.generatedCopies.isEmpty()) {
			try {
				ClientStorageJsons.ClientGeneratedCopiesIndexFields parsed = ConfigTools.readState(legacyGenerated, ClientStorageJsons.ClientGeneratedCopiesIndexFields.class,
						"Legacy generated-copy state", fields -> fields).orElse(null);
				if (parsed != null && parsed.states != null && !parsed.states.isEmpty()) {
					runtime.generatedCopies = new ArrayList<>(parsed.states);
					changed = true;
				}
			} catch (IOException | RuntimeException e) {
				LOGGER.debug("Skipping unreadable legacy generated copies {}", legacyGenerated, e);
			}
		}

		if (changed) {
			Files.createDirectories(runtimeFile.getParent());
			DurableFiles.writeAtomic(runtimeFile, ConfigTools.COMPACT.toJson(runtime).getBytes(StandardCharsets.UTF_8));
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

	private static ClientStorageJsons.LoopGuardFields readLegacyLoop(Path file) {
		try {
			ClientStorageJsons.LoopGuardFields parsed = ConfigTools.GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), ClientStorageJsons.LoopGuardFields.class);
			if (parsed != null && parsed.schemaVersion == 1 && parsed.fingerprint != null && !parsed.fingerprint.isBlank() && parsed.allowedRestarts > 0) return parsed;
		} catch (IOException | RuntimeException e) {
			LOGGER.debug("Skipping unreadable legacy loop guard {}", file, e);
		}
		return null;
	}
}
