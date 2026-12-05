package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.PendingUpdateView;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * The one in-game and launch session over {@link ModpackApply}: each flow plans, previews, and commits through the same
 * three steps, while the launch path keeps its own gate and restart tail.
 */
public class ModpackUpdater implements AutoCloseable {
	private static final Logger LOGGER = LogManager.getLogger(ModpackUpdater.class);
	private static final String LAUNCH_FAILURE = "Failed to apply the selected modpack; no projection changes were made outside the existing transaction guarantees";

	/** The update engine's background pool: one daemon-thread pool for flow, review, and controller dispatch on the client; the transport keeps its own. */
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

		static Source stored(String modpackId, boolean mayAskUser) {
			return new Source(null, null, modpackId, mayAskUser);
		}

		public static Source offline() {
			return new Source(null, null, null, false);
		}
	}

	enum Result {
		NO_RESTART, RESTART_ASKED, DEFERRED, FORGOTTEN, FAILED
	}

	record Outcome(Result result, ModpackApply.Applied applied) {}

	/** What the launch flow does with one resolution. */
	enum LaunchAction {
		APPLY, REUSE_ACTIVE, WAIT_FOR_REVIEW, SKIP_NO_TARGET, SKIP_MANUAL_VERSION, SKIP_UNVERIFIED_JARS
	}

	record LaunchDecision(LaunchAction action, ModpackApply.Prepared prepared) {}

	@FunctionalInterface
	private interface Body {
		void run() throws Exception;
	}

	private final ModpackApply apply;
	private final ClientStorage storage;
	private final ProjectionLoader projectionLoader;
	private final ReviewSession review;

	public ModpackUpdater(ClientStorage storage, ModpackLoaderService modpackLoader, SelectedModpackTarget target, Source source) {
		this.apply = ModpackApply.open(target, storage, source.connection(), source.transport(), source.storedModpackId(), source.storedMayAskUser(), modpackLoader);
		this.storage = storage;
		this.projectionLoader = new ProjectionLoader(storage, this::storedTarget, modpackLoader);
		this.review = new ReviewSession(this, apply, storage);
	}

	/** The review this session drives; package-visible so the state machine tests drive the same instance the session does. */
	ReviewSession reviewSession() {
		return review;
	}

	/** The actions and live polls a review-backed screen may drive; the seam type, backed by this session's review. */
	ReviewConsent reviewConsent() {
		return review.reviewConsent();
	}

	public void cancelFromPlayer() {
		review.cancelFromPlayer();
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
			if (showWaitingScreen) ScreenManager.waiting(review::cancelFromPlayer);

			SelectedModpackTarget target = apply.target();
			if (!new ClientGenerationStore(storage).hasLocalState(target.manifest().modpackId())) {
				review.beginFirstInstallReview();
				return UpdateOutcome.REVIEW_OPENED;
			}
			if (storage.readActiveState() == null || !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)) return reactivate();
			return review.startUpdate();
		} catch (UpdateDeferredException e) {
			Changelogs changelogs = apply.lastChangelogs();
			close();
			if (review.isCancelledByPlayer()) return UpdateOutcome.INCOMPLETE;
			UpdateRecovery.handoffToHelper(e);
			new ReLauncher(UpdateType.UPDATE, changelogs).restart(false);
			return UpdateOutcome.INCOMPLETE;
		} catch (Exception e) {
			close();
			if (review.abortedByPlayer(e)) return UpdateOutcome.INCOMPLETE;
			showUpdateFailure(e);
			return UpdateOutcome.INCOMPLETE;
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
			Outcome outcome = commit(approved, ModpackApply.RestartMode.IN_GAME_SILENT_CORRECTION, UpdateType.UPDATE, e -> false);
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
		switch (decision.action()) {
			case APPLY -> {
				long start = System.currentTimeMillis();
				ModpackApply.Prepared approved = apply.consent(decision.prepared(), ModpackApply.Consent.APPROVE);
				ModpackApply.Applied applied = apply.apply(approved);
				if (applyFirstInstall) apply.rememberLaunchConsent();
				apply.recordLaunchApplyReceipt(applied.changelogs());
				ModpackApply.RestartPlan restart = apply.restartPlan(applied, ModpackApply.RestartMode.LAUNCH);
				LOGGER.info("Launch apply completed; restart demand: {} Took: {}ms", restart.demand(), System.currentTimeMillis() - start);
				restartAfterLaunchApply(applied, restart);
			}
			case REUSE_ACTIVE -> {
				if (applyFirstInstall) apply.rememberLaunchConsent();
				if (decision.prepared() != null) recordStandardModsFingerprint(storage);
			}
			case WAIT_FOR_REVIEW, SKIP_NO_TARGET, SKIP_MANUAL_VERSION, SKIP_UNVERIFIED_JARS -> {
			}
		}
	}

	/** One launch resolution before a plan exists: wait for the welcome, reuse the installed projection, or plan and decide. */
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
		return decideLaunch(apply.planUpdate(null, ExistingMods.NONE, false, false), trustedBootstrap);
	}

	/** One launch resolution with the plan in hand: skip what this boot cannot write, reuse an unchanged projection, or apply. */
	private LaunchDecision decideLaunch(ModpackApply.Prepared prepared, boolean trustedBootstrap) throws IOException {
		SelectedModpackTarget target = prepared.target();
		if (prepared.plan().restartReasons().contains(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH)) {
			LOGGER.warn(
					"Launch apply skipped: the selected pack needs Minecraft {} ({}) and this launcher cannot switch versions automatically - join the server in-game to sync it, then set the instance's version manually",
					target.flatTarget().mcVersion, target.flatTarget().loader);
			return new LaunchDecision(LaunchAction.SKIP_MANUAL_VERSION, prepared);
		}
		if (apply.sources().planWritesUnverifiedJar(prepared.plan()) && !trustedBootstrap && !apply.launchWritesUnverified()) {
			LOGGER.warn("Launch apply aborted: unverified jars will not be written during preload; leaving the live pack unchanged");
			return new LaunchDecision(LaunchAction.SKIP_UNVERIFIED_JARS, prepared);
		}
		if (prepared.installKind() == InstallKind.INSTALLED && !apply.requiresReconciliation(prepared)) {
			LOGGER.info("Launch apply reused the active projection");
			return new LaunchDecision(LaunchAction.REUSE_ACTIVE, prepared);
		}
		return new LaunchDecision(LaunchAction.APPLY, prepared);
	}

	/** The one launch restart tail: relaunch at preload when the applied plan needs it, with the loop guard. */
	private void restartAfterLaunchApply(ModpackApply.Applied applied, ModpackApply.RestartPlan restart) {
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

	/** Switches an installed generation, reusing local objects and connecting only when the selected target needs more. */
	public static void switchInstalled(ClientStorage storage, PackDocument record, SelectionIntent expectedSelection, SelectionIntent targetSelection, String modpackName, Runnable released,
			ModpackLoaderService modpackLoader) {
		executor().execute(() -> {
			ModpackUpdater updater = null;
			try {
				SelectedModpackTarget target = SelectedModpackTarget.prepare(record, expectedSelection, targetSelection, ClientPlatform.effective(targetSelection));
				updater = new ModpackUpdater(storage, modpackLoader, target, Source.stored(target.manifest().modpackId(), true));
				updater.switchTo(modpackName, released);
			} catch (Exception e) {
				if (updater != null) updater.close();
				ScreenManager.clientThread(released);
				showUpdateFailure(e);
			}
		});
	}

	/** Rolls the active pack back to one journal generation, reconstructed offline from the mirror and CAS. */
	public static void rollbackInstalled(ClientStorage storage, String modpackId, JournalEntry entry, String modpackName, Runnable released, ModpackLoaderService modpackLoader) {
		executor().execute(() -> {
			ModpackUpdater updater = null;
			try {
				ClientGenerationStore generations = new ClientGenerationStore(storage);
				PackDocument record = generations.document(modpackId, entry);
				SelectionIntent appliedSelection = generations.appliedSelection(modpackId).orElse(null);
				SelectionIntent desiredSelection = storage.selections().get(modpackId).orElse(null);
				SelectionIntent targetSelection = desiredSelection == null ? SelectionIntent.DEFAULTS : desiredSelection;
				SelectedModpackTarget target = SelectedModpackTarget.prepare(record, appliedSelection, targetSelection, ClientPlatform.effective(targetSelection));
				updater = new ModpackUpdater(storage, modpackLoader, target, Source.offline());
				updater.rollbackTo(modpackName, released);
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
		ModpackApply.RemovalKind kind = deactivation ? ModpackApply.RemovalKind.DEACTIVATION : ModpackApply.RemovalKind.REMOVAL;
		inGame(released, () -> remove(kind, modpackName, released, removed));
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
		review.confirmationClosed();
		apply.close();
		ScreenManager.restore();
	}

	private void switchTo(String modpackName, Runnable released) {
		inGame(released, () -> select(apply::planSwitch, modpackName, released, false));
	}

	private void rollbackTo(String modpackName, Runnable released) {
		inGame(released, () -> select(apply::planRollback, modpackName, released, true));
	}

	/** Plans and presents one switch or rollback; returns whether a review preview took the screen. */
	private boolean select(Callable<Optional<ModpackApply.Prepared>> plan, String modpackName, Runnable released, boolean alwaysPreview) throws Exception {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		review.resetLocalModCleanup();
		Optional<ModpackApply.Prepared> planned = plan.call();
		if (planned.isEmpty() || apply.isCancelled()) {
			closeAndRelease(released);
			return false;
		}
		ModpackApply.Prepared prepared = planned.get();
		if (!alwaysPreview && !apply.switchNeedsPreview(prepared)) {
			applySwitch(prepared, false, released);
			return false;
		}
		if (confirm(prepared, modpackName, () -> inGame(released, () -> applySwitch(prepared, true, released)), () -> closeAndRelease(released))) return true;
		closeAndRelease(released);
		return false;
	}

	private void applySwitch(ModpackApply.Prepared prepared, boolean reviewed, Runnable released) throws Exception {
		Boolean launchConsent = reviewed ? review.stagedLaunchConsent() : null;
		boolean archive = reviewed && review.localModArchive();
		ModpackApply.Prepared approved = apply.consent(prepared, new ModpackApply.Consent(archive, launchConsent));
		Outcome outcome = commit(approved, ModpackApply.RestartMode.IN_GAME, UpdateType.SELECT, e -> apply.isCancelled());
		if (outcome.result() == Result.NO_RESTART) completeWithoutRestart(outcome.applied());
		if (outcome.result() == Result.FAILED) closeAndRelease(released);
		else close();
	}

	private void remove(ModpackApply.RemovalKind kind, String modpackName, Runnable released, Runnable removed) throws Exception {
		ModpackApply.Prepared prepared = apply.planRemoval(kind, modpackName);
		boolean shown = confirm(prepared, modpackName, () -> inGame(released, () -> removeConfirmed(prepared, released, removed)), () -> closeAndRelease(released));
		if (!shown) closeAndRelease(released);
	}

	private void removeConfirmed(ModpackApply.Prepared prepared, Runnable released, Runnable removed) throws Exception {
		ModpackApply.Prepared approved = apply.consent(prepared, ModpackApply.Consent.APPROVE);
		Outcome outcome = commit(approved, ModpackApply.RestartMode.IN_GAME, UpdateType.UPDATE, e -> false);
		close();
		boolean navigate = removed != null && outcome.result() == Result.NO_RESTART;
		ScreenManager.clientThread(() -> {
			if (released != null) released.run();
			if (navigate) removed.run();
		});
	}

	private UpdateOutcome reactivate() throws Exception {
		return select(apply::planSwitch, getModpackName(), null, true) ? UpdateOutcome.REVIEW_OPENED : UpdateOutcome.INCOMPLETE;
	}

	private String getModpackName() {
		return apply.modpackName();
	}

	private ModpackJsons.ModpackContentFields storedTarget() throws IOException {
		PendingUpdateView pending = PendingUpdateView.observe(storage);
		ModpackJsons.ModpackContentFields committed = new ClientGenerationStore(storage).readActiveTarget().map(SelectedModpackTarget::flatTarget).orElse(null);
		return pending.installed(committed);
	}

	Outcome commit(ModpackApply.Prepared approved, ModpackApply.RestartMode mode, UpdateType deferredRestart, Predicate<Throwable> quiet) {
		try {
			ModpackApply.Applied applied = apply.apply(approved);
			ModpackApply.RestartPlan restart = apply.restartPlan(applied, mode);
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

	boolean confirm(ModpackApply.Prepared prepared, String modpackName, Runnable onConfirm, Runnable onCancel) throws IOException {
		AtomicBoolean armed = new AtomicBoolean(true);
		return ScreenManager.preview(apply.previewPayload(prepared, modpackName, review.reviewConsent(), () -> {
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
			apply.reconcileStaging();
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
}
