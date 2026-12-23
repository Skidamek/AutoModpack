package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.json.AppendLog;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper.Switch;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper.Versions;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.UpdatePlan.Content;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.RestartReason;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * The instance as it will be once the pending transaction wrote its last file. A change counts as done when it is
 * journaled, so whatever looks at the instance to decide something looks through this: an owed file is what the journal
 * will write, every other file is what the disk holds. A plan made that way takes over the owed files with
 * {@link #rebased}, which gives the same instance as restarting between the two changes would.
 */
public final class OwedFiles {
	private static final Logger LOGGER = LogManager.getLogger(OwedFiles.class);
	private final ClientStorage storage;
	private final UpdateTransaction transaction;
	private final Map<FileKey, FileEdit> rows = new TreeMap<>(FileKey.ORDER);
	private final Map<FileKey, List<FileEdit>> spellings = new HashMap<>();

	private OwedFiles(ClientStorage storage, UpdateTransaction transaction) throws IOException {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.transaction = transaction;
		if (transaction == null) return;
		for (FileEdit row : transaction.plan().files()) {
			if (!row.hasWork() || row.landed() || row.after() != null && !stored(row.after())) continue;
			String path = LogicalPath.normalize(row.relativePath());
			rows.put(new FileKey(row.root(), path), row);
			spellings.computeIfAbsent(new FileKey(row.root(), PathFold.key(path)), ignored -> new ArrayList<>())
					.add(row);
		}
	}

	/** Observes the journal once and read-only: an unusable one owes nothing and stays where boot recovery will find it. */
	public static OwedFiles observe(ClientStorage storage) throws IOException {
		try {
			return of(storage, new UpdateJournal(storage).observe());
		} catch (AppendLog.UnusableContentException unusable) {
			LOGGER.warn(
					"A pending update transaction is unusable and stays in place for recovery: {}",
					unusable.getMessage());
			return new OwedFiles(storage, null);
		}
	}

	static OwedFiles of(ClientStorage storage, UpdateJournal.Cursor pending) throws IOException {
		return new OwedFiles(storage, pending == null || !pending.started() ? null : pending.transaction());
	}

	/** An owed file whose bytes are gone can never be written, so what the disk holds is all there is. */
	private boolean stored(Content content) throws IOException {
		return FileIntegrity.matchesNamed(
				storage.objectFile(content.sha1()), content.size(), content.sha1(), storage.identity().files);
	}

	/** The pending transaction a plan made from this observation takes over, or null. */
	public String transactionId() {
		return transaction == null ? null : transaction.transactionId;
	}

	public boolean isEmpty() {
		return rows.isEmpty();
	}

	Collection<FileEdit> rows() {
		return Collections.unmodifiableCollection(rows.values());
	}

	/** What the journal still does to the file at {@code path}, under any spelling the disk resolves to it, or null when the disk already holds its final state. */
	FileEdit row(Root root, String path) throws IOException {
		if (rows.isEmpty()) return null;
		String normalized = LogicalPath.normalize(path);
		FileEdit exact = rows.get(new FileKey(root, normalized));
		if (exact != null) return exact;
		for (FileEdit row : spellings.getOrDefault(new FileKey(root, PathFold.key(normalized)), List.of())) {
			if (PathFold.sameFile(storage.root(root), normalized, row.relativePath())) return row;
		}
		return null;
	}

	/** Where the final bytes of a file are now: its stored object while it is owed, null when it is about to go. */
	public Path file(Root root, String path) throws IOException {
		FileEdit row = row(root, path);
		if (row == null) return storage.rootedPath(root, path);
		return row.after() == null ? null : storage.objectFile(row.after().sha1());
	}

	/** Everything straight in the mods folder, by logical path, with where its final bytes are now. */
	public Map<String, Path> modsFolder() throws IOException {
		Map<String, Path> children = new TreeMap<>();
		// A relocated mods/ is a supported setup, so the root itself may resolve through a link; its entries are checked on their own.
		if (Files.isDirectory(storage.modsDirectory())) {
			List<Path> listed;
			try (Stream<Path> stream = Files.list(storage.modsDirectory())) {
				listed = stream.toList();
			}
			for (Path child : listed) {
				String name = child.getFileName().toString();
				// A backslash is a legal Linux name character no logical path can hold.
				if (name.indexOf('\\') >= 0) continue;
				String path = ModpackPathPolicy.MODS_ROOT + "/" + name;
				if (row(Root.GAME_DIR, path) == null) children.put(path, child);
			}
		}
		for (Map.Entry<FileKey, FileEdit> owed : rows.entrySet()) {
			String path = owed.getKey().relativePath();
			if (owed.getKey().root() != Root.GAME_DIR || owed.getValue().after() == null || !inModsFolder(path)) {
				continue;
			}
			children.put(path, storage.objectFile(owed.getValue().after().sha1()));
		}
		return children;
	}

	static boolean inModsFolder(String path) {
		String folder = ModpackPathPolicy.MODS_ROOT + "/";
		return path.startsWith(folder) && path.indexOf('/', folder.length()) < 0;
	}

	/** Whether somebody changed the owed file since it was planned: the disk holds neither what was there nor what goes there. */
	boolean drifted(FileEdit row) throws IOException {
		if (!row.beforeKnown()) return false;
		Content now = onDisk(row.root(), row.relativePath());
		return !same(now, row.before()) && !same(now, row.after());
	}

	private static boolean same(Content first, Content second) {
		return first == null ? second == null : first.matches(second);
	}

	/** The bytes the disk holds at a path now, or null when it holds no file there. */
	private Content onDisk(Root root, String path) throws IOException {
		FileCache cache = storage.identity().files;
		Path file = storage.rootedPath(root, path);
		FileCache.StatSnapshot snapshot;
		try {
			snapshot = FileCache.statSnapshot(file);
		} catch (NoSuchFileException missing) {
			return null;
		}
		if (!snapshot.isTrackedRegularFile()) return null;
		return new Content(
				root == Root.PROJECTION ? cache.getOrComputeHash(file, snapshot)
						: cache.getOrComputeHashEditable(file, snapshot),
				snapshot.size());
	}

	/** An owed file's final state the way an observation spells it, or null when it is about to go. */
	static FileState state(FileEdit row) {
		return row.after() == null ? null : new FileState(row.after().sha1(), row.after().size(), true);
	}

	/** Every path the pending transaction changes, written already or not: the running game has not caught up with any of them. */
	public Set<String> changedPaths() {
		return transaction == null ? Set.of() : transaction.plan().changedPaths();
	}

	/** The launcher versions the pending transaction still has to switch, or null. */
	public Switch launcherSwitch() {
		return transaction == null ? null : transaction.plan().launcherSwitch();
	}

	/** The versions the launcher will name once the owed switch is made. */
	Versions launcherVersions() {
		Versions current = LauncherVersionSwapper.currentVersions(storage.gameDirectory());
		Switch owed = launcherSwitch();
		return current == null || owed == null ? current : owed.over(current);
	}

	/**
	 * Turns a plan made from this observation into one that starts from the disk: every owed path the plan decides keeps
	 * that decision, every other one keeps what the journal owes it, and both start from the bytes that are there now. What
	 * the pending transaction did to the mods folder still needs its restart, whichever change lands the rest.
	 */
	public UpdatePlan rebased(UpdatePlan plan) throws IOException {
		if (transaction == null) return plan;
		Map<FileKey, FileEdit> files = new TreeMap<>(FileKey.ORDER);
		Set<FileEdit> decided = Collections.newSetFromMap(new IdentityHashMap<>());
		for (FileEdit file : plan.files()) {
			FileEdit owed = row(file.root(), file.relativePath());
			if (owed == null) {
				files.put(file.key(), file);
				continue;
			}
			decided.add(owed);
			put(files, file.startingFrom(onDisk(file.root(), file.relativePath())));
		}
		for (FileEdit owed : rows.values()) {
			if (decided.contains(owed)) continue;
			put(
					files, new FileEdit(
							owed.root(), owed.relativePath(), onDisk(owed.root(), owed.relativePath()), owed.after()));
		}
		Set<RestartReason> reasons = new LinkedHashSet<>(transaction.plan().restartReasons());
		reasons.removeIf(reason -> !reason.isStandardModsMutation());
		return plan.withFiles(List.copyOf(files.values())).withRestartReasons(reasons);
	}

	/** The pending plan with {@code content} as what it writes for one of its owed files. */
	UpdatePlan putting(FileEdit row, Content content) {
		return transaction.plan()
				.withFiles(
						transaction.plan()
								.files()
								.stream()
								.map(
										file -> file == row
												? new FileEdit(row.root(), row.relativePath(), row.before(), content)
												: file)
								.toList());
	}

	private static void put(Map<FileKey, FileEdit> files, FileEdit file) {
		if (file.before() != null || file.after() != null) files.put(file.key(), file);
	}
}
