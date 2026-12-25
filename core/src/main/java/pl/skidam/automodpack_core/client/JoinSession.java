package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionResolutionException;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.protocol.CertificatePinMismatchException;
import pl.skidam.automodpack_core.protocol.CertificateTrustCancelledException;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.protocol.PeerHosts;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * The login-join decision ladder: offer, origin change, detached prompt, repair, empty-pack check, wire outcome,
 * self-check silence, transport ownership and self-update ordering all live here. The player and the Minecraft client
 * enter only through {@link JoinPrompts}; the fetch and updater seams let a test drive every branch without a socket.
 */
public final class JoinSession {
	private static final Logger LOGGER = LogManager.getLogger(JoinSession.class);

	@FunctionalInterface
	interface Fetcher {
		CompletableFuture<ModpackSync.Fetched> fetch(
				ConnectionJsons.ConnectionInfo connectionInfo,
				Secrets.Secret secret,
				String validatorId);
	}

	@FunctionalInterface
	interface UpdaterFactory {
		JoinUpdater create(
				SelectedModpackTarget target,
				ConnectionJsons.ConnectionInfo connection,
				PackTransport transport);
	}

	interface JoinUpdater extends AutoCloseable {
		PackSession.SilentOutcome processSilentUpdate();

		PackSession.UpdateOutcome processModpackUpdate(boolean showWaitingScreen);

		default CompletableFuture<JoinOutcome> processJoinUpdate(Runnable disconnectForRestart) {
			disconnectForRestart.run();
			processModpackUpdate(true);
			return CompletableFuture.completedFuture(JoinOutcome.UPDATE_REQUIRED);
		}

		default void requestAttach() {}

		void attachAndSync();

		void cancelFromPlayer();

		@Override
		void close();
	}

	private record Attempt(ModpackSync sync, JoinPrompts prompts, boolean selfCheck) {}

	private record Resumed(boolean alreadyDisconnected, boolean originApproved) {
		static final Resumed LIVE = new Resumed(false, false);
		static final Resumed AFTER_PROMPT = new Resumed(true, false);
	}

	private final ClientStorage storage;
	private final ModpackLoaderService loader;
	private final JoinPrompts prompts;
	private final Fetcher fetcher;
	private final UpdaterFactory updaters;

	public JoinSession(ClientStorage storage, ModpackLoaderService loader, JoinPrompts prompts) {
		this(storage, loader, prompts,
				(connectionInfo, secret, validatorId) -> new ModpackSync(storage, loader)
						.fetchLive(connectionInfo, secret, validatorId),
				(target, connection, transport) -> new ModpackUpdater(
						storage, loader, target, PackSession.Source.live(connection, transport)));
	}

	JoinSession(ClientStorage storage, ModpackLoaderService loader, JoinPrompts prompts, Fetcher fetcher,
			UpdaterFactory updaters) {
		this.storage = storage;
		this.loader = loader;
		this.prompts = prompts;
		this.fetcher = fetcher;
		this.updaters = updaters;
	}

	/**
	 * The entry to the login work: an optional modpack first asks a client with nothing synced from this server whether
	 * it wants the pack at all. The self-check path runs the same ladder: quiet while it is only checking, loud the
	 * moment it finds work for the player.
	 */
	public CompletableFuture<JoinOutcome> reconcile(
			ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret,
			boolean requireAutoModpack,
			Supplier<Boolean> versionSync) {
		return PackVisits
				.join(() -> reconcile(connectionInfo, secret, requireAutoModpack, false, prompts, versionSync));
	}

