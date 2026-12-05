package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Objects;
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

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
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
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.PendingUpdateView;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.RestartPolicy;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdateLoopDetector;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePreview;
import pl.skidam.automodpack_core.update.UpdateReviewPolicy;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * The one in-game and launch session over {@link ModpackApply}: each flow plans, previews, and commits through the same
 * three steps, while the launch path keeps its own gate and restart tail. It also owns the review's one decision: OPEN
 * awaits the player, APPROVED is the yes while the plan prepares, STARTED is the point of no return, CANCELLED ends
 * without applying. The OPEN compare-and-set rejects a second confirm click, and STARTED refuses a late cancel.
 */
public class ModpackUpdater implements AutoCloseable {
	private static final Logger LOGGER = LogManager.getLogger(ModpackUpdater.class);
	private static final String LAUNCH_FAILURE = "Failed to apply the selected modpack; no projection changes were made outside the existing transaction guarantees";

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

	/** The restart the flow should execute; {@code suppressed} is the loop guard's verdict for a preload relaunch. */
	record RestartPlan(RestartDemand demand, UpdateType type, boolean suppressed) {}

	/** How the flow will use the restart plan; the mode is the flow's only restart choice. */
	enum RestartMode {
		LAUNCH,
		IN_GAME,
		/** A join-time write-back of drifted projection bytes: the running game read the pack's copies, so only a required restart stands. */
		IN_GAME_SILENT_CORRECTION
	}

	enum LaunchAction {
		APPLY, REUSE_ACTIVE, WAIT_FOR_REVIEW, SKIP_NO_TARGET, SKIP_MANUAL_VERSION, SKIP_UNVERIFIED_JARS
	}

	record LaunchDecision(LaunchAction action, ModpackApply.Prepared prepared) {}

	private enum Decision {
		OPEN, APPROVED, STARTED, CANCELLED
	}

	@FunctionalInterface
	private interface Body {
		void run() throws Exception;
	}

	private final ModpackApply apply;
	private final ClientStorage storage;
	private final ProjectionLoader projectionLoader;
	private final UpdateLoopDetector updateLoopDetector;
	private final AtomicReference<Decision> decision = new AtomicReference<>();
	private InstallKind installKind = InstallKind.INSTALLED;
	private Set<String> firstInstallLocalModPaths = Set.of();
	private ExistingMods existingMods = ExistingMods.NONE;
	private boolean archiveLocalMods;
	private Boolean launchConsent;

	public ModpackUpdater(ClientStorage storage, ModpackLoaderService modpackLoader, SelectedModpackTarget target, Source source) {
		this.apply = ModpackApply.open(target, storage, source.connection(), source.transport(), source.storedModpackId(), source.storedMayAskUser(), modpackLoader);
		this.storage = storage;
		this.projectionLoader = new ProjectionLoader(storage, this::storedTarget, modpackLoader);
		this.updateLoopDetector = UpdateLoopDetector.forRestart(storage);
	}

	/** The actions and live polls a review-backed screen may drive; the seam type, backed by this session. */
	ReviewConsent reviewConsent() {
		return new ReviewConsent(this::setFirstInstallLocalModCleanup, this::setLocalModCleanup, this::localModArchive, this::startConfirmedUpdate, this::reselectAndPreview,
				this::setLaunchWritesUnverified, this::cancelConfirmation, this::cancelFromPlayer, this::reviewActive, this::reviewClosed, apply.sources()::sourceAvailability);
	}

	public void cancelFromPlayer() {
		if (decision.get() == Decision.STARTED) {
			LOGGER.info("Ignoring modpack update cancellation because the commit already began");
			return;
		}
		if (!apply.cancelFromPlayer()) return;
		LOGGER.info("Modpack update cancelled by the player");
		if (decision.compareAndSet(Decision.OPEN, Decision.CANCELLED)) close();
		else decision.compareAndSet(Decision.APPROVED, Decision.CANCELLED);
	}

	public void attachAndSync() {
		requestAttach();
		processModpackUpdate(true);
	}

	public void requestAttach() {
		apply.requestAttach();
	}

	public enum UpdateOutcome {
		/** A first-install welcome or a review preview took the screen; completion belongs to that flow now. */
		REVIEW_OPENED,
		/** The update applied inline; nothing is pending and the pack is current. */
		APPLIED,
		/** Cancelled by the player, deferred to a restart, or failed; the wait episode is settled. */
		INCOMPLETE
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

