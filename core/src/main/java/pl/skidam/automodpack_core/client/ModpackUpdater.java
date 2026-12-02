package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.client.RestartDecision.ApplyResult;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.SourceCounts;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientProjectionView;
import pl.skidam.automodpack_core.update.ClientRuntimeStore;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.RestartPolicy;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdateLoopDetector;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePreview;
import pl.skidam.automodpack_core.utils.DownloadSource;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.WorkStatus;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The update engine facade: the one construction point for storage, loaders, the transfer client, and the review, and
 * the driver of the sync, switch, and lifecycle flows. The player-facing review lives in {@link ReviewSession}; the
 * apply machinery and every restart decision stay here.
 */
public class ModpackUpdater implements AutoCloseable {
	private static final Logger LOGGER = LogManager.getLogger(ModpackUpdater.class);

	/** The update engine's background pool: one daemon-thread pool for flow, review, and controller dispatch on the client; the transport keeps its own. */
	private static final ExecutorService APP_EXECUTOR = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "automodpack-update");
		t.setDaemon(true);
		return t;
	});

	/** The app's client-side background pool. */
	public static ExecutorService executor() {
		return APP_EXECUTOR;
	}

	private Changelogs changelogs = new Changelogs();
	private final ModpackLoaderService modpackLoader;
	boolean fullDownload = false;
	private SelectedModpackTarget selectedTarget;
	private ModpackJsons.ModpackContentFields serverModpackContent;
	private final ConnectionJsons.ConnectionInfo connectionInfo;
	private final PackTransport transport;
	private final AtomicBoolean closed = new AtomicBoolean();
	private final UpdateLoopDetector updateLoopDetector;
	private final ClientStorage storage;
	private final PlatformCache platformCache;
	private final ClientUpdatePlanBuilder planBuilder;
	private final SourceCatalogue sourceCatalogue;
	private final ProjectionLoader projectionLoader;
	private final ModpackObjectAcquisition objectAcquisition;
	private final AtomicReference<UpdateAttempt> attempt = new AtomicReference<>();
	private final ReviewSession review;
	private final LifecycleFlow lifecycle;
	/**
	 * The attaching intent of an explicitly requested sync. Detachment ends only through this intent: an applied plan
	 * clears the flag inside the commit, and a requested sync that finds nothing to apply clears it on its early exit.
	 * Detachment is declared by explicit entry points; nothing else ever clears it.
	 */
	private boolean attaching;

	private String getModpackName() {
		return serverModpackContent.modpackName;
	}

	SelectedModpackTarget getSelectedTarget() {
		return Objects.requireNonNull(selectedTarget, "Selected modpack target is unavailable");
	}

	/** The selected target's objects the local store still misses, after counting the sources already available locally. */
	private Set<ModpackJsons.ModpackContentFields.ModpackContentItem> missingSelectedTargetObjects() throws IOException {
		if (selectedTarget == null || serverModpackContent == null) throw new IOException("Selected modpack target is unavailable");
		try (var cache = FileCache.open(storage.fileCacheFile())) {
			return objectAcquisition.missingTargetObjects(selectedTarget.flatTarget(), cache, ClientProjectionView.observe(storage));
		}
	}

	/** Returns whether the selected installed target needs an authenticated object-transfer session. */
	boolean requiresSelectedTargetDownload() throws IOException {
		return !missingSelectedTargetObjects().isEmpty();
	}

	/** The selected target's remaining wire cost: missing objects minus finished staging slices. */
	long uncachedSelectedTargetBytes() throws IOException {
		return ModpackUtils.remainingUncachedBytes(missingSelectedTargetObjects(), storage);
	}

	ConnectionJsons.ConnectionInfo connectionInfo() {
		return connectionInfo;
	}

	ModpackJsons.ModpackContentFields storedTarget() throws IOException {
		return ClientProjectionView.observe(storage).target();
	}

	/** Applies a new group selection to the installed target on an explicit review reselect. */
	void reselectTarget(SelectionIntent intent) {
		Objects.requireNonNull(intent, "intent");
		SelectedModpackTarget current = getSelectedTarget();
		SelectedModpackTarget replacement = SelectedModpackTarget.prepare(current.document(), current.expectedPriorIntent(), intent, ClientPlatform.effective(intent));
		selectedTarget = replacement;
		serverModpackContent = replacement.flatTarget();
	}

	/** The actions and live polls a review-backed screen may drive; the seam type, backed by this engine's review. */
	ReviewConsent reviewConsent() {
		return review.reviewConsent();
	}

	/** Selected jar paths of the selected target without a Modrinth/CurseForge hash hit. */
	List<String> unverifiedSelectedJarPaths() {
		return review.unverifiedSelectedJarPaths();
	}

	/** Platforms the source lookup could not reach, so the screen can offer a retry instead of a silent miss. */
	Set<DownloadSource.Provider> unreachableProviders() {
		return sourceCatalogue.unreachableProviders();
	}

	/** Jar counts by lookup source over the selected target; the lookup settles before review screens open. */
	SourceCounts selectedJarSourceCounts() {
		return sourceCatalogue.selectedJarSourceCounts(getSelectedTarget());
	}

	/** Minecraft join target as `host:port`, or "" when this engine has no live connection. */
	String joinOrigin() {
		return review.joinOrigin();
	}

	/** True when the plan would write a gated jar that has no first-party hit. */
	int planUnverifiedJarCount(UpdatePlan plan) {
		return review.planUnverifiedJarCount(plan);
	}

	boolean planWritesUnverifiedJar(UpdatePlan plan) {
		return review.planWritesUnverifiedJar(plan);
	}

	/** Stops the in-flight update work after the player backed out of the preparing screen. */
	public void cancelFromPlayer() {
		review.cancelFromPlayer();
	}

	/**
	 * Builds the switch plan for an installed generation, acquiring selected objects when necessary, or returns null
	 * when the desired state already is the applied one - a saved desire equal to the installed projection is the
	 * standard nothing-to-do answer, not an error. Identity compares the target against what the pointer says was
	 * applied, not against the target's own prior slot: a desire saved ahead of the installed projection is a pending
	 * switch. Intent equality ignores the platform override on purpose, so the applied intent's platform is compared
	 * separately: a platform-only rechoice changes the projection and must switch.
	 */
	UpdatePreview previewInstalledSwitch() throws Exception {
		if (selectedTarget == null || serverModpackContent == null) throw new IllegalStateException("Installed modpack target is unavailable");
		review.resetLocalModCleanup();
		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		boolean projectionPresent = active != null && Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS);
		SelectionIntent applied = new ClientGenerationStore(storage).appliedSelection(active == null ? selectedTarget.manifest().modpackId() : active.modpackId).orElse(null);
		if (projectionPresent && selectedTarget.manifest().modpackId().equals(active.modpackId)
				&& selectedTarget.document().contentToken().equals(active.contentToken)
				&& Objects.equals(applied, selectedTarget.selection().intent())
				&& Objects.equals(ClientPlatform.effective(applied), selectedTarget.platform()))
			return null;
		UpdateSession switchAttempt = beginUpdateAttempt();
		switchAttempt.prepare(true, true);
		return switchAttempt.preview(UpdateSession.InstalledTokenRule.ACTIVE_OR_MIRROR_HEAD);
	}

	/** Applies the last installed-generation switch plan through the normal atomic transaction executor. */
	void applyInstalledSwitch() throws Exception {
		UpdateAttempt current = attempt.get();
		if (!(current instanceof UpdateSession switchPlan) || selectedTarget == null) throw new IllegalStateException("Installed modpack switch was not prepared");
		// The preview's checkbox is the consent for the local mods that would otherwise stay beside the new pack.
		switchPlan.applyLocalModConsent(review.localModArchive());
		// The confirm click that reached this action is the review's consent; commit itself refuses an unapproved plan.
		switchPlan.approve();
		// The switch flow reports its failure through its own caller, so its failure handling carries the failure out of the harness.
		AtomicReference<Exception> propagated = new AtomicReference<>();
		runReviewedFlow(new ApplyFlow("Installed modpack switch", () -> new ReLauncher(UpdateType.SELECT, changelogs).restart(false), propagated::set, this::close),
				() -> restartAfterApply(commitFlow(switchPlan)));
		if (propagated.get() != null) throw propagated.get();
	}

	/**
	 * Applies the last prepared switch as a rollback to an older generation: detachment is declared before the commit so
	 * the published active state keeps the flag, making the rollback itself the declaration of local sovereignty.
	 */
	void applyGenerationRollback() throws Exception {
		if (selectedTarget == null) throw new IllegalStateException("Generation rollback was not prepared");
		UpdateAttempt current = attempt.get();
		if (!(current instanceof UpdateSession session)) throw new IllegalStateException("Installed modpack switch was not prepared");
		new ClientGenerationStore(storage).declareDetached(selectedTarget.manifest().modpackId());
		session.declareStateKind(ClientStateJournal.Kind.ROLLBACK);
		applyInstalledSwitch();
	}

	public ModpackUpdater(SelectedModpackTarget selectedTarget, ConnectionJsons.ConnectionInfo connectionInfo, Secrets.Secret secret, ClientStorage storage, ModpackLoaderService modpackLoader) {
		this(selectedTarget, connectionInfo, secret, storage, null, modpackLoader);
	}

	public ModpackUpdater(ConnectionJsons.ConnectionInfo connectionInfo, Secrets.Secret secret, ClientStorage storage, ModpackLoaderService modpackLoader) {
		this(null, connectionInfo, secret, storage, null, modpackLoader);
	}

	public ModpackUpdater(SelectedModpackTarget selectedTarget, ConnectionJsons.ConnectionInfo connectionInfo, Secrets.Secret secret, ClientStorage storage,
			PackTransport transport, ModpackLoaderService modpackLoader) {
		this.selectedTarget = selectedTarget;
		this.serverModpackContent = selectedTarget == null ? null : selectedTarget.flatTarget();
		this.connectionInfo = connectionInfo;
		this.storage = Objects.requireNonNull(storage, "storage");
		this.modpackLoader = Objects.requireNonNull(modpackLoader, "modpackLoader");
		this.platformCache = openPlatformCache(storage);
		this.planBuilder = new ClientUpdatePlanBuilder(this.storage, this.modpackLoader, Environment.current().loader());
		this.updateLoopDetector = UpdateLoopDetector.forRestart(storage);
		this.sourceCatalogue = new SourceCatalogue(() -> selectedTarget, this.platformCache);
		this.projectionLoader = new ProjectionLoader(this.storage, this::storedTarget, this.modpackLoader);
		this.transport = transport;
		AtomicBoolean playerCancelled = new AtomicBoolean();
		this.objectAcquisition = new ModpackObjectAcquisition(this.storage, this.platformCache, this.sourceCatalogue, this.planBuilder, this.connectionInfo, this.transport,
				playerCancelled, this::getModpackName, this::cancelFromPlayer, selectedTarget == null ? "" : selectedTarget.document().waitingMusicSha1());
		this.review = new ReviewSession(this, this.storage, this.sourceCatalogue, playerCancelled);
		this.lifecycle = new LifecycleFlow(this, this.storage, this.planBuilder, this.changelogs);
	}

	/** A session for one update attempt against the currently selected target, carrying this attempt's consent and attach intent. */
	private UpdateSession newSession() {
		return new UpdateSession(storage, planBuilder, objectAcquisition, sourceCatalogue, changelogs, connectionInfo, getSelectedTarget(), review.firstConnection(),
				review.existingMods(), attaching);
	}

	/** Replaces any in-flight attempt so prepare, review, and commit cannot drift across two sessions. */
	<T extends UpdateAttempt> T beginAttempt(T next) {
		UpdateAttempt previous = attempt.getAndSet(next);
		if (previous != null) previous.cancel();
		return next;
	}

	UpdateSession beginUpdateAttempt() {
		return beginAttempt(newSession());
	}

	RemovalAttempt requireRemoval(RemovalAttempt.Kind kind) {
		UpdateAttempt current = attempt.get();
		if (!(current instanceof RemovalAttempt removal) || removal.kind() != kind) throw new IllegalStateException("Modpack lifecycle action was not prepared");
		return removal;
	}

	private static PlatformCache openPlatformCache(ClientStorage storage) {
		try {
			return PlatformCache.open(storage.platformCacheFile());
		} catch (IOException e) {
			throw new IllegalStateException("Cannot open platform cache for " + storage.gameDirectory(), e);
		}
	}

	/** Trusted bootstrap install: apply the selected pack on this launch without a review screen. */
	void applyTrustedInstall() {
		applySelectedTargetWithoutReview(true, false);
	}

	/**
	 * Offline launch apply for an unreachable server: the resolved target is the stored active one, so the plan runs
	 * without the transfer-session guard and acquisition may only draw on local content. The normal launch-apply tails
	 * handle the restart demand, so force-copy corrections still land and are narrated like the online apply.
	 */
	void applyStoredTargetOffline() {
		applySelectedTargetWithoutReview(false, true);
	}

	/**
	 * Explicit attach of a detached pack: the player asked to sync to the server head, so the normal reviewed update
	 * runs and its commit dissolves the detachment. A declined or failed attach leaves the flag untouched.
	 */
	public void attachAndSync() {
		requestAttach();
		processModpackUpdate(true);
	}

	/** Declares the attaching intent of an explicitly requested sync; an attached pack simply stays attached. */
	public void requestAttach() {
		attaching = true;
	}

	/**
	 * Ends an explicitly requested sync that found nothing to apply; the commit is the sync's other exit. The clear is
	 * a no-op for a pack that was never detached, so every explicitly requested sync ends attached without branching.
	 */
	public void finishAttachWithoutChanges() throws IOException {
		if (selectedTarget == null || serverModpackContent == null) throw new IllegalStateException("Selected modpack target is unavailable");
		String modpackId = selectedTarget.manifest().modpackId();
		storage.setDetached(modpackId, false);
		try {
			new ClientGenerationStore(storage).reconcileProjectionOwnership();
		} catch (IOException e) {
			LOGGER.warn("Modpack {} is attached, but its projection files keep their private copies until the next sync re-links them", modpackId, e);
		}
		LOGGER.info("Modpack {} is attached again: syncing to the server's current generation", modpackId);
	}

	/** How an update attempt ended: a player-facing review took over the screen, the update applied inline, or nothing was applied. */
	public enum UpdateOutcome {
		/** A first-install welcome or a review preview took the screen; completion belongs to that flow now. */
		REVIEW_OPENED,
		/** The update applied inline; nothing is pending and the pack is current. */
		APPLIED,
		/** Cancelled by the player, deferred to a restart, or failed; the wait episode is settled. */
		INCOMPLETE
	}

	/**
	 * When {@code showWaitingScreen} is false a player-facing screen already owns the wait and shows its own busy state.
	 * Returns {@link UpdateOutcome#APPLIED} exactly when the update ran inline to completion; {@link
	 * UpdateOutcome#REVIEW_OPENED} when a player-facing flow took over (first-install welcome, or a review preview
	 * accepted for display); {@link UpdateOutcome#INCOMPLETE} when the flow was cancelled, deferred to a restart, or
	 * failed. A wait episode never outlives this call: a successor screen or {@link ScreenManager#restore()} settled it.
	 */
	public UpdateOutcome processModpackUpdate(boolean showWaitingScreen) {
		if (Environment.isPrelaunching()) {
			applySelectedTargetWithoutReview(false, false);
			return UpdateOutcome.APPLIED;
		}

		try {
			requireLiveConnection();
			if (showWaitingScreen) ScreenManager.waiting(review::cancelFromPlayer);

			if (selectedTarget == null || serverModpackContent == null) throw new IllegalStateException("Selected modpack target is unavailable");

			// Handle a modpack installed for the first time: the local-mod consent and group defaults only apply here
			if (!new ClientGenerationStore(storage).hasLocalState(selectedTarget.manifest().modpackId())) {
				review.beginFirstInstallReview();
				return UpdateOutcome.REVIEW_OPENED;
			} else if (storage.readActiveState() == null || !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)) {
				// Handle an installed modpack without an active projection: reactivate it through the reviewed switch plan
				return startInstalledSwitch(showWaitingScreen);
			} else {
				return review.startUpdate(showWaitingScreen);
			}
		} catch (UpdateDeferredException e) {
			close();
			if (review.isCancelledByPlayer()) return UpdateOutcome.INCOMPLETE;
			LOGGER.warn("Update transaction {} is waiting for the detached helper to release {}", e.getTransactionId(), e.getBlockedPath());
			UpdateRecovery.handoffToHelper();
			new ReLauncher(UpdateType.UPDATE, changelogs).restart(Environment.isPrelaunching());
			return UpdateOutcome.INCOMPLETE;
		} catch (Exception e) {
			close();
			if (review.abortedByPlayer(e)) return UpdateOutcome.INCOMPLETE;
			showUpdateFailure(e);
			return UpdateOutcome.INCOMPLETE;
		}
	}

	/**
	 * Applies the selected pack during launch. Preload has no review screen. The plan's restart reasons are the
	 * authority: copies or deletes in the standard mods folder, a loader-version swap, and the other restart reasons
	 * stop this process so the next launch sees the real {@code mods/} tree. Projection-only work loads in this process.
	 * A deferred transaction restarts for the detached helper. First install waits for in-game review unless
	 * {@code applyFirstInstall} is set (trusted bootstrap). Offline skips the live-connection guard because the target
	 * was resolved from local storage; acquisition still fails loudly when content is missing locally.
	 */
	private void applySelectedTargetWithoutReview(boolean applyFirstInstall, boolean offline) {
		runReviewedFlow(new ApplyFlow(offline ? "Offline launch apply" : "Launch apply", () -> new ReLauncher(UpdateType.UPDATE, changelogs).restart(true), e -> {
			LOGGER.error("Failed to apply the selected modpack; no projection changes were made outside the existing transaction guarantees", e);
			if (!Environment.isPrelaunching() && !review.abortedByPlayer(e)) showUpdateFailure(e);
		}, this::closeLaunchApply), () -> launchApply(applyFirstInstall, offline));
	}

	/** The launch apply's own steps: resolve the target, prepare without a preview, and commit the approved plan. */
	private void launchApply(boolean applyFirstInstall, boolean offline) throws Exception {
		if (selectedTarget == null || serverModpackContent == null) {
			LOGGER.info("Skipping launch apply because no resolved target is available");
			return;
		}
		if (!offline) requireLiveConnection();
		review.firstConnection(!new ClientGenerationStore(storage).hasLocalState(selectedTarget.manifest().modpackId()));
		review.resetLocalModConsent();
		review.resetLaunchConsent();
		if (review.firstConnection() && !applyFirstInstall) {
			try (var cache = FileCache.open(storage.fileCacheFile())) {
				objectAcquisition.acquireTargetObjects(selectedTarget.flatTarget(), cache, false);
			}
			LOGGER.info("Launch apply is waiting for first-install review");
			return;
		}
		if (!review.firstConnection() && canReuseCleanAttachedProjection()) {
			LOGGER.info("Launch apply reused the active projection");
			if (applyFirstInstall) rememberLaunchConsent();
			return;
		}
		long start = System.currentTimeMillis();
		sourceCatalogue.startSourceFetch();
		UpdateSession launch = beginUpdateAttempt();
		launch.prepare(false, false);
		if (launch.prepared().plan().restartReasons().contains(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH)) {
			LOGGER.warn(
					"Launch apply skipped: the selected pack needs Minecraft {} ({}) and this launcher cannot switch versions automatically - join the server in-game to sync it, then set the instance's version manually",
					serverModpackContent.mcVersion, serverModpackContent.loader);
			return;
		}
		if (review.planWritesUnverifiedJar(launch.prepared().plan()) && !launchMayWriteUnverified(applyFirstInstall)) {
			LOGGER.warn("Launch apply aborted: unverified jars will not be written during preload; leaving the live pack unchanged");
			return;
		}
		if (!review.firstConnection() && !launch.requiresReconciliation(storedTarget())) {
			LOGGER.info("Launch apply reused the active projection");
			if (applyFirstInstall) rememberLaunchConsent();
			recordStandardModsFingerprint();
			return;
		}
		launch.approve();
		ApplyResult applyResult = commitFlow(launch);
		if (applyFirstInstall) rememberLaunchConsent();
		rememberLaunchApplyReceipt();
		LOGGER.info("Launch apply completed; restart demand: {} Took: {}ms", RestartPolicy.atPreload(applyResult.restartReasons(), canAbsorbStandardModsMutations(applyResult)), System.currentTimeMillis() - start);
		finishLaunchApply(applyResult);
	}

	private static boolean canAbsorbStandardModsMutations(ApplyResult applyResult) {
		Environment environment = Environment.installed();
		return Environment.isPrelaunching() && environment != null && environment.runsBeforeModsDiscovery() && !applyResult.touchedStandardEarlyServiceMod();
	}

	private boolean canReuseCleanAttachedProjection() {
		try {
			if (selectedTarget == null) return false;
			if (Files.exists(storage.transactionFile(), LinkOption.NOFOLLOW_LINKS) || Files.exists(storage.repairJournalFile(), LinkOption.NOFOLLOW_LINKS)) return false;
			if (!Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)) return false;
			if (!ProjectionAvailability.stateStanding(storage.gameDirectory()).none()) return false;
			var active = storage.readActiveState();
			if (active == null || active.detached || active.selection == null) return false;
			if (!selectedTarget.manifest().modpackId().equals(active.modpackId)) return false;
			if (!selectedTarget.packTarget().contentToken().equals(active.contentToken)) return false;
			if (!selectedTarget.packTarget().policySha1().equals(active.manifestSha1)) return false;
			if (!selectedTarget.selection().intent().equals(active.selection.toIntent())) return false;
			String recorded = ClientRuntimeStore.readStandardModsFingerprint(storage);
			return !recorded.isEmpty() && recorded.equals(standardModsFingerprint());
		} catch (IOException | RuntimeException e) {
			return false;
		}
	}

	private void recordStandardModsFingerprint() {
		try {
			ClientRuntimeStore.writeStandardModsFingerprint(storage, standardModsFingerprint());
		} catch (IOException e) {
			LOGGER.debug("Could not persist standard mods fingerprint", e);
		}
	}

	private String standardModsFingerprint() throws IOException {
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

	private boolean launchMayWriteUnverified(boolean applyFirstInstall) {
		if (selectedTarget == null) return false;
		if (applyFirstInstall) return true;
		return LaunchApplyState.allowsUnverifiedLaunchWrites(storage, selectedTarget.manifest().modpackId());
	}

	private void rememberLaunchConsent() {
		LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, selectedTarget.manifest().modpackId(), true);
	}

	private void rememberLaunchApplyReceipt() {
		if (!Environment.isPrelaunching() || changelogs.changedOrRemovedPaths().isEmpty() || selectedTarget == null) return;
		LaunchApplyState.recordUnseenApply(storage, selectedTarget.manifest().modpackId());
	}

	/** Launch apply's close handling: hot-load the active projection when preloading, then close. */
	private void closeLaunchApply() {
		try {
			if (Environment.isPrelaunching()) projectionLoader.loadSelectedActiveProjection();
		} catch (Exception e) {
			LOGGER.error("Failed to load the active modpack projection after launch apply", e);
		}
		close();
	}

	private void finishLaunchApply(ApplyResult applyResult) {
		if (!Environment.isPrelaunching()) {
			restartAfterApply(applyResult);
			return;
		}
		if (RestartPolicy.atPreload(applyResult.restartReasons(), canAbsorbStandardModsMutations(applyResult)) != RestartDemand.REQUIRED) {
			LOGGER.info("Launch apply needs no restart at preload; hot-loading the fresh pack in this boot");
			return;
		}
		UpdateLoopDetector.Decision decision;
		try {
			decision = updateLoopDetector.evaluateAndRecord(RestartDecision.stateFingerprint(storage, applyResult)).decision();
		} catch (IOException e) {
			// Past the commit boundary a failed read cannot unapply the correction; the loud log is the receipt and
			// the restart proceeds, this once without loop suppression.
			LOGGER.error("Cannot track rapid modpack restarts because the correction or loop state is unreadable; restarting without loop suppression", e);
			decision = UpdateLoopDetector.Decision.RESTART;
		}
		if (decision == UpdateLoopDetector.Decision.SUPPRESS) {
			LOGGER.error("Automatic restart loop detected. AutoModpack already requested two rapid restarts for the same correction state.");
			LOGGER.error("Corrections were applied but still require a restart: {}", String.join(", ", applyResult.reasonDescriptions()));
			LOGGER.error("Another automatic restart was suppressed. The modpack may not be fully active; inspect the surrounding logs and report recurring issues at https://github.com/Skidamek/AutoModpack/issues");
			if (!changelogs.changedOrRemovedPaths().isEmpty()) SessionUpdateState.markAppliedContentNotLoaded();
			return;
		}
		LOGGER.info("Restart required because: {}", String.join(", ", applyResult.reasonDescriptions()));
		new ReLauncher(RestartDecision.launchRestartType(review.firstConnection(), applyResult.restartReasons()), changelogs).restart(true);
	}

	void loadModpack() throws Exception {
		projectionLoader.loadModpack();
	}

	public boolean requiresUpdateBeforeLogin(ModpackUtils.UpdateCheckResult result) throws Exception {
		if (result == null || result.requiresUpdate()) return true;
		if (storage.readActiveState() == null || !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)) return true;
		if (selectedTarget == null || serverModpackContent == null) throw new IllegalStateException("Selected modpack target is unavailable");
		return newSession().requiresUpdateBeforeLogin(result);
	}

	/** Removal and deactivation of the installed modpack: the lifecycle flow owns the dance, the facade is its construction point. */
	public void removeOrDeactivate(boolean deactivation, String modpackName, Runnable released, Runnable removed) {
		lifecycle.removeOrDeactivate(deactivation, modpackName, released, removed);
	}

	/**
	 * The one flow completion: the commit lands the attempt's planned config document on the engine, the same for every
	 * flow. The write lock spans the commit too, because the transaction's durable config write is part of the same
	 * critical section as the landing - a concurrent preference save must wait for it rather than interleave.
	 */
	ApplyResult commitFlow(UpdateAttempt attempt) throws Exception {
		ApplyResult result = storage.clientConfig().critical(writer -> {
			ApplyResult applied = attempt.commit();
			writer.land(attempt.plannedClientConfig());
			return applied;
		});
		// The confirm screens hand their answers here, so a cancelled dialog never grants anything and a confirmed one does.
		review.applyLaunchConsent();
		recordStandardModsFingerprint();
		return result;
	}

	/** The pending restart demand is satisfied: no restart was asked for, so the loop detector forgets the history. */
	void clearUpdateLoopDetector() {
		updateLoopDetector.clear();
	}

	/**
	 * Post-apply restart for a running game. {@link RestartPolicy#inGame} chooses required, offered, or none.
	 * Required and offered both open the restart screen with a way back; none returns to the multiplayer hub.
	 * File-changing applies mark content as not loaded so a failed join before a world exists can nudge a restart.
	 */
	void restartAfterApply(ApplyResult applyResult) {
		Set<String> paths = changelogs.changedOrRemovedPaths();
		if (!paths.isEmpty()) SessionUpdateState.markAppliedContentNotLoaded();
		RestartDemand demand = RestartPolicy.inGame(applyResult.restartReasons(), paths);
		if (demand == RestartDemand.NONE) {
			updateLoopDetector.clear();
			ScreenManager.completeWithoutRestart();
			return;
		}
		LOGGER.info("Update applied with in-game restart demand {}; asking the player to restart", demand);
		LOGGER.info("Restart required because: {}", String.join(", ", applyResult.reasonDescriptions()));
		ScreenManager.restart(RestartDecision.applyRestartType(fullDownload, applyResult.restartReasons()), changelogs);
	}

	/**
	 * Presents the switch plan for an installed modpack that has no active projection, instead of replaying the
	 * first-install flow. Returns true only when the preview was accepted for display.
	 */
	private UpdateOutcome startInstalledSwitch(boolean showWaitingScreen) {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		try {
			requireLiveConnection();
			if (showWaitingScreen) ScreenManager.waiting(review::cancelFromPlayer);
			UpdatePreview preview = previewInstalledSwitch();
			if (review.isCancelledByPlayer()) {
				close();
				return UpdateOutcome.INCOMPLETE;
			}
			UpdateAttempt switchAttempt = attempt.get();
			Runnable continueAction = () -> {
				try {
					if (attempt.get() != switchAttempt) return;
					applyInstalledSwitch();
				} catch (Exception e) {
					if (!review.abortedByPlayer(e)) showUpdateFailure(e);
				}
			};
			if (!ScreenManager.preview(previewPayload(preview, (Runnable) () -> executor().execute(continueAction), this::close))) {
				LOGGER.warn("Installed modpack switch preview could not be shown; leaving the client without an active modpack");
				close();
				return UpdateOutcome.INCOMPLETE;
			}
			return UpdateOutcome.REVIEW_OPENED;
		} catch (Exception e) {
			if (!review.abortedByPlayer(e)) showUpdateFailure(e);
			close();
			return UpdateOutcome.INCOMPLETE;
		}
	}

	/** Runs the reviewed plan's commit through the shared apply harness; the review drives it, the engine owns the tails. */
	ModpackUpdater.ApplyStatus applyApprovedPlan(UpdateSession reviewed, long start) {
		if (review.isCancelledByPlayer()) {
			close();
			return ApplyStatus.FAILED;
		}
		return runReviewedFlow(new ApplyFlow("Update", () -> {
			if (!review.isCancelledByPlayer()) new ReLauncher(UpdateType.UPDATE, changelogs).restart(Environment.isPrelaunching());
		}, e -> {
			if (review.abortedByPlayer(e)) LOGGER.info("Modpack update apply was aborted by the player");
			else showUpdateFailure(e);
		}, this::close), () -> {
			ApplyResult applyResult = commitFlow(reviewed);
			LOGGER.info("Update completed! Restart demand: {} Took: {}ms", RestartPolicy.inGame(applyResult.restartReasons(), changelogs.changedOrRemovedPaths()),
					System.currentTimeMillis() - start);
			restartAfterApply(applyResult);
		});
	}

	/** Drops slice directories whose sha1 is not in the selected target; acquired objects already deleted theirs on promote. */
	private void reconcileStaging() {
		try {
			Set<String> needed = new HashSet<>();
			if (selectedTarget != null && selectedTarget.flatTarget().list != null) {
				for (var item : selectedTarget.flatTarget().list) {
					if (item.sha1 != null && !item.sha1.isBlank()) needed.add(HashUtils.normalizeSha1(item.sha1));
				}
			}
			PartialResume.keepOnly(storage.stagingDirectory(), needed);
		} catch (IOException e) {
			LOGGER.warn("Could not drop unneeded download slices after the update", e);
		}
	}

	void requireLiveConnection() throws IOException {
		if (connectionInfo == null || !connectionInfo.isComplete()) throw new IOException("Modpack connection is unavailable");
		objectAcquisition.requireTransferSession();
	}

	/**
	 * The reviewed apply harness owning the shared tails of every flow once: a deferred transaction warns with the
	 * flow's name and takes the flow's deferred restart, missing generation content forgets the pack through the shared
	 * boot recovery instead of a flow failure, a failure goes to the flow's failure handling, and every exit closes
	 * through the flow's close handling. The body is the flow's own steps; the harness absorbs none of its decisions.
	 */
	private ApplyStatus runReviewedFlow(ApplyFlow flow, FlowBody body) {
		try {
			body.run();
			reconcileStaging();
			return ApplyStatus.APPLIED;
		} catch (UpdateDeferredException e) {
			LOGGER.warn("{} transaction {} is waiting for the detached helper to release {}", flow.name(), e.getTransactionId(), e.getBlockedPath());
			UpdateRecovery.handoffToHelper();
			flow.deferredRestart().run();
			return ApplyStatus.DEFERRED;
		} catch (MissingGenerationContentException e) {
			try {
				ClientLaunch.forgetUnresolvableModpack(storage, e);
				return ApplyStatus.APPLIED;
			} catch (IOException recoveryFailure) {
				recoveryFailure.addSuppressed(e);
				flow.failed().accept(recoveryFailure);
				return ApplyStatus.FAILED;
			}
		} catch (Exception e) {
			flow.failed().accept(e);
			return ApplyStatus.FAILED;
		} finally {
			flow.closed().run();
		}
	}

	/** The failure tail every flow shares: the player-facing update failure on the current screen. */
	static void showUpdateFailure(Exception e) {
		ScreenManager.failure(FailureRequest.of(e, "automodpack.error.update", FailureCategory.UPDATE, FailureDestination.CURRENT_SCREEN, null));
	}

	/** The pack's durable launch consent, as the screens' checkbox should show it; nothing resolved reads as refused. */
	public boolean launchWritesUnverified() {
		if (selectedTarget == null || serverModpackContent == null) return false;
		return LaunchApplyState.allowsUnverifiedLaunchWrites(storage, selectedTarget.manifest().modpackId());
	}

	/** Wraps a reviewable plan with this engine's review backing; the unverified-jar gate is precomputed, mode-gated. */
	PreviewPayload previewPayload(UpdatePreview preview, Runnable continueAction, Runnable cancelAction) {
		boolean updateOrRollback = preview.mode() == UpdatePreview.Mode.UPDATE || preview.mode() == UpdatePreview.Mode.ROLLBACK;
		int unverifiedPlanJarCount = updateOrRollback ? review.planUnverifiedJarCount(preview.plan()) : 0;
		return PreviewPayload.review(preview, getModpackName(), review.joinOrigin(), unverifiedPlanJarCount, getSelectedTarget(), review.unverifiedSelectedJarPaths(),
				sourceCatalogue.selectedJarSourceCounts(getSelectedTarget()), launchWritesUnverified(), sourceCatalogue.unreachableProviders(), review.reviewConsent(), continueAction, cancelAction);
	}

	boolean isCurrentAttempt(UpdateAttempt candidate) {
		return attempt.get() == candidate;
	}

	/** The review this engine drives; package-visible so the state machine tests drive the same instance the engine does. */
	ReviewSession reviewSession() {
		return review;
	}

	void interruptInFlight() {
		sourceCatalogue.cancelIfRunning();
		objectAcquisition.interrupt();
	}

	@Override
	public void close() {
		review.confirmationClosed();
		interruptInFlight();
		UpdateAttempt current = attempt.getAndSet(null);
		if (current != null) current.cancel();
		objectAcquisition.release();
		if (closed.compareAndSet(false, true)) {
			if (transport != null) transport.close();
			platformCache.close();
		}
		ScreenManager.restore();
	}

	enum ApplyStatus {
		APPLIED, DEFERRED, FAILED
	}

	/** One reviewed flow's own tail decisions, stated by the flow instead of absorbed into the harness. */
	private record ApplyFlow(String name, Runnable deferredRestart, Consumer<Exception> failed, Runnable closed) {}

	@FunctionalInterface
	private interface FlowBody {
		void run() throws Exception;
	}

}