	/** Join-time fallback for AutoModpack server queries a proxy swallowed: the client self-checks against its stored connection to this origin. */
	public CompletableFuture<JoinOutcome> selfCheck(
			InetSocketAddress origin,
			String expectedFingerprint,
			String expectedSigningFingerprint) {
		JoinPrompts quiet = prompts.silentUntilWork();
		PackVisits.awaitLeave();
		try {
			ConnectionStore.OriginConnection originConnection = ConnectionStore.connectionForOrigin(storage, origin);
			if (originConnection == null) return CompletableFuture.completedFuture(JoinOutcome.CONTINUE);
			String modpackId = originConnection.modpackId();
			if (storage.isDetached(modpackId)) {
				LOGGER.info("Modpack {} is detached; the self-check leaves it alone", modpackId);
				return CompletableFuture.completedFuture(JoinOutcome.CONTINUE);
			}
			ConnectionJsons.ConnectionInfo stored = originConnection.connection();
			ConnectionJsons.ConnectionInfo connectionInfo = new ConnectionJsons.ConnectionInfo(
					origin, stored.endpoint, stored.connectionMode, expectedFingerprint);
			connectionInfo.expectedSigningFingerprint = expectedSigningFingerprint;
			connectionInfo.marker = stored.marker;
			Secrets.Secret secret = ConnectionStore.getClientSecret(storage, modpackId, origin);
			LOGGER.info(
					"AutoModpack server queries did not arrive this join; self-checking modpack {} against the stored connection",
					modpackId);
			return PackVisits.join(() -> reconcile(connectionInfo, secret, false, true, quiet, null))
					.whenComplete((outcome, error) -> {
						if (error != null) {
							LOGGER.warn("AutoModpack self-check for modpack {} failed", modpackId, error);
						} else {
							LOGGER.info("AutoModpack self-check for modpack {} finished: {}", modpackId, outcome);
						}
					});
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("AutoModpack self-check skipped; cannot read the stored connection state", e);
			return CompletableFuture.completedFuture(JoinOutcome.CONTINUE);
		}
	}

	private CompletableFuture<JoinOutcome> reconcile(
			ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret,
			boolean requireAutoModpack,
			boolean selfCheck,
			JoinPrompts activePrompts,
			Supplier<Boolean> versionSync) {
		Attempt attempt = new Attempt(new ModpackSync(storage, loader), activePrompts, selfCheck);
		if (!selfCheck && !requireAutoModpack && !JoinVersionPolicy.syncedFromOrigin(storage, connectionInfo.origin)) {
			return offerModpack(attempt, connectionInfo, secret, versionSync);
		}
		return fetchAndReconcile(attempt, connectionInfo, secret, Resumed.LIVE);
	}

	/**
	 * The join offer for an optional modpack: the player picks before any transport opens, so nothing is fetched or
	 * persisted yet. Sync chains into the standard flow unchanged; joining without it resumes the login in-session and
	 * persists no connection record, trust entry or secret; backing out drops the join at the multiplayer hub.
	 */
	private CompletableFuture<JoinOutcome> offerModpack(
			Attempt attempt,
			ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret,
			Supplier<Boolean> versionSync) {
		if (!attempt.prompts.hasScreen()) {
			LOGGER.info("No screen available, treating the offered modpack as required");
			return fetchAndReconcile(attempt, connectionInfo, secret, Resumed.LIVE);
		}
		LOGGER.info("The server offers its modpack; asking the player before any sync");
		CompletableFuture<JoinOutcome> answered = new CompletableFuture<>();
		AtomicBoolean claimed = new AtomicBoolean();
		Runnable syncModpack = () -> {
			if (!claimed.compareAndSet(false, true)) return;
			PackSession.executor().execute(() -> {
				try {
					if (versionSync != null && versionSync.get()) {
						answered.complete(JoinOutcome.UPDATE_REQUIRED);
						return;
					}
					fetchAndReconcile(attempt, connectionInfo, secret, Resumed.LIVE).whenComplete((outcome, error) -> {
						if (error == null) answered.complete(outcome);
						else answered.completeExceptionally(error);
					});
				} catch (Throwable error) {
					answered.completeExceptionally(error);
				}
			});
		};
		Runnable joinWithout = () -> {
			if (!claimed.compareAndSet(false, true)) return;
			PackSession.executor().execute(() -> {
				LOGGER.info("Joining without the offered modpack; nothing is synced");
				answered.complete(JoinOutcome.CONTINUE);
			});
		};
		Runnable cancel = () -> {
			if (!claimed.compareAndSet(false, true)) return;
			PackSession.executor().execute(() -> {
				// The answer must flush before the channel closes, or the server never records the cancellation.
				answered.complete(JoinOutcome.JOIN_CANCELLED);
				attempt.prompts.disconnect();
				attempt.prompts.multiplayer();
			});
		};
		attempt.prompts
				.modpackOffer(AddressHelpers.formatAddress(connectionInfo.origin), syncModpack, joinWithout, cancel);
		return answered;
	}

