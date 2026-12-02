package pl.skidam.automodpack_core.update;

import static pl.skidam.automodpack_core.storage.StoragePaths.CLIENT_ACTIVE_DIR;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;

/**
 * One process's answer about the active projection: whether a loader may take it now, whether a directory-scanning
 * loader already did, and whether this boot must relaunch because recovery changed what that loader took.
 *
 * <p>
 * A loader resolves the game directory before preload, so the scan decision is process state keyed by that directory.
 * Holding the decision, its failure and the persisted relaunch guard here gives every gate one question and leaves
 * {@link ClientStorage} with none of it.
 */
public final class ProjectionAvailability {
	private static final Logger LOGGER = LogManager.getLogger(ProjectionAvailability.class);

	private static final Map<Path, ProjectionAvailability> BY_GAME_DIRECTORY = new HashMap<>();
	private static final int SCAN_READ_ATTEMPTS = 5;
	private static final long SCAN_READ_RETRY_MILLIS = 100;

	/**
	 * What the scan-time gate decided, from one read: the state it read (null when unreadable), whether that state
	 * refused the projection, whether {@code active/mods} went to the directory-scanning loaders, and the failure when
	 * the active state could not be read.
	 */
	public record Scan(ProjectionState state, boolean refusedByState, boolean exposed, IOException stateFailure) {
		public long revision() {
			return state == null ? -1 : state.revision();
		}
	}

	/** Why a load may not happen, with the failure behind it when there is one. */
	public record Refusal(String reason, IOException cause) {
		public boolean none() {
			return reason == null;
		}
	}

	/** The trees this boot's relaunch already visited, newest first; a boot that finds its target among them does not loop. */
	static final class GuardFields {
		List<String> relaunched;
	}

	/**
	 * How many trees the guard remembers. A recovery that alternates between two trees would otherwise relaunch on
	 * every boot forever; four covers the pairs and short cycles a repair can produce while keeping the file one
	 * small list.
	 */
	private static final int RELAUNCHED_TREES_REMEMBERED = 4;
	/** The guard's key for a settled tree whose document carries no content digest: one relaunch, never a second. */
	private static final String UNNAMED_TREE = "unknown";

	private final Path gameDirectory;
	private volatile Scan scan;

	private ProjectionAvailability(Path gameDirectory) {
		this.gameDirectory = gameDirectory;
	}

	public static ProjectionAvailability of(Path gameDirectory) {
		Path key = gameDirectory.toAbsolutePath().normalize();
		synchronized (BY_GAME_DIRECTORY) {
			return BY_GAME_DIRECTORY.computeIfAbsent(key, ProjectionAvailability::new);
		}
	}

	/**
	 * The directory-scanning loader gate: {@code active/mods} when the loaders may take it, null when they may not. The
	 * directory loads when it exists, the projection state is settled (P3 of {@link ProjectionState}) and selected and
	 * active state do not disagree; an unreadable state file refuses. It runs before preload, so it reads files only, and
	 * it records the decision the relaunch guard compares against.
	 */
	public static Path loadableModsDirectory(Path gameDirectory) {
		return of(gameDirectory).expose();
	}

	/** What the gate decided this process, or null when no directory-scanning loader asked. */
	public static Scan scan(Path gameDirectory) {
		return of(gameDirectory).scan;
	}

	/** Whether a directory-scanning loader holds a decision this process's commits can invalidate. */
	public static boolean scanned(Path gameDirectory) {
		return of(gameDirectory).scan != null;
	}

	/** Test seam: one unit test stands in for several boots of the same game directory. */
	static void forget(Path gameDirectory) {
		Path key = gameDirectory.toAbsolutePath().normalize();
		synchronized (BY_GAME_DIRECTORY) {
			BY_GAME_DIRECTORY.remove(key);
		}
	}

	/** The projection state's own answer, for a load that has already checked the selection. */
	public static Refusal stateStanding(Path gameDirectory) {
		ProjectionState.Inspection inspection = ProjectionState.inspect(ProjectionState.file(gameDirectory));
		return new Refusal(inspection.refusal(), inspection.failure());
	}

	public static Refusal loadRefusal(ClientStorage storage) throws IOException {
		Refusal standing = stateStanding(storage.gameDirectory());
		if (!standing.none()) return standing;
		return new Refusal(storage.readActiveState() == null ? "the active state is missing" : null, null);
	}

	/** What the scan-time gate withheld from a load through the loader API, or none. */
	public static Refusal loaderApiWithholding(Path gameDirectory) {
		Scan current = of(gameDirectory).scan;
		if (current == null) return new Refusal(null, null);
		if (current.stateFailure() != null)
			return new Refusal("the scan-time projection gate could not read the client active state, so directory-scanning loaders did not receive the projection", current.stateFailure());
		if (current.refusedByState()) return new Refusal("directory-scanning loaders were refused the projection at scan time and this boot did not relaunch into it", null);
		return new Refusal(null, null);
	}

