package pl.skidam.automodpack.networking.packet;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.networking.ModPackets;
import pl.skidam.automodpack.networking.client.ClientLoginDisconnect;
import pl.skidam.automodpack.networking.content.LoginUpdateResponse;
import pl.skidam.automodpack_core.auth.ConnectionStore;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.client.ManifestFetcher;
import pl.skidam.automodpack_core.client.ModpackSync;
import pl.skidam.automodpack_core.client.ModpackUpdater;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.modpack.group.SelectionResolutionException;
import pl.skidam.automodpack_core.protocol.CertificatePinMismatchException;
import pl.skidam.automodpack_core.protocol.CertificateTrustCancelledException;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.AddressHelpers;
import pl.skidam.automodpack_core.utils.Throwables;

/** The join-only prompts and wire response mapping over {@link ModpackSync}: offer, origin change, detach, repair, and self-check silence. */
public final class JoinAdapter {
	private static final Logger LOGGER = LogManager.getLogger(JoinAdapter.class);

	private JoinAdapter() {}

	/**
	 * The entry to the login work: an optional modpack first asks a client with nothing synced from this server whether it wants the pack at all. The self-check path runs the same ladder: quiet while it is only
	 * checking, loud the moment it finds work for the player: a plain update syncs after the kick, an update needing a re-pick asks over a kicked-out join.
	 */
	static CompletableFuture<LoginUpdateResponse> reconcile(ClientHandshakePacketListenerImpl handler, ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret, ClientStorage storage, boolean requireModpack, boolean selfCheck) {
		if (!selfCheck && !requireModpack && !syncedFromOrigin(storage, connectionInfo.origin)) return offerModpack(handler, connectionInfo, secret, storage);
		return fetchAndReconcile(handler, connectionInfo, secret, storage, selfCheck);
	}

	/** Join-time fallback for AutoModpack server queries a proxy swallowed: the client self-checks against its stored connection to this origin. */
	public static void selfCheck(ClientHandshakePacketListenerImpl handler) {
		ModPackets.ConnectionAttempt attempt = ModPackets.getConnectionAttempt();
		if (attempt == null) return;
		ModpackUpdater.executor().execute(() -> runSelfCheck(handler, attempt));
	}

	private static void runSelfCheck(ClientHandshakePacketListenerImpl handler, ModPackets.ConnectionAttempt attempt) {
		try {
			ClientStorage storage = ClientStorage.open(GameDirectory.current());
			ConnectionStore.OriginConnection originConnection = ConnectionStore.connectionForOrigin(storage, attempt.origin());
			if (originConnection == null) return;
			String modpackId = originConnection.modpackId();
			if (new ClientGenerationStore(storage).isDetached(modpackId)) {
				LOGGER.info("Modpack {} is detached; the self-check leaves it alone", modpackId);
				return;
			}
			ConnectionJsons.ConnectionInfo stored = originConnection.connection();
			ConnectionJsons.ConnectionInfo connectionInfo = new ConnectionJsons.ConnectionInfo(attempt.origin(), stored.endpoint, stored.connectionMode, attempt.expectedFingerprint());
			Secrets.Secret secret = ConnectionStore.getClientSecret(storage, modpackId, attempt.origin());
			LOGGER.info("AutoModpack server queries did not arrive this join; self-checking modpack {} against the stored connection", modpackId);
			reconcile(handler, connectionInfo, secret, storage, false, true).whenComplete((response, error) -> {
				if (error != null) LOGGER.warn("AutoModpack self-check for modpack {} failed", modpackId, error);
				else LOGGER.info("AutoModpack self-check for modpack {} finished: {}", modpackId, response);
			});
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("AutoModpack self-check skipped; cannot read the stored connection state", e);
		}
	}

	/** Whether any installed pack's connection record names this joining origin; unreadable storage reads as never synced here, so the offer still shows. */
	private static boolean syncedFromOrigin(ClientStorage storage, InetSocketAddress origin) {
		try {
			return ConnectionStore.connectionForOrigin(storage, origin) != null;
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Cannot read the installed packs to compare connection origins; offering the modpack", e);
			return false;
		}
	}

