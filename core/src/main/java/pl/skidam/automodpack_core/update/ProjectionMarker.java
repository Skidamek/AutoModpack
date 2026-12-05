package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The one durable answer to "may a loader scan {@code active/} as it stands": the projection marker embedded in
 * {@code runtime.json}. Invariants:
 * <ul>
 * <li><b>P1 (loadable).</b> Absent or clean means {@code active/} is one complete projection; every other writer only
 * re-links files to that same tree and says so with {@link #touched}.</li>
 * <li><b>P2 (marked before mixed).</b> The dirty marker with its complete fallback is durable before the first
 * projection write; clean returns only after COMMITTED or a restore.</li>
 * <li><b>P3 (gates consult it).</b> Every loader gate refuses {@code active/} while the marker is dirty or unreadable.</li>
 * <li><b>P4 (a boot never runs on owed projection work).</b> Boot recovery and the publication sweep restore the
 * fallback whenever they leave a dirty projection behind.</li>
 * <li><b>P5 (tree identity).</b> A clean marker names the digest of the tree it vouches for; a dirty one names the tree
 * it converges to, so a loader can tell whether it scanned this boot's content.</li>
 * <li><b>P6 (bad contents are never a reason to load doubt).</b> Only content that parses to no valid marker is
 * {@link UnreadableException}; physical failures propagate. Unreadable contents are set aside and the marker fails safe
 * to dirty; recovery restores the recorded or committed fallback.</li>
 * <li><b>P7 (missing means legacy, deliberately).</b> No marker reads as clean because older versions only left
 * complete projections; an interrupted non-atomic replace leaves a temporary, which reads as unreadable.</li>
 * </ul>
 */
public final class ProjectionMarker {
	private static final Logger LOGGER = LogManager.getLogger(ProjectionMarker.class);
	public static final class UnreadableException extends IOException {
		UnreadableException(String message, Throwable cause) {
			super(message, cause);
		}
	}
	public enum Fallback {
		RECORDED,
		COMMITTED
	}
	public record Row(String path, String sha1, long size) {
		public Row {
			path = LogicalPath.normalize(path);
			if (!HashUtils.isSha1(sha1)) throw new IllegalArgumentException("Invalid projection row hash for " + path);
			sha1 = HashUtils.normalizeSha1(sha1);
			if (size < 0) throw new IllegalArgumentException("Negative projection row size for " + path);
		}
	}
	private static final ProjectionMarker CLEAN = new ProjectionMarker(false, null, null, Fallback.RECORDED, null, List.of());
	private final boolean dirty;
	private final String transactionId;
	private final String markedGeneration;
	private final Fallback fallbackSource;
	private final String treeDigest;
	private final List<Row> fallback;
	private ProjectionMarker(boolean dirty, String transactionId, String markedGeneration, Fallback fallbackSource, String treeDigest, List<Row> fallback) {
		this.dirty = dirty;
		this.transactionId = transactionId;
		this.markedGeneration = markedGeneration;
		// A clean marker does not persist it; the read rejects a dirty one that does not name it.
		this.fallbackSource = fallbackSource == null ? Fallback.RECORDED : fallbackSource;
		this.treeDigest = treeDigest;
		this.fallback = List.copyOf(fallback);
	}

	public boolean dirty() {
		return dirty;
	}

	public String transactionId() {
		return transactionId;
	}

	public String markedGeneration() {
		return markedGeneration;
	}

	public Fallback fallbackSource() {
		return fallbackSource;
	}

	public String treeDigest() {
		return treeDigest;
	}

	public List<Row> fallback() {
		return fallback;
	}

	public static Path file(Path gameDirectory) {
		return gameDirectory.resolve(StoragePaths.CLIENT_RUNTIME_FILE).normalize();
	}

	public static ProjectionMarker read(ClientStorage storage) throws IOException {
		return read(storage.runtimeFile());
	}

	public static ProjectionMarker read(Path file) throws IOException {
		return read(file, READ_ATTEMPTS, READ_RETRY_MILLIS);
	}

	static ProjectionMarker read(Path file, int attempts, long retryMillis) throws IOException {
		byte[] bytes;
		try {
			bytes = readBytes(file, attempts, retryMillis);
		} catch (NoSuchFileException missing) {
			if (interruptedReplace(file)) throw new UnreadableException("Projection marker is missing beside the temporary of an interrupted replace: " + file, missing);
			return CLEAN;
		}
		try {
			String text = new String(bytes, StandardCharsets.UTF_8);
			JsonObject runtime = ConfigTools.COMPACT.fromJson(text, JsonObject.class);
			return fromRuntime(runtime, file);
		} catch (JsonParseException | IllegalStateException | IllegalArgumentException e) {
			throw new UnreadableException("Projection marker is unreadable: " + file, e);
		}
	}

	static ProjectionMarker fromRuntime(JsonObject runtime, Path file) throws UnreadableException {
		if (runtime == null) throw new UnreadableException("Client runtime state is invalid: " + file, null);
		int schemaVersion;
		try {
			schemaVersion = runtime.has("schemaVersion") ? runtime.get("schemaVersion").getAsInt() : -1;
		} catch (RuntimeException e) {
			throw new UnreadableException("Client runtime schema version is invalid: " + file, e);
		}
		if (schemaVersion != 1) throw new UnreadableException("Client runtime state is invalid: " + file, null);
		JsonElement projection = runtime.get("projection");
		if (projection == null || projection.isJsonNull()) return CLEAN;
		if (!projection.isJsonObject()) throw new UnreadableException("Projection marker is invalid: " + file, null);
		JsonObject fields = projection.getAsJsonObject();
		if (fields.has("dirty")) return fromFields(ConfigTools.COMPACT.fromJson(fields, ClientStorageJsons.ProjectionMarkerFields.class), file);
		throw new UnreadableException("Projection marker has no dirty bit: " + file, null);
	}

	private static ProjectionMarker fromFields(ClientStorageJsons.ProjectionMarkerFields fields, Path file) throws UnreadableException {
		if (fields == null) throw new UnreadableException("Projection marker is invalid: " + file, null);
		Fallback fallbackSource = fallbackSource(fields.fallbackSource, file);
		List<Row> rows = rows(fields.fallback, file);
		if (!fields.dirty && !rows.isEmpty()) throw new UnreadableException("Clean projection marker carries a fallback: " + file, null);
		if (fields.dirty && fallbackSource == null) throw new UnreadableException("Dirty projection marker does not name its fallback source: " + file, null);
		if (fields.treeDigest != null && !HashUtils.isSha1(fields.treeDigest)) throw new UnreadableException("Projection marker tree digest is invalid: " + file, null);
		return new ProjectionMarker(fields.dirty, fields.transactionId, fields.markedGeneration, fallbackSource, fields.treeDigest, rows);
	}

	private static Fallback fallbackSource(String name, Path file) throws UnreadableException {
		if (name == null) return null;
		try {
			return Fallback.valueOf(name);
		} catch (IllegalArgumentException e) {
			throw new UnreadableException("Projection marker fallback source is invalid: " + file, e);
		}
	}

	private static List<Row> rows(List<ClientStorageJsons.ProjectionMarkerFields.ProjectionRowFields> persisted, Path file) throws UnreadableException {
		List<Row> rows = new ArrayList<>();
		try {
			if (persisted != null) for (ClientStorageJsons.ProjectionMarkerFields.ProjectionRowFields row : persisted) rows.add(new Row(row.path, row.sha1, row.size));
		} catch (RuntimeException e) {
			throw new UnreadableException("Projection marker fallback is invalid: " + file, e);
		}
		return rows;
	}

	private static byte[] readBytes(Path file, int attempts, long retryMillis) throws IOException {
		for (int attempt = 1;; attempt++) {
			try {
				return Files.readAllBytes(file);
			} catch (NoSuchFileException missing) {
				throw missing;
			} catch (IOException physical) {
				if (attempt >= attempts) throw physical;
				try {
					Thread.sleep(retryMillis);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					throw physical;
				}
			}
		}
	}
	private static final int READ_ATTEMPTS = 3;
	private static final long READ_RETRY_MILLIS = 25;
	static boolean interruptedReplace(Path file) throws IOException {
		Path parent = file.getParent();
		if (parent == null || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) return false;
		String prefix = "." + file.getFileName() + ".";
		try (Stream<Path> siblings = Files.list(parent)) {
			return siblings.map(path -> path.getFileName().toString()).anyMatch(name -> name.startsWith(prefix) && name.endsWith(DurableFiles.TEMPORARY_SUFFIX));
		}
	}

	public enum Standing {
		SETTLED,
		CONVERGING,
		UNREADABLE,
		UNAVAILABLE
	}
	public record Inspection(Standing standing, ProjectionMarker state, IOException failure) {
		public String refusal() {
			return switch (standing) {
				case SETTLED -> null;
				case CONVERGING -> "a projection update has not finished (transaction " + state.transactionId() + ")";
				case UNREADABLE, UNAVAILABLE -> "the projection marker cannot be read (" + failure.getMessage() + ")";
			};
		}
	}

	public static Inspection inspect(ClientStorage storage) {
		return inspect(storage.projectionStateFile());
	}

	public static Inspection inspect(Path file) {
		return inspect(file, READ_ATTEMPTS, READ_RETRY_MILLIS);
	}

	public static Inspection inspect(Path file, int attempts, long retryMillis) {
		try {
			ProjectionMarker state = read(file, attempts, retryMillis);
			return new Inspection(state.dirty() ? Standing.CONVERGING : Standing.SETTLED, state, null);
		} catch (UnreadableException unreadable) {
			return new Inspection(Standing.UNREADABLE, null, unreadable);
		} catch (IOException unavailable) {
			return new Inspection(Standing.UNAVAILABLE, null, unavailable);
		}
	}

	public static boolean owed(ClientStorage storage) throws IOException {
		Inspection inspection = inspect(storage);
		return switch (inspection.standing()) {
			case SETTLED -> false;
			case CONVERGING, UNREADABLE -> true;
			case UNAVAILABLE -> throw inspection.failure();
		};
	}

	static void setAsideUnreadable(ClientStorage storage, UnreadableException cause) throws IOException {
		LOGGER.error("The projection marker is unreadable; keeping it as evidence and repairing it", cause);
		Path file = storage.projectionStateFile();
		if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) DurableFiles.setAside(file, "Projection marker", cause);
		// The temporary of an interrupted non-atomic replace (P7) is evidence too: it is no longer the next document.
		Path parent = file.getParent();
		String prefix = "." + file.getFileName() + ".";
		try (Stream<Path> siblings = Files.list(parent)) {
			for (Path sibling : siblings.toList())
				if (sibling.getFileName().toString().startsWith(prefix) && sibling.getFileName().toString().endsWith(DurableFiles.TEMPORARY_SUFFIX))
					Files.move(sibling, parent.resolve(file.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER + "temporary-" + sibling.getFileName().toString().substring(1)));
		}
	}

	static ProjectionMarker converging(ClientStorage storage, String transactionId, List<Row> fallback, String treeDigest) throws IOException {
		ProjectionMarker current = read(storage);
		// Re-entering keeps the first fallback: it is the last complete tree.
		if (current.dirty)
			return write(storage, new ProjectionMarker(true, transactionId, current.markedGeneration, current.fallbackSource, treeDigest, current.fallback));
		return write(storage, new ProjectionMarker(true, transactionId, activeGeneration(storage), Fallback.RECORDED, treeDigest, fallback));
	}

	static ProjectionMarker converging(ClientStorage storage, String transactionId, List<Row> fallback) throws IOException {
		return converging(storage, transactionId, fallback, null);
	}

	static ProjectionMarker repairClean(ClientStorage storage) throws IOException {
		return write(storage, new ProjectionMarker(false, null, activeGeneration(storage), Fallback.RECORDED, null, List.of()));
	}

	static ProjectionMarker repairDirty(ClientStorage storage) throws IOException {
		return write(storage, new ProjectionMarker(true, null, activeGeneration(storage), Fallback.COMMITTED, null, List.of()));
	}

	static ProjectionMarker settled(ClientStorage storage, String transactionId) throws IOException {
		ProjectionMarker current;
		try {
			current = read(storage);
		} catch (UnreadableException e) {
			// The transaction committed after converging, so the tree is complete; only the marker needs repair.
			setAsideUnreadable(storage, e);
			return write(storage, new ProjectionMarker(false, transactionId, null, Fallback.RECORDED, null, List.of()));
		}
		if (!current.dirty && Objects.equals(current.transactionId, transactionId)) return current;
		return write(storage, new ProjectionMarker(false, transactionId, null, Fallback.RECORDED, current.treeDigest, List.of()));
	}

	static ProjectionMarker restored(ClientStorage storage, List<Row> rows) throws IOException {
		return write(storage, new ProjectionMarker(false, null, null, Fallback.RECORDED, rows == null ? null : digest(rows), List.of()));
	}

	public static void touched(ClientStorage storage) throws IOException {
		ProjectionMarker current = read(storage);
		write(storage, new ProjectionMarker(current.dirty, current.transactionId, current.markedGeneration, current.fallbackSource, current.dirty ? current.treeDigest : null,
				current.fallback));
	}

	static String digest(List<Row> rows) {
		try {
			MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
			for (Row row : rows.stream().sorted(Comparator.comparing(Row::path)).toList())
				sha1.update((row.path() + "\0" + row.sha1() + "\0" + row.size() + "\n").getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(sha1.digest());
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	static String activeGeneration(ClientStorage storage) throws IOException {
		var active = storage.readActiveState();
		return active == null ? null : active.contentToken;
	}

	private static ProjectionMarker write(ClientStorage storage, ProjectionMarker marker) throws IOException {
		ClientStorageJsons.ProjectionMarkerFields fields = toFields(marker);
		storage.stateFiles().updateRuntime(runtime -> runtime.projection = fields);
		return marker;
	}

	private static ClientStorageJsons.ProjectionMarkerFields toFields(ProjectionMarker marker) {
		ClientStorageJsons.ProjectionMarkerFields fields = new ClientStorageJsons.ProjectionMarkerFields();
		fields.dirty = marker.dirty;
		fields.transactionId = marker.transactionId;
		fields.treeDigest = marker.treeDigest;
		if (marker.dirty) {
			fields.markedGeneration = marker.markedGeneration;
			fields.fallbackSource = marker.fallbackSource == null ? null : marker.fallbackSource.name();
			fields.fallback = new ArrayList<>();
			for (Row row : marker.fallback) {
				ClientStorageJsons.ProjectionMarkerFields.ProjectionRowFields persisted = new ClientStorageJsons.ProjectionMarkerFields.ProjectionRowFields();
				persisted.path = row.path();
				persisted.sha1 = row.sha1();
				persisted.size = row.size();
				fields.fallback.add(persisted);
			}
		}
		return fields;
	}
}