	/**
	 * Directory-scanning loaders already took {@code active/mods} this boot. If recovery then settled a different
	 * tree, this process cannot load those mods: they are only discovered at preload. Restart into the settled tree.
	 * The guard remembers the trees this boot already relaunched into, so a repair that alternates between two of them
	 * cannot relaunch on every boot; only a tree none of them names is new.
	 */
	public static boolean mustRelaunch(ClientStorage storage) {
		return mustRelaunch(storage, of(storage.gameDirectory()).scan);
	}

	static boolean mustRelaunch(ClientStorage storage, Scan scan) {
		Path runtimeFile = storage.runtimeFile();
		try {
			if (scan == null) {
				clearRelaunched(runtimeFile);
				return false;
			}
			ProjectionState.Inspection inspection = ProjectionState.inspect(storage);
			if (inspection.state() == null) {
				LOGGER.error("The projection state cannot be read after recovery; the projection does not load this boot", inspection.failure());
				return false;
			}
			ProjectionState now = inspection.state();
			boolean refusedNowLoadable = !now.converging() && scan.refusedByState() && Files.isDirectory(storage.activePath("mods"), LinkOption.NOFOLLOW_LINKS);
			// Content is the only honest comparison: a revision moves on a re-proof of the same tree. A state that carries
			// no digest cannot prove it moved, so it never counts as movement.
			String digest = now.contentDigest() == null ? null : "digest:" + now.contentDigest();
			String scanned = scan.state() == null || scan.state().contentDigest() == null ? null : "digest:" + scan.state().contentDigest();
			boolean moved = !now.converging() && scan.exposed() && digest != null && scanned != null && !digest.equals(scanned);
			if (!refusedNowLoadable && !moved) {
				clearRelaunched(runtimeFile);
				return false;
			}
			String tree = digest == null ? UNNAMED_TREE : digest;
			List<String> relaunched = ClientRuntimeStore.readLenient(runtimeFile).relaunchedTrees;
			if (relaunched.contains(tree)) {
				LOGGER.info("Recovery settled a projection this boot has already relaunched into; keeping what the loader took instead of looping");
				return false;
			}
			remember(runtimeFile, tree);
		} catch (IOException e) {
			LOGGER.error("The projection relaunch guard cannot be updated; not relaunching, so no relaunch can repeat", e);
			return false;
		}
		LOGGER.info("Recovery changed the projection a directory-scanning loader decided on; restarting into it");
		return true;
	}

	private static void clearRelaunched(Path runtimeFile) throws IOException {
		if (!ClientRuntimeStore.readLenient(runtimeFile).relaunchedTrees.isEmpty()) {
			ClientRuntimeStore.update(runtimeFile, runtime -> runtime.relaunchedTrees = List.of());
		}
	}

	/** Makes {@code tree} the newest remembered tree, keeping the last few so no short cycle can relaunch forever. */
	private static void remember(Path runtimeFile, String tree) throws IOException {
		ClientRuntimeStore.update(runtimeFile, runtime -> {
			List<String> relaunched = new ArrayList<>();
			relaunched.add(tree);
			if (runtime.relaunchedTrees != null)
				for (String previous : runtime.relaunchedTrees) {
					if (relaunched.size() >= RELAUNCHED_TREES_REMEMBERED) break;
					if (!relaunched.contains(previous)) relaunched.add(previous);
				}
			runtime.relaunchedTrees = List.copyOf(relaunched);
		});
	}

	private Path expose() {
		// One read decides the gate and is what the scan record keeps, so recovery compares against exactly what was decided.
		// A physical read failure this early is usually a startup scanner holding the file: the gate spends the longest
		// budget on it (5 x 100 ms) rather than refusing Kilt the projection and spending a relaunch on it.
		ProjectionState.Inspection inspection = ProjectionState.inspect(ProjectionState.file(gameDirectory), SCAN_READ_ATTEMPTS, SCAN_READ_RETRY_MILLIS);
		ProjectionState projection = inspection.state();
		String refusal = inspection.refusal();
		scan = new Scan(projection, false, false, null);
		Path activeDirectory = gameDirectory.resolve(CLIENT_ACTIVE_DIR).normalize();
		if (!Files.isDirectory(activeDirectory, LinkOption.NOFOLLOW_LINKS)) return null;
		Path activeModsDirectory = activeDirectory.resolve(ModpackPathPolicy.MODS_ROOT);
		if (!Files.isDirectory(activeModsDirectory, LinkOption.NOFOLLOW_LINKS)) return null;
		if (refusal != null) {
			LOGGER.warn("Not exposing the projection to directory-scanning loaders before recovery: {}", refusal);
			scan = new Scan(projection, true, false, null);
			return null;
		}

		ClientStorageJsons.ClientGenerationStateFields state;
		try {
			state = ClientStateStore.readActiveForBootGate(gameDirectory);
		} catch (IOException e) {
			// The state is durable, so this is a locked or unreadable file, not corrupt content. The gate cannot decide,
			// and returning null quietly would let preload load a projection the directory-scanning loaders never
			// received, so the failure is recorded and the authoritative load refuses to run on this boot.
			LOGGER.error("Failed to read the client active state; not exposing the projection to directory-scanning loaders", e);
			scan = new Scan(projection, false, false, e);
			return null;
		}
		if (state == null) return null;
		scan = new Scan(projection, false, true, null);
		return activeModsDirectory;
	}
}
