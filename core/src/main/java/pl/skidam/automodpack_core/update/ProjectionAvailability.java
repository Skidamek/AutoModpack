package pl.skidam.automodpack_core.update;

import static pl.skidam.automodpack_core.storage.StoragePaths.CLIENT_ACTIVE_DIR;
import static pl.skidam.automodpack_core.storage.StoragePaths.CLIENT_MUTATION_LOCK_FILE;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;

/**
 * One process's answer about the live client projection: whether a loader may take {@code active/mods} now, and whether
 * a boot that already scanned it must relaunch because a swap finished after the scan. There is no durable marker any
 * more: a staged swap only ever renames a complete tree into {@code active/}, so the directory's presence is the answer,
 * and the only recovery left is finishing a swap a locked live tree deferred.
 */
public final class ProjectionAvailability {
	private static final Logger LOGGER = LogManager.getLogger(ProjectionAvailability.class);

	private static final Map<Path, ProjectionAvailability> BY_GAME_DIRECTORY = new HashMap<>();

	/** What the scan-time gate decided: the active generation it exposed, whether it exposed anything, or its failure. */
	public record Scan(String identity, boolean exposed, IOException failure) {}

	/** Why a load may not happen, with the failure behind it when there is one. */
	public record Refusal(String reason, IOException cause) {
		public boolean none() {
			return reason == null;
		}
	}

	private final Path gameDirectory;
	private volatile Scan scan;
	/** Set when this boot refused the active projection for a version mismatch, so recovery never relaunches into it. */
	private volatile boolean versionGated;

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
	 * The directory-scanning loader gate: {@code active/mods} when the loaders may take it, null when they may not. It
	 * finishes any swap a locked live tree deferred before answering, so a loader never opens a jar from a stale tree
	 * the pre-loader could have replaced, then exposes the live mods directory only when the active state exists and
	 * its fatal version axes match the running game.
	 */
	public static Path loadableModsDirectory(Path gameDirectory) {
		Environment installed = Environment.installed();
		return loadableModsDirectory(
				gameDirectory, installed == null ? null : installed.mcVersion(),
				installed == null ? null : installed.loader());
	}

	/** The same gate with the running versions handed in by a loader that resolves them before the environment exists. */
	public static Path loadableModsDirectory(Path gameDirectory, String runningMcVersion, String runningLoader) {
		return of(gameDirectory).expose(runningMcVersion, runningLoader);
	}

	/**
	 * Whether the active pack can load in this game. Only the fatal axes gate: Minecraft version and loader name. The
	 * loader build ({@code loaderVersion}) never blocks, and a pack that names neither axis is version-agnostic.
	 */
	public static boolean isVersionCompatible(
			ModpackJsons.CompleteModpackContentFields manifest,
			String runningMcVersion,
			String runningLoader) {
		if (manifest == null) return true;
		boolean mcBlank = blank(manifest.mcVersion);
		boolean loaderBlank = blank(manifest.loader);
		if (mcBlank && loaderBlank) return true;
		if (!mcBlank && differs(manifest.mcVersion, runningMcVersion)) return false;
		if (!loaderBlank && differsIgnoringCase(manifest.loader, runningLoader)) return false;
		return true;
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

	/** Whether a staged tree or its predecessor is still on disk and a boot should not treat the projection as settled. */
	public static boolean hasPendingSwap(Path gameDirectory) {
		return StagedProjection.hasPending(gameDirectory);
	}

	/** Finishes or cleans any staged swap under the mutation lock, so preload and the loader gates see one live tree. */
	public static void finishPendingSwap(Path gameDirectory) throws IOException {
		Path client = gameDirectory.resolve(CLIENT_ACTIVE_DIR).getParent();
		if (client == null || !Files.isDirectory(client, LinkOption.NOFOLLOW_LINKS)) return;
		ClientStorageMutation.run(gameDirectory.resolve(CLIENT_MUTATION_LOCK_FILE), () -> {
			StagedProjection.recover(gameDirectory);
			return null;
		});
	}

	/** Whether the live projection directory is present and shaped like a tree a loader can scan. */
	public static Refusal stateStanding(Path gameDirectory) {
		Path active = gameDirectory.resolve(CLIENT_ACTIVE_DIR).normalize();
		if (!Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS)) {
			return new Refusal("the client active projection is missing", null);
		}
		return new Refusal(null, null);
	}

	public static Refusal loadRefusal(ClientStorage storage) throws IOException {
		Refusal standing = stateStanding(storage.gameDirectory());
		if (!standing.none()) return standing;
		return new Refusal(storage.readActiveState() == null ? "the active state is missing" : null, null);
	}

	/** What the scan-time gate withheld from a load through the loader API, or none. */
	public static Refusal loaderApiWithholding(Path gameDirectory) {
		ProjectionAvailability availability = of(gameDirectory);
		if (availability.versionGated) return new Refusal(null, null);
		Scan current = availability.scan;
		if (current == null) return new Refusal(null, null);
		if (current.failure() != null) {
			return new Refusal(
					"the scan-time projection gate could not finish the client projection swap, so directory-scanning loaders did not receive the projection",
					current.failure());
		}
		if (!current.exposed() && loadableNow(gameDirectory)) {
			return new Refusal(
					"directory-scanning loaders were refused the projection at scan time and this boot did not relaunch into it",
					null);
		}
		return new Refusal(null, null);
	}

