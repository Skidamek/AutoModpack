package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.platforms.ModrinthAPI;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.SelfUpdateSwap;
import pl.skidam.automodpack_core.utils.SemanticVersion;

public class SelfUpdater {
	private static final Logger LOGGER = LogManager.getLogger(SelfUpdater.class);

	public static final String AUTOMODPACK_ID = "k68glP2e"; // AutoModpack modrinth id

	/** The shared-CAS ownership component pinning an in-flight self-update download. */
	private static final String SELF_UPDATE_OWNER = "selfupdate";

	// Hardcoded floor: 5.0.0 Stable.
	// Logic: 5.0.0-beta1 < 5.0.0 Stable. This prevents downgrading to unsafe betas.
	private static final SemanticVersion MINIMUM_SAFE_VERSION = new SemanticVersion(5, 0, 0, List.of());

	public sealed interface InstallOutcome permits InstallOutcome.Restarting, InstallOutcome.Failed {
		/** The swap applied or is durably deferred to the helper; the caller decides how to restart. */
		record Restarting() implements InstallOutcome {}
		/** Nothing restarted; the caller decides how to report the cause. */
		record Failed(Throwable cause) implements InstallOutcome {
			public Failed {
				Objects.requireNonNull(cause, "cause");
			}
		}
	}

	public static boolean update() {
		return update(null);
	}

	public static boolean update(ModpackJsons.ModpackContentFields serverModpackContent) {
		Optional<ModrinthAPI> update = findUpdate(serverModpackContent);
		if (update.isEmpty()) return false;
		InstallOutcome outcome = installModVersion(update.get());
		if (outcome instanceof InstallOutcome.Failed failed) {
			PreloadErrors.error(LOGGER, "Failed to update AutoModpack", failed.cause());
		} else {
			new ReLauncher(UpdateType.AUTOMODPACK).restart(true);
		}
		return true;
	}

	public static Optional<ModrinthAPI> findUpdate(ModpackJsons.ModpackContentFields serverModpackContent) {
		return findUpdate(serverModpackContent, false);
	}

	/** When explicitOptIn is true, the player is choosing the update from a prompt, so sync-automodpack-version = false does not suppress the lookup. */
	public static Optional<ModrinthAPI> findUpdate(
			ModpackJsons.ModpackContentFields serverModpackContent,
			boolean explicitOptIn) {
		if (Environment.current().development()) return Optional.empty();

		if (Environment.current().isServer() && !ServerConfigStore.current().selfUpdater) {
			LOGGER.info("AutoModpack self-updater is disabled in server config.");
			return Optional.empty();
		}

		boolean gettingServerVersion = serverModpackContent != null && serverModpackContent.automodpackVersion != null
				&& !serverModpackContent.automodpackVersion.isBlank();

		ClientConfigJsons.ClientConfigFieldsV3 clientConfig = Environment.current().isClient()
				? ClientStorage.current().clientConfig().current()
				: null;
		if (!gettingServerVersion && clientConfig != null && !clientConfig.selfUpdater) {
			LOGGER.info("AutoModpack self-updater is disabled in client config.");
			return Optional.empty();
		}

		SemanticVersion currentVersion;
		try {
			currentVersion = SemanticVersion.parse(Environment.current().modVersion());
		} catch (IllegalArgumentException e) {
			LOGGER.error(
					"Current installed AutoModpack version is corrupt/invalid: " + Environment.current().modVersion());
			return Optional.empty();
		}

		List<ModrinthAPI> modrinthAPIList = new ArrayList<>();

		if (gettingServerVersion) {
			if (serverModpackContent.automodpackVersion.equals(Environment.current().modVersion())) {
				LOGGER.debug(
						"AutoModpack is up-to-date with server version: {}", serverModpackContent.automodpackVersion);
				return Optional.empty();
			}

			if (!explicitOptIn && clientConfig != null && !clientConfig.syncAutoModpackVersion) {
				LOGGER.warn(
						"Version syncing disabled. Cannot sync to server version: {}",
						serverModpackContent.automodpackVersion);
				return Optional.empty();
			}

			LOGGER.info("Updating AutoModpack to {}", serverModpackContent.automodpackVersion);
			String mcVersion = lookupMcVersion(serverModpackContent.mcVersion);
			ModrinthAPI lookup = ModrinthAPI
					.getModSpecificVersion(AUTOMODPACK_ID, serverModpackContent.automodpackVersion, mcVersion);
			if (lookup == null) {
				LOGGER.warn(
						"Modrinth has no AutoModpack {} build for Minecraft {}, so the client stays on {}",
						serverModpackContent.automodpackVersion, mcVersion, Environment.current().modVersion());
				return Optional.empty();
			}
			modrinthAPIList.add(lookup);
		} else {
			LOGGER.debug("Checking if AutoModpack is up-to-date...");
			modrinthAPIList = ModrinthAPI.getModInfosFromID(AUTOMODPACK_ID);
		}

		if (modrinthAPIList == null || modrinthAPIList.isEmpty()) {
			LOGGER.warn("Couldn't get version info from Modrinth API.");
			return Optional.empty();
		}

		// The jar's identity cannot change while this loop runs, so it is hashed once, not per candidate.
		String localJarHash = FileIntegrity.identityHash(Environment.current().thisModJar(), null);
		for (ModrinthAPI automodpack : modrinthAPIList) {
			if (automodpack == null || automodpack.fileVersion() == null) continue;

			String rawRemoteVersion = automodpack.fileVersion();
			SemanticVersion remoteVersion;

			try {
				remoteVersion = SemanticVersion.parse(rawRemoteVersion);
			} catch (IllegalArgumentException e) {
				continue; // Skip malformed remote versions
			}

			// Exact Hash Match (Fastest check)
			if (automodpack.SHA1Hash().equals(localJarHash)) {
				LOGGER.debug("Already on the target version (Hash match): {}", Environment.current().modVersion());
				return Optional.empty();
			}

			int comparison = remoteVersion.compareTo(currentVersion);

			// If we are NOT forced to sync to server, and remote is older or equal
			if (!gettingServerVersion && comparison <= 0) {
				if (comparison == 0) {
					LOGGER.debug("No updates found. You are on the latest version: {}", rawRemoteVersion);
				} else {
					LOGGER.debug(
							"Development check: Installed version {} is newer/different than release {}.",
							Environment.current().modVersion(), rawRemoteVersion);
				}
				// Since Modrinth lists are usually sorted latest-first, if the first is older, no newer exists.
				return Optional.empty();
			}

			// Stable -> Beta Protection
			// If checking for updates (not syncing), do not update FROM Stable TO Beta.
			if (!gettingServerVersion && currentVersion.isStable() && !remoteVersion.isStable()) {
				LOGGER.debug(
						"Skipping update: You are on Stable ({}) and latest is Pre-release ({}).",
						Environment.current().modVersion(), rawRemoteVersion);
				continue; // Skip this beta, keep looking for a newer Stable version in the list
			}

			// Safety / Downgrade Check
			if (!validUpdate(remoteVersion, currentVersion)) {
				// If the specific version requested by server is unsafe, we abort.
				// If we are just scanning the list, we skip this invalid entry.
				if (gettingServerVersion) return Optional.empty();
				continue;
			}

			LOGGER.info("Updating AutoModpack to {}", rawRemoteVersion);
			return Optional.of(automodpack);
		}

		if (!gettingServerVersion) LOGGER.debug("No suitable updates found.");
		return Optional.empty();
	}

