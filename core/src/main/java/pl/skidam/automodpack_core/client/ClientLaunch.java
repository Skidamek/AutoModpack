package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.utils.AddressHelpers;

/**
 * The launch adapter over {@link ModpackSync}: boot gates, offline fallback, local projection load, and the self-update
 * dispatch. The sync ladder itself and the apply decisions stay outside this class.
 */
public final class ClientLaunch {
	private static final Logger LOGGER = LogManager.getLogger(ClientLaunch.class);

	private final ClientStorage storage;
	private final ModpackSync sync;
	private final ModpackLoaderService modpackLoader;
	private final boolean trustedBootstrapApply;
	private final boolean bootAsIs;

	public ClientLaunch(ClientStorage storage, boolean trustedBootstrapApply, boolean bootAsIs, ModpackLoaderService modpackLoader) {
		this.storage = storage;
		this.modpackLoader = modpackLoader;
		this.sync = new ModpackSync(storage, modpackLoader);
		this.trustedBootstrapApply = trustedBootstrapApply;
		this.bootAsIs = bootAsIs;
	}

	public void run() throws Exception {
		if (bootAsIs) {
			LOGGER.info("Booting the installed modpack without contacting the server");
			loadLocalModpack(null);
			return;
		}

		boolean pendingInstall = !storage.pendingInstallId().isBlank();
		String followId = followId();
		ModpackSync.Route.Stored route = storedRoute(followId, pendingInstall);
		if (route == null) {
			bootLocalOrSelfUpdate(null);
			return;
		}

		if (!trustedBootstrapApply && !pendingInstall && !storage.clientConfig().current().updateSelectedModpackOnLaunch) {
			bootLocalOrSelfUpdate(route);
			return;
		}

		if (!trustedBootstrapApply && !pendingInstall && isDetachedFromServer(followId)) {
			LOGGER.info("Selected modpack is detached; booting the local pack without server sync");
			bootLocalOrSelfUpdate(route);
			return;
		}

		syncFromServer(route);
	}

	private String followId() {
		String pending = storage.pendingInstallId();
		return !pending.isBlank() ? pending : storage.activeModpackId();
	}

	private ModpackSync.Route.Stored storedRoute(String followId, boolean pendingInstall) {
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
			return sync.storedRoute(followId, false).orElse(null);
		} catch (IOException e) {
			LOGGER.error("Failed to load modpack connection state", e);
			return null;
		}
	}

	private void syncFromServer(ModpackSync.Route.Stored route) throws Exception {
		ModpackSync.Fetched fetched;
		try {
			fetched = sync.fetch(route);
		} catch (ModpackSync.FetchFailure e) {
			// An unreachable server is a normal boot condition, not a failure: the installed pack keeps working and the
			// next launch with the server up catches up. One calm line says so; the cause stays at debug.
			LOGGER.info("Modpack server {} is unreachable; continuing with the local state without a sync", AddressHelpers.formatAddress(route.seeded().connection().origin));
			LOGGER.debug("Manifest fetch did not succeed", e.failure());
			reconcileStoredTarget(route);
			return;
		}

		try (fetched) {
			SelectedModpackTarget selectedTarget;
			try {
				selectedTarget = sync.resolve(fetched);
			} catch (RuntimeException | IOException e) {
				LOGGER.error("Failed to resolve the downloaded modpack catalogue and group selection", e);
				loadLocalModpack(route);
				return;
			}
			if (SelfUpdater.update(selectedTarget.flatTarget())) return;
			ModpackUpdater updater = new ModpackUpdater(selectedTarget, fetched.connection(), fetched.secret(), storage, fetched.takeTransport(), modpackLoader);
			updater.applyLaunch(trustedBootstrapApply, false, () -> sync.verdict(selectedTarget, fetched.connection()).needsWork());
		}
	}

	private void bootLocalOrSelfUpdate(ModpackSync.Route.Stored route) throws Exception {
		boolean projectionActive = hasActiveProjection();
		if (projectionActive) loadLocalModpack(route);
		if (storage.activeModpackId().isBlank() || !projectionActive) SelfUpdater.update();
	}

	private void loadLocalModpack(ModpackSync.Route.Stored route) throws Exception {
		if (!hasActiveProjection()) return;
		ConnectionJsons.ConnectionInfo connection = route == null ? null : route.seeded().connection();
		Secrets.Secret secret = route == null ? null : route.seeded().secret();
		try {
			new ModpackUpdater(connection, secret, storage, modpackLoader).loadModpack();
		} catch (MissingGenerationContentException e) {
			BootRecovery.forgetUnresolvableModpack(storage, e);
		}
	}

	/**
	 * The server is unreachable, so the launch apply targets the stored active projection: its force-copy corrections
	 * (e.g. early-window service jars that must not load in place) still have to land in the standard mods folder
	 * offline. The updater's launch-apply tails hot-load the projection afterwards, and a target that cannot be
	 * resolved falls back to the plain projection load.
	 */
	private void reconcileStoredTarget(ModpackSync.Route.Stored route) throws Exception {
		if (!hasActiveProjection()) return;
		ModpackSync.Fetched fetched;
		try {
			fetched = sync.fetch(new ModpackSync.Route.Active());
		} catch (MissingGenerationContentException e) {
			BootRecovery.forgetUnresolvableModpack(storage, e);
			return;
		}
		try (fetched) {
			SelectedModpackTarget target = sync.resolve(fetched);
			if (target == null) {
				loadLocalModpack(route);
				return;
			}
			new ModpackUpdater(target, route.seeded().connection(), route.seeded().secret(), storage, modpackLoader)
					.applyLaunch(false, true, () -> sync.verdict(target, route.seeded().connection()).needsWork());
		}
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
