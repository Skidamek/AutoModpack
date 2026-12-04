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
 * {@code runtime.json}.
 *
 * <p>
 * Invariants, each enforced where named:
 * <ul>
 * <li><b>P1 (loadable).</b> While the marker is absent or clean, {@code active/} is one complete projection: the one the
 * last committed transaction converged it to (or, for a detached pack, what the player made of it). Every other writer
 * of {@code active/} (offline repair) only re-links files to that same projection, and says so with {@link #touched}.</li>
 * <li><b>P2 (marked before mixed).</b> The commit persists the dirty marker, with the complete fallback tree
 * {@code active/} held at that moment, before its first projection write ({@code ProjectionConvergence.converge}), and
 * returns to clean only after its transaction's COMMITTED marker, or after the fallback was restored.</li>
 * <li><b>P3 (gates consult it).</b> Every loader gate refuses {@code active/} while the marker is dirty or cannot be
 * read, for any reason: {@link ProjectionAvailability#loadableModsDirectory}, {@code ClientLaunch.hasActiveProjection}
 * and {@code ProjectionLoader}, through {@link ProjectionAvailability}.</li>
 * <li><b>P4 (a boot never runs on owed projection work).</b> Boot recovery and the publication sweep restore the
 * fallback from CAS whenever they leave a dirty projection behind ({@code BootRecovery.settleProjection},
 * {@code PublicationSweep}).</li>
 * <li><b>P5 (tree identity).</b> A clean marker names the digest of the tree it vouches for, and a dirty one names the
 * digest of the tree it converges to, so a loader that scanned before recovery can tell whether it scanned the content
 * this boot runs on, even across a restore to the same tree.</li>
 * <li><b>P6 (bad contents are never a reason to load doubt).</b> Only content that parses to no valid marker is
 * {@link UnreadableException}; a read that fails physically (permissions, I/O, a sharing violation) propagates as the
 * plain IOException it is, and no writer treats it as corruption. Unreadable contents are set aside as evidence and the
 * marker fails safe to dirty, because whether a convergence was in flight cannot be rebuilt; recovery restores the
 * recorded or committed fallback, then settles.</li>
 * <li><b>P7 (missing means legacy, deliberately).</b> No marker reads as clean, because every version before this one
 * left only complete projections behind and an upgrade must keep loading them. The one way a marker of this version
 * goes missing - a filesystem without atomic rename replacing it - leaves its temporary behind, and that reads as
 * unreadable instead.</li>
 * </ul>
 */
public final class ProjectionMarker {
	private static final Logger LOGGER = LogManager.getLogger(ProjectionMarker.class);

	/** The marker exists but its content proves nothing: a torn or foreign write. Never a physical read failure. */
	public static final class UnreadableException extends IOException {
		UnreadableException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	/** Where a dirty marker's fallback comes from: the rows recorded at the mark, or the committed generation (a repair). */
	public enum Fallback {
		RECORDED,
		COMMITTED
	}

	/** One file of a complete projection: the root-relative path and the CAS object it holds. */
	public record Row(String path, String sha1, long size) {
		public Row {
			path = LogicalPath.normalize(path);
			if (!HashUtils.isSha1(sha1)) throw new IllegalArgumentException("Invalid projection row hash for " + path);
			sha1 = HashUtils.normalizeSha1(sha1);
			if (size < 0) throw new IllegalArgumentException("Negative projection row size for " + path);
		}
	}

	/** The state of an instance without a marker: older versions only ever left a complete projection behind. */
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

	/** The transaction that last wrote the marker, or null. */
	public String transactionId() {
		return transactionId;
	}

	/**
	 * While dirty: the content token the active state named when the fallback was taken. A different one at restore time
	 * means another writer - an older version after a downgrade - committed a generation since, so the fallback is that
	 * generation's projection instead ({@code ProjectionConvergence.restoreFallback}).
	 */
	public String markedGeneration() {
		return markedGeneration;
	}

	/** While dirty: whether the fallback is the recorded rows or, after a repair, the committed generation. */
	public Fallback fallbackSource() {
		return fallbackSource;
	}

	/** While clean: the digest of the tree {@code active/} holds; while dirty: the digest of the tree it converges to. Null means unknown (legacy, repair, offline repair). */
	public String treeDigest() {
		return treeDigest;
	}

	/** While dirty: the complete tree {@code active/} held when the convergence began. Empty when clean. */
	public List<Row> fallback() {
		return fallback;
	}

	public static Path file(Path gameDirectory) {
		return gameDirectory.resolve(StoragePaths.CLIENT_RUNTIME_FILE).normalize();
	}

	public static ProjectionMarker read(ClientStorage storage) throws IOException {
		return read(storage.runtimeFile());
	}

	/**
	 * Reads without side effects, so a loader hook may call it. A physical failure propagates as itself; only content
	 * that is no valid marker is an {@link UnreadableException} (P6). A missing marker is legacy, unless the temporary
	 * of an interrupted non-atomic replace stands beside it (P7).
	 */
	public static ProjectionMarker read(Path file) throws IOException {
		return read(file, READ_ATTEMPTS, READ_RETRY_MILLIS);
	}

	/** {@link #read(Path)} with the caller's own retry budget, so a longer-budget caller never nests two loops. */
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

	/**
	 * The marker inside a parsed runtime document. Never returns a clean
	 * marker for unreadable content: the caller sees {@link UnreadableException} and every gate keeps refusing.
	 */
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

	/** A transient hold (a scanner, a sharing violation) is retried on the caller's budget; what persists propagates as itself. */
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

	/** What one read of the marker says; the door every gate and recovery caller asks, so no caller invents a policy. */
	public enum Standing {
		/** One complete projection, loadable as it stands. */
		SETTLED,
		/** A convergence has not finished: no gate may load the mixed tree. */
		CONVERGING,
		/** The contents are no marker: they are set aside and repaired (P6). */
		UNREADABLE,
		/** The file could not be read at all (permissions, a sharing violation). */
		UNAVAILABLE
	}

	/** One read's answer. {@code state} is present for {@link Standing#SETTLED} and {@link Standing#CONVERGING}. */
	public record Inspection(Standing standing, ProjectionMarker state, IOException failure) {
		public boolean loadable() {
			return standing == Standing.SETTLED;
		}

		/** Why a loader must not take {@code active/}, or null when it may (P3). */
		public String refusal() {
			return switch (standing) {
				case SETTLED -> null;
				case CONVERGING -> "a projection update has not finished (transaction " + state.transactionId() + ")";
				case UNREADABLE, UNAVAILABLE -> "the projection marker cannot be read (" + failure.getMessage() + ")";
			};
		}
	}

	/** Reads and classifies, for callers that must keep going on every answer; writers read through {@link #read}. */
	public static Inspection inspect(ClientStorage storage) {
		return inspect(storage.projectionStateFile());
	}

	public static Inspection inspect(Path file) {
		return inspect(file, READ_ATTEMPTS, READ_RETRY_MILLIS);
	}

	/** {@link #inspect(Path)} on the caller's retry budget, so the scan gate's longer wait is not multiplied by the default one. */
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

	/** Whether a boot must settle the projection before any loader takes it: dirty, or unreadable contents (P4, P6). A physical read failure propagates. */
	public static boolean owed(ClientStorage storage) throws IOException {
		Inspection inspection = inspect(storage);
		return switch (inspection.standing()) {
			case SETTLED -> false;
			case CONVERGING, UNREADABLE -> true;
			case UNAVAILABLE -> throw inspection.failure();
		};
	}

	/** P6: sets unreadable contents aside as evidence, so the repair that follows writes a fresh marker. */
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

	/**
	 * P2: persists the dirty marker with the tree to fall back to and the digest of the tree it converges to;
	 * re-entering keeps the first fallback, which is the last complete tree.
	 */
	static ProjectionMarker converging(ClientStorage storage, String transactionId, List<Row> fallback, String treeDigest) throws IOException {
		ProjectionMarker current = read(storage);
		if (current.dirty)
			return write(storage, new ProjectionMarker(true, transactionId, current.markedGeneration, current.fallbackSource, treeDigest, current.fallback));
		return write(storage, new ProjectionMarker(true, transactionId, activeGeneration(storage), Fallback.RECORDED, treeDigest, fallback));
	}

	static ProjectionMarker converging(ClientStorage storage, String transactionId, List<Row> fallback) throws IOException {
		return converging(storage, transactionId, fallback, null);
	}

	/** P6 repair with a journal pending: dirty, falling back to the committed generation, until the journal rolls forward. */
	/** No journal means nothing can be converging (P6): the marker is rewritten clean and {@code active/} is vouched for as it stands, content unknown. */
	static ProjectionMarker repairClean(ClientStorage storage) throws IOException {
		return write(storage, new ProjectionMarker(false, null, activeGeneration(storage), Fallback.RECORDED, null, List.of()));
	}

	static ProjectionMarker repairDirty(ClientStorage storage) throws IOException {
		return write(storage, new ProjectionMarker(true, null, activeGeneration(storage), Fallback.COMMITTED, null, List.of()));
	}

	/**
	 * Back to loadable after the transaction committed (P1): the clean tree is the convergence's target. A no-op when
	 * already clean for this transaction, so a replayed tail does not write again.
	 */
	static ProjectionMarker settled(ClientStorage storage, String transactionId) throws IOException {
		ProjectionMarker current;
		try {
			current = read(storage);
		} catch (UnreadableException e) {
			// The transaction committed after converging, so the tree is complete; only the marker needs repair.
			setAsideUnreadable(storage, e);
			return write(storage, new ProjectionMarker(false, transactionId, null, Fallback.RECORDED, null, List.of()));
		}
		if (!current.dirty && Objects.equals(current.transactionId, transactionId) && Files.exists(storage.projectionStateFile(), LinkOption.NOFOLLOW_LINKS))
			return current;
		return write(storage, new ProjectionMarker(false, transactionId, null, Fallback.RECORDED, current.treeDigest, List.of()));
	}

	/** Back to loadable after a restore put {@code rows} back (P4). */
	static ProjectionMarker restored(ClientStorage storage, List<Row> rows) throws IOException {
		return write(storage, new ProjectionMarker(false, null, null, Fallback.RECORDED, rows == null ? null : digest(rows), List.of()));
	}

	/**
	 * P1/P5 for a writer outside the commit (offline repair): {@code active/} changed while staying complete, so the
	 * content digest is no longer known. A dirty marker stays dirty.
	 */
	public static void touched(ClientStorage storage) throws IOException {
		ProjectionMarker current = read(storage);
		write(storage, new ProjectionMarker(current.dirty, current.transactionId, current.markedGeneration, current.fallbackSource, current.dirty ? current.treeDigest : null,
				current.fallback));
	}

	/** The digest of a complete tree: its rows in path order. */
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

	/** The content token the active state names now, or null without one. */
	static String activeGeneration(ClientStorage storage) throws IOException {
		var active = storage.readActiveState();
		return active == null ? null : active.contentToken;
	}

	private static ProjectionMarker write(ClientStorage storage, ProjectionMarker marker) throws IOException {
		ClientStorageJsons.ProjectionMarkerFields fields = toFields(marker);
		ClientRuntimeStore.update(storage.runtimeFile(), runtime -> runtime.projection = fields);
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