	/**
	 * Checks if the target update is safe.
	 * Prevents landing below 5.0.0 Stable.
	 * * Logic:
	 * 5.0.0 (Stable) is SAFE.
	 * 5.1.0 (Stable) is SAFE.
	 * 5.0.0-betaX from 5.0.0 Stable is UNSAFE (a downgrade below the floor).
	 * 5.0.0-rc.1 from 5.0.0-betaX is SAFE (still below the floor, but it moves forward).
	 */
	public static boolean validUpdate(SemanticVersion remoteVersion, SemanticVersion currentVersion) {
		if (remoteVersion.compareTo(MINIMUM_SAFE_VERSION) < 0 && remoteVersion.compareTo(currentVersion) <= 0) {
			LOGGER.error(
					"Downgrading AutoModpack to version {} is strongly discouraged/disabled due to security concerns (Target is older than 5.0.0 Stable and not newer than the installed {}).",
					remoteVersion, currentVersion);
			return false;
		}
		return true;
	}

	static Path plannedTarget(Path modsDirectory, Path currentJar, String fileName, String targetSha1) {
		Path target = modsDirectory.resolve(Path.of(fileName).getFileName()).normalize();
		if (!target.equals(currentJar)) return target;
		String name = target.getFileName().toString();
		int extension = name.lastIndexOf('.');
		String stem = extension > 0 ? name.substring(0, extension) : name;
		String suffix = extension > 0 ? name.substring(extension) : "";
		return target.resolveSibling(stem + "-update-" + targetSha1.substring(0, 8) + suffix).normalize();
	}

	/**
	 * The Minecraft version to look an AutoModpack build up for: the pack's advertised one, or the running game's
	 * when the pack publishes none. A files-only pack (advertise-versions-to-sync: false) cannot switch the game
	 * version, so the running version is the one the updated build has to match. The lookup's loader side is already
	 * the running loader: ModrinthAPI reads it from the loader manager.
	 */
	static String lookupMcVersion(String advertisedMcVersion) {
		return advertisedMcVersion == null || advertisedMcVersion.isBlank() ? Environment.current().mcVersion()
				: advertisedMcVersion;
	}

	@FunctionalInterface
	interface SwapCommit {
		SelfUpdateSwap.CommitResult commit(
				Path gameDirectory,
				DataRootResolver.Location dataLocation,
				String currentPath,
				String targetPath,
				String targetSha1,
				long targetSize,
				String currentSha1) throws IOException;
	}

	@FunctionalInterface
	interface HelperHandoff {
		/** Starts the detached helper; returns null on success or the launch failure. */
		IOException launch();
	}

