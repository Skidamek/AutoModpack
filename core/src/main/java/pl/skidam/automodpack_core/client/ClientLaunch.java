package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Objects;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.ClientSelectionStore;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.utils.AddressHelpers;
import pl.skidam.automodpack_core.utils.DurableFiles;

/**
 * After pending recovery, how this client boot starts the selected pack: load the local projection,
 * or contact the server and run {@link ModpackUpdater}. Preload stays the entrypoint that recovers
 * and then calls this.
 */
public final class ClientLaunch {
	private static final Logger LOGGER = LogManager.getLogger(ClientLaunch.class);

	private final ClientStorage storage;
	private final ModpackLoaderService modpackLoader;
	private final boolean trustedBootstrapApply;
	private final boolean bootAsIs;

	public ClientLaunch(ClientStorage storage, boolean trustedBootstrapApply, boolean bootAsIs, ModpackLoaderService modpackLoader) {
		this.modpackLoader = modpackLoader;
		this.storage = storage;
		this.trustedBootstrapApply = trustedBootstrapApply;
		this.bootAsIs = bootAsIs;
	}

	public void run() throws Exception {
		if (bootAsIs) {
			LOGGER.info("Booting the installed modpack without contacting the server");
			boolean projectionActive = hasActiveProjection();
			if (projectionActive) loadLocalModpack(null, null, projectionActive);
			return;
		}

		boolean pendingInstall = !storage.pendingInstallId().isBlank();
		String followId = followId();
		StoredModpackConnection.Seeded seeded = seedFollow(followId, pendingInstall);
		if (seeded == null || !seeded.connection().isComplete()) {
			bootLocalOrSelfUpdate(null, null);
			return;
		}

		ConnectionJsons.ConnectionInfo connectionInfo = seeded.connection();
		Secrets.Secret secret = seeded.secret();

		if (!trustedBootstrapApply && !pendingInstall && !storage.clientConfig().current().updateSelectedModpackOnLaunch) {
			bootLocalOrSelfUpdate(connectionInfo, secret);
			return;
		}

		if (!trustedBootstrapApply && !pendingInstall && isDetachedFromServer(followId)) {
			LOGGER.info("Selected modpack is detached; booting the local pack without server sync");
			bootLocalOrSelfUpdate(connectionInfo, secret);
			return;
		}

		syncFromServer(followId, connectionInfo, secret);
	}

	private String followId() {
		String pending = storage.pendingInstallId();
		return !pending.isBlank() ? pending : storage.activeModpackId();
	}

	private StoredModpackConnection.Seeded seedFollow(String followId, boolean pendingInstall) {
		if (followId.isBlank()) return null;
		if (!ModpackId.isValid(followId)) {
			LOGGER.error("Ignoring invalid modpack ID: {}", followId);
			if (pendingInstall) {
				try {
					storage.clearPendingInstall();
				} catch (IOException e) {
					LOGGER.error("Failed to clear invalid pending install ID", e);
				}
			}
			return null;
		}
		try {
			return StoredModpackConnection.seed(storage, followId);
		} catch (IOException e) {
			LOGGER.error("Failed to load modpack connection state", e);
			return null;
		}
	}