	private CompletableFuture<JoinOutcome> fetchAndReconcile(
			Attempt attempt,
			ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret,
			Resumed resumed) {
		CompletableFuture<JoinOutcome> answered = new CompletableFuture<>();
		fetcher.fetch(connectionInfo, secret, storage.activeModpackId()).thenComposeAsync(fetched -> {
			SelectionIntent savedSelection = null;
			SelectedModpackTarget selectedTarget;
			try {
				savedSelection = storage.selections().get(fetched.document().manifest().modpackId()).orElse(null);
				selectedTarget = attempt.sync.resolve(fetched, null);
			} catch (RuntimeException | IOException e) {
				if (e instanceof SelectionResolutionException && savedSelection != null
						&& attempt.sync.resolvesDefault(fetched, ClientPlatform.effective(savedSelection))) {
					// Loud for the self-check too: the re-pick is a step of the update, and a swallowed-query proxy offers no later join to ask at.
					attempt.prompts.disconnect();
					openInteractiveRepair(
							attempt, fetched, savedSelection,
							repaired -> continueReconcile(attempt, fetched, repaired, Resumed.AFTER_PROMPT));
					return CompletableFuture.completedFuture(JoinOutcome.UPDATE_REQUIRED);
				}
				fetched.close();
				if (attempt.selfCheck) {
					return CompletableFuture
							.completedFuture(selfCheckStop("the fetched head does not resolve against local state", e));
				}
				presentFailure(attempt, e, "automodpack.error.corruptState", FailureCategory.CORRUPT_STATE);
				attempt.prompts.disconnect();
				return CompletableFuture.completedFuture(JoinOutcome.UPDATE_REQUIRED);
			}

			return suppliesNothing(selectedTarget) ? resolveWhatToInstall(attempt, fetched, savedSelection)
					: continueReconcile(attempt, fetched, selectedTarget, resumed);
		}, PackSession.executor()).whenComplete((outcome, e) -> {
			if (e == null) {
				answered.complete(outcome);
				return;
			}
			Throwable failure = Throwables.unwrap(e);
			if (attempt.selfCheck) {
				answered.complete(selfCheckStop("the reconcile ladder failed", failure));
				return;
			}
			// The answer must flush before the channel closes, or the server never learns why the client left.
			try {
				answered.complete(
						presentReconcileFailure(
								attempt, failure,
								failure instanceof ModpackSync.FetchFailure fetch ? fetch.state() : null,
								connectionInfo));
			} catch (Throwable t) {
				answered.completeExceptionally(t);
			}
			attempt.prompts.disconnect();
		});
		return answered;
	}

	/**
	 * The selection this client resolved to installs nothing. A pack whose own default selection is empty is the
	 * operator's configuration, so it is named as theirs and they are not let to paper over it by hand. A selection
	 * the player brought is theirs, and the group screen is the fix, so they get it with the multiplayer hub as the way
	 * out. Picking still nothing means the pack holds nothing this client can use, which is the operator's again.
	 */
	private CompletableFuture<JoinOutcome> resolveWhatToInstall(
			Attempt attempt,
			ModpackSync.Fetched fetched,
			SelectionIntent savedSelection) {
		if (savedSelection == null) {
			fetched.close();
			if (attempt.selfCheck) {
				return CompletableFuture
						.completedFuture(selfCheckStop("the modpack selects nothing for this client", null));
			}
			presentFailure(
					attempt, new IllegalStateException("The server's modpack selects no files for this client"),
					"automodpack.error.emptyModpack", FailureCategory.HOST);
			attempt.prompts.disconnect();
			return CompletableFuture.completedFuture(JoinOutcome.HOST_ERROR);
		}

		// Loud for the self-check too: the re-pick is a step of the update, and a swallowed-query proxy offers no later join to ask at.
		attempt.prompts.disconnect();
		openInteractiveRepair(attempt, fetched, savedSelection, repaired -> {
			if (suppliesNothing(repaired)) {
				fetched.close();
				presentFailure(
						attempt, new IllegalStateException("The server's modpack selects no files for this client"),
						"automodpack.error.emptyModpack", FailureCategory.HOST);
				return;
			}
			continueReconcile(attempt, fetched, repaired, Resumed.AFTER_PROMPT);
		});
		return CompletableFuture.completedFuture(JoinOutcome.UPDATE_REQUIRED);
	}

