package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionStore;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.GenerationJsons;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.protocol.DownloadClient;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.utils.AddressHelpers;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The one client sync ladder: seed a route, fetch its head, resolve the selected target, and answer whether the
 * installed state needs work. Screens, prompts, self-update, and projection loads stay with the flow that owns them.
 */
public final class ModpackSync {
	private static final Logger LOGGER = LogManager.getLogger(ModpackSync.class);

	/** Where the target document comes from; the route carries its own transport policy and identity pin. */
	public interface Route {
		/** A stored per-pack connection: launch and manager pin the served id and may ask for certificate trust on the manager route. */
		record Stored(Seeded seeded, String modpackId, boolean mayAskUser) implements Route {}

		/** The live login route: the server may advertise any pack id, which is how a new pack installs. */
		record Live(ConnectionJsons.ConnectionInfo connection, Secrets.Secret secret, String validatorId) implements Route {}

		/** The active pointer only: offline launch resolves what is already installed, never the saved desire. */
		record Active() implements Route {}
	}

	/** A stored connection seeded with its exact certificate pin and the client secret its login issued, when it issued one. */
	public record Seeded(ConnectionJsons.ConnectionInfo connection, Secrets.Secret secret) {}

	/** Thrown when the server endpoint could not be reached (offline, refused, DNS failure, timeout). */
	public static final class ServerUnreachableException extends IOException {
		public ServerUnreachableException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	/**
	 * The cheap answer before any plan: whether the installed state needs work, the dispatch facts a flow needs, and
	 * whether the only work is a silent projection write-back that must not open an update screen.
	 */
	public record Verdict(boolean needsWork, boolean firstInstall, boolean activeProjectionMissing, boolean silentCorrection) {}

	/** A wire route that produced no document, with the fetch state that says whether the server was reachable at all. */
	public static final class FetchFailure extends IOException {
		private final ManifestFetcher.ManifestFetchState state;
		private final Throwable failure;

		FetchFailure(ManifestFetcher.ManifestFetchState state, Throwable failure) {
			super(failure == null ? "Could not fetch the modpack head" : failure.getMessage(), failure);
			this.state = state == null ? ManifestFetcher.ManifestFetchState.CONNECTION_FAILED : state;
			this.failure = failure;
		}

		public ManifestFetcher.ManifestFetchState state() {
			return state;
		}

		public Throwable failure() {
			return failure;
		}

		public boolean serverUnreachable() {
			return state == ManifestFetcher.ManifestFetchState.CONNECTION_FAILED;
		}
	}

	/** One fetched head, or the already-resolved active target, plus the transport that serves its objects. */
	public static final class Fetched implements AutoCloseable {
		private final GenerationJsons.HeadDocumentFields fields;
		private final ConnectionJsons.ConnectionInfo connection;
		private final Secrets.Secret secret;
		private final String expectedModpackId;
		private final SelectedModpackTarget activeTarget;
		private PackTransport transport;
		private PackDocument document;

		private Fetched(GenerationJsons.HeadDocumentFields fields, ConnectionJsons.ConnectionInfo connection, Secrets.Secret secret, String expectedModpackId, PackTransport transport,
				SelectedModpackTarget activeTarget) {
			this.fields = fields;
			this.connection = connection;
			this.secret = secret;
			this.expectedModpackId = expectedModpackId;
			this.transport = transport;
			this.activeTarget = activeTarget;
		}

		private static Fetched wire(GenerationJsons.HeadDocumentFields fields, ConnectionJsons.ConnectionInfo connection, Secrets.Secret secret, String expectedModpackId,
				PackTransport transport) {
			return new Fetched(Objects.requireNonNull(fields, "wire document"), connection, secret, expectedModpackId, transport, null);
		}

		private static Fetched active(SelectedModpackTarget target) {
			return new Fetched(null, null, null, null, null, target);
		}

		public GenerationJsons.HeadDocumentFields fields() {
			return fields;
		}

