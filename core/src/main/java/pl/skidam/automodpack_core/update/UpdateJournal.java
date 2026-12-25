package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.json.AppendLog;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The one file of a pending client update: line 1 is the compact transaction document, every later line is one phase
 * record appended at a boundary. A record this build cannot read is unusable content set aside with a loud log,
 * because ignoring one would silently walk the phase backwards.
 */
public final class UpdateJournal {
	private static final String DESCRIPTION = "Persisted update transaction";
	private static final int PHASE_RECORD_SCHEMA_VERSION = 1;
	private final Path file;
	private final AppendLog log;
	public UpdateJournal(ClientStorage storage) {
		this(storage.transactionFile());
	}

	public UpdateJournal(Path file) {
		this.file = Objects.requireNonNull(file, "file");
		this.log = new AppendLog(file, DESCRIPTION, AppendLog.Fate.REBUILDABLE);
	}

	public record Cursor(UpdateTransaction transaction, UpdateTransaction.Phase phase) {
		public Cursor {
			Objects.requireNonNull(transaction, "transaction");
			Objects.requireNonNull(phase, "phase");
		}

		/** Whether anything may already be written; only a journal of an older version was ever persisted before that. */
		public boolean started() {
			return phase != UpdateTransaction.Phase.PLANNED;
		}

		/** Whether the change already counts as done and only its owed files are left to write. */
		public boolean committed() {
			return phase == UpdateTransaction.Phase.LANDING;
		}
	}
	/** The canonical reader: unusable content is set aside as evidence and reads as no pending update, while physical IO propagates. */
	public Cursor read() throws IOException {
		try {
			return observed(log.read(parser()));
		} catch (AppendLog.UnusableContentException semantic) {
			DurableFiles.setAside(file, DESCRIPTION, semantic);
			return null;
		}
	}

	/** The root of an in-flight transaction's sources and destinations; physical IO throws, unusable content throws a type a receipt publish can tolerate. */
	static GcRoot root(ClientStorage storage) {
		UpdateJournal journal = new UpdateJournal(storage);
		return retained -> {
			Cursor pending;
			try {
				pending = journal.observe();
			} catch (AppendLog.UnusableContentException unusable) {
				throw new UnusablePendingTransactionException(unusable);
			}
			if (pending == null) return;
			for (FileEdit file : pending.transaction().plan().files()) {
				if (file.after() != null) {
					retained.optional(file.after().sha1(), file.after().size(), "in-flight transaction destination");
				}
				if (file.before() != null && file.beforeKnown()) {
					retained.optional(file.before().sha1(), file.before().size(), "in-flight transaction source");
				}
			}
		};
	}

	/** A pending transaction no build can read: collection refuses, but a receipt publish can leave it for recovery to set aside. */
	static final class UnusablePendingTransactionException extends IOException {
		UnusablePendingTransactionException(AppendLog.UnusableContentException cause) {
			super("The pending update transaction is unusable: " + cause.getMessage(), cause);
		}
	}

	/** Reads without repairing or asiding: a journal retired during the read is no pending update, and unusable content stays where recovery will find it. */
	public Cursor observe() throws IOException {
		return observed(log.observe(parser()));
	}

	private static void requireSealed(UpdateTransaction transaction) {
		if (transaction.plan != null && !HashUtils.isSha1(transaction.planDigest)) {
			throw new IllegalStateException("Update transaction " + transaction.transactionId + " is not sealed");
		}
	}

	public void advance(UpdateTransaction transaction, UpdateTransaction.Phase phase) throws IOException {
		log.append(new PhaseRecord(transaction.transactionId, phase));
	}

	/** Writes the journal as its document plus one phase record in one atomic replace, so a crash can never keep one without the other. */
	public void write(UpdateTransaction transaction, UpdateTransaction.Phase phase) throws IOException {
		requireSealed(transaction);
		log.rewrite(List.of(transaction, new PhaseRecord(transaction.transactionId, phase)));
	}

	public void retire() throws IOException {
		Files.deleteIfExists(file);
	}

	/** Moves a transaction no build can ever finish out of the way, with its content kept as evidence. */
	void setAside(IOException cause) throws IOException {
		DurableFiles.setAside(file, DESCRIPTION, cause);
	}