	static InstallOutcome commitDownloaded(
			Path gameDirectory,
			DataRootResolver.Location dataLocation,
			Path currentJar,
			Path targetJar,
			String targetSha1,
			long targetSize,
			String currentSha1) {
		return commitDownloaded(
				gameDirectory, dataLocation, currentJar, targetJar, targetSha1, targetSize, currentSha1,
				SelfUpdateSwap::commit, UpdateRecovery::handoffToHelper);
	}

	static InstallOutcome commitDownloaded(
			Path gameDirectory,
			DataRootResolver.Location dataLocation,
			Path currentJar,
			Path targetJar,
			String targetSha1,
			long targetSize,
			String currentSha1,
			SwapCommit committer,
			HelperHandoff handoff) {
		String currentPath = LogicalPath.normalize(gameDirectory.relativize(currentJar).toString());
		String targetPath = LogicalPath.normalize(gameDirectory.relativize(targetJar).toString());
		SelfUpdateSwap.CommitResult result;
		try {
			result = committer
					.commit(gameDirectory, dataLocation, currentPath, targetPath, targetSha1, targetSize, currentSha1);
		} catch (Exception e) {
			return new InstallOutcome.Failed(e);
		}
		if (result == SelfUpdateSwap.CommitResult.DEFERRED) {
			LOGGER.debug("Self-update swap deferred to the helper; the running jar is still in use");
			IOException handoffFailure = handoff.launch();
			if (handoffFailure != null) {
				return new InstallOutcome.Failed(
						new IOException(
								"Could not launch the detached update helper to finish the self-update",
								handoffFailure));
			}
		}
		LOGGER.info("AutoModpack update is ready; restart required");
		return new InstallOutcome.Restarting();
	}

	public static InstallOutcome installModVersion(ModrinthAPI automodpack) {
		Path gameDirectory = GameDirectory.current();
		DataRootResolver.Location dataLocation = DataRootResolver.resolve(gameDirectory);
		try {
			SharedObjectOwnership.publish(dataLocation, SELF_UPDATE_OWNER, Set.of(automodpack.SHA1Hash()));
			Path modsDirectory = gameDirectory.resolve(ModpackPathPolicy.MODS_ROOT).toAbsolutePath().normalize();
			Path currentJar = Environment.current().thisModJar().toAbsolutePath().normalize();
			if (!currentJar.getParent().equals(modsDirectory)) {
				throw new IllegalStateException("Loaded AutoModpack JAR is not a direct child of the mods directory");
			}
			Path targetJar = plannedTarget(modsDirectory, currentJar, automodpack.fileName(), automodpack.SHA1Hash());
			String currentHash = FileIntegrity.identityHash(currentJar, null);
			if (currentHash == null || !Files.isRegularFile(currentJar)) {
				throw new IllegalStateException("Loaded AutoModpack JAR cannot be verified");
			}
			SelfUpdateSwap.requireNoConflictingPending(
					gameDirectory, LogicalPath.normalize(gameDirectory.relativize(currentJar).toString()),
					LogicalPath.normalize(gameDirectory.relativize(targetJar).toString()), automodpack.SHA1Hash(),
					automodpack.fileSize(), currentHash);

			Identity identity = Identity.of(dataLocation.root());
			DownloadManager downloadManager = new DownloadManager(
					automodpack.fileSize(), dataLocation, dataLocation.stagingDirectory(),
					new FetchManager(List.of(), identity.platforms), identity.files);
			try {
				// No transport owns a self-update download: end any session a previous in-process pack download
				// left behind, or the audio layer replays the previous server's track over this screen.
				WaitingMusic.endRun();
				ScreenManager.download(downloadManager, "AutoModpack " + automodpack.fileVersion());
				downloadManager.download(
						targetJar.getFileName().toString(), automodpack.SHA1Hash(), null, ModpackContentType.MOD,
						List.of(new DownloadSource(automodpack.downloadUrl(), DownloadSource.Provider.MODRINTH)),
						automodpack.fileSize(), () -> LOGGER.debug("Downloaded update for AutoModpack."),
						category -> LOGGER.error("Failed to download update for AutoModpack."));
				downloadManager.joinAll();
			} finally {
				downloadManager.finish();
			}

			Path storeObject = dataLocation.layout().objectFile(automodpack.SHA1Hash());
			if (!FileIntegrity.matches(storeObject, automodpack.fileSize(), automodpack.SHA1Hash())) {
				throw new IllegalStateException("Downloaded official AutoModpack JAR failed verification");
			}
			return commitDownloaded(
					gameDirectory, dataLocation, currentJar, targetJar, automodpack.SHA1Hash(), automodpack.fileSize(),
					currentHash);
		} catch (Exception e) {
			return new InstallOutcome.Failed(e);
		} finally {
			try {
				SharedObjectOwnership.publish(dataLocation, SELF_UPDATE_OWNER, Set.of());
			} catch (IOException e) {
				LOGGER.warn("Could not release the self-update CAS pin; the next startup will refresh it", e);
			}
		}
	}
}