		public ConnectionJsons.ConnectionInfo connection() {
			return connection;
		}

		public Secrets.Secret secret() {
			return secret;
		}

		public PackDocument document() {
			if (document == null) document = PackDocument.fromFields(Objects.requireNonNull(fields, "wire document"));
			return document;
		}

		String expectedModpackId() {
			return expectedModpackId;
		}

		public SelectedModpackTarget activeTarget() {
			return activeTarget;
		}

		/** The live transfer, or null after {@link #takeTransport} consumed it or {@link #close} ran. */
		public synchronized PackTransport transport() {
			return transport;
		}

		public synchronized PackTransport takeTransport() {
			PackTransport taken = transport;
			transport = null;
			return taken;
		}

		@Override
		public synchronized void close() {
			if (transport != null) {
				transport.close();
				transport = null;
			}
		}
	}

	private final ClientStorage storage;
	private final ModpackLoaderService modpackLoader;

	public ModpackSync(ClientStorage storage, ModpackLoaderService modpackLoader) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.modpackLoader = Objects.requireNonNull(modpackLoader, "modpackLoader");
	}

	/** Loads a stored route, or empty when the pack has no complete saved connection. */
	public Optional<Route.Stored> storedRoute(String modpackId, boolean mayAskUser) throws IOException {
		Seeded seeded = seed(storage, modpackId);
		if (seeded == null || !seeded.connection().isComplete()) return Optional.empty();
		return Optional.of(new Route.Stored(seeded, modpackId, mayAskUser));
	}

	/** Loads the stored connection route and seeds its fingerprint-checked connection and secret; null when no complete connection is stored. */
	public static Seeded seed(ClientStorage storage, String modpackId) throws IOException {
		ConnectionJsons.ConnectionInfo stored = ConnectionStore.getConnection(storage, modpackId);
		if (stored == null || stored.connectionMode == null || stored.origin == null || stored.endpoint == null) return null;
		ConnectionJsons.ConnectionInfo connection = new ConnectionJsons.ConnectionInfo(stored.origin, stored.endpoint, stored.connectionMode,
				CertificateTrustStore.getFingerprint(stored.origin));
		stored.approvedOrigins().forEach(connection::approveOrigin);
		return new Seeded(connection, ConnectionStore.getClientSecret(storage, modpackId, stored.origin));
	}

	/** Opens only the stored route's transfer session. No head is fetched or resolved, so the caller's already-resolved target stays authoritative. */
	public static PackTransport openTransport(ConnectionJsons.ConnectionInfo connection, Secrets.Secret secret, boolean allowAskingUser) throws Exception {
		PackTransport opened;
		try {
			opened = ManifestFetcher.await(DownloadClient.createAsync(connection, secret == null ? null : secret.secret(), ManifestFetcher.manualValidationCallbackAsync(connection, allowAskingUser)),
					null, null);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw e;
		} catch (Exception e) {
			Throwable cause = Throwables.unwrap(e);
			String message = cause.getMessage() == null ? "Could not open the modpack transfer session" : cause.getMessage();
			if (ManifestFetcher.classify(cause).serverUnreachable()) throw new ServerUnreachableException(message, cause);
			if (cause instanceof RuntimeException runtime) throw runtime;
			throw cause instanceof Exception exception ? exception : new IOException(message, cause);
		}
		return opened;
	}

	/** Fetches a blocking route; the live login route uses {@link #fetchAsync}. */
	public Fetched fetch(Route route) throws Exception {
		if (route instanceof Route.Stored stored) return fetchStored(stored);
		if (route instanceof Route.Active) return fetchActive();
		if (route instanceof Route.Live) throw new IllegalArgumentException("Live modpack sync routes fetch asynchronously");
		throw new IllegalArgumentException("Unknown modpack sync route");
	}