	/**
	 * The shared repair-selection scaffolding: one abandonment flag, the waiting-cancel wiring, the executor hop, and
	 * the corrupt-state failure tail; the transport closes exactly once, or the continuation hands it to the updater.
	 * The picked repair is also the desire now, so it survives a failed apply instead of dying with the screen.
	 */
	private void openInteractiveRepair(
			Attempt attempt,
			ModpackSync.Fetched fetched,
			SelectionIntent savedSelection,
			Consumer<SelectedModpackTarget> continuation) {
		AtomicBoolean abandoned = new AtomicBoolean();
		AtomicBoolean answered = new AtomicBoolean();
		attempt.prompts.repairSelection(fetched.fields(), savedSelection, intent -> {
			if (!answered.compareAndSet(false, true)) return;
			attempt.prompts.waiting(() -> {
				abandoned.set(true);
				fetched.close();
			});
			PackSession.executor().execute(() -> {
				if (abandoned.get()) return;
				try {
					String modpackId = ModpackId.requireValid(fetched.document().manifest().modpackId());
					storage.selections().put(modpackId, intent);
					continuation.accept(attempt.sync.resolve(fetched, intent));
				} catch (RuntimeException | IOException repairError) {
					if (abandoned.get()) return;
					fetched.close();
					presentFailure(
							attempt, repairError, "automodpack.error.corruptState", FailureCategory.CORRUPT_STATE);
				}
			});
		}, () -> {
			if (!answered.compareAndSet(false, true)) return;
			abandoned.set(true);
			fetched.close();
		});
	}

	private static boolean suppliesNothing(SelectedModpackTarget target) {
		return target.flatTarget().list == null || target.flatTarget().list.isEmpty();
	}

	/**
	 * The failure tail shared by every path into the manifest fetch: shows the one screen that tells the player the
	 * truth and returns the response that tells the server the same story. A refused certificate or a dismissed
	 * verification is named on the wire so the server stops blaming its own config; everything else stays a host error.
	 */
	private JoinOutcome presentReconcileFailure(
			Attempt attempt,
			Throwable failure,
			ManifestFetcher.ManifestFetchState state,
			ConnectionJsons.ConnectionInfo connectionInfo) {
		if (Throwables.findCause(failure, CertificateTrustCancelledException.class) != null) {
			return JoinOutcome.CLIENT_DECLINED;
		}
		CertificatePinMismatchException mismatch = Throwables.findCause(failure, CertificatePinMismatchException.class);
		if (mismatch != null) {
			FailureRequest request = FailureRequest.of(
					failure, "automodpack.pin.mismatch", FailureCategory.SECURITY, FailureDestination.MULTIPLAYER, null)
					.withDiagnosticDetails(
							"Origin: " + mismatch.getOrigin(),
							"Expected fingerprint: " + mismatch.getExpectedFingerprint(),
							"Presented fingerprint: " + mismatch.getPresentedFingerprint());
			attempt.prompts.failure(request);
			return JoinOutcome.CLIENT_REJECTED;
		}
		if (state == ManifestFetcher.ManifestFetchState.OPERATION_FAILED) {
			presentFailure(attempt, failure, "automodpack.error.hostContent", FailureCategory.HOST);
		} else {
			presentConnectionFailure(attempt, failure, connectionInfo);
		}
		return JoinOutcome.HOST_ERROR;
	}

	private void presentFailure(Attempt attempt, Throwable failure, String messageKey, FailureCategory category) {
		attempt.prompts.failure(FailureRequest.of(failure, messageKey, category, FailureDestination.MULTIPLAYER, null));
	}