	/**
	 * The join offer for an optional modpack: the player picks before any transport opens, so nothing is fetched or
	 * persisted yet. Sync chains into the standard flow unchanged; joining without it resumes the login in-session and
	 * persists no connection record, trust entry or secret; backing out drops the join at the multiplayer hub.
	 */
	private static CompletableFuture<LoginUpdateResponse> offerModpack(ClientHandshakePacketListenerImpl handler, ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret, ClientStorage storage) {
		if (!ScreenManager.hasScreen()) {
			LOGGER.info("No screen available, treating the offered modpack as required");
			return fetchAndReconcile(handler, connectionInfo, secret, storage, false);
		}
		LOGGER.info("The server offers its modpack; asking the player before any sync");
		CompletableFuture<LoginUpdateResponse> answered = new CompletableFuture<>();
		Runnable syncModpack = () -> ModpackUpdater.executor().execute(() -> fetchAndReconcile(handler, connectionInfo, secret, storage, false)
				.whenComplete((response, error) -> {
					if (error == null) answered.complete(response);
					else answered.completeExceptionally(error);
				}));
		Runnable joinWithout = () -> ModpackUpdater.executor().execute(() -> {
			LOGGER.info("Joining without the offered modpack; nothing is synced");
			answered.complete(LoginUpdateResponse.CONTINUE);
		});
		Runnable cancel = () -> ModpackUpdater.executor().execute(() -> {
			// The answer must flush before the channel closes, or the server never records the cancellation.
			answered.complete(LoginUpdateResponse.JOIN_CANCELLED);
			disconnectImmediately(handler);
			ScreenImpl.multiplayer();
		});
		ScreenManager.modpackOffer(syncModpack, joinWithout, cancel);
		return answered;
	}

	private static CompletableFuture<LoginUpdateResponse> fetchAndReconcile(ClientHandshakePacketListenerImpl handler, ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret, ClientStorage storage, boolean selfCheck) {
		ModpackSync sync = new ModpackSync(storage, LoaderServices.modpackLoader());
		return sync.fetchLive(connectionInfo, secret, storage.activeModpackId()).thenComposeAsync(fetched -> {
			SelectionIntent savedSelection = null;
			SelectedModpackTarget selectedTarget;
			try {
				savedSelection = storage.selections().get(fetched.document().manifest().modpackId()).orElse(null);
				selectedTarget = sync.resolve(fetched, null);
			} catch (RuntimeException | IOException e) {
				if (e instanceof SelectionResolutionException && savedSelection != null && sync.resolvesDefault(fetched, ClientPlatform.effective(savedSelection))) {
					// Loud for the self-check too: the re-pick is a step of the update, and a swallowed-query proxy offers no later join to ask at.
					disconnectImmediately(handler);
					openInteractiveRepair(storage, sync, fetched, savedSelection,
							repaired -> continueReconcile(handler, sync, fetched, repaired, true, false, selfCheck, storage));
					return CompletableFuture.completedFuture(LoginUpdateResponse.UPDATE_REQUIRED);
				}
				fetched.close();
				if (selfCheck) return CompletableFuture.completedFuture(selfCheckStop("the fetched head does not resolve against local state", e));
				presentFailure(e, "automodpack.error.corruptState", FailureCategory.CORRUPT_STATE);
				disconnectImmediately(handler);
				return CompletableFuture.completedFuture(LoginUpdateResponse.UPDATE_REQUIRED);
			}

			return suppliesNothing(selectedTarget)
					? resolveWhatToInstall(handler, sync, fetched, savedSelection, selfCheck, storage)
					: continueReconcile(handler, sync, fetched, selectedTarget, false, false, selfCheck, storage);
		}, ModpackUpdater.executor()).exceptionally(e -> {
			Throwable failure = Throwables.unwrap(e);
			if (selfCheck) return selfCheckStop("the reconcile ladder failed", failure);
			disconnectImmediately(handler);
			return presentReconcileFailure(failure, failure instanceof ModpackSync.FetchFailure fetch ? fetch.state() : null, connectionInfo);
		});
	}

