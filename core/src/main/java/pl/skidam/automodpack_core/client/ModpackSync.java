package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.loader.PreloadProgress;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.protocol.CertificatePinMismatchException;
import pl.skidam.automodpack_core.protocol.CertificateRejectedException;
import pl.skidam.automodpack_core.protocol.DownloadClient;
import pl.skidam.automodpack_core.protocol.LocalStorageException;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientGenerationReconcile;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * The one client sync ladder: seed a route, fetch its head, resolve the selected target, and answer whether the
 * installed state needs work. Screens, prompts, self-update, and projection loads stay with the flow that owns them.
 */
public final class ModpackSync {
	private static final Logger LOGGER = LogManager.getLogger(ModpackSync.class);

	/** A stored connection seeded with its exact certificate pin and the client secret its login issued, when it issued one. */
	public record Seeded(ConnectionJsons.ConnectionInfo connection, Secrets.Secret secret) {}

	/** Thrown when the server endpoint could not be reached (offline, refused, DNS failure, timeout). */
	public static final class ServerUnreachableException extends IOException {
		public ServerUnreachableException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	/**
	 * The answer before any plan: whether the installed state needs work, the dispatch facts a flow needs, and whether
	 * the only work is a silent projection write-back that must not open an update screen.
	 */
	public record Verdict(
			boolean needsWork,
			boolean firstInstall,
			boolean activeProjectionMissing,
			boolean silentCorrection) {}

	/** A wire route that produced no document, with the fetch state that says whether the server was reachable at all. */
	public static final class FetchFailure extends IOException {
		private final ManifestFetcher.ManifestFetchState state;
		private final Throwable failure;

		FetchFailure(ManifestFetcher.ManifestFetchState state, Throwable failure) {
			super(failure == null ? "Could not fetch the modpack head" : Throwables.detail(failure), failure);
			this.state = state == null ? ManifestFetcher.ManifestFetchState.CONNECTION_FAILED : state;
			this.failure = failure;
		}

		public ManifestFetcher.ManifestFetchState state() {
			return state;
		}

		public Throwable failure() {
			return failure;
		}

		/** A certificate nobody trusts or this computer's own files can also stop the connection, and neither is the network's fault. */
		public boolean serverUnreachable() {
			return state == ManifestFetcher.ManifestFetchState.CONNECTION_FAILED
					&& Throwables.findCause(failure, CertificatePinMismatchException.class) == null
					&& Throwables.findCause(failure, CertificateRejectedException.class) == null
					&& Throwables.findCause(failure, ConfigTools.ConfigException.class) == null
					&& Throwables.findCause(failure, LocalStorageException.class) == null;
		}
	}

	/** One fetched head, or the already-resolved active target, plus the transport that serves its objects. */
	public static final class Fetched implements AutoCloseable {
		private final GenerationJsons.HeadDocumentFields fields;
		private final ConnectionJsons.ConnectionInfo connection;
		private final Secrets.Secret secret;
		private final String expectedModpackId;
		private final SelectedModpackTarget activeTarget;
		private PackDocument document;
		private PackTransport transport;

		private Fetched(GenerationJsons.HeadDocumentFields fields, ConnectionJsons.ConnectionInfo connection,
				Secrets.Secret secret, String expectedModpackId, PackTransport transport,
				SelectedModpackTarget activeTarget) {
			this.fields = fields;
			this.connection = connection;
			this.secret = secret;
			this.expectedModpackId = expectedModpackId;
			this.transport = transport;
			this.activeTarget = activeTarget;
		}

		static Fetched wire(
				GenerationJsons.HeadDocumentFields fields,
				ConnectionJsons.ConnectionInfo connection,
				Secrets.Secret secret,
				String expectedModpackId,
				PackTransport transport) {
			return new Fetched(
					Objects.requireNonNull(fields, "wire document"), connection, secret, expectedModpackId, transport,
					null);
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

	@FunctionalInterface
	interface HeadFetcher {
		Fetched fetch(Seeded seeded, String modpackId, boolean mayAskUser) throws Exception;
	}

	private final ClientStorage storage;
	private final ModpackLoaderService modpackLoader;
	private final PreloadProgress preloadProgress;
	private final HeadFetcher headFetcher;

	public ModpackSync(ClientStorage storage, ModpackLoaderService modpackLoader) {
		this(storage, modpackLoader, PreloadProgress.NOOP);
	}

	public ModpackSync(ClientStorage storage, ModpackLoaderService modpackLoader, PreloadProgress preloadProgress) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.modpackLoader = Objects.requireNonNull(modpackLoader, "modpackLoader");
		this.preloadProgress = preloadProgress == null ? PreloadProgress.NOOP : preloadProgress;
		this.headFetcher = this::fetch;
	}