	/**
	 * Directory-scanning loaders already took {@code active/mods} this boot. If recovery then adopted another generation,
	 * this process cannot load those mods: they are only discovered at preload. Restart into the adopted generation. The
	 * comparison is in memory only, which is enough because a staged swap leaves no half tree a later boot could keep
	 * alternating between. A version-gated projection is never loaded, so it never needs a relaunch either.
	 */
	public static boolean mustRelaunch(ClientStorage storage) {
		ProjectionAvailability availability = of(storage.gameDirectory());
		if (availability.versionGated) return false;
		return mustRelaunch(storage, availability.scan);
	}

	static boolean mustRelaunch(ClientStorage storage, Scan scan) {
		if (scan == null) return false;
		String now = currentIdentity(storage);
		if (scan.exposed()) return now != null && !scan.identity().equals(now);
		return now != null
				&& Files.isDirectory(storage.activePath(ModpackPathPolicy.MODS_ROOT), LinkOption.NOFOLLOW_LINKS);
	}

	private static String currentIdentity(ClientStorage storage) {
		try {
			ClientStorageJsons.ClientGenerationStateFields state = storage.readActiveState();
			return state == null ? null : identity(state);
		} catch (IOException e) {
			LOGGER.error("The active client state cannot be read; not relaunching after recovery", e);
			return null;
		}
	}

	private static boolean loadableNow(Path gameDirectory) {
		if (of(gameDirectory).versionGated) return false;
		try {
			ClientStorageJsons.ClientGenerationStateFields state = ClientStateFiles
					.readActiveForBootGate(gameDirectory);
			if (state == null) return false;
			Environment installed = Environment.installed();
			if (installed != null && !isVersionCompatible(state.manifest, installed.mcVersion(), installed.loader())) {
				return false;
			}
			return Files.isDirectory(
					gameDirectory.resolve(CLIENT_ACTIVE_DIR).resolve(ModpackPathPolicy.MODS_ROOT),
					LinkOption.NOFOLLOW_LINKS);
		} catch (IOException e) {
			return false;
		}
	}

	private static String identity(ClientStorageJsons.ClientGenerationStateFields state) {
		return state.modpackId + "|" + state.contentToken + "|"
				+ UpdateTransaction.digest(state.selection == null ? null : state.selection.toIntent());
	}

	private Path expose(String runningMcVersion, String runningLoader) {
		Path activeDirectory = gameDirectory.resolve(CLIENT_ACTIVE_DIR).normalize();
		Path activeModsDirectory = activeDirectory.resolve(ModpackPathPolicy.MODS_ROOT);
		versionGated = false;
		try {
			finishPendingSwap(gameDirectory);
		} catch (IOException e) {
			// The stage is complete but the live tree could not be released, or the marker could not be cleaned: refusing
			// is safer than letting a loader open jars from a tree the next boot will replace.
			LOGGER.error(
					"The client projection swap could not be finished; not exposing the projection to directory-scanning loaders",
					e);
			scan = new Scan(null, false, e);
			return null;
		}
		if (StagedProjection.hasPending(gameDirectory)) {
			LOGGER.warn(
					"A staged client projection swap is still pending; not exposing the old projection to directory-scanning loaders");
			scan = new Scan(null, false, null);
			return null;
		}
		if (!Files.isDirectory(activeDirectory, LinkOption.NOFOLLOW_LINKS)
				|| !Files.isDirectory(activeModsDirectory, LinkOption.NOFOLLOW_LINKS)) {
			scan = new Scan(null, false, null);
			return null;
		}
		ClientStorageJsons.ClientGenerationStateFields state;
		try {
			state = ClientStateFiles.readActiveForBootGate(gameDirectory);
		} catch (IOException e) {
			// The state is durable, so this is a locked or unreadable file, not corrupt content. The gate cannot decide,
			// and returning null quietly would let preload load a projection the directory-scanning loaders never received.
			LOGGER.error(
					"Failed to read the client active state; not exposing the projection to directory-scanning loaders",
					e);
			scan = new Scan(null, false, e);
			return null;
		}
		if (state == null) {
			scan = new Scan(null, false, null);
			return null;
		}
		if ((runningMcVersion != null || runningLoader != null)
				&& !isVersionCompatible(state.manifest, runningMcVersion, runningLoader)) {
			versionGated = true;
			LOGGER.warn(
					"Active modpack {} requires {} ({}); running {} ({}) - skipping modpack load for this boot",
					state.modpackId, state.manifest.mcVersion, state.manifest.loader, runningMcVersion, runningLoader);
			scan = new Scan(null, false, null);
			return null;
		}
		scan = new Scan(identity(state), true, null);
		return activeModsDirectory;
	}

	private static boolean blank(String value) {
		return value == null || value.isBlank();
	}

	private static boolean differs(String required, String running) {
		return running == null || !required.trim().equals(running.trim());
	}

	private static boolean differsIgnoringCase(String required, String running) {
		return running == null
				|| !required.trim().toLowerCase(Locale.ROOT).equals(running.trim().toLowerCase(Locale.ROOT));
	}
}