	/**
	 * The selection this client resolved to installs nothing. A pack whose own default selection is empty is the
	 * operator's configuration, so it is named as theirs and they are not let to paper over it by hand. A selection
	 * the player brought is theirs, and the group screen is the fix, so they get it with the multiplayer hub as the way
	 * out. Picking still nothing means the pack holds nothing this client can use, which is the operator's again.
	 */
	private static CompletableFuture<LoginUpdateResponse> resolveWhatToInstall(ClientHandshakePacketListenerImpl handler, ModpackSync sync, ModpackSync.Fetched fetched,
			SelectionIntent savedSelection, boolean selfCheck, ClientStorage storage) {
		if (savedSelection == null) {
			fetched.close();
			if (selfCheck) return CompletableFuture.completedFuture(selfCheckStop("the modpack selects nothing for this client", null));
			presentFailure(new IllegalStateException("The server's modpack selects no files for this client"), "automodpack.error.emptyModpack", FailureCategory.HOST);
			disconnectImmediately(handler);
			return CompletableFuture.completedFuture(LoginUpdateResponse.HOST_ERROR);
		}

		// Loud for the self-check too: the re-pick is a step of the update, and a swallowed-query proxy offers no later join to ask at.
		disconnectImmediately(handler);
		openInteractiveRepair(storage, sync, fetched, savedSelection, repaired -> {
			if (suppliesNothing(repaired)) {
				fetched.close();
				presentFailure(new IllegalStateException("The server's modpack selects no files for this client"), "automodpack.error.emptyModpack", FailureCategory.HOST);
				return;
			}
			continueReconcile(handler, sync, fetched, repaired, true, false, selfCheck, storage);
		});
		return CompletableFuture.completedFuture(LoginUpdateResponse.UPDATE_REQUIRED);
	}

	/**
	 * The shared repair-selection scaffolding: one abandonment flag, the waiting-cancel wiring, the executor hop, and the corrupt-state failure tail; the transport closes exactly once, or the continuation hands it to
	 * the updater. The picked repair is also the desire now, so it survives a failed apply instead of dying with the screen.
	 */
	private static void openInteractiveRepair(ClientStorage storage, ModpackSync sync, ModpackSync.Fetched fetched, SelectionIntent savedSelection,
			Consumer<SelectedModpackTarget> continuation) {
		AtomicBoolean abandoned = new AtomicBoolean();
		ScreenImpl.repairSelection(fetched.fields(), savedSelection, intent -> {
			ScreenManager.waiting(() -> {
				abandoned.set(true);
				fetched.close();
			});
			ModpackUpdater.executor().execute(() -> {
				if (abandoned.get()) return;
				try {
					String modpackId = ModpackId.requireValid(fetched.document().manifest().modpackId());
					storage.selections().put(modpackId, intent);
					continuation.accept(sync.resolve(fetched, intent));
				} catch (RuntimeException | IOException repairError) {
					if (abandoned.get()) return;
					fetched.close();
					presentFailure(repairError, "automodpack.error.corruptState", FailureCategory.CORRUPT_STATE);
				}
			});
		}, fetched::close);
	}

	private static boolean suppliesNothing(SelectedModpackTarget target) {
		return target.flatTarget().list == null || target.flatTarget().list.isEmpty();
	}