	/** The login route's async fetch: the connecting screen and the player's prompt stay with the caller. */
	public CompletableFuture<Fetched> fetchAsync(Route.Live live) {
		return ManifestFetcher.requestServerModpackContentAsync(storage, live.connection(), live.secret(), true, live.validatorId())
				.thenCompose(result -> result.successful()
						? CompletableFuture.completedFuture(Fetched.wire(result.content(), live.connection(), live.secret(), null, result.transport()))
						: CompletableFuture.failedFuture(new FetchFailure(result.state(), result.failure())));
	}

	private Fetched fetchStored(Route.Stored route) throws Exception {
		ManifestFetcher.ManifestFetchResult result = ManifestFetcher.requestServerModpackContent(storage, route.seeded().connection(), route.seeded().secret(),
				route.mayAskUser(), route.modpackId());
		if (!result.successful()) throw new FetchFailure(result.state(), result.failure());
		return Fetched.wire(result.content(), route.seeded().connection(), route.seeded().secret(), route.modpackId(), result.transport());
	}

	private Fetched fetchActive() throws IOException {
		return Fetched.active(new ClientGenerationStore(storage).readActiveTarget().orElse(null));
	}

	/** The one resolve: saved desire plus applied pointer for a wire route, the applied pointer only for an active route. */
	public SelectedModpackTarget resolve(Fetched fetched) throws IOException {
		return resolve(fetched, null);
	}

	/** The same resolve under a repaired desire the caller already persisted. */
	public SelectedModpackTarget resolve(Fetched fetched, SelectionIntent repairedDesire) throws IOException {
		SelectedModpackTarget active = fetched.activeTarget();
		if (active != null) return active;
		PackDocument document = fetched.document();
		String modpackId = ModpackId.requireValid(document.manifest().modpackId());
		if (fetched.expectedModpackId() != null && !fetched.expectedModpackId().equals(modpackId))
			throw new IOException("Connected modpack identity does not match the installed pack");
		SelectionIntent desired = repairedDesire != null ? repairedDesire : storage.selections().get(modpackId).orElse(null);
		ClientPlatform platform = ClientPlatform.effective(desired);
		SelectionIntent applied = new ClientGenerationStore(storage).appliedSelection(modpackId).orElse(null);
		return SelectedModpackTarget.resolve(document, desired, applied, platform);
	}

	/** Whether the fetched head resolves a default selection under the platform; the join repair gate. */
	public boolean resolvesDefault(Fetched fetched, ClientPlatform platform) {
		try {
			SelectedModpackTarget.prepareDefault(fetched.document(), platform);
			return true;
		} catch (RuntimeException ignored) {
			return false;
		}
	}

	/** The preload launch: follow the stored pack, fetch its head, resolve the target, self-update, and hand the resolved route to the launch apply. */
	public void launch(boolean trustedBootstrapApply, boolean bootAsIs) throws Exception {
		if (bootAsIs) {
			LOGGER.info("Booting the installed modpack without contacting the server");
			loadLocalModpack(null);
			return;
		}

		boolean pendingInstall = !storage.pendingInstallId().isBlank();
		String followId = followId();
		Route.Stored route = resolveStoredRoute(followId, pendingInstall);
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

		syncFromServer(route, trustedBootstrapApply);
	}

	private String followId() {
		String pending = storage.pendingInstallId();
		return !pending.isBlank() ? pending : storage.activeModpackId();
	}

