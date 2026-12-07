package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.protocol.CertificateTrustCancelledException;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ReviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.PackMirror;
import pl.skidam.automodpack_core.update.PendingUpdateView;
import pl.skidam.automodpack_core.update.ProjectionOwnership;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdateLoopDetector;
import pl.skidam.automodpack_core.update.UpdatePreview;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * The one client update session over {@link ModpackApply}: every entry point plans, previews, and commits through the
 * single review gate, the launch path lives in {@link LaunchApply}. A review awaits the player, a claim rejects a
 * second confirm click, and the started sentinel refuses a late cancel.
 */
class PackSession implements AutoCloseable, JoinSession.JoinUpdater {
	private static final Logger LOGGER = LogManager.getLogger(PackSession.class);
	private static final Object STARTED = new Object();
	private static final ExecutorService APP_EXECUTOR = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "automodpack-update");
		t.setDaemon(true);
		return t;
	});

	public static ExecutorService executor() {
		return APP_EXECUTOR;
	}

	public record Source(ConnectionJsons.ConnectionInfo connection, PackTransport transport, String storedModpackId, boolean storedMayAskUser) {
		public static Source live(ConnectionJsons.ConnectionInfo connection, PackTransport transport) {
			return new Source(connection, transport, null, false);
		}

		public static Source offline() {
			return new Source(null, null, null, false);
		}
	}

	enum Result {
		NO_RESTART, RESTART_ASKED, DEFERRED, FORGOTTEN, FAILED
	}

	record Outcome(Result result, ModpackApply.Applied applied) {}

	public enum UpdateOutcome {
		/** A first-install welcome or a review preview took the screen; completion belongs to that flow now. */
		REVIEW_OPENED,
		/** The update applied inline; nothing is pending and the pack is current. */
		APPLIED,
		/** Cancelled by the player, deferred to a restart, or failed; the wait episode is settled. */
		INCOMPLETE
	}

	private interface Body {
		void run() throws Exception;
	}

	final ModpackApply apply;
	final LaunchApply launch;
	private final ClientStorage storage;
	private final ProjectionLoader projectionLoader;
	private final UpdateLoopDetector updateLoopDetector;
	private InstallKind installKind = InstallKind.INSTALLED;
	private Set<String> firstInstallLocalModPaths = Set.of();
	private ExistingMods existingMods = ExistingMods.NONE;
	private boolean archiveLocalMods;
	private Boolean launchConsent;

	PackSession(ClientStorage storage, ModpackLoaderService modpackLoader, SelectedModpackTarget target, ConnectionJsons.ConnectionInfo connection, PackTransport transport,
			String storedModpackId, boolean storedMayAskUser) {
		this(ModpackApply.open(target, storage, connection, transport, storedModpackId, storedMayAskUser, modpackLoader), storage, modpackLoader);
	}

	/** Gate-only construction for the review tests; the flow methods require the full storage constructor. */
	PackSession(ModpackApply apply) {
		this(apply, null, null);
	}

	private PackSession(ModpackApply apply, ClientStorage storage, ModpackLoaderService modpackLoader) {
		this.apply = apply;
		this.storage = storage;
		this.projectionLoader = storage == null ? null : new ProjectionLoader(storage, this::storedTarget, modpackLoader);
		this.updateLoopDetector = storage == null ? null : UpdateLoopDetector.forRestart(storage);
		this.launch = storage == null ? null : new LaunchApply(apply, storage, projectionLoader, updateLoopDetector);
	}

	/** The actions and live polls a review-backed screen may drive; the seam type, backed by this session. */
	ReviewConsent reviewConsent() {
		return new ReviewConsent(this::setFirstInstallLocalModCleanup, this::setLocalModCleanup, this::localModArchive, this::startConfirmedUpdate, this::reselectAndPreview,
				this::setLaunchWritesUnverified, this::cancelConfirmation, this::cancelFromPlayer, this::reviewActive, this::reviewClosed, apply.sources()::sourceAvailability);
	}

	public void cancelFromPlayer() {
		PackSession.CancelOutcome outcome = cancel();
		if (outcome == PackSession.CancelOutcome.IGNORED) return;
		LOGGER.info("Modpack update cancelled by the player");
		if (outcome == PackSession.CancelOutcome.CANCELLED_REVIEW) close();
	}

	public void attachAndSync() {
		requestAttach();
		processModpackUpdate(true);
	}

	public void requestAttach() {
		apply.requestAttach();
	}

	public UpdateOutcome processModpackUpdate(boolean showWaitingScreen) {
		try {
			apply.requireLiveConnection();
			if (showWaitingScreen) ScreenManager.waiting(this::cancelFromPlayer);

			if (!new ClientGenerationStore(storage).hasLocalState(apply.target().manifest().modpackId())) {
				beginFirstInstallReview();
				return UpdateOutcome.REVIEW_OPENED;
			}
			if (storage.readActiveState() == null || !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)) return reactivate();
			return startUpdate();
		} catch (Exception e) {
			return failed(e);
		}
	}

	private UpdateOutcome failed(Exception e) {
		close();
		if (e instanceof UpdateDeferredException deferred) {
			if (isCancelledByPlayer()) return UpdateOutcome.INCOMPLETE;
			UpdateRecovery.handoffToHelper(deferred);
			new ReLauncher(UpdateType.UPDATE, apply.lastChangelogs()).restart(false);
			return UpdateOutcome.INCOMPLETE;
		}
		if (abortedByPlayer(e)) return UpdateOutcome.INCOMPLETE;
		showUpdateFailure(e);
		return UpdateOutcome.INCOMPLETE;
	}

	/** The player pressed continue on a first-install welcome; the plan is built and committed under the same review. */
	void startConfirmedUpdate() {
		PackSession.Review review = currentReview();
		if (review == null) return;
		ScreenManager.waiting(this::cancelFromPlayer);
		executor().execute(() -> {
			try {
				commit(review, this::prepareUpdatePlan, new ModpackApply.Consent(archiveLocalMods, launchConsent), PackSession.Confirmation.ACCEPT_UNVERIFIED,
						this::applyApproved);
			} catch (Exception e) {
				if (isCancelledByPlayer()) close();
				else failed(e);
			}
		});
	}

	void reselectAndPreview(SelectionIntent intent) {
		if (!reviewActive()) throw new IllegalStateException("Modpack review is no longer open");
		apply.reselectTarget(intent);
		if (installKind == InstallKind.FIRST_INSTALL) {
			review();
			ScreenManager.welcome(payload());
			return;
		}
		ScreenManager.waiting(this::cancelFromPlayer);
		executor().execute(this::startUpdate);
	}

	private ModpackApply.Prepared prepareUpdatePlan() throws Exception {
		apply.requireLiveConnection();
		resetForNewPreview();
		if (isCancelledByPlayer()) throw new InterruptedException("Modpack update cancelled by the player");
		apply.sources().startSourceFetch();
		if (isCancelledByPlayer()) throw new InterruptedException("Modpack update cancelled by the player");
		return apply.planUpdate(installKind, installKind == InstallKind.FIRST_INSTALL ? existingMods : ExistingMods.NONE, true, false);
	}

	private UpdateOutcome startUpdate() {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		try {
			PackSession.Review review = review();
			ModpackApply.Prepared prepared = prepareUpdatePlan();
			if (isCancelledByPlayer()) {
				close();
				return UpdateOutcome.INCOMPLETE;
			}
			if (installKind == InstallKind.FIRST_INSTALL || !ApplyPolicy.needsReview(prepared)) {
				PackSession.Confirmation confirmation = installKind == InstallKind.FIRST_INSTALL ? PackSession.Confirmation.ACCEPT_UNVERIFIED : PackSession.Confirmation.ACCEPT;
				UpdateOutcome outcome = commit(review, () -> prepared, new ModpackApply.Consent(false, launchConsent), confirmation, this::applyApproved);
				return outcome == null ? UpdateOutcome.INCOMPLETE : outcome;
			}
			PackSession.Review previewReview = review(prepared);
			Runnable continueAction = () -> {
				try {
					commit(previewReview, null, new ModpackApply.Consent(archiveLocalMods, launchConsent), PackSession.Confirmation.ACCEPT_UNVERIFIED, this::applyApproved);
				} catch (Exception e) {
					if (isCancelledByPlayer()) close();
					else failed(e);
				}
			};
			Runnable cancelAction = () -> {
				cancelReview();
				detachOnDeclinedUpdate();
				close();
			};
			UpdateOutcome outcome = confirm(prepared, prepared.modpackName(), continueAction, cancelAction) ? UpdateOutcome.REVIEW_OPENED : UpdateOutcome.INCOMPLETE;
			if (outcome != UpdateOutcome.REVIEW_OPENED) close();
			return outcome;
		} catch (Exception e) {
			return failed(e);
		}
	}

	private UpdateOutcome applyApproved(ModpackApply.Prepared prepared) {
		if (isCancelledByPlayer()) {
			close();
			return UpdateOutcome.INCOMPLETE;
		}
		try {
			long start = System.currentTimeMillis();
			Outcome outcome = commitApproved(prepared, UpdateType.UPDATE, this::abortedByPlayer);
			if (outcome.result() == Result.NO_RESTART) completeWithoutRestart(outcome.applied());
			if (outcome.result() == Result.DEFERRED || outcome.result() == Result.FAILED) return UpdateOutcome.INCOMPLETE;
			LOGGER.info("Update completed! Took: {}ms", System.currentTimeMillis() - start);
			return UpdateOutcome.APPLIED;
		} finally {
			close();
		}
	}

	/** Declining a reviewed advance of the active generation is local sovereignty: the pack stops syncing until the player attaches again. */
	private void detachOnDeclinedUpdate() {
		try {
			SelectedModpackTarget target = apply.target();
			new ProjectionOwnership(storage).detachOnDeclinedAdvance(target.manifest().modpackId(), target.document().contentToken());
		} catch (IOException e) {
			LOGGER.warn("The declined update could not be recorded as detachment", e);
		}
	}

	/**
	 * Silently writes back a projection the committed generation no longer matches, with no update screen. Returns true
	 * only when the apply finished and the login can continue; a demanded restart or a failure owns the screen and the
	 * caller must treat the connection as updating.
	 */
	public boolean processSilentUpdate() {
		try {
			ModpackApply.Prepared prepared = apply.planUpdate(InstallKind.INSTALLED, ExistingMods.NONE, false, false);
			Outcome outcome = runCommit(() -> {
				if (!allowsUnverified(prepared, ModpackApply.Consent.APPROVE, Confirmation.ACCEPT))
					throw new IllegalStateException("Refusing to write an unverified jar without an explicit acknowledgement");
				return apply.apply(apply.consent(prepared, ModpackApply.Consent.APPROVE));
			}, true, UpdateType.UPDATE, e -> false);
			if (outcome.result() != Result.NO_RESTART) return false;
			LOGGER.info("Wrote back the projection without an update screen");
			return true;
		} catch (Exception e) {
			showUpdateFailure(e);
			return false;
		} finally {
			close();
		}
	}

	/** Applies the selected pack during launch; see LaunchApply. Closes the session afterwards, as every launch exit did. */
	void applyLaunch(boolean applyFirstInstall, boolean offline, Callable<Boolean> needsWork) {
		try {
			launch.run(applyFirstInstall, offline, needsWork);
		} finally {
			close();
		}
	}

	void loadModpack() throws Exception {
		projectionLoader.loadModpack();
	}

	public void removeOrDeactivate(boolean deactivation, String modpackName, Runnable released, Runnable removed) {
		inGame(released, () -> remove(deactivation ? ModpackApply.RemovalKind.DEACTIVATION : ModpackApply.RemovalKind.REMOVAL, modpackName, released, removed));
	}

	@Override
	public void close() {
		gate.set(null);
		apply.close();
		ScreenManager.restore();
	}

	/** Plans and presents one switch or rollback; returns whether a review preview took the screen. */
	boolean select(Callable<Optional<ModpackApply.Prepared>> plan, String modpackName, Runnable released, boolean alwaysPreview) throws Exception {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		resetForNewPreview();
		Optional<ModpackApply.Prepared> planned = plan.call();
		if (planned.isEmpty() || apply.isCancelled()) {
			closeAndRelease(released);
			return false;
		}
		ModpackApply.Prepared prepared = planned.get();
		PackSession.Review review = review(prepared);
		if (!alwaysPreview && !switchNeedsPreview(prepared)) {
			applySwitch(review, prepared, false, released);
			return false;
		}
		if (confirm(prepared, modpackName, () -> inGame(released, () -> applySwitch(review, prepared, true, released)), () -> closeAndRelease(released))) return true;
		closeAndRelease(released);
		return false;
	}

	/** A switch previews only for a jar it would write without the launch consent, or for a local mod it would leave behind. */
	boolean switchNeedsPreview(ModpackApply.Prepared plan) {
		if (plan.update() == null) return ApplyPolicy.switchNeedsPreview(false, 0, false, false);
		try {
			UpdatePreview preview = apply.preview(plan);
			return ApplyPolicy.switchNeedsPreview(true, apply.sources().planUnverifiedJarCount(preview.plan()), launchWritesUnverified(), !preview.unownedLocalMods().isEmpty());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private void applySwitch(PackSession.Review review, ModpackApply.Prepared prepared, boolean reviewed, Runnable released) throws Exception {
		Outcome outcome = commit(review, null, new ModpackApply.Consent(reviewed && archiveLocalMods, reviewed ? launchConsent : null),
				reviewed ? PackSession.Confirmation.ACCEPT_UNVERIFIED : PackSession.Confirmation.ACCEPT,
				approved -> commitApproved(approved, UpdateType.SELECT, e -> apply.isCancelled()));
		if (outcome == null) return;
		if (outcome.result() == Result.NO_RESTART) completeWithoutRestart(outcome.applied());
		if (outcome.result() == Result.FAILED) closeAndRelease(released);
		else close();
	}

	private void remove(ModpackApply.RemovalKind kind, String modpackName, Runnable released, Runnable removed) throws Exception {
		ModpackApply.Prepared prepared = apply.planRemoval(kind, modpackName);
		PackSession.Review review = review(prepared);
		boolean shown = confirm(prepared, modpackName, () -> inGame(released, () -> {
			Outcome outcome = commit(review, null, ModpackApply.Consent.APPROVE, PackSession.Confirmation.ACCEPT,
					approved -> commitApproved(approved, UpdateType.UPDATE, e -> false));
			if (outcome == null) return;
			close();
			boolean navigate = removed != null && outcome.result() == Result.NO_RESTART;
			ScreenManager.clientThread(() -> {
				if (released != null) released.run();
				if (navigate) removed.run();
			});
		}), () -> closeAndRelease(released));
		if (!shown) closeAndRelease(released);
	}

	private UpdateOutcome reactivate() throws Exception {
		return select(apply::planSwitch, apply.modpackName(), null, true) ? UpdateOutcome.REVIEW_OPENED : UpdateOutcome.INCOMPLETE;
	}

	private ModpackJsons.ModpackContentFields storedTarget() throws IOException {
		PendingUpdateView pending = PendingUpdateView.observe(storage);
		ModpackJsons.ModpackContentFields committed = new ClientGenerationStore(storage).readActiveTarget().map(SelectedModpackTarget::flatTarget).orElse(null);
		return pending.installed(committed);
	}

	private Outcome commitApproved(ModpackApply.Prepared approved, UpdateType deferredRestart, Predicate<Throwable> quiet) {
		return runCommit(() -> apply.apply(approved), false, deferredRestart, quiet);
	}

	private Outcome runCommit(Callable<ModpackApply.Applied> call, boolean silentCorrection, UpdateType deferredRestart, Predicate<Throwable> quiet) {
		try {
			ModpackApply.Applied applied = call.call();
			ApplyPolicy.RestartPlan restart = restartPlan(applied, silentCorrection);
			if (restart.demand() == RestartDemand.NONE) return new Outcome(Result.NO_RESTART, applied);
			if (!applied.changelogs().changedOrRemovedPaths().isEmpty()) SessionUpdateState.markAppliedContentNotLoaded();
			LOGGER.info("Update applied with in-game restart demand {}; asking the player to restart", restart.demand());
			LOGGER.info("Restart required because: {}", applied.restartReasons());
			ScreenManager.restart(restart.type(), applied.changelogs());
			return new Outcome(Result.RESTART_ASKED, applied);
		} catch (UpdateDeferredException e) {
			UpdateRecovery.handoffToHelper(e);
			if (!quiet.test(e)) new ReLauncher(deferredRestart, apply.lastChangelogs()).restart(false);
			return new Outcome(Result.DEFERRED, null);
		} catch (MissingGenerationContentException e) {
			try {
				BootRecovery.forgetUnresolvableModpack(storage, e);
				return new Outcome(Result.FORGOTTEN, null);
			} catch (IOException recoveryFailure) {
				recoveryFailure.addSuppressed(e);
				fail(recoveryFailure, quiet);
				return new Outcome(Result.FAILED, null);
			}
		} catch (Exception e) {
			fail(e, quiet);
			return new Outcome(Result.FAILED, null);
		}
	}

	/** The one preview payload builder: every flow states only its name, its screen actions, and what continue/cancel do. */
	private PreviewPayload previewPayload(ModpackApply.Prepared plan, String modpackName, ReviewConsent actions, Runnable continueAction, Runnable cancelAction) throws IOException {
		UpdatePreview preview = apply.preview(plan);
		if (plan.update() == null) return PreviewPayload.storageRemoval(preview, modpackName, apply.joinOrigin(), actions, continueAction, cancelAction);
		boolean updateOrRollback = preview.mode() == UpdatePreview.Mode.UPDATE || preview.mode() == UpdatePreview.Mode.ROLLBACK;
		int unverifiedPlanJarCount = updateOrRollback ? apply.sources().planUnverifiedJarCount(preview.plan()) : 0;
		return PreviewPayload.review(preview, modpackName, apply.joinOrigin(), unverifiedPlanJarCount, plan.target(), apply.sources().unverifiedSelectedJarPaths(),
				apply.sources().selectedJarSourceCounts(), launchWritesUnverified(), apply.sources().unreachableProviders(), actions, continueAction, cancelAction);
	}

	boolean confirm(ModpackApply.Prepared prepared, String modpackName, Runnable onConfirm, Runnable onCancel) throws IOException {
		return ScreenManager.preview(previewPayload(prepared, modpackName, reviewConsent(), () -> executor().execute(onConfirm), onCancel));
	}

	private void inGame(Runnable released, Body body) {
		executor().execute(() -> {
			try {
				body.run();
			} catch (Exception e) {
				close();
				if (released != null) ScreenManager.clientThread(released);
				if (!apply.isCancelled()) showUpdateFailure(e);
			}
		});
	}

	private void closeAndRelease(Runnable released) {
		close();
		if (released != null) ScreenManager.clientThread(released);
	}

	private void fail(Exception e, Predicate<Throwable> quiet) {
		if (quiet.test(e)) LOGGER.info("Modpack apply was aborted by the player");
		else showUpdateFailure(e);
	}

	boolean launchWritesUnverified() {
		SelectedModpackTarget target = apply.targetOrNull();
		return target != null && LaunchApplyState.allowsUnverifiedLaunchWrites(storage, target.manifest().modpackId());
	}

	/** The in-game restart plan; a silent correction keeps only a required restart. */
	ApplyPolicy.RestartPlan restartPlan(ModpackApply.Applied applied, boolean silentCorrection) {
		ApplyPolicy.RestartPlan inGame = ApplyPolicy.inGameRestartPlan(applied.installKind(), applied.restartReasons(), applied.changelogs().changedOrRemovedPaths());
		if (inGame.demand() == RestartDemand.NONE) updateLoopDetector.clear();
		return !silentCorrection || inGame.demand() == RestartDemand.REQUIRED ? inGame : ApplyPolicy.silentCorrectionRestart(inGame);
	}

	private void setFirstInstallLocalModCleanup(boolean archive) {
		if (installKind != InstallKind.FIRST_INSTALL || !reviewActive()) return;
		existingMods = archive ? ExistingMods.archive(firstInstallLocalModPaths) : ExistingMods.keep();
	}

	private void setLocalModCleanup(boolean archive) {
		archiveLocalMods = archive;
	}

	private boolean localModArchive() {
		return archiveLocalMods;
	}

	private void setLaunchWritesUnverified(boolean allowed) {
		launchConsent = allowed;
	}

	/** A new review starts from keep and the stored consent; an earlier dialog's answer is never written by this one. */
	void resetForNewPreview() {
		archiveLocalMods = false;
		if (installKind != InstallKind.FIRST_INSTALL) launchConsent = null;
	}

	Boolean stagedLaunchConsent() {
		return launchConsent;
	}

	ExistingMods existingMods() {
		return existingMods;
	}

	InstallKind installKind() {
		return installKind;
	}

	boolean isCancelledByPlayer() {
		return apply.isCancelled();
	}

	boolean abortedByPlayer(Throwable cause) {
		return isCancelledByPlayer() || CertificateTrustCancelledException.is(cause) || Throwables.findCause(cause, InterruptedException.class) != null;
	}

	private void cancelConfirmation() {
		if (cancelReview()) close();
	}

	private ReviewPayload payload() {
		long uncached;
		try {
			uncached = apply.remainingSelectedBytes();
		} catch (IOException e) {
			LOGGER.warn("Cannot measure the first-install download cost", e);
			uncached = -1;
		}
		SelectedModpackTarget target = apply.target();
		return new ReviewPayload(target, catalogue(target), patchNotes(target), apply.joinOrigin(), apply.sources().unverifiedSelectedJarPaths(),
				apply.sources().selectedJarSourceCounts(), List.copyOf(firstInstallLocalModPaths), uncached < 0 ? OptionalLong.empty() : OptionalLong.of(uncached), existingMods.keepExisting(),
				launchConsent != null ? launchConsent : launchWritesUnverified(), apply.sources().unreachableProviders(), reviewConsent());
	}

	private ChangeSet catalogue(SelectedModpackTarget target) {
		return ChangeSet.catalogue(target.manifest(), ChangeSet.Kind.ADDED, target.selection().selectedGroups()).withReferences(apply.sources()::mainPageUrlsForCatalogue);
	}

	private List<JournalEntry> patchNotes(SelectedModpackTarget target) {
		try {
			return new PackMirror(storage).journalEntries(target.manifest().modpackId());
		} catch (IOException e) {
			LOGGER.warn("Journal mirror is unreadable; first-install history is unavailable", e);
			return List.of();
		}
	}

	/**
	 * Opens the first-install review: scans the loader-visible mods for the cleanup consent, installs the review, and
	 * shows the welcome screen. The caller has already established that the pack has no local state.
	 */
	void beginFirstInstallReview() throws IOException, InterruptedException {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		installKind = InstallKind.FIRST_INSTALL;
		LOGGER.info("First-time install; scanning existing mods before the review screen");
		apply.sources().startSourceFetch();
		if (apply.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		firstInstallLocalModPaths = ExistingMods.scan(storage);
		existingMods = ExistingMods.archive(firstInstallLocalModPaths);
		launchConsent = null;
		if (apply.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		review();
		ScreenManager.welcome(payload());
	}

	/** The player's explicit answer to the unverified jar gate. */
	enum Confirmation {
		ACCEPT, ACCEPT_UNVERIFIED
	}

	enum CancelOutcome {
		CANCELLED_REVIEW, CANCELLED_IDLE, IGNORED
	}

	/** One review the player may confirm; its plan is absent until a first-install confirmed flow plans it. */
	static final class Review {
		private volatile ModpackApply.Prepared plan;
		private final AtomicBoolean confirmed = new AtomicBoolean();

		private Review(ModpackApply.Prepared plan) {
			this.plan = plan;
		}

		ModpackApply.Prepared plan() {
			return plan;
		}
	}

	@FunctionalInterface
	interface CommitAction<T> {
		T run(ModpackApply.Prepared approved) throws Exception;
	}

	private final AtomicReference<Object> gate = new AtomicReference<>();

	Review review() {
		return install(null);
	}

	Review review(ModpackApply.Prepared plan) {
		return install(plan);
	}

	private Review install(ModpackApply.Prepared plan) {
		Review next = new Review(plan);
		while (true) {
			Object current = gate.get();
			if (current == STARTED) throw new IllegalStateException("The modpack commit already began");
			if (gate.compareAndSet(current, next)) return next;
		}
	}

	Review currentReview() {
		return gate.get() instanceof Review review ? review : null;
	}

	boolean reviewActive() {
		return gate.get() instanceof Review review && !review.confirmed.get();
	}

	boolean reviewClosed() {
		return gate.get() == null;
	}

	boolean isStarted() {
		return gate.get() == STARTED;
	}

	/**
	 * Claims the review, optionally plans, records consent, crosses the commit gate, and runs the action. Returns null
	 * when the review was already confirmed, replaced, cancelled, or refuses an unverified jar without an explicit
	 * acknowledgement; the action never runs in those cases.
	 */
	<T> T commit(Review review, Callable<ModpackApply.Prepared> preparation, ModpackApply.Consent consent, Confirmation confirmation, CommitAction<T> action) throws Exception {
		ModpackApply.Prepared plan = preparation == null ? review.plan() : null;
		if (preparation == null) {
			if (!stillCurrent(review)) return null;
			if (!allowsUnverified(plan, consent, confirmation)) return refuseUnverified();
		}
		if (!claim(review)) return null;
		if (preparation != null) {
			plan = preparation.call();
			if (plan == null) throw new IllegalStateException("The modpack review has no plan to commit");
			review.plan = plan;
			if (!stillCurrent(review)) return null;
			if (!allowsUnverified(plan, consent, confirmation)) return refuseUnverified();
		}
		ModpackApply.Prepared approved = apply.consent(plan, consent);
		review.plan = approved;
		if (!stillCurrent(review)) return null;
		if (!gate.compareAndSet(review, STARTED)) return null;
		return action.run(approved);
	}

	private boolean claim(Review review) {
		if (gate.get() != review) return false;
		return review.confirmed.compareAndSet(false, true);
	}

	private boolean stillCurrent(Review review) {
		return gate.get() == review && !apply.isCancelled();
	}

	private boolean allowsUnverified(ModpackApply.Prepared plan, ModpackApply.Consent consent, Confirmation confirmation) {
		if (plan == null || !apply.sources().planWritesUnverifiedJar(plan.plan())) return true;
		if (confirmation == Confirmation.ACCEPT_UNVERIFIED) return true;
		return consent != null && Boolean.TRUE.equals(consent.launchWritesUnverified());
	}

	private static <T> T refuseUnverified() {
		LOGGER.warn("Refusing to commit an unverified jar without an explicit acknowledgement");
		return null;
	}

	/** Cancels the current review or the idle session; a started commit is a durable fact and refuses the cancel. */
	CancelOutcome cancel() {
		while (true) {
			Object current = gate.get();
			if (current == STARTED) {
				LOGGER.info("Ignoring modpack update cancellation because the commit already began");
				return CancelOutcome.IGNORED;
			}
			if (gate.compareAndSet(current, null)) {
				if (!apply.cancelFromPlayer()) return CancelOutcome.IGNORED;
				return current instanceof Review ? CancelOutcome.CANCELLED_REVIEW : CancelOutcome.CANCELLED_IDLE;
			}
		}
	}

	/** Drops an open review without cancelling the engine; an executing review refuses. */
	boolean cancelReview() {
		while (true) {
			Object current = gate.get();
			if (current == STARTED || !(current instanceof Review)) return false;
			if (gate.compareAndSet(current, null)) return true;
		}
	}

	static void showUpdateFailure(Exception e) {
		ScreenManager.failure(FailureRequest.of(e, "automodpack.error.update", FailureCategory.UPDATE, FailureDestination.CURRENT_SCREEN, null));
	}

	static void completeWithoutRestart(ModpackApply.Applied applied) {
		if (!applied.changelogs().changedOrRemovedPaths().isEmpty()) SessionUpdateState.markAppliedContentNotLoaded();
		ScreenManager.completeWithoutRestart();
	}
}