	/**
	 * The failure tail shared by every path into the manifest fetch: shows the one screen that tells the player the truth
	 * and returns the response that tells the server the same story. A refused certificate or a dismissed verification is
	 * named on the wire so the server stops blaming its own config; everything else stays a host error.
	 */
	private static LoginUpdateResponse presentReconcileFailure(Throwable failure, ManifestFetcher.ManifestFetchState state, ConnectionJsons.ConnectionInfo connectionInfo) {
		if (Throwables.findCause(failure, CertificateTrustCancelledException.class) != null) return LoginUpdateResponse.CLIENT_DECLINED;
		CertificatePinMismatchException mismatch = Throwables.findCause(failure, CertificatePinMismatchException.class);
		if (mismatch != null) {
			FailureRequest request = FailureRequest.of(failure, "automodpack.pin.mismatch", FailureCategory.SECURITY, FailureDestination.MULTIPLAYER, null)
					.withDiagnosticDetails("Origin: " + mismatch.getOrigin(), "Expected fingerprint: " + mismatch.getExpectedFingerprint(),
							"Presented fingerprint: " + mismatch.getPresentedFingerprint());
			ScreenManager.failure(request);
			return LoginUpdateResponse.CLIENT_REJECTED;
		}
		if (state == ManifestFetcher.ManifestFetchState.OPERATION_FAILED) {
			presentFailure(failure, "automodpack.error.hostContent", FailureCategory.HOST);
		} else {
			presentConnectionFailure(failure, connectionInfo);
		}
		return LoginUpdateResponse.HOST_ERROR;
	}

	private static void presentFailure(Throwable failure, String messageKey, FailureCategory category) {
		ScreenManager.failure(FailureRequest.of(failure, messageKey, category, FailureDestination.MULTIPLAYER, null));
	}

	private static void presentConnectionFailure(Throwable failure, ConnectionJsons.ConnectionInfo connectionInfo) {
		FailureRequest request = FailureRequest.of(failure, "automodpack.error.connection", FailureCategory.CONNECTION, FailureDestination.MULTIPLAYER, null);
		if (connectionInfo != null && connectionInfo.origin != null && connectionInfo.endpoint != null) {
			request = request.withDiagnosticDetails("Origin: " + AddressHelpers.formatAddress(connectionInfo.origin),
					"Endpoint: " + AddressHelpers.formatAddress(connectionInfo.endpoint), "Mode: " + connectionInfo.connectionMode);
			if (AddressHelpers.isLoopbackLiteral(connectionInfo.endpoint.getHostString()) && connectionInfo.endpoint.getPort() != connectionInfo.origin.getPort()) {
				request = request.withDiagnosticDetails(
						"The modpack endpoint is local and on a different port than the join address. A single-port tunnel carries only the join port; use HOLEPUNCH or share the modpack port too.");
			}
		}
		ScreenManager.failure(request);
	}

	private static CompletableFuture<LoginUpdateResponse> continueReconcile(ClientHandshakePacketListenerImpl handler, ModpackSync sync, ModpackSync.Fetched fetched,
			SelectedModpackTarget selectedTarget, boolean alreadyDisconnected, boolean originApproved, boolean selfCheck, ClientStorage storage) {
		ModpackJsons.ModpackContentFields serverModpackContent = selectedTarget.flatTarget();
		ConnectionJsons.ConnectionInfo stored = storedConnection(storage, serverModpackContent.modpackId);
		if (!originApproved && stored != null && stored.origin != null && !stored.isApprovedOrigin(fetched.connection().origin)) {
			return CompletableFuture.completedFuture(offerOriginChange(handler, sync, fetched, selectedTarget, alreadyDisconnected, stored, storage));
		}
		try {
			ConnectionStore.saveConnection(storage, serverModpackContent.modpackId, fetched.connection());
			ConnectionStore.saveClientSecret(storage, serverModpackContent.modpackId, fetched.connection().origin, fetched.secret());
		} catch (Exception e) {
			fetched.close();
			if (selfCheck) return CompletableFuture.completedFuture(selfCheckStop("the connection state cannot be saved", e));
			presentFailure(e, "automodpack.error.storage", FailureCategory.STORAGE);
			if (!alreadyDisconnected) disconnectImmediately(handler);
			return CompletableFuture.completedFuture(LoginUpdateResponse.UPDATE_REQUIRED);
		}

		try {
			ClientGenerationStore generations = new ClientGenerationStore(storage);
			if (generations.isDetached(serverModpackContent.modpackId)) {
				boolean headMatchesActive = generations.headMatchesActive(serverModpackContent.modpackId, serverModpackContent.contentToken);
				LOGGER.info("Modpack {} runs detached from the server head; asking the player before any sync", serverModpackContent.modpackId);
				return detachedJoin(handler, fetched, selectedTarget, alreadyDisconnected, headMatchesActive, storage);
			}
			ModpackSync.Verdict verdict = sync.verdict(selectedTarget, fetched.connection());
			return CompletableFuture.completedFuture(syncDuringLogin(handler, fetched, selectedTarget, alreadyDisconnected, verdict, storage));
		} catch (Exception e) {
			fetched.close();
			if (selfCheck) return CompletableFuture.completedFuture(selfCheckStop("the modpack cannot be checked before login", e));
			presentFailure(e, "automodpack.error.update", FailureCategory.UPDATE);
			if (!alreadyDisconnected) disconnectImmediately(handler);
			return CompletableFuture.completedFuture(LoginUpdateResponse.UPDATE_REQUIRED);
		}
	}