	/** The player pressed continue on a review or welcome; the plan it approved is the only plan that may commit. */
	void startConfirmedUpdate() {
		if (!decision.compareAndSet(Decision.OPEN, Decision.APPROVED)) return;
		ScreenManager.waiting(this::cancelFromPlayer);
		executor().execute(this::startUpdate);
	}

	void reselectAndPreview(SelectionIntent intent) {
		if (!reviewActive()) throw new IllegalStateException("Modpack review is no longer open");
		apply.reselectTarget(intent);
		apply.discardCurrent();
		if (installKind == InstallKind.FIRST_INSTALL) {
			ScreenManager.welcome(payload());
			return;
		}
		ScreenManager.waiting(this::cancelFromPlayer);
		executor().execute(this::startUpdate);
	}

	private UpdateOutcome startUpdate() {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		decision.compareAndSet(null, Decision.OPEN);
		Decision current = decision.get();
		if ((current != Decision.OPEN && current != Decision.APPROVED) || isCancelledByPlayer()) {
			close();
			return UpdateOutcome.INCOMPLETE;
		}
		try {
			apply.requireLiveConnection();
			resetForNewPreview();
			if (isCancelledByPlayer()) return UpdateOutcome.INCOMPLETE;
			apply.sources().startSourceFetch();
			if (isCancelledByPlayer()) return UpdateOutcome.INCOMPLETE;
			ModpackApply.Prepared prepared = apply.planUpdate(installKind, installKind == InstallKind.FIRST_INSTALL ? existingMods : ExistingMods.NONE, true, false);
			if (isCancelledByPlayer()) return UpdateOutcome.INCOMPLETE;
			if (installKind == InstallKind.FIRST_INSTALL || !needsReview(prepared)) {
				if (!start()) return UpdateOutcome.INCOMPLETE;
				return applyApproved(apply.consent(prepared, new ModpackApply.Consent(false, launchConsent)));
			}
			Runnable continueAction = () -> {
				if (!decision.compareAndSet(Decision.OPEN, Decision.APPROVED)) return;
				try {
					ModpackApply.Prepared approved = apply.consent(prepared, new ModpackApply.Consent(archiveLocalMods, launchConsent));
					if (start()) applyApproved(approved);
				} catch (Exception e) {
					if (!isCancelledByPlayer()) failed(e);
				}
			};
			Runnable cancelAction = () -> {
				if (apply.isCurrent(prepared)) apply.discardCurrent();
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

	/** Moves an open or approved review past the point of no return; a cancelled review never commits. */
	private boolean start() {
		Decision current = decision.get();
		return current == Decision.OPEN ? decision.compareAndSet(Decision.OPEN, Decision.STARTED) : current == Decision.APPROVED && decision.compareAndSet(Decision.APPROVED, Decision.STARTED);
	}

	/** Whether the plan needs a player review: a missing projection or any plan impact. */
	private boolean needsReview(ModpackApply.Prepared plan) {
		if (plan.installKind() == InstallKind.FIRST_INSTALL) return true;
		boolean planImpact = plan.plan().hasWork() || !plan.plan().conflicts().isEmpty() || !plan.plan().restartReasons().isEmpty()
				|| !Objects.equals(plan.plan().plannedClientConfig(), plan.update() == null ? null : plan.update().logicalConfig());
		ModpackJsons.ModpackContentFields installed = plan.installed();
		if (installed != null && !planImpact) return false;
		var installedTarget = installed == null ? null : PackTarget.fromFlat(installed);
		return UpdateReviewPolicy.requiresPlayerReview(false, installedTarget, plan.plan().packTarget(), planImpact);
	}

	private UpdateOutcome applyApproved(ModpackApply.Prepared prepared) {
		if (isCancelledByPlayer()) {
			close();
			return UpdateOutcome.INCOMPLETE;
		}
		try {
			long start = System.currentTimeMillis();
			Outcome outcome = commit(prepared, RestartMode.IN_GAME, UpdateType.UPDATE, this::abortedByPlayer);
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
			new ClientGenerationStore(storage).detachOnDeclinedAdvance(target.manifest().modpackId(), target.document().contentToken());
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
			ModpackApply.Prepared approved = apply.consent(prepared, ModpackApply.Consent.APPROVE);
			Outcome outcome = commit(approved, RestartMode.IN_GAME_SILENT_CORRECTION, UpdateType.UPDATE, e -> false);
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

	/**
	 * Applies the selected pack during launch. Preload has no review screen. The plan's restart reasons are the
	 * authority: a deferred transaction restarts for the detached helper. First install waits for in-game review unless
	 * {@code applyFirstInstall} is set (trusted bootstrap). Offline skips the live-connection guard because the target
	 * was resolved from local storage; acquisition still fails loudly when content is missing locally.
	 */
	void applyLaunch(boolean applyFirstInstall, boolean offline, Callable<Boolean> needsWork) {
		runAtLaunch(() -> launchApply(applyFirstInstall, offline, needsWork));
	}

	private void launchApply(boolean applyFirstInstall, boolean offline, Callable<Boolean> needsWork) throws Exception {
		LaunchDecision decision = launchDecision(applyFirstInstall, offline, needsWork);
		if (decision.action() == LaunchAction.APPLY) {
			long start = System.currentTimeMillis();
			ModpackApply.Prepared approved = apply.consent(decision.prepared(), ModpackApply.Consent.APPROVE);
			ModpackApply.Applied applied = apply.apply(approved);
			if (applyFirstInstall) rememberLaunchConsent();
			recordLaunchApplyReceipt(applied.changelogs());
			RestartPlan restart = restartPlan(applied, RestartMode.LAUNCH);
			LOGGER.info("Launch apply completed; restart demand: {} Took: {}ms", restart.demand(), System.currentTimeMillis() - start);
			restartAfterLaunchApply(applied, restart);
		} else if (decision.action() == LaunchAction.REUSE_ACTIVE) {
			if (applyFirstInstall) rememberLaunchConsent();
			if (decision.prepared() != null) recordStandardModsFingerprint(storage);
		}
		apply.reconcileStaging();
	}

	/** One launch resolution: wait for the welcome, reuse the installed projection, or plan and decide. */
	LaunchDecision launchDecision(boolean trustedBootstrap, boolean offline, Callable<Boolean> needsWork) throws Exception {
		SelectedModpackTarget target = apply.targetOrNull();
		if (target == null) {
			LOGGER.info("Skipping launch apply because no resolved target is available");
			return new LaunchDecision(LaunchAction.SKIP_NO_TARGET, null);
		}
		if (!offline) apply.requireLiveConnection();
		boolean firstInstall = !new ClientGenerationStore(storage).hasLocalState(target.manifest().modpackId());
		if (firstInstall && !trustedBootstrap) {
			apply.preacquire();
			LOGGER.info("Launch apply is waiting for first-install review");
			return new LaunchDecision(LaunchAction.WAIT_FOR_REVIEW, null);
		}
		if (!firstInstall && launchCanReuse(needsWork)) {
			LOGGER.info("Launch apply reused the active projection");
			return new LaunchDecision(LaunchAction.REUSE_ACTIVE, null);
		}
		apply.sources().startSourceFetch();
		ModpackApply.Prepared prepared = apply.planUpdate(null, ExistingMods.NONE, false, false);
		if (prepared.plan().restartReasons().contains(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH)) {
			LOGGER.warn(
					"Launch apply skipped: the selected pack needs Minecraft {} ({}) and this launcher cannot switch versions automatically - join the server in-game to sync it, then set the instance's version manually",
					target.flatTarget().mcVersion, target.flatTarget().loader);
			return new LaunchDecision(LaunchAction.SKIP_MANUAL_VERSION, prepared);
		}
		if (apply.sources().planWritesUnverifiedJar(prepared.plan()) && !trustedBootstrap && !launchWritesUnverified()) {
			LOGGER.warn("Launch apply aborted: unverified jars will not be written during preload; leaving the live pack unchanged");
			return new LaunchDecision(LaunchAction.SKIP_UNVERIFIED_JARS, prepared);
		}
		if (prepared.installKind() == InstallKind.INSTALLED && !needsReview(prepared)) {
			LOGGER.info("Launch apply reused the active projection");
			return new LaunchDecision(LaunchAction.REUSE_ACTIVE, prepared);
		}
		return new LaunchDecision(LaunchAction.APPLY, prepared);
	}

	/** One launch restart tail: relaunch at preload when the applied plan needs it, with the loop guard. */
	private void restartAfterLaunchApply(ModpackApply.Applied applied, RestartPlan restart) {
		if (restart.demand() != RestartDemand.REQUIRED) {
			LOGGER.info("Launch apply needs no restart at preload; hot-loading the fresh pack in this boot");
			return;
		}
		if (restart.suppressed()) {
			PreloadErrors.error(LOGGER, "Automatic restart loop detected. AutoModpack already requested two rapid restarts for the same correction state.");
			LOGGER.error("Corrections were applied but still require a restart: {}", applied.restartReasons());
			LOGGER.error("Another automatic restart was suppressed. The modpack may not be fully active; inspect the surrounding logs and report recurring issues at https://github.com/Skidamek/AutoModpack/issues");
			if (!applied.changelogs().changedOrRemovedPaths().isEmpty()) SessionUpdateState.markAppliedContentNotLoaded();
			return;
		}
		LOGGER.info("Restart required because: {}", applied.restartReasons());
		new ReLauncher(restart.type(), applied.changelogs()).restart(true);
	}

	public static void switchInstalled(ClientStorage storage, PackDocument record, SelectionIntent expectedSelection, SelectionIntent targetSelection, String modpackName, Runnable released,
			ModpackLoaderService modpackLoader) {
		background(() -> SelectedModpackTarget.prepare(record, expectedSelection, targetSelection, ClientPlatform.effective(targetSelection)), storage, modpackLoader,
				new Source(null, null, record.manifest().modpackId(), true), updater -> updater.select(updater.apply::planSwitch, modpackName, released, false), released);
	}

	public static void rollbackInstalled(ClientStorage storage, String modpackId, JournalEntry entry, String modpackName, Runnable released, ModpackLoaderService modpackLoader) {
		background(() -> {
			ClientGenerationStore generations = new ClientGenerationStore(storage);
			SelectionIntent desired = storage.selections().get(modpackId).orElse(null);
			SelectionIntent targetSelection = desired == null ? SelectionIntent.DEFAULTS : desired;
			return SelectedModpackTarget.prepare(generations.document(modpackId, entry), generations.appliedSelection(modpackId).orElse(null), targetSelection,
					ClientPlatform.effective(targetSelection));
		}, storage, modpackLoader, Source.offline(), updater -> updater.select(updater.apply::planRollback, modpackName, released, true), released);
	}

	private interface TargetSource {
		SelectedModpackTarget get() throws Exception;
	}

	@FunctionalInterface
	private interface Flow {
		void run(ModpackUpdater updater) throws Exception;
	}

	private static void background(TargetSource target, ClientStorage storage, ModpackLoaderService modpackLoader, Source source, Flow flow, Runnable released) {
		executor().execute(() -> {
			ModpackUpdater updater = null;
			try {
				updater = new ModpackUpdater(storage, modpackLoader, target.get(), source);
				flow.run(updater);
			} catch (Exception e) {
				if (updater != null) updater.close();
				ScreenManager.clientThread(released);
				showUpdateFailure(e);
			}
		});
	}

	void loadModpack() throws Exception {
		projectionLoader.loadModpack();
	}

	public void removeOrDeactivate(boolean deactivation, String modpackName, Runnable released, Runnable removed) {
		inGame(released, () -> remove(deactivation ? ModpackApply.RemovalKind.DEACTIVATION : ModpackApply.RemovalKind.REMOVAL, modpackName, released, removed));
	}

	static void showUpdateFailure(Exception e) {
		ScreenManager.failure(FailureRequest.of(e, "automodpack.error.update", FailureCategory.UPDATE, FailureDestination.CURRENT_SCREEN, null));
	}

	static void completeWithoutRestart(ModpackApply.Applied applied) {
		if (!applied.changelogs().changedOrRemovedPaths().isEmpty()) SessionUpdateState.markAppliedContentNotLoaded();
		ScreenManager.completeWithoutRestart();
	}

	@Override
	public void close() {
		decision.compareAndSet(Decision.OPEN, Decision.CANCELLED);
		decision.compareAndSet(Decision.APPROVED, Decision.CANCELLED);
		apply.close();
		ScreenManager.restore();
	}

	/** Plans and presents one switch or rollback; returns whether a review preview took the screen. */
	private boolean select(Callable<Optional<ModpackApply.Prepared>> plan, String modpackName, Runnable released, boolean alwaysPreview) throws Exception {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		resetForNewPreview();
		Optional<ModpackApply.Prepared> planned = plan.call();
		if (planned.isEmpty() || apply.isCancelled()) {
			closeAndRelease(released);
			return false;
		}
		ModpackApply.Prepared prepared = planned.get();
		if (!alwaysPreview && !switchNeedsPreview(prepared)) {
			applySwitch(prepared, false, released);
			return false;
		}
		if (confirm(prepared, modpackName, () -> inGame(released, () -> applySwitch(prepared, true, released)), () -> closeAndRelease(released))) return true;
		closeAndRelease(released);
		return false;
	}

	/** A switch previews only for a jar it would write without the launch consent, or for a local mod it would leave behind. */
	private boolean switchNeedsPreview(ModpackApply.Prepared plan) {
		if (plan.update() == null) return false;
		try {
			UpdatePreview preview = apply.preview(plan);
			return apply.sources().planUnverifiedJarCount(preview.plan()) > 0 && !launchWritesUnverified() || !preview.unownedLocalMods().isEmpty();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private void applySwitch(ModpackApply.Prepared prepared, boolean reviewed, Runnable released) throws Exception {
		Outcome outcome = commit(apply.consent(prepared, new ModpackApply.Consent(reviewed && archiveLocalMods, reviewed ? launchConsent : null)), RestartMode.IN_GAME, UpdateType.SELECT,
				e -> apply.isCancelled());
		if (outcome.result() == Result.NO_RESTART) completeWithoutRestart(outcome.applied());
		if (outcome.result() == Result.FAILED) closeAndRelease(released);
		else close();
	}

	private void remove(ModpackApply.RemovalKind kind, String modpackName, Runnable released, Runnable removed) throws Exception {
		ModpackApply.Prepared prepared = apply.planRemoval(kind, modpackName);
		boolean shown = confirm(prepared, modpackName, () -> inGame(released, () -> {
			Outcome outcome = commit(apply.consent(prepared, ModpackApply.Consent.APPROVE), RestartMode.IN_GAME, UpdateType.UPDATE, e -> false);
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

	Outcome commit(ModpackApply.Prepared approved, RestartMode mode, UpdateType deferredRestart, Predicate<Throwable> quiet) {
		try {
			ModpackApply.Applied applied = apply.apply(approved);
			RestartPlan restart = restartPlan(applied, mode);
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
		return PreviewPayload.review(preview, modpackName, apply.joinOrigin(), unverifiedPlanJarCount, plan.target(), apply.sources().unverifiedSelectedJarPaths(), launchWritesUnverified(),
				apply.sources().unreachableProviders(), actions, continueAction, cancelAction);
	}

	boolean confirm(ModpackApply.Prepared prepared, String modpackName, Runnable onConfirm, Runnable onCancel) throws IOException {
		AtomicBoolean armed = new AtomicBoolean(true);
		return ScreenManager.preview(previewPayload(prepared, modpackName, reviewConsent(), () -> {
			if (!armed.compareAndSet(true, false)) return;
			executor().execute(() -> {
				if (!apply.isCurrent(prepared)) return;
				onConfirm.run();
			});
		}, onCancel));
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

	static void recordStandardModsFingerprint(ClientStorage storage) {
		try {
			storage.writeStandardModsFingerprint(standardModsFingerprint(storage));
		} catch (IOException e) {
			LOGGER.debug("Could not persist standard mods fingerprint", e);
		}
	}

	private boolean standardModsUnchanged() {
		try {
			String recorded = storage.standardModsFingerprint();
			return !recorded.isEmpty() && recorded.equals(standardModsFingerprint(storage));
		} catch (IOException | RuntimeException e) {
			return false;
		}
	}

	private static String standardModsFingerprint(ClientStorage storage) throws IOException {
		Path modsDir = storage.modsDirectory();
		if (!Files.isDirectory(modsDir, LinkOption.NOFOLLOW_LINKS)) return HashUtils.sha1("empty");
		StringBuilder sb = new StringBuilder();
		try (var stream = Files.list(modsDir)) {
			for (Path path : stream.sorted().toList()) {
				if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
				var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
				sb.append(path.getFileName()).append('\0').append(attrs.size()).append('\0').append(attrs.lastModifiedTime().toMillis()).append('\n');
			}
		}
		return HashUtils.sha1(sb.toString());
	}

	boolean launchWritesUnverified() {
		SelectedModpackTarget target = apply.targetOrNull();
		return target != null && LaunchApplyState.allowsUnverifiedLaunchWrites(storage, target.manifest().modpackId());
	}

	private void rememberLaunchConsent() {
		SelectedModpackTarget target = apply.targetOrNull();
		if (target != null) LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, target.manifest().modpackId(), true);
	}

	private void recordLaunchApplyReceipt(Changelogs changelogs) {
		SelectedModpackTarget target = apply.targetOrNull();
		if (target != null && !changelogs.changedOrRemovedPaths().isEmpty()) LaunchApplyState.recordUnseenApply(storage, target.manifest().modpackId());
	}

	RestartPlan restartPlan(ModpackApply.Applied applied, RestartMode mode) {
		Set<String> changedPaths = applied.changelogs().changedOrRemovedPaths();
		if (mode == RestartMode.LAUNCH) {
			RestartDemand demand = RestartPolicy.atPreload(applied.restartReasons(), canAbsorbStandardModsMutations(applied));
			return new RestartPlan(demand, launchRestartType(applied.installKind(), applied.restartReasons()), demand == RestartDemand.REQUIRED && suppressRestart(applied));
		}
		RestartPlan inGame = inGameRestart(applied, changedPaths);
		return mode == RestartMode.IN_GAME || inGame.demand() == RestartDemand.REQUIRED ? inGame : new RestartPlan(RestartDemand.NONE, inGame.type(), false);
	}

	private RestartPlan inGameRestart(ModpackApply.Applied applied, Set<String> changedPaths) {
		RestartDemand demand = RestartPolicy.inGame(applied.restartReasons(), changedPaths);
		if (demand == RestartDemand.NONE) updateLoopDetector.clear();
		return new RestartPlan(demand, inGameRestartType(applied.installKind(), applied.restartReasons()), false);
	}

	/**
	 * Launch restart type: a first install reads as a full download even though the fresh pack also matches
	 * {@code SELECTED_MODPACK}; only a later changed selection counts as a select.
	 */
	static UpdateType launchRestartType(InstallKind installKind, Set<UpdatePlan.RestartReason> reasons) {
		return installKind == InstallKind.FIRST_INSTALL ? UpdateType.FULL : reasons.contains(UpdatePlan.RestartReason.SELECTED_MODPACK) ? UpdateType.SELECT : UpdateType.UPDATE;
	}

	/**
	 * In-game restart type: an explicit stable pack selection outranks a full download because the player chose it; that
	 * is the opposite priority of {@link #launchRestartType}, and both orderings are load-bearing.
	 */
	private static UpdateType inGameRestartType(InstallKind installKind, Set<UpdatePlan.RestartReason> reasons) {
		return reasons.contains(UpdatePlan.RestartReason.SELECTED_MODPACK) ? UpdateType.SELECT : installKind == InstallKind.FIRST_INSTALL ? UpdateType.FULL : UpdateType.UPDATE;
	}

	private static boolean canAbsorbStandardModsMutations(ModpackApply.Applied applied) {
		Environment environment = Environment.installed();
		return Environment.isPrelaunching() && environment != null && environment.runsBeforeModsDiscovery() && !applied.touchedStandardEarlyServiceMod();
	}

	/** Records the restart and answers whether the loop guard suppresses this one; a read failure restarts once without suppression. */
	private boolean suppressRestart(ModpackApply.Applied applied) {
		try {
			return updateLoopDetector.evaluateAndRecord(stateFingerprint(applied)).decision() == UpdateLoopDetector.Decision.SUPPRESS;
		} catch (IOException e) {
			// Past the commit boundary a failed read cannot unapply the correction; the loud log is the receipt and the
			// restart proceeds, this once without loop suppression.
			PreloadErrors.error(LOGGER, "Cannot track rapid modpack restarts because the correction or loop state is unreadable; restarting without loop suppression", e);
			return false;
		}
	}

	private String stateFingerprint(ModpackApply.Applied applied) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = storage.readActiveState();
		String contentToken = state == null ? "none" : state.contentToken;
		List<String> reasonIds = applied.restartReasons().stream().map(Enum::name).toList();
		return String.join("\n", storage.activeDirectory().toAbsolutePath().normalize().toString(), contentToken, String.join(",", reasonIds));
	}

	private boolean launchCanReuse(Callable<Boolean> needsWork) throws Exception {
		return !hasPendingProjectionWork() && !isDetachedActive() && standardModsUnchanged() && !needsWork.call();
	}

	private boolean isDetachedActive() {
		try {
			var active = storage.readActiveState();
			return active == null || active.detached;
		} catch (IOException e) {
			return true;
		}
	}

	private boolean hasPendingProjectionWork() {
		return Files.exists(storage.transactionFile(), LinkOption.NOFOLLOW_LINKS)
				|| Files.exists(storage.repairJournalFile(), LinkOption.NOFOLLOW_LINKS)
				|| !ProjectionAvailability.stateStanding(storage.gameDirectory()).none();
	}

	/**
	 * The launch apply harness: a deferred transaction takes the launch deferred restart, missing generation content
	 * forgets the pack through the shared boot recovery instead of a launch failure, a failure goes to the launch
	 * failure handling, and every exit hot-loads the active projection and closes.
	 */
	private void runAtLaunch(Body body) {
		try {
			body.run();
		} catch (UpdateDeferredException e) {
			UpdateRecovery.handoffToHelper(e);
			new ReLauncher(UpdateType.UPDATE, apply.lastChangelogs()).restart(true);
		} catch (MissingGenerationContentException e) {
			try {
				BootRecovery.forgetUnresolvableModpack(storage, e);
			} catch (IOException recoveryFailure) {
				recoveryFailure.addSuppressed(e);
				PreloadErrors.error(LOGGER, LAUNCH_FAILURE, recoveryFailure);
			}
		} catch (Exception e) {
			PreloadErrors.error(LOGGER, LAUNCH_FAILURE, e);
		} finally {
			try {
				projectionLoader.loadSelectedActiveProjection();
			} catch (Exception e) {
				PreloadErrors.error(LOGGER, "Failed to load the active modpack projection after launch apply", e);
			}
			close();
		}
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
	private void resetForNewPreview() {
		archiveLocalMods = false;
		if (installKind != InstallKind.FIRST_INSTALL) launchConsent = null;
	}

	void resetLaunchConsent() {
		launchConsent = null;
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

	boolean reviewActive() {
		return decision.get() == Decision.OPEN;
	}

	boolean reviewClosed() {
		return decision.get() == Decision.CANCELLED;
	}

	boolean isCancelledByPlayer() {
		return apply.isCancelled();
	}

	boolean abortedByPlayer(Throwable cause) {
		return isCancelledByPlayer() || CertificateTrustCancelledException.is(cause) || Throwables.findCause(cause, InterruptedException.class) != null;
	}

	private void cancelConfirmation() {
		if (!decision.compareAndSet(Decision.OPEN, Decision.CANCELLED)) return;
		close();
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
		return new ReviewPayload(target, catalogue(target), patchNotes(target), apply.joinOrigin(), apply.sources().unverifiedSelectedJarPaths(), List.copyOf(firstInstallLocalModPaths),
				uncached < 0 ? OptionalLong.empty() : OptionalLong.of(uncached), existingMods.keepExisting(), launchConsent != null ? launchConsent : launchWritesUnverified(),
				apply.sources().unreachableProviders(), reviewConsent());
	}

	private ChangeSet catalogue(SelectedModpackTarget target) {
		return ChangeSet.catalogue(target.manifest(), ChangeSet.Kind.ADDED, target.selection().selectedGroups()).withReferences(apply.sources()::mainPageUrlsForCatalogue);
	}

	private List<JournalEntry> patchNotes(SelectedModpackTarget target) {
		try {
			return new ClientGenerationStore(storage).journalEntries(target.manifest().modpackId());
		} catch (IOException e) {
			LOGGER.warn("Journal mirror is unreadable; first-install history is unavailable", e);
			return List.of();
		}
	}

	/**
	 * Opens the first-install review: scans the loader-visible mods for the cleanup consent, arms the decision, and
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
		if (!decision.compareAndSet(null, Decision.OPEN)) throw new IllegalStateException("Modpack confirmation is already active");
		ScreenManager.welcome(payload());
	}
}
