package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.generation.HeadRequirementsException;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.protocol.HeadMovedBackwardsException;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * Play-state sync of a newly published generation: a matching {@code contentToken} ends it with no request, an update
 * the player cannot notice applies in place through {@link PackSession#applyInPlay}, and any other update is reported
 * as {@link Result#UPDATE_AVAILABLE} for the update stage, without interrupting play.
 */
public final class LiveSyncSession {
	private static final Logger LOGGER = LogManager.getLogger(LiveSyncSession.class);

	public enum Result {
		UP_TO_DATE, DETACHED, APPLIED, UPDATE_AVAILABLE, REQUIRES_NEWER_MOD, BACKWARDS, SKIPPED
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
	interface LiveApplier {
		PackSession.InPlay tryApply(
				SelectedModpackTarget target,
				ConnectionJsons.ConnectionInfo connection,
				PackTransport transport);
	}

	private final ClientStorage storage;
	private final ModpackLoaderService loader;
	private final JoinSession.Fetcher fetcher;
	private final LiveApplier applier;

	public LiveSyncSession(ClientStorage storage, ModpackLoaderService loader) {
		this(storage, loader, new ModpackSync(storage, loader)::fetchLive,
				(target, connection, transport) -> new PackSession(
						storage, loader, target, PackSession.Source.live(connection, transport)).applyInPlay());
	}

	LiveSyncSession(ClientStorage storage, ModpackLoaderService loader, JoinSession.Fetcher fetcher,
			LiveApplier applier) {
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
				HeadRequirementsException requires = Throwables.findCause(error, HeadRequirementsException.class);
				if (requires != null) {
					LOGGER.warn("Live sync skipped: {}", requires.getMessage());
					return Outcome.of(Result.REQUIRES_NEWER_MOD, requires.modpackName(), advertisedToken);
				}
				HeadMovedBackwardsException backwards = Throwables.findCause(error, HeadMovedBackwardsException.class);
				if (backwards != null) {
					LOGGER.warn("Live sync skipped: {}", backwards.getMessage());
					return Outcome.of(Result.BACKWARDS, backwards.modpackName(), advertisedToken);
				}
				LOGGER.warn("Live sync check failed while fetching head", error);
				return Outcome.of(Result.SKIPPED, null, advertisedToken);
			}
			try {
				SelectedModpackTarget target = sync.resolve(fetched, null);
				ModpackContentFields flat = target.flatTarget();
				String modpackId = flat.modpackId;
				String displayName = ModpackSync.displayName(target);
				String token = target.document().contentToken();

				if (storage.isDetached(modpackId)) {
					fetched.close();
					return Outcome.of(Result.DETACHED, displayName, token);
				}
				ConnectionJsons.ConnectionInfo stored = ConnectionStore.connectionOrNull(storage, modpackId);
				if (OriginApproval.needed(stored, fetched.connection().origin)) {
					fetched.close();
					return Outcome.of(Result.UPDATE_AVAILABLE, displayName, token);
				}
				try {
					ConnectionStore.saveRoute(storage, modpackId, fetched.connection(), fetched.secret());
				} catch (Exception e) {
					LOGGER.warn("Live sync could not refresh stored connection state for {}", modpackId, e);
				}

				ModpackSync.Verdict verdict = sync.verdict(target);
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
}