	ModpackSync(ClientStorage storage, ModpackLoaderService modpackLoader, PreloadProgress preloadProgress,
			HeadFetcher headFetcher) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.modpackLoader = Objects.requireNonNull(modpackLoader, "modpackLoader");
		this.preloadProgress = preloadProgress == null ? PreloadProgress.NOOP : preloadProgress;
		this.headFetcher = Objects.requireNonNull(headFetcher, "headFetcher");
	}

	/** Loads the stored connection and seeds its fingerprint-checked connection and secret; null when no complete connection is stored. */
	public static Seeded seed(ClientStorage storage, String modpackId) throws IOException {
		ConnectionJsons.ConnectionInfo stored = ConnectionStore.getConnection(storage, modpackId);
		if (stored == null || stored.connectionMode == null || stored.origin == null || stored.endpoint == null) {
			return null;
		}
		ConnectionJsons.CertificateTrustEntry pin = OriginTrustStore.get(storage, stored.origin);
		ConnectionJsons.ConnectionInfo connection = stored.withTrust(
				stored.origin, pin == null ? null : pin.fingerprint,
				OriginTrustStore.signingFingerprint(storage, stored.origin));
		return new Seeded(connection, ConnectionStore.getClientSecret(storage, modpackId, stored.origin));
	}

	/** Opens only the stored route's transfer session. No head is fetched or resolved, so the caller's already-resolved target stays authoritative. */
	public static PackTransport openTransport(
			ConnectionJsons.ConnectionInfo connection,
			Secrets.Secret secret,
			boolean allowAskingUser) throws Exception {
		PackTransport opened;
		try {
			opened = ManifestFetcher
					.await(
							DownloadClient.createAsync(
									connection, secret == null ? null : secret.secret(),
									ManifestFetcher.manualValidationCallbackAsync(connection, allowAskingUser)),
							null, null);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw e;
		} catch (Exception e) {
			Throwable cause = Throwables.unwrap(e);
			String message = cause.getMessage() == null ? "Could not open the modpack transfer session"
					: cause.getMessage();
			if (ManifestFetcher.classify(cause).serverUnreachable()) {
				throw new ServerUnreachableException(message, cause);
			}
			if (cause instanceof RuntimeException runtime) throw runtime;
			throw cause instanceof Exception exception ? exception : new IOException(message, cause);
		}
		return opened;
	}

	public Fetched fetchStored(String modpackId, boolean mayAskUser) throws Exception {
		Seeded seeded = seed(storage, modpackId);
		if (seeded == null || !seeded.connection().isComplete()) {
			throw new IOException("Saved modpack connection is unavailable");
		}
		return fetch(seeded, modpackId, mayAskUser);
	}

	/** The login route's async fetch: the connecting screen and the player's prompt stay with the caller. */
	public CompletableFuture<Fetched> fetchLive(
			ConnectionJsons.ConnectionInfo connection,
			Secrets.Secret secret,
			String validatorId) {
		return ManifestFetcher.requestServerModpackContentAsync(storage, connection, secret, true, validatorId)
				.thenCompose(
						result -> result.successful()
								? CompletableFuture.completedFuture(
										Fetched.wire(result.content(), connection, secret, null, result.transport()))
								: CompletableFuture.failedFuture(new FetchFailure(result.state(), result.failure())));
	}

	public Fetched fetch(Seeded seeded, String modpackId, boolean mayAskUser) throws Exception {
		ManifestFetcher.ManifestFetchResult result = ManifestFetcher
				.requestServerModpackContent(storage, seeded.connection(), seeded.secret(), mayAskUser, modpackId);
		if (!result.successful()) throw new FetchFailure(result.state(), result.failure());
		return Fetched.wire(result.content(), seeded.connection(), seeded.secret(), modpackId, result.transport());
	}