	/**
	 * The non-detached join: the advertised head is checked against the local generation, an already-current pack lets
	 * the login proceed, and everything else runs the reviewed update through the engine after the connecting screen is
	 * released.
	 */
	private static LoginUpdateResponse syncDuringLogin(ClientHandshakePacketListenerImpl handler, ModpackSync.Fetched fetched, SelectedModpackTarget selectedTarget,
			boolean alreadyDisconnected, ModpackSync.Verdict verdict, ClientStorage storage) throws Exception {
		if (!verdict.needsWork()) {
			fetched.close();
			if (alreadyDisconnected) ScreenImpl.multiplayer();
			return alreadyDisconnected ? LoginUpdateResponse.UPDATE_REQUIRED : LoginUpdateResponse.CONTINUE;
		}
		ModpackUpdater updater = new ModpackUpdater(storage, LoaderServices.modpackLoader(), selectedTarget,
				ModpackUpdater.Source.live(fetched.connection(), fetched.takeTransport()));
		if (verdict.silentCorrection()) {
			LOGGER.info("Projection files changed outside AutoModpack; writing them back without an update screen");
			boolean applied = updater.processSilentUpdate();
			if (applied) {
				if (alreadyDisconnected) ScreenImpl.multiplayer();
				return alreadyDisconnected ? LoginUpdateResponse.UPDATE_REQUIRED : LoginUpdateResponse.CONTINUE;
			}
			if (!alreadyDisconnected) disconnectImmediately(handler);
			return LoginUpdateResponse.UPDATE_REQUIRED;
		}
		if (!alreadyDisconnected) {
			LOGGER.info("Modpack update required; leaving the connecting screen");
			leaveConnecting(handler, updater);
		}
		updater.processModpackUpdate(true);
		return LoginUpdateResponse.UPDATE_REQUIRED;
	}