	private void syncFromServer(String followId, ConnectionJsons.ConnectionInfo connectionInfo, Secrets.Secret secret) throws Exception {
		var manifestResult = ManifestFetcher.requestServerModpackContent(storage, connectionInfo, secret, false, followId);
		if (!manifestResult.successful()) {
			// An unreachable server is a normal boot condition, not a failure: the installed pack keeps working and the
			// next launch with the server up catches up. One calm line says so; the cause stays at debug.
			LOGGER.info("Modpack server {} is unreachable; continuing with the local state without a sync", AddressHelpers.formatAddress(connectionInfo.origin));
			LOGGER.debug("Manifest fetch did not succeed", manifestResult.failure());
			reconcileStoredTarget(connectionInfo, secret);
			return;
		}

		PackTransport transport = manifestResult.transport();
		SelectedModpackTarget selectedTarget;
		try {
			String modpackId = ModpackId.requireValid(manifestResult.content().policy.modpackId);
			SelectionIntent desired = new ClientSelectionStore(storage.selectionFile()).get(modpackId).orElse(null);
			ClientPlatform platform = ClientPlatform.effective(desired);
			selectedTarget = desired == null
					? SelectedModpackTarget.prepareDefault(manifestResult.content(), platform)
					: SelectedModpackTarget.prepare(manifestResult.content(), new ClientGenerationStore(storage).appliedSelection(modpackId).orElse(null), desired, platform);
		} catch (RuntimeException e) {
			LOGGER.error("Failed to resolve the downloaded modpack catalogue and group selection", e);
			transport.close();
			loadLocalModpack(connectionInfo, secret, hasActiveProjection());
			return;
		}
		ModpackJsons.ModpackContentFields latestModpackContent = selectedTarget.flatTarget();
		if (!Objects.equals(followId, latestModpackContent.modpackId)) {
			LOGGER.error("Selected modpack catalogue changed ID from {} to {}", followId, latestModpackContent.modpackId);
			transport.close();
			loadLocalModpack(connectionInfo, secret, hasActiveProjection());
			return;
		}
		if (SelfUpdater.update(latestModpackContent)) {
			transport.close();
			return;
		}
		ModpackUpdater updater = new ModpackUpdater(selectedTarget, connectionInfo, secret, storage, transport, modpackLoader);
		if (trustedBootstrapApply) updater.applyTrustedInstall();
		else updater.processModpackUpdate(true);
	}

	private void bootLocalOrSelfUpdate(ConnectionJsons.ConnectionInfo connectionInfo, Secrets.Secret secret) throws Exception {
		boolean projectionActive = hasActiveProjection();
		if (projectionActive) loadLocalModpack(connectionInfo, secret, projectionActive);
		if (storage.activeModpackId().isBlank() || !projectionActive) SelfUpdater.update();
	}

	private void loadLocalModpack(ConnectionJsons.ConnectionInfo connectionInfo, Secrets.Secret secret, boolean projectionActive) throws Exception {
		if (!projectionActive) return;
		try {
			new ModpackUpdater(connectionInfo, secret, storage, modpackLoader).loadModpack();
		} catch (MissingGenerationContentException e) {
			forgetUnresolvableModpack(storage, e);
		}
	}

	/**
	 * The pointer is fine but its generation content is gone (data root deleted, moved, or not mounted), so the pack
	 * cannot load this boot. Retire the pointer as evidence and continue without the modpack; joining the server again
	 * reinstalls it, and the planner repairs the stale instance files as drifted live state.
	 */
	static void forgetUnresolvableModpack(ClientStorage storage, MissingGenerationContentException e) throws IOException {
		DurableFiles.setAside(storage.stateFile(), "Client active state", e);
		LOGGER.warn(
				"The installed modpack's records are missing from the shared data root: it was deleted, moved, or the drive is not mounted. Starting without the modpack; join the server again to reinstall it. The old pointer was saved aside next to the state file as evidence.",
				e);
	}

	/**
	 * The server is unreachable, so the launch apply targets the stored active projection: its force-copy corrections
	 * (e.g. early-window service jars that must not load in place) still have to land in the standard mods folder
	 * offline. The updater's launch-apply tails hot-load the projection afterwards, and a target that cannot be
	 * resolved falls back to the plain projection load.
	 */
	private void reconcileStoredTarget(ConnectionJsons.ConnectionInfo connectionInfo, Secrets.Secret secret) throws Exception {
		if (!hasActiveProjection()) return;
		SelectedModpackTarget target;
		try {
			target = new ClientGenerationStore(storage).readActiveTarget().orElse(null);
		} catch (MissingGenerationContentException e) {
			forgetUnresolvableModpack(storage, e);
			return;
		}
		if (target == null) {
			loadLocalModpack(connectionInfo, secret, true);
			return;
		}
		new ModpackUpdater(target, connectionInfo, secret, storage, modpackLoader).applyStoredTargetOffline();
	}

	/** Whether {@code active/} should load this boot: the directory exists, its projection state is settled, and selected does not disagree with active-state. */
	private boolean hasActiveProjection() throws IOException {
		if (!Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)) return false;
		ProjectionAvailability.Refusal refusal = ProjectionAvailability.loadRefusal(storage);
		if (!refusal.none()) {
			LOGGER.error("Skipping active modpack load because {}", refusal.reason());
			return false;
		}
		return true;
	}

	private boolean isDetachedFromServer(String followId) throws IOException {
		return new ClientGenerationStore(storage).isDetached(followId);
	}
}