	private void presentConnectionFailure(
			Attempt attempt,
			Throwable failure,
			ConnectionJsons.ConnectionInfo connectionInfo) {
		FailureRequest request = FailureRequest.of(
				failure,
				connectionInfo != null && PeerHosts.isPeer(connectionInfo.endpoint) ? "automodpack.error.oneClient"
						: "automodpack.error.connection",
				FailureCategory.CONNECTION, FailureDestination.MULTIPLAYER, null);
		if (connectionInfo != null && connectionInfo.origin != null && connectionInfo.endpoint != null) {
			request = request.withDiagnosticDetails(
					"Origin: " + AddressHelpers.formatAddress(connectionInfo.origin),
					"Endpoint: " + AddressHelpers.formatAddress(connectionInfo.endpoint),
					"Mode: " + connectionInfo.connectionMode);
			if (AddressHelpers.isLoopbackLiteral(connectionInfo.endpoint.getHostString())
					&& connectionInfo.endpoint.getPort() != connectionInfo.origin.getPort()) {
				request = request.withDiagnosticDetails(
						"The modpack endpoint is local and on a different port than the join address. A single-port tunnel carries only the join port; use HOLEPUNCH or share the modpack port too.");
			}
		}
		attempt.prompts.failure(request);
	}

	private CompletableFuture<JoinOutcome> continueReconcile(
			Attempt attempt,
			ModpackSync.Fetched fetched,
			SelectedModpackTarget selectedTarget,
			Resumed resumed) {
		ModpackContentFields serverModpackContent = selectedTarget.flatTarget();
		ConnectionJsons.ConnectionInfo stored = storedConnection(serverModpackContent.modpackId);
		if (!resumed.originApproved && OriginApproval.needed(stored, fetched.connection().origin)) {
			return offerOriginChange(attempt, fetched, selectedTarget, resumed, stored);
		}
		try {
			ConnectionStore.saveConnection(storage, serverModpackContent.modpackId, fetched.connection());
			ConnectionStore.saveClientSecret(
					storage, serverModpackContent.modpackId, fetched.connection().origin, fetched.secret());
		} catch (Exception e) {
			fetched.close();
			if (attempt.selfCheck) {
				return CompletableFuture.completedFuture(selfCheckStop("the connection state cannot be saved", e));
			}
			presentFailure(attempt, e, "automodpack.error.storage", FailureCategory.STORAGE);
			if (!resumed.alreadyDisconnected) attempt.prompts.disconnect();
			return CompletableFuture.completedFuture(JoinOutcome.UPDATE_REQUIRED);
		}

		try {
			ClientGenerationStore generations = new ClientGenerationStore(storage);
			if (storage.isDetached(serverModpackContent.modpackId)) {
				boolean headMatchesActive = generations
						.headMatchesActive(serverModpackContent.modpackId, serverModpackContent.contentToken);
				LOGGER.info(
						"Modpack {} runs detached from the server head; asking the player before any sync",
						serverModpackContent.modpackId);
				return detachedJoin(attempt, fetched, selectedTarget, resumed.alreadyDisconnected, headMatchesActive);
			}
			ModpackSync.Verdict verdict = attempt.sync.verdict(selectedTarget);
			return syncDuringLogin(attempt, fetched, selectedTarget, resumed.alreadyDisconnected, verdict);
		} catch (Exception e) {
			fetched.close();
			if (attempt.selfCheck) {
				return CompletableFuture
						.completedFuture(selfCheckStop("the modpack cannot be checked before login", e));
			}
			presentFailure(attempt, e, "automodpack.error.update", FailureCategory.UPDATE);
			if (!resumed.alreadyDisconnected) attempt.prompts.disconnect();
			return CompletableFuture.completedFuture(JoinOutcome.UPDATE_REQUIRED);
		}
	}