	private Cursor observed(List<Object> lines) throws AppendLog.UnusableContentException {
		if (lines.isEmpty()) {
			if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
			// The value is a line number, not a byte offset: it is only shown in the message.
			throw new AppendLog.UnusableContentException(1, DESCRIPTION + " has no document: " + file, null);
		}
		UpdateTransaction transaction = (UpdateTransaction) lines.get(0);
		UpdateTransaction.Phase phase = UpdateTransaction.Phase.PLANNED;
		for (int index = 1; index < lines.size(); index++) {
			PhaseRecord record = (PhaseRecord) lines.get(index);
			if (!Objects.equals(record.transactionId, transaction.transactionId)) {
				throw new AppendLog.UnusableContentException(
						index + 1, "Phase record " + (index + 1) + " names transaction " + record.transactionId
								+ " but the document is " + transaction.transactionId,
						null);
			}
			phase = phaseOf(record, index + 1);
		}
		return current(transaction, phase);
	}

	/**
	 * Builds up to rc.10 wrote files first and the state last. LIVE_APPLIED proves the files outside the projection
	 * landed, though it marked held projection rows landed too, and COMMITTED proves every file did. Both read as a
	 * transaction whose state is not committed yet: committing it again gives the same state.
	 */
	private static Cursor current(UpdateTransaction transaction, UpdateTransaction.Phase phase) {
		if (phase != UpdateTransaction.Phase.LIVE_APPLIED && phase != UpdateTransaction.Phase.COMMITTED) {
			return new Cursor(transaction, phase);
		}
		transaction.replacePlan(
				transaction.plan()
						.withFiles(
								transaction.plan()
										.files()
										.stream()
										.map(
												file -> phase == UpdateTransaction.Phase.COMMITTED
														|| file.root() != Root.PROJECTION ? file.done() : file.owed())
										.toList()));
		return new Cursor(transaction, UpdateTransaction.Phase.PREPARING);
	}

	/** A phase this build does not know is unusable content, never a record to skip: skipping it would read the phase from an earlier record. */
	private static UpdateTransaction.Phase phaseOf(PhaseRecord record, int lineNumber)
			throws AppendLog.UnusableContentException {
		try {
			UpdateTransaction.Phase phase = UpdateTransaction.Phase.valueOf(record.phase);
			return phase == UpdateTransaction.Phase.PREPARING && record.committed ? UpdateTransaction.Phase.LANDING
					: phase;
		} catch (IllegalArgumentException | NullPointerException unknown) {
			throw new AppendLog.UnusableContentException(
					lineNumber, "Phase record " + lineNumber + " names an unknown phase '" + record.phase + "'",
					unknown);
		}
	}

	private static Function<String, Object> parser() {
		int[] position = {0};
		return line -> position[0]++ == 0 ? document(line) : phaseRecord(line);
	}

	/** The document is published by one atomic replace, so any failure in it is unusable content rather than a torn tail. */
	private static UpdateTransaction document(String line) {
		try {
			return UpdateTransaction.validated(ConfigTools.COMPACT.fromJson(line, UpdateTransaction.class));
		} catch (RuntimeException unusable) {
			throw new IllegalArgumentException("The update transaction document is unusable", unusable);
		}
	}

	/**
	 * An unknown schema or a missing transaction name is corrupt anywhere. Malformed JSON deliberately stays a
	 * {@link com.google.gson.JsonParseException} so the AppendLog rule treats an unterminated final line as torn.
	 */
	private static PhaseRecord phaseRecord(String line) {
		PhaseRecord record = ConfigTools.COMPACT.fromJson(line, PhaseRecord.class);
		if (record == null || record.schemaVersion != PHASE_RECORD_SCHEMA_VERSION) {
			throw new IllegalArgumentException(
					"An update transaction phase record names no known record schema: " + line);
		}
		if (record.transactionId == null || record.transactionId.isBlank()) {
			throw new IllegalArgumentException("An update transaction phase record names no transaction: " + line);
		}
		return record;
	}
	/** One append-only phase record. A class tree, not a record: the game's Gson cannot deserialize records. */
	static final class PhaseRecord {
		public int schemaVersion = PHASE_RECORD_SCHEMA_VERSION;
		public String transactionId;
		public String phase;
		public boolean committed;
		public PhaseRecord() {}

		PhaseRecord(String transactionId, UpdateTransaction.Phase phase) {
			this.transactionId = transactionId;
			this.committed = phase == UpdateTransaction.Phase.LANDING;
			this.phase = (committed ? UpdateTransaction.Phase.PREPARING : phase).name();
		}
	}
}