	/**
	 * The detached join prompt: warn but allow, shown during the login phase before any disconnect. Nothing syncs here.
	 * Continue completes the login query so the vanilla join proceeds in-session with the local pack untouched; sync now
	 * disconnects and runs the reviewed update whose commit attaches the pack. The prompt shows on every detached join;
	 * {@code headMatchesActive} only picks the body, because equal tokens say nothing about locally changed files.
	 */
	private static CompletableFuture<LoginUpdateResponse> detachedJoin(ClientHandshakePacketListenerImpl handler, ModpackSync.Fetched fetched, SelectedModpackTarget selectedTarget,
			boolean alreadyDisconnected, boolean headMatchesActive, ClientStorage storage) {
		CompletableFuture<LoginUpdateResponse> answered = new CompletableFuture<>();
		String name = displayName(selectedTarget);
		Runnable continueJoin = () -> ModpackUpdater.executor().execute(() -> {
			fetched.close();
			answered.complete(alreadyDisconnected ? LoginUpdateResponse.UPDATE_REQUIRED : LoginUpdateResponse.CONTINUE);
		});
		Runnable syncNow = () -> ModpackUpdater.executor().execute(() -> {
			LOGGER.info("Attaching the detached modpack {} to the server head", selectedTarget.manifest().modpackId());
			try {
				ModpackUpdater updater = new ModpackUpdater(storage, LoaderServices.modpackLoader(), selectedTarget,
						ModpackUpdater.Source.live(fetched.connection(), fetched.takeTransport()));
				if (!alreadyDisconnected) leaveConnecting(handler, updater);
				updater.attachAndSync();
				answered.complete(LoginUpdateResponse.UPDATE_REQUIRED);
			} catch (Exception e) {
				fetched.close();
				presentFailure(e, "automodpack.error.update", FailureCategory.UPDATE);
				answered.complete(LoginUpdateResponse.UPDATE_REQUIRED);
			}
		});
		ScreenManager.detachedJoin(name, headMatchesActive, continueJoin, syncNow);
		return answered;
	}

	private static String displayName(SelectedModpackTarget target) {
		String name = target.manifest().modpackName();
		return name.isBlank() ? target.flatTarget().modpackId : name;
	}

	private static void leaveConnecting(ClientHandshakePacketListenerImpl handler, ModpackUpdater updater) {
		ScreenManager.waiting(updater::cancelFromPlayer);
		disconnectImmediately(handler);
	}

	/** Nobody asked for this check and the server demanded nothing, so a stopped check is one logged line: no screen, no disconnect, and the join keeps its course. */
	private static LoginUpdateResponse selfCheckStop(String what, Throwable failure) {
		if (failure == null) LOGGER.warn("AutoModpack self-check stopped: {}", what);
		else LOGGER.warn("AutoModpack self-check stopped: {}", what, failure);
		return LoginUpdateResponse.CONTINUE;
	}

	private static void disconnectImmediately(ClientHandshakePacketListenerImpl handler) {
		if (handler != null) ClientLoginDisconnect.disconnect(handler);
	}

	private static ConnectionJsons.ConnectionInfo storedConnection(ClientStorage storage, String modpackId) {
		try {
			return ConnectionStore.getConnection(storage, modpackId);
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Cannot read the stored connection for modpack {}", modpackId, e);
			return null;
		}
	}

	/**
	 * A new address serving an installed pack can be a sibling server, a migration or an impostor; the player decides
	 * once and the approval set makes it stick. Only the login query reaches this prompt: the self-check joins the very
	 * origin the stored record names, and a record keeps its own origin approved, so its approval always holds.
	 */
	private static LoginUpdateResponse offerOriginChange(ClientHandshakePacketListenerImpl handler, ModpackSync sync, ModpackSync.Fetched fetched, SelectedModpackTarget selectedTarget,
			boolean alreadyDisconnected, ConnectionJsons.ConnectionInfo stored, ClientStorage storage) {
		if (!alreadyDisconnected) disconnectImmediately(handler);
		if (!ScreenManager.hasScreen()) {
			LOGGER.warn("No screen available, refusing the changed origin for modpack {}", selectedTarget.flatTarget().modpackId);
			fetched.close();
			return LoginUpdateResponse.UPDATE_REQUIRED;
		}
		String modpackName = displayName(selectedTarget);
		List<String> approved = new ArrayList<>(stored.approvedOrigins());
		if (approved.isEmpty() && stored.origin != null) approved.add(AddressHelpers.formatAddress(stored.origin));
		ScreenManager.originChange(modpackName, String.join(", ", approved), AddressHelpers.formatAddress(fetched.connection().origin),
				() -> ModpackUpdater.executor().execute(() -> continueReconcile(handler, sync, fetched, selectedTarget, true, true, false, storage)),
				() -> {
					fetched.close();
					ScreenImpl.multiplayer();
				});
		return LoginUpdateResponse.UPDATE_REQUIRED;
	}
}