	/**
	 * The non-detached join: the advertised head is checked against the local generation, an already-current pack lets
	 * the login proceed, and a non-restart (or live-loaded) update stays connected and returns {@link JoinOutcome#CONTINUE}
	 * once applied; a restart-required update disconnects before the download begins.
	 */
	private CompletableFuture<JoinOutcome> syncDuringLogin(
			Attempt attempt,
			ModpackSync.Fetched fetched,
			SelectedModpackTarget selectedTarget,
			boolean alreadyDisconnected,
			ModpackSync.Verdict verdict) {
		if (!verdict.needsWork()) {
			fetched.close();
			if (alreadyDisconnected) attempt.prompts.multiplayer();
			return CompletableFuture
					.completedFuture(alreadyDisconnected ? JoinOutcome.UPDATE_REQUIRED : JoinOutcome.CONTINUE);
		}
		PackTransport transport = fetched.takeTransport();
		JoinUpdater updater;
		try {
			updater = updaters.create(selectedTarget, fetched.connection(), transport);
		} catch (RuntimeException | Error e) {
			if (transport != null) transport.close();
			throw e;
		}
		if (verdict.silentCorrection()) {
			PackSession.SilentOutcome silent = updater.processSilentUpdate();
			if (silent == PackSession.SilentOutcome.CONTINUE) {
				if (alreadyDisconnected) attempt.prompts.multiplayer();
				return CompletableFuture
						.completedFuture(alreadyDisconnected ? JoinOutcome.UPDATE_REQUIRED : JoinOutcome.CONTINUE);
			}
			if (silent == PackSession.SilentOutcome.UPDATING) {
				if (!alreadyDisconnected) attempt.prompts.disconnect();
				return CompletableFuture.completedFuture(JoinOutcome.UPDATE_REQUIRED);
			}
		}
		if (alreadyDisconnected) {
			updater.processModpackUpdate(true);
			return CompletableFuture.completedFuture(JoinOutcome.UPDATE_REQUIRED);
		}
		LOGGER.info("Modpack update required; running join update flow");
		try {
			attempt.prompts.waiting(updater::cancelFromPlayer);
		} catch (RuntimeException | Error e) {
			// The updater already owns the taken transport, so failing to open the waiting screen must not leak it.
			updater.close();
			throw e;
		}
		AtomicBoolean disconnected = new AtomicBoolean();
		Runnable disconnectOnce = () -> { if (disconnected.compareAndSet(false, true)) attempt.prompts.disconnect(); };
		return updater.processJoinUpdate(disconnectOnce);
	}

	/**
	 * The detached join prompt: warn but allow, shown during the login phase before any disconnect. Nothing syncs here.
	 * Continue completes the login query so the vanilla join proceeds in-session with the local pack untouched; sync now
	 * disconnects and runs the reviewed update whose commit attaches the pack. The prompt shows on every detached join;
	 * {@code headMatchesActive} only picks the body, because equal tokens say nothing about locally changed files.
	 */
	private CompletableFuture<JoinOutcome> detachedJoin(
			Attempt attempt,
			ModpackSync.Fetched fetched,
			SelectedModpackTarget selectedTarget,
			boolean alreadyDisconnected,
			boolean headMatchesActive) {
		CompletableFuture<JoinOutcome> answered = new CompletableFuture<>();
		AtomicBoolean claimed = new AtomicBoolean();
		String name = displayName(selectedTarget);
		Runnable continueJoin = () -> {
			if (!claimed.compareAndSet(false, true)) return;
			PackSession.executor().execute(() -> {
				fetched.close();
				answered.complete(alreadyDisconnected ? JoinOutcome.UPDATE_REQUIRED : JoinOutcome.CONTINUE);
			});
		};
		Runnable syncNow = () -> {
			if (!claimed.compareAndSet(false, true)) return;
			PackSession.executor().execute(() -> {
				LOGGER.info(
						"Attaching the detached modpack {} to the server head", selectedTarget.manifest().modpackId());
				JoinUpdater updater = null;
				try {
					PackTransport transport = fetched.takeTransport();
					try {
						updater = updaters.create(selectedTarget, fetched.connection(), transport);
					} catch (RuntimeException | Error e) {
						if (transport != null) transport.close();
						throw e;
					}
					if (alreadyDisconnected) {
						updater.attachAndSync();
						answered.complete(JoinOutcome.UPDATE_REQUIRED);
						return;
					}
					attempt.prompts.waiting(updater::cancelFromPlayer);
					AtomicBoolean disconnected = new AtomicBoolean();
					Runnable disconnectOnce = () -> {
						if (disconnected.compareAndSet(false, true)) attempt.prompts.disconnect();
					};
					updater.requestAttach();
					updater.processJoinUpdate(disconnectOnce).whenComplete((outcome, error) -> {
						if (error == null) answered.complete(outcome);
						else answered.completeExceptionally(error);
					});
				} catch (Exception e) {
					// Both the updater and the fetched route are closed: once the transport was taken, fetched.close cannot release it.
					if (updater != null) updater.close();
					fetched.close();
					presentFailure(attempt, e, "automodpack.error.update", FailureCategory.UPDATE);
					answered.complete(JoinOutcome.UPDATE_REQUIRED);
					if (!alreadyDisconnected) attempt.prompts.disconnect();
				}
			});
		};
		attempt.prompts.detachedJoin(name, headMatchesActive, continueJoin, syncNow);
		return answered;
	}