	private Route.Stored resolveStoredRoute(String followId, boolean pendingInstall) {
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
			return storedRoute(followId, false).orElse(null);
		} catch (IOException e) {
			LOGGER.error("Failed to load modpack connection state", e);
			return null;
		}
	}

	private void syncFromServer(Route.Stored route, boolean trustedBootstrapApply) throws Exception {
		Fetched fetched;
		try {
			fetched = fetch(route);
		} catch (FetchFailure e) {
			LOGGER.info("Modpack server {} is unreachable; continuing with the local state without a sync", AddressHelpers.formatAddress(route.seeded().connection().origin));
			LOGGER.debug("Manifest fetch did not succeed", e.failure());
			reconcileStoredTarget(route);
			return;
		}

		try (fetched) {
			SelectedModpackTarget selectedTarget;
			try {
				selectedTarget = resolve(fetched);
			} catch (RuntimeException | IOException e) {
				LOGGER.error("Failed to resolve the downloaded modpack catalogue and group selection", e);
				loadLocalModpack(route);
				return;
			}
			if (SelfUpdater.update(selectedTarget.flatTarget())) return;
			ModpackUpdater updater = new ModpackUpdater(storage, modpackLoader, selectedTarget,
					ModpackUpdater.Source.live(fetched.connection(), fetched.takeTransport()));
			updater.applyLaunch(trustedBootstrapApply, false, () -> verdict(selectedTarget, fetched.connection()).needsWork());
		}
	}

	private void bootLocalOrSelfUpdate(Route.Stored route) throws Exception {
		boolean projectionActive = hasActiveProjection();
		if (projectionActive) loadLocalModpack(route);
		if (storage.activeModpackId().isBlank() || !projectionActive) SelfUpdater.update();
	}

	private void loadLocalModpack(Route.Stored route) throws Exception {
		if (!hasActiveProjection()) return;
		ModpackUpdater.Source source = route == null
				? ModpackUpdater.Source.offline()
				: ModpackUpdater.Source.live(route.seeded().connection(), null);
		try {
			new ModpackUpdater(storage, modpackLoader, null, source).loadModpack();
		} catch (MissingGenerationContentException e) {
			BootRecovery.forgetUnresolvableModpack(storage, e);
		}
	}

	private void reconcileStoredTarget(Route.Stored route) throws Exception {
		if (!hasActiveProjection()) return;
		Fetched fetched;
		try {
			fetched = fetch(new Route.Active());
		} catch (MissingGenerationContentException e) {
			BootRecovery.forgetUnresolvableModpack(storage, e);
			return;
		}
		try (fetched) {
			SelectedModpackTarget target = resolve(fetched);
			if (target == null) {
				loadLocalModpack(route);
				return;
			}
			new ModpackUpdater(storage, modpackLoader, target, ModpackUpdater.Source.live(route.seeded().connection(), null))
					.applyLaunch(false, true, () -> verdict(target, route.seeded().connection()).needsWork());
		}
	}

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

	/** The one cheap verdict: no plan is built here; the plan-dependent gates stay in {@link ModpackApply}. */
	public Verdict verdict(SelectedModpackTarget target, ConnectionJsons.ConnectionInfo connection) throws Exception {
		String modpackId = target.manifest().modpackId();
		boolean firstInstall = !new ClientGenerationStore(storage).hasLocalState(modpackId);
		boolean activeProjectionMissing = storage.readActiveState() == null || !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS);
		if (firstInstall || activeProjectionMissing) return new Verdict(true, firstInstall, activeProjectionMissing, false);
		try (var cache = FileCache.open(storage.fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(target, storage.clientConfig().current(), ClientGenerationDiff.Scope.JOIN), cache, null, modpackLoader);
			observed = ClientGenerationDiff.reconcile(storage, observed, cache);
			boolean identityChanged = observed.installed() == null || !PackTarget.fromFlat(observed.installed()).equals(PackTarget.fromFlat(target.flatTarget()));
			boolean contentChanged = observed.installed() == null || !observed.installed().modpackId.equals(target.flatTarget().modpackId)
					|| !observed.installed().contentToken.equals(target.flatTarget().contentToken);
			boolean configChanged = !Objects.equals(observed.plannedConfig(), observed.logicalConfig());
			boolean projectionChanged = observed.verdict() == ClientGenerationDiff.Verdict.UPDATE && observed.projectionChanged();
			boolean needsWork = projectionChanged || identityChanged || configChanged;
			boolean silent = projectionChanged && !contentChanged && !configChanged && observed.pending().pending() == null && !observed.repairPending();
			return new Verdict(needsWork, false, false, silent && needsWork);
		}
	}
}
