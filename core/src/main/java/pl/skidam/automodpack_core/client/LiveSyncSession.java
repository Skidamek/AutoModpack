package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;

/**
 * Play-state sync of a newly published generation: a matching {@code contentToken} ends it with no request, an update
 * the player cannot notice applies in place through {@link PackSession#applyInPlay}, and any other update is reported
 * as {@link Result#UPDATE_AVAILABLE} for the update stage, without interrupting play.
 */
public final class LiveSyncSession {
	private static final Logger LOGGER = LogManager.getLogger(LiveSyncSession.class);

	public enum Result {
		UP_TO_DATE, DETACHED, APPLIED, UPDATE_AVAILABLE, SKIPPED
	}

	/** {@code changes} describe the update for the chat line; {@code restartNeeded} when an applied part waits for a restart. */
	public record Outcome(
			Result result,
			String modpackName,
			String contentToken,
			ChangeSet changes,
			boolean restartNeeded) {
		public Outcome {
			changes = changes == null ? ChangeSet.empty() : changes;
		}

		static Outcome of(Result result, String modpackName, String contentToken) {
			return new Outcome(result, modpackName, contentToken, ChangeSet.empty(), false);
		}
	}

	@FunctionalInterface
	interface Fetcher {
		CompletableFuture<ModpackSync.Fetched> fetch(
				ConnectionJsons.ConnectionInfo connectionInfo,
				Secrets.Secret secret,
				String validatorId);
	}

	@FunctionalInterface
	interface LiveApplier {
		PackSession.InPlay tryApply(
				SelectedModpackTarget target,
				ConnectionJsons.ConnectionInfo connection,
				PackTransport transport);
	}

	private final ClientStorage storage;
	private final ModpackLoaderService loader;
	private final Fetcher fetcher;
	private final LiveApplier applier;

	public LiveSyncSession(ClientStorage storage, ModpackLoaderService loader) {
		this(storage, loader,
				(connectionInfo, secret, validatorId) -> new ModpackSync(storage, loader)
						.fetchLive(connectionInfo, secret, validatorId),
				(target, connection, transport) -> new ModpackUpdater(
						storage, loader, target, PackSession.Source.live(connection, transport)).applyInPlay());
	}

	LiveSyncSession(ClientStorage storage, ModpackLoaderService loader, Fetcher fetcher, LiveApplier applier) {
		this.storage = storage;
		this.loader = loader;
		this.fetcher = fetcher;
		this.applier = applier;
	}

	public CompletableFuture<Outcome> checkAndMaybeApply(
			ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret,
			String advertisedToken) {
		String activeId = storage.activeModpackId();
		if (activeId != null) {
			try {
				if (storage.isDetached(activeId)) {
					LOGGER.debug("Live sync skipped; active modpack {} is detached", activeId);
					return CompletableFuture.completedFuture(Outcome.of(Result.DETACHED, activeId, advertisedToken));
				}
				if (advertisedToken != null && !advertisedToken.isBlank()) {
					ClientGenerationStore generations = new ClientGenerationStore(storage);
					if (generations.headMatchesActive(activeId, advertisedToken)) {
						LOGGER.debug(
								"Live sync short-circuited; active modpack {} already matches {}", activeId,
								advertisedToken);
						return CompletableFuture
								.completedFuture(Outcome.of(Result.UP_TO_DATE, activeId, advertisedToken));
					}
				}
			} catch (IOException | RuntimeException e) {
				LOGGER.debug("Could not compare advertised token against active generation", e);
			}
		}

		ModpackSync sync = new ModpackSync(storage, loader);
		return fetcher.fetch(connectionInfo, secret, activeId).handleAsync((fetched, error) -> {
			if (error != null || fetched == null) {
				LOGGER.warn("Live sync check failed while fetching head", error);
				return Outcome.of(Result.SKIPPED, null, advertisedToken);
			}
			try {
				SelectedModpackTarget target = sync.resolve(fetched, null);
				ModpackJsons.ModpackContentFields flat = target.flatTarget();
				String modpackId = flat.modpackId;
				String displayName = displayName(target);
				String token = target.document().contentToken();

				if (storage.isDetached(modpackId)) {
					fetched.close();
					return Outcome.of(Result.DETACHED, displayName, token);
				}
				ConnectionJsons.ConnectionInfo stored = storedConnection(modpackId);
				if (OriginApproval.needed(stored, fetched.connection().origin)) {
					fetched.close();
					return Outcome.of(Result.UPDATE_AVAILABLE, displayName, token);
				}
				try {
					ConnectionStore.saveConnection(storage, modpackId, fetched.connection());
					ConnectionStore.saveClientSecret(storage, modpackId, fetched.connection().origin, fetched.secret());
				} catch (Exception e) {
					LOGGER.warn("Live sync could not refresh stored connection state for {}", modpackId, e);
				}

				ModpackSync.Verdict verdict = sync.verdict(target, fetched.connection());
				if (!verdict.needsWork()) {
					fetched.close();
					return Outcome.of(Result.UP_TO_DATE, displayName, token);
				}

				PackTransport transport = fetched.takeTransport();
				PackSession.InPlay inPlay;
				try {
					inPlay = applier.tryApply(target, fetched.connection(), transport);
				} catch (RuntimeException | Error e) {
					if (transport != null) transport.close();
					LOGGER.warn(
							"The update for {} could not apply in play; telling the player it is ready", modpackId, e);
					return Outcome.of(Result.UPDATE_AVAILABLE, displayName, token);
				}
				return new Outcome(
						inPlay.applied() ? Result.APPLIED : Result.UPDATE_AVAILABLE, displayName, token,
						inPlay.changes(), inPlay.restartNeeded());
			} catch (Exception e) {
				fetched.close();
				LOGGER.warn("Live sync could not resolve target; surfacing update notice", e);
				return Outcome.of(Result.UPDATE_AVAILABLE, null, advertisedToken);
			}
		}, PackSession.executor());
	}

	private ConnectionJsons.ConnectionInfo storedConnection(String modpackId) {
		try {
			return ConnectionStore.getConnection(storage, modpackId);
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Cannot read stored connection for {}", modpackId, e);
			return null;
		}
	}

	private static String displayName(SelectedModpackTarget target) {
		String name = target.manifest().modpackName();
		return name == null || name.isBlank() ? target.flatTarget().modpackId : name;
	}
}