	private static String displayName(SelectedModpackTarget target) {
		String name = target.manifest().modpackName();
		return name.isBlank() ? target.flatTarget().modpackId : name;
	}

	/** Nobody asked for this check and the server demanded nothing, so a stopped check is one logged line: no screen, no disconnect, and the join keeps its course. */
	private static JoinOutcome selfCheckStop(String what, Throwable failure) {
		if (failure == null) LOGGER.warn("AutoModpack self-check stopped: {}", what);
		else LOGGER.warn("AutoModpack self-check stopped: {}", what, failure);
		return JoinOutcome.CONTINUE;
	}

	private ConnectionJsons.ConnectionInfo storedConnection(String modpackId) {
		try {
			return ConnectionStore.getConnection(storage, modpackId);
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Cannot read the stored connection for modpack {}", modpackId, e);
			return null;
		}
	}

	/**
	 * A new address serving an installed pack can be a sibling server, a migration, a transfer target or an impostor;
	 * the player decides once and the approval set makes it stick. The join waits on the answer, so an approval goes on
	 * into the server it was made for. Only the login query reaches this prompt: the self-check joins the very origin
	 * the stored record names, and a record keeps its own origin approved, so its approval always holds.
	 */
	private CompletableFuture<JoinOutcome> offerOriginChange(
			Attempt attempt,
			ModpackSync.Fetched fetched,
			SelectedModpackTarget selectedTarget,
			Resumed resumed,
			ConnectionJsons.ConnectionInfo stored) {
		if (!attempt.prompts.hasScreen()) {
			LOGGER.warn(
					"No screen available, refusing the changed origin for modpack {}",
					selectedTarget.flatTarget().modpackId);
			fetched.close();
			if (!resumed.alreadyDisconnected) attempt.prompts.disconnect();
			return CompletableFuture.completedFuture(JoinOutcome.UPDATE_REQUIRED);
		}
		String modpackName = displayName(selectedTarget);
		CompletableFuture<JoinOutcome> answered = new CompletableFuture<>();
		AtomicBoolean claimed = new AtomicBoolean();
		attempt.prompts.originChange(
				modpackName, OriginApproval.approvedList(stored),
				AddressHelpers.formatAddress(fetched.connection().origin), () -> {
					if (!claimed.compareAndSet(false, true)) return;
					PackSession.executor()
							.execute(
									() -> continueReconcile(
											attempt, fetched, selectedTarget,
											new Resumed(resumed.alreadyDisconnected, true))
											.whenComplete((outcome, error) -> {
												if (error == null) {
													answered.complete(outcome);
													return;
												}
												LOGGER.warn("The approved origin continuation failed", error);
												answered.completeExceptionally(error);
												if (!resumed.alreadyDisconnected) attempt.prompts.disconnect();
											}));
				}, () -> {
					if (!claimed.compareAndSet(false, true)) return;
					PackSession.executor().execute(() -> {
						fetched.close();
						// The answer must flush before the channel closes, or the server never records the cancellation.
						answered.complete(JoinOutcome.JOIN_CANCELLED);
						if (!resumed.alreadyDisconnected) attempt.prompts.disconnect();
						attempt.prompts.multiplayer();
					});
				});
		return answered;
	}
}