	public Fetched fetchActive() throws IOException {
		return Fetched.active(new ClientGenerationStore(storage).readActiveTarget().orElse(null));
	}

	public SelectedModpackTarget resolve(Fetched fetched, SelectionIntent repairedDesire) throws IOException {
		if (fetched.activeTarget != null) return fetched.activeTarget;
		PackDocument document = fetched.document();
		String modpackId = ModpackId.requireValid(document.manifest().modpackId());
		if (fetched.expectedModpackId != null && !fetched.expectedModpackId.equals(modpackId)) {
			throw new IOException("Connected modpack identity does not match the installed pack");
		}
		SelectionIntent desired = repairedDesire != null ? repairedDesire
				: storage.selections().get(modpackId).orElse(null);
		SelectionIntent applied = new ClientGenerationStore(storage).appliedSelection(modpackId).orElse(null);
		return SelectedModpackTarget.resolve(document, desired, applied, ClientPlatform.effective(desired));
	}

	/** What to call the pack on a screen: its name, or its id when it has none. */
	static String displayName(SelectedModpackTarget target) {
		String name = target.manifest().modpackName();
		return name == null || name.isBlank() ? target.flatTarget().modpackId : name;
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
		HeadFailureActions.install(() -> storage);
		// The game runs no pack jar until the projection loader records the ones this boot loads.
		if (Environment.isPrelaunching()) RunningMods.booted(List.of());
		if (bootAsIs) {
			LOGGER.info("Booting the installed modpack without contacting the server");
			loadLocalModpack();
			return;
		}

		boolean pendingInstall = !storage.pendingInstallId().isBlank();
		if (!pendingInstall && !trustedBootstrapApply
				&& ProjectionLoader.refuseIncompatibleActive(storage.activePointer())) {
			return;
		}
		String followId = followId();
		Seeded route = resolveStoredRoute(followId, pendingInstall);
		if (route == null) {
			bootLocalOrSelfUpdate();
			return;
		}

		if (!trustedBootstrapApply && !pendingInstall) {
			if (!storage.clientConfig().current().updateSelectedModpackOnLaunch) {
				bootLocalOrSelfUpdate();
				return;
			}
			if (storage.isDetached(followId)) {
				LOGGER.info("Selected modpack is detached; booting the local pack without server sync");
				bootLocalOrSelfUpdate();
				return;
			}
		}

		syncFromServer(route, followId, trustedBootstrapApply);
	}

	private String followId() {
		String pending = storage.pendingInstallId();
		return pending.isBlank() ? storage.activeModpackId() : pending;
	}

	private Seeded resolveStoredRoute(String followId, boolean pendingInstall) {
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
			return seed(storage, followId);
		} catch (IOException e) {
			LOGGER.error("Failed to load modpack connection state", e);
			return null;
		}
	}

	private void syncFromServer(Seeded route, String followId, boolean trustedBootstrapApply) throws Exception {
		preloadProgress.stage("Checking for updates...");
		Fetched fetched;
		try {
			fetched = headFetcher.fetch(route, followId, false);
		} catch (FetchFailure e) {
			String server = AddressHelpers.formatAddress(route.connection().origin);
			Runnable retry = () -> retryAfterAccept(route, followId);
			if (HeadFailureActions.postTitlePrompt(storage, e.failure(), retry)) {
				LOGGER.warn(
						"Could not check the modpack of {}; keeping the local pack and queueing a prompt ({})", server,
						e.getMessage());
			} else if (e.serverUnreachable()) {
				LOGGER.info(
						"Modpack server {} is unreachable; continuing with the local state without a sync ({})", server,
						e.getMessage());
			} else {
				LOGGER.warn(
						"Could not check the modpack of {}; continuing with the local state without a sync", server,
						e.failure());
			}
			reconcileStoredTarget(route);
			return;
		}

		try (fetched) {
			SelectedModpackTarget selectedTarget;
			try {
				selectedTarget = resolve(fetched, null);
			} catch (RuntimeException | IOException e) {
				LOGGER.error("Failed to resolve the downloaded modpack catalogue and group selection", e);
				loadLocalModpack();
				return;
			}
			if (SelfUpdater.update(selectedTarget.flatTarget())) return;
			try (LaunchApply launch = new LaunchApply(
					storage, modpackLoader, selectedTarget,
					PackSession.Source.live(fetched.connection(), fetched.takeTransport()), preloadProgress)) {
				launch.run(trustedBootstrapApply, false, () -> verdict(selectedTarget).needsWork());
			}
		}
	}

