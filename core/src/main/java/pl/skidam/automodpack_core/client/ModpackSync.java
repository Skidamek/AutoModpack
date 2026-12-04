package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.GenerationJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientProjectionView;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The one client sync ladder: seed a route, fetch its head, resolve the selected target, and answer whether the
 * installed state needs work. Screens, prompts, self-update, and projection loads stay with the flow that owns them.
 */
public final class ModpackSync {
	/** Where the target document comes from; the route carries its own transport policy and identity pin. */
	public interface Route {
		/** A stored per-pack connection: launch and manager pin the served id and may ask for certificate trust on the manager route. */
		record Stored(StoredModpackConnection.Seeded seeded, String modpackId, boolean mayAskUser) implements Route {}

		/** The live login route: the server may advertise any pack id, which is how a new pack installs. */
		record Live(ConnectionJsons.ConnectionInfo connection, Secrets.Secret secret, String validatorId) implements Route {}

		/** The active pointer only: offline launch resolves what is already installed, never the saved desire. */
		record Active() implements Route {}
	}

	/** The cheap answer before any plan: whether the installed state needs work, and the dispatch facts a flow needs. */
	public record Verdict(boolean needsWork, boolean firstInstall, boolean activeProjectionMissing) {}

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
		StoredModpackConnection.Seeded seeded = StoredModpackConnection.seed(storage, modpackId);
		if (seeded == null || !seeded.connection().isComplete()) return Optional.empty();
		return Optional.of(new Route.Stored(seeded, modpackId, mayAskUser));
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
		try (StoredModpackConnection opened = StoredModpackConnection.open(storage, route.seeded(), route.modpackId(), route.mayAskUser())) {
			return Fetched.wire(opened.advertisedFields(), route.seeded().connection(), route.seeded().secret(), route.modpackId(), opened.takeTransport());
		} catch (StoredModpackConnection.ServerUnreachableException e) {
			throw new FetchFailure(ManifestFetcher.ManifestFetchState.CONNECTION_FAILED, e);
		} catch (IOException e) {
			throw new FetchFailure(ManifestFetcher.ManifestFetchState.OPERATION_FAILED, e);
		}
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
		return desired == null ? SelectedModpackTarget.prepareDefault(document, platform) : SelectedModpackTarget.prepare(document, applied, desired, platform);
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

	/** The one cheap verdict: no plan is built here; the plan-dependent gates stay in {@link ModpackApply}. */
	public Verdict verdict(SelectedModpackTarget target, ConnectionJsons.ConnectionInfo connection) throws Exception {
		String modpackId = target.manifest().modpackId();
		boolean firstInstall = !new ClientGenerationStore(storage).hasLocalState(modpackId);
		boolean activeProjectionMissing = storage.readActiveState() == null || !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS);
		if (firstInstall || activeProjectionMissing) return new Verdict(true, firstInstall, activeProjectionMissing);
		try (var cache = FileCache.open(storage.fileCacheFile())) {
			ClientProjectionView projectionView = ClientProjectionView.observe(storage);
			if (ModpackUtils.isUpdate(target.flatTarget(), storage, projectionView, cache).requiresUpdate()) return new Verdict(true, false, false);
			new ClientUpdatePlanBuilder(storage, modpackLoader, Environment.current().loader()).reconcileEditableState(cache, projectionView, target.flatTarget());
			ModpackJsons.ModpackContentFields installed = projectionView.target();
			if (installed == null) return new Verdict(true, false, false);
			if (!PackTarget.fromFlat(installed).equals(PackTarget.fromFlat(target.flatTarget()))) return new Verdict(true, false, false);
			ClientConfigJsons.ClientConfigFieldsV3 expectedClientConfig = TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
					.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
			ClientConfigJsons.ClientConfigFieldsV3 logicalConfig = projectionView.logicalConfig(storage.clientConfig().current(), expectedClientConfig);
			ClientConfigJsons.ClientConfigFieldsV3 plannedConfig = connection != null && connection.isComplete()
					? ModpackUtils.planModpackSelection(modpackId, connection, logicalConfig)
					: ModpackUtils.planCachedModpackSelection(modpackId, logicalConfig);
			return new Verdict(!Objects.equals(plannedConfig, logicalConfig), false, false);
		}
	}
}
