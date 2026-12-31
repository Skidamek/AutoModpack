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
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionResolutionException;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.protocol.CertificatePinMismatchException;
import pl.skidam.automodpack_core.protocol.CertificateTrustCancelledException;
import pl.skidam.automodpack_core.protocol.HeadMovedBackwardsException;
import pl.skidam.automodpack_core.protocol.LocalStorageException;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.protocol.PeerHosts;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.Prompts;
import pl.skidam.automodpack_core.screen.ScreenManager;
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

	/** Fetches the head a live connection advertises; a test answers without a socket. */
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
			return completed(JoinOutcome.UPDATE_REQUIRED);
		}

		default void requestAttach() {}

		void attachAndSync();

		void cancelFromPlayer();

		@Override
		void close();
	}

	/** One join: {@code disconnected} once a prompt outlived the login, {@code originApproved} once the player allowed the new address. */
	private record Attempt(
			ModpackSync sync,
			JoinPrompts prompts,
			boolean selfCheck,
			boolean disconnected,
			boolean originApproved) {
		Attempt afterDisconnect() {
			return new Attempt(sync, prompts, selfCheck, true, originApproved);
		}

		Attempt withApprovedOrigin() {
			return new Attempt(sync, prompts, selfCheck, disconnected, true);
		}

		void disconnect() {
			if (!disconnected) prompts.disconnect();
		}

		/** What the login hears when nothing is left to do: one that already ended cannot continue. */
		CompletableFuture<JoinOutcome> done() {
			if (disconnected) prompts.multiplayer();
			return completed(disconnected ? JoinOutcome.UPDATE_REQUIRED : JoinOutcome.CONTINUE);
		}
	}

	@FunctionalInterface
	private interface Choice {
		void run() throws Exception;
	}

	/** One prompt the login waits on: the first choice wins and runs on the update executor. */
	private static final class Question {
		private final CompletableFuture<JoinOutcome> answer = new CompletableFuture<>();
		private final AtomicBoolean claimed = new AtomicBoolean();

		Runnable choice(Choice choice) {
			return () -> {
				if (!claimed.compareAndSet(false, true)) return;
				PackSession.executor().execute(() -> {
					try {
						choice.run();
					} catch (Throwable error) {
						answer.completeExceptionally(error);
					}
				});
			};
		}

		void follow(CompletableFuture<JoinOutcome> outcome) {
			outcome.whenComplete((result, error) -> {
				if (error == null) answer.complete(result);
				else answer.completeExceptionally(error);
			});
		}
	}

	private static CompletableFuture<JoinOutcome> completed(JoinOutcome outcome) {
		return CompletableFuture.completedFuture(outcome);
	}

	private final ClientStorage storage;
	private final ModpackLoaderService loader;
	private final JoinPrompts prompts;
	private final Fetcher fetcher;
	private final UpdaterFactory updaters;

	public JoinSession(ClientStorage storage, ModpackLoaderService loader, JoinPrompts prompts) {
		this(storage, loader, prompts, new ModpackSync(storage, loader)::fetchLive,
				(target, connection, transport) -> new PackSession(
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
			if (originConnection == null) return completed(JoinOutcome.CONTINUE);
			String modpackId = originConnection.modpackId();
			if (storage.isDetached(modpackId)) {
				LOGGER.info("Modpack {} is detached; the self-check leaves it alone", modpackId);
				return completed(JoinOutcome.CONTINUE);
			}
			ConnectionJsons.ConnectionInfo stored = originConnection.connection();
			ConnectionJsons.ConnectionInfo connectionInfo = stored
					.withTrust(origin, expectedFingerprint, expectedSigningFingerprint);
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
			return completed(JoinOutcome.CONTINUE);
		}
	}

	private CompletableFuture<JoinOutcome> reconcile(
			ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret,
			boolean requireAutoModpack,
			boolean selfCheck,
			JoinPrompts activePrompts,
			Supplier<Boolean> versionSync) {
		Attempt attempt = new Attempt(new ModpackSync(storage, loader), activePrompts, selfCheck, false, false);
		if (!selfCheck && !requireAutoModpack && !JoinVersionPolicy.syncedFromOrigin(storage, connectionInfo.origin)) {
			return offerModpack(attempt, connectionInfo, secret, versionSync);
		}
		return fetchAndReconcile(attempt, connectionInfo, secret);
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
			return fetchAndReconcile(attempt, connectionInfo, secret);
		}
		LOGGER.info("The server offers its modpack; asking the player before any sync");
		Question question = new Question();
		attempt.prompts.modpackOffer(AddressHelpers.formatAddress(connectionInfo.origin), question.choice(() -> {
			if (versionSync != null && versionSync.get()) question.answer.complete(JoinOutcome.UPDATE_REQUIRED);
			else question.follow(fetchAndReconcile(attempt, connectionInfo, secret));
		}), question.choice(() -> {
			LOGGER.info("Joining without the offered modpack; nothing is synced");
			question.answer.complete(JoinOutcome.CONTINUE);
		}), question.choice(() -> {
			// The answer must flush before the channel closes, or the server never records the cancellation.
			question.answer.complete(JoinOutcome.JOIN_CANCELLED);
			attempt.prompts.disconnect();
			attempt.prompts.multiplayer();
		}));
		return question.answer;
	}

	private CompletableFuture<JoinOutcome> fetchAndReconcile(
			Attempt attempt,
			ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret) {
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
							repaired -> continueReconcile(attempt.afterDisconnect(), fetched, repaired));
					return completed(JoinOutcome.UPDATE_REQUIRED);
				}
				return stop(
						attempt, fetched, "the fetched head does not resolve against local state", e,
						"automodpack.error.corruptState", FailureCategory.CORRUPT_STATE);
			}

			return suppliesNothing(selectedTarget) ? resolveWhatToInstall(attempt, fetched, savedSelection)
					: continueReconcile(attempt, fetched, selectedTarget);
		}, PackSession.executor()).whenComplete((outcome, e) -> {
			if (e == null) {
				answered.complete(outcome);
				return;
			}
			Throwable failure = Throwables.unwrap(e);
			HeadMovedBackwardsException backwards = Throwables.findCause(failure, HeadMovedBackwardsException.class);
			if (backwards != null) {
				if (attempt.selfCheck) {
					answered.complete(selfCheckStop("the modpack moved backwards", backwards));
					return;
				}
				attempt.prompts.disconnect();
				Runnable retry = () -> fetchAndReconcile(attempt.afterDisconnect(), connectionInfo, secret)
						.whenComplete((result, err) -> {
							if (err == null) answered.complete(result);
							else answered.completeExceptionally(err);
						});
				ScreenManager.failure(
						FailureRequest.of(
								failure, "automodpack.error.connection", FailureCategory.SECURITY,
								FailureDestination.MULTIPLAYER, retry))
						.thenAccept(answer -> {
							if (!Prompts.ALLOW.equals(answer)) {
								attempt.prompts.multiplayer();
								answered.complete(JoinOutcome.JOIN_CANCELLED);
							}
						});
				return;
			}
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
			if (attempt.selfCheck) return completed(selfCheckStop("the modpack selects nothing for this client", null));
			presentEmptyModpack(attempt);
			attempt.prompts.disconnect();
			return completed(JoinOutcome.HOST_ERROR);
		}
		// Loud for the self-check too: the re-pick is a step of the update, and a swallowed-query proxy offers no later join to ask at.
		attempt.prompts.disconnect();
		openInteractiveRepair(attempt, fetched, savedSelection, repaired -> {
			if (suppliesNothing(repaired)) {
				fetched.close();
				presentEmptyModpack(attempt);
				return;
			}
			continueReconcile(attempt.afterDisconnect(), fetched, repaired);
		});
		return completed(JoinOutcome.UPDATE_REQUIRED);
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
	 * verification is named on the wire so the server stops blaming its own config, and so is a failure of this
	 * computer's storage; everything else stays a host error.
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
		boolean local = Throwables.findCause(failure, LocalStorageException.class) != null;
		if (local) {
			presentFailure(attempt, failure, "automodpack.error.storage", FailureCategory.STORAGE);
		} else if (state == ManifestFetcher.ManifestFetchState.OPERATION_FAILED) {
			presentFailure(attempt, failure, "automodpack.error.hostContent", FailureCategory.HOST);
		} else {
			presentConnectionFailure(attempt, failure, connectionInfo);
		}
		return local ? JoinOutcome.UPDATE_REQUIRED : JoinOutcome.HOST_ERROR;
	}

	private void presentFailure(Attempt attempt, Throwable failure, String messageKey, FailureCategory category) {
		attempt.prompts.failure(FailureRequest.of(failure, messageKey, category, FailureDestination.MULTIPLAYER, null));
	}

	private void presentEmptyModpack(Attempt attempt) {
		presentFailure(
				attempt, new IllegalStateException("The server's modpack selects no files for this client"),
				"automodpack.error.emptyModpack", FailureCategory.HOST);
	}

	/** Ends a sync that cannot go on: a self-check only logs it, any other join shows it and leaves the server. */
	private CompletableFuture<JoinOutcome> stop(
			Attempt attempt,
			ModpackSync.Fetched fetched,
			String what,
			Exception failure,
			String messageKey,
			FailureCategory category) {
		fetched.close();
		if (attempt.selfCheck) return completed(selfCheckStop(what, failure));
		presentFailure(attempt, failure, messageKey, category);
		attempt.disconnect();
		return completed(JoinOutcome.UPDATE_REQUIRED);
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
			String endpointLabel = AddressHelpers.formatAddress(connectionInfo.endpoint) + connectionInfo.basePath();
			request = request.withDiagnosticDetails(
					"Origin: " + AddressHelpers.formatAddress(connectionInfo.origin), "Endpoint: " + endpointLabel,
					"Mode: " + connectionInfo.connectionMode);
			if (!connectionInfo.documentsSubpath().isEmpty()) {
				request = request.withDiagnosticDetails("Documents path: " + connectionInfo.documentPrefix());
			}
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
			SelectedModpackTarget selectedTarget) {
		String modpackId = selectedTarget.flatTarget().modpackId;
		ConnectionJsons.ConnectionInfo stored = ConnectionStore.connectionOrNull(storage, modpackId);
		if (!attempt.originApproved && OriginApproval.needed(stored, fetched.connection().origin)) {
			return offerOriginChange(attempt, fetched, selectedTarget, stored);
		}
		try {
			ConnectionStore.saveRoute(storage, modpackId, fetched.connection(), fetched.secret());
		} catch (Exception e) {
			return stop(
					attempt, fetched, "the connection state cannot be saved", e, "automodpack.error.storage",
					FailureCategory.STORAGE);
		}
		try {
			if (storage.isDetached(modpackId)) {
				LOGGER.info(
						"Modpack {} runs detached from the server head; asking the player before any sync", modpackId);
				return detachedJoin(
						attempt, fetched, selectedTarget, new ClientGenerationStore(storage)
								.headMatchesActive(modpackId, selectedTarget.flatTarget().contentToken));
			}
			return syncDuringLogin(attempt, fetched, selectedTarget, attempt.sync.verdict(selectedTarget));
		} catch (Exception e) {
			return stop(
					attempt, fetched, "the modpack cannot be checked before login", e, "automodpack.error.update",
					FailureCategory.UPDATE);
		}
	}

	/** The updater owns the fetched route from here; a failure to make one releases it. */
	private JoinUpdater updater(ModpackSync.Fetched fetched, SelectedModpackTarget target) {
		PackTransport transport = fetched.takeTransport();
		try {
			return updaters.create(target, fetched.connection(), transport);
		} catch (RuntimeException | Error e) {
			if (transport != null) transport.close();
			throw e;
		}
	}

	private static CompletableFuture<JoinOutcome> updateDuringLogin(Attempt attempt, JoinUpdater updater) {
		AtomicBoolean disconnected = new AtomicBoolean();
		return updater.processJoinUpdate(
				() -> { if (disconnected.compareAndSet(false, true)) attempt.prompts.disconnect(); });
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
			ModpackSync.Verdict verdict) {
		if (!verdict.needsWork()) {
			fetched.close();
			return attempt.done();
		}
		JoinUpdater updater = updater(fetched, selectedTarget);
		if (verdict.silentCorrection()) {
			PackSession.SilentOutcome silent = updater.processSilentUpdate();
			if (silent == PackSession.SilentOutcome.CONTINUE) return attempt.done();
			if (silent == PackSession.SilentOutcome.UPDATING) {
				attempt.disconnect();
				return completed(JoinOutcome.UPDATE_REQUIRED);
			}
		}
		if (attempt.disconnected) {
			updater.processModpackUpdate(true);
			return completed(JoinOutcome.UPDATE_REQUIRED);
		}
		LOGGER.info("Modpack update required; running join update flow");
		try {
			attempt.prompts.waiting(updater::cancelFromPlayer);
		} catch (RuntimeException | Error e) {
			// The updater already owns the taken transport, so failing to open the waiting screen must not leak it.
			updater.close();
			throw e;
		}
		return updateDuringLogin(attempt, updater);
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
			boolean headMatchesActive) {
		Question question = new Question();
		attempt.prompts.detachedJoin(ModpackSync.displayName(selectedTarget), headMatchesActive, question.choice(() -> {
			fetched.close();
			question.answer.complete(attempt.disconnected ? JoinOutcome.UPDATE_REQUIRED : JoinOutcome.CONTINUE);
		}), question.choice(() -> {
			LOGGER.info("Attaching the detached modpack {} to the server head", selectedTarget.manifest().modpackId());
			JoinUpdater updater = null;
			try {
				updater = updater(fetched, selectedTarget);
				if (attempt.disconnected) {
					updater.attachAndSync();
					question.answer.complete(JoinOutcome.UPDATE_REQUIRED);
					return;
				}
				attempt.prompts.waiting(updater::cancelFromPlayer);
				updater.requestAttach();
				question.follow(updateDuringLogin(attempt, updater));
			} catch (Exception e) {
				// Both the updater and the fetched route are closed: once the transport was taken, fetched.close cannot release it.
				if (updater != null) updater.close();
				fetched.close();
				presentFailure(attempt, e, "automodpack.error.update", FailureCategory.UPDATE);
				question.answer.complete(JoinOutcome.UPDATE_REQUIRED);
				attempt.disconnect();
			}
		}));
		return question.answer;
	}

	/** Nobody asked for this check and the server demanded nothing, so a stopped check is one logged line: no screen, no disconnect, and the join keeps its course. */
	private static JoinOutcome selfCheckStop(String what, Throwable failure) {
		if (failure == null) LOGGER.warn("AutoModpack self-check stopped: {}", what);
		else LOGGER.warn("AutoModpack self-check stopped: {}", what, failure);
		return JoinOutcome.CONTINUE;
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
			ConnectionJsons.ConnectionInfo stored) {
		if (!attempt.prompts.hasScreen()) {
			LOGGER.warn(
					"No screen available, refusing the changed origin for modpack {}",
					selectedTarget.flatTarget().modpackId);
			fetched.close();
			attempt.disconnect();
			return completed(JoinOutcome.UPDATE_REQUIRED);
		}
		Question question = new Question();
		attempt.prompts.originChange(
				ModpackSync.displayName(selectedTarget), OriginApproval.approvedList(stored),
				AddressHelpers.formatAddress(fetched.connection().origin),
				question.choice(
						() -> continueReconcile(attempt.withApprovedOrigin(), fetched, selectedTarget)
								.whenComplete((outcome, error) -> {
									if (error == null) {
										question.answer.complete(outcome);
										return;
									}
									LOGGER.warn("The approved origin continuation failed", error);
									question.answer.completeExceptionally(error);
									attempt.disconnect();
								})),
				question.choice(() -> {
					fetched.close();
					// The answer must flush before the channel closes, or the server never records the cancellation.
					question.answer.complete(JoinOutcome.JOIN_CANCELLED);
					attempt.disconnect();
					attempt.prompts.multiplayer();
				}));
		return question.answer;
	}
}