	private void retryAfterAccept(Seeded route, String followId) {
		PackSession session = null;
		try (Fetched retried = headFetcher.fetch(route, followId, true)) {
			SelectedModpackTarget target = resolve(retried, null);
			session = new PackSession(
					storage, modpackLoader, target,
					PackSession.Source.live(retried.connection(), retried.takeTransport()));
			PackSession.UpdateOutcome outcome = session.processModpackUpdate(true);
			if (outcome != PackSession.UpdateOutcome.REVIEW_OPENED) session.close();
		} catch (Exception ex) {
			if (session != null) session.close();
			ScreenManager.failure(
					FailureRequest.of(
							ex, "automodpack.error.update", FailureCategory.UPDATE, FailureDestination.CURRENT_SCREEN,
							null));
		}
	}

	private void bootLocalOrSelfUpdate() throws Exception {
		boolean projectionActive = hasActiveProjection();
		if (projectionActive) loadLocalModpack();
		if (storage.activeModpackId().isBlank() || !projectionActive) SelfUpdater.update();
	}

	private void loadLocalModpack() throws Exception {
		if (!hasActiveProjection()) return;
		try {
			new ProjectionLoader(storage, modpackLoader).loadModpack();
		} catch (MissingGenerationContentException e) {
			BootRecovery.forgetUnresolvableModpack(storage, e);
		} finally {
			ModpackApply.saveCaches(storage);
		}
	}

	private void reconcileStoredTarget(Seeded route) throws Exception {
		if (!hasActiveProjection()) return;
		Fetched fetched;
		try {
			fetched = fetchActive();
		} catch (MissingGenerationContentException e) {
			BootRecovery.forgetUnresolvableModpack(storage, e);
			return;
		}
		try (fetched) {
			SelectedModpackTarget target = resolve(fetched, null);
			if (target == null) {
				loadLocalModpack();
				return;
			}
			try (LaunchApply launch = new LaunchApply(
					storage, modpackLoader, target, PackSession.Source.live(route.connection(), null),
					preloadProgress)) {
				launch.run(false, true, () -> verdict(target).needsWork());
			}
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

	/**
	 * Observes the instance against {@code target} and puts drifted pack files back first, so this commits; files another
	 * process holds are left to the detached helper.
	 */
	public Verdict verdict(SelectedModpackTarget target) throws Exception {
		String modpackId = target.manifest().modpackId();
		boolean firstInstall = !new ClientGenerationStore(storage).hasLocalState(modpackId);
		boolean activeProjectionMissing = storage.activePointer() == null
				|| !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS);
		if (firstInstall || activeProjectionMissing) {
			return new Verdict(true, firstInstall, activeProjectionMissing, false);
		}
		ClientGenerationDiff.Result observed = observe(target);
		UpdateCommit.Outcome putBack = ClientGenerationReconcile.putBackDrift(storage, observed);
		if (putBack != null) {
			if (putBack instanceof UpdateCommit.Deferred) UpdateRecovery.handoffToHelper();
			observed = observe(target);
		}
		boolean identityChanged = observed.installed() == null
				|| !PackTarget.fromFlat(observed.installed()).equals(PackTarget.fromFlat(target.flatTarget()));
		// The selected files this client publishes, not the content token: a republish can change the token or the
		// policy while this client's files stay the same.
		boolean filesChanged = observed.installed() == null
				|| !observed.installed().modpackId.equals(target.flatTarget().modpackId)
				|| !observed.targetItems().equals(observed.installedItems());
		boolean needsWork = observed.projectionChanged() || identityChanged;
		boolean silent = ApplyPolicy.silentCorrection(needsWork, filesChanged, observed.owed().transactionId() != null);
		return new Verdict(needsWork, false, false, silent);
	}

	private ClientGenerationDiff.Result observe(SelectedModpackTarget target) throws IOException {
		return ClientGenerationDiff.verdict(storage, target);
	}
}
