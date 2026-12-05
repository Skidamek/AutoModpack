package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.auth.ConnectionStore;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.ResolvedSelection;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.RestartPolicy;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdateLoopDetector;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePreview;
import pl.skidam.automodpack_core.update.UpdateReplanRequiredException;
import pl.skidam.automodpack_core.update.UpdateReviewPolicy;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The client apply engine: plan, one decision, preview, consent, commit, and the restart plan for an update, switch,
 * rollback, or removal. It owns no screen and no process; every flow turns its data into a screen, a relaunch, or an
 * exit. One prepared plan carries the consent it was approved under, so a review can never apply another plan's work.
 */
public final class ModpackApply implements AutoCloseable {
	private static final Logger LOGGER = LogManager.getLogger(ModpackApply.class);

	/** The two lifecycle mutations; removal drops the saved selection, deactivation keeps it. */
	enum RemovalKind {
		REMOVAL, DEACTIVATION
	}

	enum Decision {
		APPLY, REVIEW
	}

	/** The player's answers at the one consent moment; {@code launchWritesUnverified} null when the dialog was untouched. */
	record Consent(boolean archiveLocalMods, Boolean launchWritesUnverified) {
		static final Consent APPROVE = new Consent(false, null);
	}

	record Applied(Changelogs changelogs, InstallKind installKind, Set<UpdatePlan.RestartReason> restartReasons, boolean touchedStandardEarlyServiceMod) {}

	/** The restart the flow should execute; {@code suppressed} is the loop guard's verdict for a preload relaunch. */
	record RestartPlan(RestartDemand demand, UpdateType type, boolean suppressed) {}

	/** How the flow will use the restart plan; the mode is the flow's only restart choice. */
	enum RestartMode {
		LAUNCH,
		IN_GAME,
		/** A join-time write-back of drifted projection bytes: the running game read the pack's copies, so only a required restart stands. */
		IN_GAME_SILENT_CORRECTION
	}

	/** Which installed state cuts a preview's journal tail: only a matching active bookmark, or the mirror's last entry as the switch flow's fallback. */
	enum InstalledTokenRule {
		ACTIVE_BOOKMARK, ACTIVE_OR_MIRROR_HEAD;

		String installedToken(ClientStorage storage, String modpackId) throws IOException {
			ClientStorageJsons.ClientGenerationStateFields state = storage.readActiveState();
			if (state != null && modpackId.equals(state.modpackId)) return state.contentToken;
			return this == ACTIVE_OR_MIRROR_HEAD ? new ClientGenerationStore(storage).lastJournalToken(modpackId).orElse("") : "";
		}
	}

	static final class Prepared {
		private final SelectedModpackTarget target;
		private final ApplyPlan.Observation observation;
		private final ApplyPlan.Removal removal;
		private final boolean objectsPrepared;
		private final UpdatePreview.Mode mode;
		private final InstalledTokenRule tokenRule;
		private final InstallKind installKind;
		private final ExistingMods localMods;
		private final String modpackName;
		private final Changelogs changelogs = new Changelogs();
		private Boolean launchWritesUnverified;
		private boolean touchedStandardEarlyServiceMod;
		private boolean approved;
		private boolean executing;
		private boolean finished;
		private boolean cancelled;

		private Prepared(SelectedModpackTarget target, ApplyPlan.Observation observation, ApplyPlan.Removal removal, boolean objectsPrepared, UpdatePreview.Mode mode, InstalledTokenRule tokenRule,
				InstallKind installKind, ExistingMods localMods, String modpackName) {
			this.target = target;
			this.observation = observation;
			this.removal = removal;
			this.objectsPrepared = objectsPrepared;
			this.mode = mode;
			this.tokenRule = tokenRule;
			this.installKind = installKind;
			this.localMods = localMods == null ? ExistingMods.NONE : localMods;
			this.modpackName = modpackName == null ? "" : modpackName;
		}

		UpdatePlan plan() {
			return observation != null ? observation.plan().plan() : removal.plan();
		}

		ApplyPlan.PreparedPlan update() {
			return observation.plan();
		}

		SelectedModpackTarget target() {
			return target;
		}

		InstallKind installKind() {
			return installKind;
		}

		String modpackName() {
			return modpackName;
		}

		void approve() {
			if (approved || executing || finished || cancelled) throw new IllegalStateException("Update plan is not waiting for approval");
			approved = true;
		}

		/** Marks the approved plan as committed-to-execution; cancellation can no longer roll it back. */
		void beginExecution() {
			if (!approved || finished || cancelled) throw new IllegalStateException("Only an approved update plan can begin execution");
			executing = true;
		}

		void complete() {
			if (!approved || cancelled) throw new IllegalStateException("Only an approved update plan can be completed");
			executing = false;
			finished = true;
		}

		/** Abandons an open review. An executing commit runs to completion, and a finished plan has nothing to abandon. */
		void cancel() {
			if (!executing && !finished) cancelled = true;
		}
	}

	private final ClientStorage storage;
	private final PlatformCache platformCache;
	private final UpdateSession updateSession;
	private final ApplyPlan plans;
	private final UpdateLoopDetector updateLoopDetector;
	private final String storedModpackId;
	private final boolean storedMayAskUser;
	private final AtomicBoolean cancelled = new AtomicBoolean();
	private final AtomicBoolean closed = new AtomicBoolean();
	private final AtomicReference<Prepared> prepared = new AtomicReference<>();
	private SelectedModpackTarget selectedTarget;
	private ConnectionJsons.ConnectionInfo connectionInfo;
	private PackTransport transport;
	private boolean attaching;

	private ModpackApply(SelectedModpackTarget selectedTarget, ConnectionJsons.ConnectionInfo connectionInfo, ClientStorage storage, PackTransport transport, String storedModpackId,
			boolean storedMayAskUser, ModpackLoaderService modpackLoader) {
		this.selectedTarget = selectedTarget;
		this.connectionInfo = connectionInfo;
		this.storage = Objects.requireNonNull(storage, "storage");
		this.platformCache = openPlatformCache(storage);
		UpdateLoopDetector loopDetector = UpdateLoopDetector.forRestart(storage);
		this.updateLoopDetector = loopDetector;
		this.transport = transport;
		this.storedModpackId = storedModpackId;
		this.storedMayAskUser = storedMayAskUser;
		this.updateSession = new UpdateSession(this.storage, this.platformCache, () -> selectedTarget, this::requireTransferTransport, this.cancelled, this::modpackName,
				this::cancelFromPlayer, selectedTarget == null ? "" : selectedTarget.document().waitingMusicSha1());
		this.plans = new ApplyPlan(this.storage, Objects.requireNonNull(modpackLoader, "modpackLoader"), Environment.current().loader(), this.updateSession);
	}

	static ModpackApply open(SelectedModpackTarget target, ClientStorage storage, ConnectionJsons.ConnectionInfo connectionInfo, PackTransport transport, String storedModpackId,
			boolean storedMayAskUser, ModpackLoaderService modpackLoader) {
		return new ModpackApply(target, connectionInfo, storage, transport, storedModpackId, storedMayAskUser, modpackLoader);
	}

	private static PlatformCache openPlatformCache(ClientStorage storage) {
		try {
			return PlatformCache.open(storage.platformCacheFile());
		} catch (IOException e) {
			throw new IllegalStateException("Cannot open platform cache for " + storage.gameDirectory(), e);
		}
	}

	private SelectedModpackTarget requireTarget() {
		if (selectedTarget == null) throw new IllegalStateException("Selected modpack target is unavailable");
		return selectedTarget;
	}

	SelectedModpackTarget target() {
		return requireTarget();
	}

	SelectedModpackTarget targetOrNull() {
		return selectedTarget;
	}

	String modpackName() {
		SelectedModpackTarget target = selectedTarget;
		if (target == null) return "";
		return target.flatTarget().modpackName;
	}

	String joinOrigin() {
		ConnectionJsons.ConnectionInfo current = connectionInfo;
		if (current == null) return "";
		return current.origin.getHostString() + ":" + current.origin.getPort();
	}

	void reselectTarget(SelectionIntent intent) {
		Objects.requireNonNull(intent, "intent");
		SelectedModpackTarget current = requireTarget();
		selectedTarget = SelectedModpackTarget.prepare(current.document(), current.expectedPriorIntent(), intent, ClientPlatform.effective(intent));
	}

	/** The selected target's remaining wire cost: missing objects minus finished staging slices. */
	long uncachedSelectedTargetBytes() throws IOException {
		return updateSession.remainingBytes(missingSelectedTargetObjects().fetchItems());
	}

	private ClientGenerationDiff.ObjectCensus missingSelectedTargetObjects() throws IOException {
		SelectedModpackTarget target = requireTarget();
		if (target.flatTarget() == null) throw new IOException("Selected modpack target is unavailable");
		try (var cache = FileCache.open(storage.fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(target, storage.clientConfig().current(), ClientGenerationDiff.Scope.OBJECTS), cache, null, plans.loader());
			return observed.objects();
		}
	}

	ChangeSet catalogue() {
		SelectedModpackTarget target = requireTarget();
		return ChangeSet.catalogue(target.manifest(), ChangeSet.Kind.ADDED, target.selection().selectedGroups()).withReferences(updateSession::mainPageUrlsForCatalogue);
	}

	List<JournalEntry> firstInstallPatchNotes() {
		SelectedModpackTarget target = selectedTarget;
		if (target == null) return List.of();
		try {
			return new ClientGenerationStore(storage).journalEntries(target.manifest().modpackId());
		} catch (IOException e) {
			LOGGER.warn("Journal mirror is unreadable; first-install history is unavailable", e);
			return List.of();
		}
	}

	UpdateSession sources() {
		return updateSession;
	}

	/** The pack's durable launch consent, as the screens' checkbox should show it; nothing resolved reads as refused. */
	boolean launchWritesUnverified() {
		SelectedModpackTarget target = selectedTarget;
		if (target == null) return false;
		return LaunchApplyState.allowsUnverifiedLaunchWrites(storage, target.manifest().modpackId());
	}

	void rememberLaunchConsent() {
		SelectedModpackTarget target = requireTarget();
		LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, target.manifest().modpackId(), true);
	}

	void recordLaunchApplyReceipt(Changelogs changelogs) {
		SelectedModpackTarget target = selectedTarget;
		if (changelogs.changedOrRemovedPaths().isEmpty() || target == null) return;
		LaunchApplyState.recordUnseenApply(storage, target.manifest().modpackId());
	}

	boolean isCancelled() {
		return cancelled.get();
	}

	/** Sets the player's cancellation once; the flow has already refused a cancel past the commit gate. */
	boolean cancelFromPlayer() {
		if (!cancelled.compareAndSet(false, true)) return false;
		interruptInFlight();
		return true;
	}

	private void interruptInFlight() {
		updateSession.cancelIfRunning();
		updateSession.interrupt();
	}

	/** Declares the attaching intent of an explicitly requested sync; an attached pack simply stays attached. */
	void requestAttach() {
		attaching = true;
	}

	/** The one attach exit: clears the pack's detach flag and re-links its projection files. */
	public static void attach(ClientStorage storage, String modpackId) throws IOException {
		storage.setDetached(modpackId, false);
		new ClientGenerationStore(storage).reconcileProjectionOwnership();
		LOGGER.info("Modpack {} is attached again: syncing to the server's current generation", modpackId);
	}

	/**
	 * The shared preparation pipeline: acquire the target's mutable objects, reconcile editable state, and build the
	 * plan. The switch flow prepares its plan objects up front and runs without a live connection; the flows that need
	 * one call the connection guard themselves.
	 */
	private Prepared prepare(SelectedModpackTarget target, ExistingMods localMods, boolean playerFacing, boolean prepareObjects, UpdatePreview.Mode mode, InstalledTokenRule tokenRule,
			InstallKind installKind, String modpackName) throws Exception {
		try (var cache = FileCache.open(storage.fileCacheFile()); var modCache = ModFileCache.open(storage.modCacheFile())) {
			ApplyPlan.Observation observed = plans.observe(target, localMods, true, playerFacing, cache, modCache);
			if (prepareObjects) plans.preparePlanObjects(observed.plan().plan(), target.flatTarget(), cache);
			InstallKind kind = installKind != null ? installKind : new ClientGenerationStore(storage).hasLocalState(target.manifest().modpackId()) ? InstallKind.INSTALLED : InstallKind.FIRST_INSTALL;
			return new Prepared(target, observed, null, prepareObjects, mode, tokenRule, kind, localMods, modpackName);
		}
	}

	private Prepared begin(Prepared next) {
		Prepared previous = prepared.getAndSet(next);
		if (previous != null) previous.cancel();
		return next;
	}

	Prepared planUpdate(InstallKind installKind, ExistingMods localMods, boolean playerFacing, boolean prepareObjects) throws Exception {
		SelectedModpackTarget target = requireTarget();
		return begin(prepare(target, localMods, playerFacing, prepareObjects, UpdatePreview.Mode.UPDATE, InstalledTokenRule.ACTIVE_BOOKMARK, installKind, target.flatTarget().modpackName));
	}

	/**
	 * Builds the switch plan for an installed generation, acquiring selected objects when necessary, or returns empty
	 * when the desired state already is the applied one. Identity compares the target against what the pointer says was
	 * applied; intent equality ignores the platform override on purpose, so the applied intent's platform is compared
	 * separately: a platform-only rechoice changes the projection and must switch.
	 */
	Optional<Prepared> planSwitch() throws Exception {
		SelectedModpackTarget target = requireTarget();
		if (switchAlreadyApplied(target)) return Optional.empty();
		updateSession.startSourceFetch();
		return Optional.of(begin(prepare(target, ExistingMods.NONE, true, true, UpdatePreview.Mode.UPDATE, InstalledTokenRule.ACTIVE_OR_MIRROR_HEAD, InstallKind.INSTALLED, target.flatTarget().modpackName)));
	}

	/**
	 * Reconstructs a rollback plan for one older generation. The rollback declares the pack detached; the server hosts
	 * only head objects, so a generation whose bytes the client no longer holds fails loudly instead of syncing.
	 */
	Optional<Prepared> planRollback() throws Exception {
		SelectedModpackTarget target = requireTarget();
		if (switchAlreadyApplied(target)) return Optional.empty();
		if (!missingSelectedTargetObjects().fetchItems().isEmpty()) throw new IOException("This version's files are no longer kept on this computer, so it cannot be restored");
		updateSession.startSourceFetch();
		return Optional.of(begin(prepare(target, ExistingMods.NONE, true, true, UpdatePreview.Mode.ROLLBACK, InstalledTokenRule.ACTIVE_OR_MIRROR_HEAD, InstallKind.INSTALLED, target.flatTarget().modpackName)));
	}

	Prepared planRemoval(RemovalKind kind, String modpackName) throws Exception {
		try (var cache = FileCache.open(storage.fileCacheFile())) {
			ApplyPlan.Removal removal = plans.prepareRemoval(cache);
			UpdatePreview.Mode mode = kind == RemovalKind.REMOVAL ? UpdatePreview.Mode.REMOVAL : UpdatePreview.Mode.DEACTIVATION;
			return begin(new Prepared(null, null, removal, true, mode, null, InstallKind.INSTALLED, ExistingMods.NONE, modpackName));
		}
	}

	private boolean switchAlreadyApplied(SelectedModpackTarget target) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		boolean projectionPresent = active != null && Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS);
		SelectionIntent applied = new ClientGenerationStore(storage).appliedSelection(active == null ? target.manifest().modpackId() : active.modpackId).orElse(null);
		return projectionPresent && target.manifest().modpackId().equals(active.modpackId)
				&& target.document().contentToken().equals(active.contentToken)
				&& Objects.equals(applied, target.selection().intent())
				&& Objects.equals(ClientPlatform.effective(applied), target.platform());
	}

	boolean isCurrent(Prepared candidate) {
		return prepared.get() == candidate;
	}

	/** Whether a switch asks first: an unverified jar the pack's launch consent does not cover, or an unowned local mod the switch would leave behind. */
	boolean switchNeedsPreview(Prepared plan) {
		if (plan.removal != null) return false;
		try {
			UpdatePreview preview = preview(plan);
			return updateSession.planUnverifiedJarCount(preview.plan()) > 0 && !launchWritesUnverified() || !preview.unownedLocalMods().isEmpty();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Cancels a not-yet-executing review; an executing plan is a durable fact and stays that way. */
	void discardCurrent() {
		Prepared current = prepared.getAndSet(null);
		if (current != null) current.cancel();
	}

	Changelogs lastChangelogs() {
		Prepared current = prepared.get();
		return current == null ? new Changelogs() : current.changelogs;
	}

	/**
	 * The one consent entry: archives the chosen local mods (rebuilding the plan against that answer), stages the launch
	 * consent, and approves exactly once. A plan that already began execution refuses every later consent.
	 */
	Prepared consent(Prepared plan, Consent consent) throws Exception {
		if (!isCurrent(plan)) throw new IllegalStateException("The modpack plan is no longer current");
		Prepared approved = plan;
		ApplyPlan.PreparedPlan update = plan.observation == null ? null : plan.observation.plan();
		ModpackJsons.ModpackContentFields installed = update == null ? null : plan.observation.result().installed();
		if (consent.archiveLocalMods() && update != null && !update.unownedLocalMods().isEmpty()
				&& (installed == null || !installed.modpackId.equals(plan.target.manifest().modpackId()))) {
			ExistingMods archived = ExistingMods.archive(update.unownedLocalMods().keySet());
			approved = prepare(plan.target, archived, true, plan.objectsPrepared, plan.mode, plan.tokenRule, plan.installKind, plan.modpackName);
			begin(approved);
		}
		approved.approve();
		approved.launchWritesUnverified = consent.launchWritesUnverified();
		return approved;
	}

	Applied apply(Prepared plan) throws Exception {
		if (!isCurrent(plan)) throw new IllegalStateException("The modpack plan is no longer current");
		return plan.removal != null ? applyRemoval(plan) : applyUpdate(plan);
	}

	private Applied applyUpdate(Prepared plan) throws Exception {
		SelectedModpackTarget target = plan.target;
		String modpackId = target.manifest().modpackId();
		if (plan.mode == UpdatePreview.Mode.ROLLBACK) new ClientGenerationStore(storage).declareDetached(modpackId);
		recordChangelogs(plan, plan.update());
		storage.selections().put(modpackId, target.selection().intent());
		UpdatePlan committed = storage.clientConfig().critical(writer -> {
			plan.beginExecution();
			UpdatePlan applied = new UpdateCommit(storage).commit(() -> commitPlanObjects(plan, plan.update()), cause -> commitPlanObjects(plan, replan(plan, cause)));
			plan.complete();
			writer.land(applied.plannedClientConfig());
			return applied;
		});
		// The transaction is committed and its journal retired, so these are bookkeeping tails: a failure must warn,
		// not invert a durable commit into a reported failure.
		if (connectionInfo != null && connectionInfo.isComplete()) {
			try {
				ConnectionStore.saveConnection(storage, modpackId, connectionInfo);
			} catch (IOException e) {
				LOGGER.warn("Modpack generation committed, but the connection record could not be saved; the next sync rewrites it", e);
			}
		}
		if (attaching) {
			try {
				attach(storage, modpackId);
			} catch (IOException e) {
				LOGGER.warn("Modpack generation committed, but the pack could not be attached again; it still reads as detached until the next sync", e);
			}
		}
		if (storage.clientConfig().current().autoPruneStorage) {
			try {
				StateHistory.autoPrune(storage);
			} catch (IOException e) {
				LOGGER.warn("Modpack generation committed, but automatic storage pruning failed", e);
			}
		}
		Boolean allowed = plan.launchWritesUnverified;
		plan.launchWritesUnverified = null;
		if (allowed != null) LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, target.manifest().modpackId(), allowed);
		ModpackUpdater.recordStandardModsFingerprint(storage);
		reconcileStaging();
		return new Applied(plan.changelogs, plan.installKind, committed.restartReasons(), plan.touchedStandardEarlyServiceMod);
	}

	private Applied applyRemoval(Prepared plan) throws Exception {
		boolean remove = plan.mode == UpdatePreview.Mode.REMOVAL;
		String modpackId = plan.removal.installed().modpackId;
		if (remove) storage.selections().remove(modpackId);
		UpdatePreview appliedPreview = removalPreview(plan);
		UpdateCommit.Outcome outcome = storage.clientConfig().critical(writer -> {
			plan.beginExecution();
			UpdateCommit.Outcome result = new UpdateCommit(storage)
					.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(ApplyPlan.transactionOf(plan.removal, remove, storage.overlayDigest(modpackId))), null));
			writer.land(plan.removal.plannedConfig());
			return result;
		});
		if (outcome instanceof UpdateCommit.ReplanRequired replan) throw new UpdateReplanRequiredException(replan.blockedPath(), replan.message());
		if (outcome instanceof UpdateCommit.Deferred deferred) throw new UpdateDeferredException(deferred.transaction().transactionId, deferred.blockedPath(), deferred.message());
		if (!(outcome instanceof UpdateCommit.Applied)) throw new IOException(remove ? "Modpack removal did not complete" : "Modpack deactivation did not complete");
		plan.complete();
		if (storage.clientConfig().current().autoPruneStorage) {
			try {
				StateHistory.autoPrune(storage);
			} catch (IOException e) {
				LOGGER.warn("The modpack was {}, but automatic storage pruning failed", remove ? "removed" : "deactivated", e);
			}
		}
		plan.changelogs.replaceWith(appliedPreview);
		ModpackUpdater.recordStandardModsFingerprint(storage);
		return new Applied(plan.changelogs, InstallKind.INSTALLED, plan.removal.plan().restartReasons(), false);
	}

	/** The one review decision for an in-game apply: first install already has its welcome consent, everything else follows the review policy. */
	Decision decide(Prepared plan) {
		return plan.installKind == InstallKind.FIRST_INSTALL || !requiresReview(plan) ? Decision.APPLY : Decision.REVIEW;
	}

	/**
	 * A review is required for a missing projection or any plan impact. A content-identical generation advance - only
	 * the installed bookmark lags the advertised identity, with zero consequences - applies silently. Login
	 * reconciliation must also advance a newly advertised generation, even when its files are unchanged.
	 */
	private boolean requiresReview(Prepared plan) {
		boolean planImpact = hasPlanImpact(plan);
		ModpackJsons.ModpackContentFields installed = plan.observation.result().installed();
		if (installed != null && !planImpact) return false;
		var installedTarget = installed == null ? null : PackTarget.fromFlat(installed);
		return UpdateReviewPolicy.requiresPlayerReview(plan.installKind == InstallKind.FIRST_INSTALL, installedTarget, plan.plan().packTarget(), planImpact);
	}

	boolean requiresReconciliation(Prepared plan) {
		return requiresReview(plan);
	}

	private boolean hasPlanImpact(Prepared plan) {
		UpdatePlan applied = plan.plan();
		return applied.hasWork() || !applied.conflicts().isEmpty() || !applied.restartReasons().isEmpty()
				|| !Objects.equals(applied.plannedClientConfig(), plan.observation.result().logicalConfig());
	}

	UpdatePreview preview(Prepared plan) throws IOException {
		if (plan.removal != null) return removalPreview(plan);
		UpdatePreview preview = previewFor(plan, plan.update(), plan.tokenRule).withReferences(updateSession.resolveMainPageReferences(plan.update()));
		return plan.mode == UpdatePreview.Mode.ROLLBACK ? preview.withMode(UpdatePreview.Mode.ROLLBACK) : preview;
	}

	/** The one preview payload builder: every flow states only its name, its screen actions, and what continue/cancel do. */
	PreviewPayload previewPayload(Prepared plan, String modpackName, ReviewConsent actions, Runnable continueAction, Runnable cancelAction) throws IOException {
		UpdatePreview preview = preview(plan);
		if (plan.removal != null) return PreviewPayload.storageRemoval(preview, modpackName, joinOrigin(), actions, continueAction, cancelAction);
		boolean updateOrRollback = preview.mode() == UpdatePreview.Mode.UPDATE || preview.mode() == UpdatePreview.Mode.ROLLBACK;
		int unverifiedPlanJarCount = updateOrRollback ? updateSession.planUnverifiedJarCount(preview.plan()) : 0;
		return PreviewPayload.review(preview, modpackName, joinOrigin(), unverifiedPlanJarCount, plan.target, updateSession.unverifiedSelectedJarPaths(), launchWritesUnverified(),
				updateSession.unreachableProviders(), actions, continueAction, cancelAction);
	}

	private UpdatePreview previewFor(Prepared plan, ApplyPlan.PreparedPlan update, InstalledTokenRule tokenRule) throws IOException {
		SelectedModpackTarget target = plan.target;
		List<JournalEntry> journal = new ClientGenerationStore(storage).journalEntries(target.manifest().modpackId());
		// Acquisition's completion check has already thrown unless every target object is locally present.
		long remaining = 0;
		return UpdatePreview.forUpdate(update.plan(), target.selection(), journal, tokenRule.installedToken(storage, target.manifest().modpackId()))
				.withFeatureManifest(target.manifest()).withNewGroups(newlyAddedChoosableGroups(target))
				.withUnownedLocalMods(update.unownedLocalMods().keySet().stream().sorted().toList()).withRemainingWireBytes(remaining);
	}

	private Set<String> newlyAddedChoosableGroups(SelectedModpackTarget target) throws IOException {
		var installed = new ClientGenerationStore(storage).newestDocument(target.manifest().modpackId());
		if (installed == null) return Set.of();
		Set<String> known = installed.manifest().groups().keySet();
		Set<String> added = new TreeSet<>();
		target.manifest().groups().forEach((id, group) -> {
			if (group.selection().choosable() && !known.contains(id)) added.add(id);
		});
		return added;
	}

	private void recordChangelogs(Prepared plan, ApplyPlan.PreparedPlan update) throws IOException {
		UpdatePreview applied = previewFor(plan, update, InstalledTokenRule.ACTIVE_BOOKMARK).withReferences(updateSession.resolveMainPageReferences(update));
		plan.changelogs.replaceWith(applied);
		if (update.plan().restartReasons().contains(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH)) {
			ModpackJsons.ModpackContentFields pack = plan.target.flatTarget();
			plan.changelogs.setRequiredLauncherVersions(pack.mcVersion, pack.loader, pack.loaderVersion);
		}
		ChangeSet.Summary summary = plan.changelogs.changeSet().summary();
		LOGGER.info("Prepared update changes: {} changed, {} removed", summary.addedFiles() + summary.modifiedFiles(), summary.removedFiles());
	}

	private UpdateCommit.Built commitPlanObjects(Prepared plan, ApplyPlan.PreparedPlan update) throws IOException {
		// A retried commit re-reads the journal on purpose: the plan's ownership proofs ride on the ledger it recorded.
		try (var cache = FileCache.open(storage.fileCacheFile()); var modCache = ModFileCache.open(storage.modCacheFile())) {
			if (!plan.objectsPrepared) plans.preparePlanObjects(update.plan(), plan.target.flatTarget(), cache);
			plan.touchedStandardEarlyServiceMod = plans.touchesStandardEarlyServiceMod(update.plan(), cache, modCache);
			return plans.transaction(update, plan.target, plan.mode == UpdatePreview.Mode.ROLLBACK ? "ROLLBACK" : "");
		}
	}

	private ApplyPlan.PreparedPlan replan(Prepared plan, UpdateCommit.Cause cause) throws IOException {
		SelectedModpackTarget target = plan.target;
		try (var cache = FileCache.open(storage.fileCacheFile()); var modCache = ModFileCache.open(storage.modCacheFile())) {
			ApplyPlan.Observation observed;
			try {
				observed = plans.observe(target, plan.localMods, false, false, cache, modCache);
			} catch (IOException e) {
				throw e;
			} catch (Exception e) {
				throw new IOException("Pending modpack update could not be replanned", e);
			}
			if (!plan.plan().sameOutcome(observed.plan().plan())) {
				LOGGER.error("The rebuilt update plan no longer matches the reviewed outcome; the first apply failed with: {}", cause.message());
				throw new UpdateReplanRequiredException(cause.blockedPath(), "Mutable input changed the reviewed update consequences");
			}
			recordChangelogs(plan, observed.plan());
			return observed.plan();
		}
	}

	private UpdatePreview removalPreview(Prepared plan) throws IOException {
		return UpdatePreview.create(plan.removal.plan(), removalSelection(plan.removal), plan.mode).withFeatureManifest(removalManifest(plan.removal));
	}

	private static ResolvedSelection removalSelection(ApplyPlan.Removal preparation) {
		SelectionIntent intent = preparation.expectedPriorIntent();
		if (intent == null) return null;
		Set<String> selected = preparation.installed().selectedGroups == null ? Set.of() : preparation.installed().selectedGroups;
		Set<String> stale = new TreeSet<>(intent.enabled());
		stale.removeAll(selected);
		return new ResolvedSelection(intent, new TreeSet<>(selected), new TreeSet<>(stale));
	}

	private GroupManifest removalManifest(ApplyPlan.Removal preparation) throws IOException {
		return new ClientGenerationStore(storage).policyDocument(preparation.installed().policySha1);
	}

	/** Drops slice directories whose sha1 is not in the selected target; acquired objects already deleted theirs on promote. */
	void reconcileStaging() {
		try {
			Set<String> needed = new HashSet<>();
			SelectedModpackTarget target = selectedTarget;
			if (target != null && target.flatTarget().list != null) {
				for (var item : target.flatTarget().list) {
					if (item.sha1 != null && !item.sha1.isBlank()) needed.add(HashUtils.normalizeSha1(item.sha1));
				}
			}
			PartialResume.keepOnly(storage.stagingDirectory(), needed);
		} catch (IOException e) {
			LOGGER.warn("Could not drop unneeded download slices after the update", e);
		}
	}

	RestartPlan restartPlan(Applied applied, RestartMode mode) {
		Set<UpdatePlan.RestartReason> reasons = applied.restartReasons();
		Set<String> changedPaths = applied.changelogs().changedOrRemovedPaths();
		return switch (mode) {
			case LAUNCH -> {
				RestartDemand demand = RestartPolicy.atPreload(reasons, canAbsorbStandardModsMutations(applied));
				yield new RestartPlan(demand, launchRestartType(applied.installKind(), reasons), demand == RestartDemand.REQUIRED && suppressRestart(applied));
			}
			case IN_GAME -> inGameRestart(applied, changedPaths);
			case IN_GAME_SILENT_CORRECTION -> {
				RestartPlan inGame = inGameRestart(applied, changedPaths);
				yield inGame.demand() == RestartDemand.REQUIRED ? inGame : new RestartPlan(RestartDemand.NONE, inGame.type(), false);
			}
		};
	}

	private RestartPlan inGameRestart(Applied applied, Set<String> changedPaths) {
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

	private static boolean canAbsorbStandardModsMutations(Applied applied) {
		Environment environment = Environment.installed();
		return Environment.isPrelaunching() && environment != null && environment.runsBeforeModsDiscovery() && !applied.touchedStandardEarlyServiceMod();
	}

	/** Records the restart and answers whether the loop guard suppresses this one; a read failure restarts once without suppression. */
	private boolean suppressRestart(Applied applied) {
		try {
			return updateLoopDetector.evaluateAndRecord(stateFingerprint(applied)).decision() == UpdateLoopDetector.Decision.SUPPRESS;
		} catch (IOException e) {
			// Past the commit boundary a failed read cannot unapply the correction; the loud log is the receipt and the
			// restart proceeds, this once without loop suppression.
			PreloadErrors.error(LOGGER, "Cannot track rapid modpack restarts because the correction or loop state is unreadable; restarting without loop suppression", e);
			return false;
		}
	}

	private String stateFingerprint(Applied applied) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = storage.readActiveState();
		String contentToken = state == null ? "none" : state.contentToken;
		List<String> reasonIds = applied.restartReasons().stream().map(Enum::name).toList();
		return String.join("\n", storage.activeDirectory().toAbsolutePath().normalize().toString(), contentToken, String.join(",", reasonIds));
	}

	/** Acquires the first install's target objects before the welcome, so the review does not move under the player. */
	void preacquire() throws Exception {
		SelectedModpackTarget target = requireTarget();
		try (var cache = FileCache.open(storage.fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(target, storage.clientConfig().current(), ClientGenerationDiff.Scope.OBJECTS), cache, null, plans.loader());
			updateSession.acquire(observed.objects(), cache, false);
		}
	}

	void requireLiveConnection() throws IOException {
		if (connectionInfo == null || !connectionInfo.isComplete()) throw new IOException("Modpack connection is unavailable");
		updateSession.requireTransferSession();
	}

	/** The stored route's transfer session, opened on first need; a switch never resolves a head to get one. */
	private PackTransport requireTransferTransport() throws IOException {
		synchronized (this) {
			if (closed.get()) throw new IOException("Modpack transfer session is unavailable");
			if (transport != null) return transport;
			if (storedModpackId == null) throw new IOException("Modpack transfer session is unavailable");
		}
		PackTransport opened;
		ConnectionJsons.ConnectionInfo storedConnection;
		try {
			ModpackSync.Seeded seeded = ModpackSync.seed(storage, storedModpackId);
			if (seeded == null) throw new IOException("Saved modpack connection is unavailable");
			storedConnection = seeded.connection();
			opened = ModpackSync.openTransport(seeded.connection(), seeded.secret(), storedMayAskUser);
		} catch (IOException e) {
			throw e;
		} catch (Exception e) {
			throw new IOException("Could not open the modpack transfer session", e);
		}
		synchronized (this) {
			if (closed.get()) {
				opened.close();
				throw new IOException("Modpack transfer session is unavailable");
			}
			if (transport != null) {
				opened.close();
				return transport;
			}
			connectionInfo = storedConnection;
			transport = opened;
			return transport;
		}
	}

	@Override
	public void close() {
		Prepared current = prepared.getAndSet(null);
		if (current != null) current.cancel();
		interruptInFlight();
		updateSession.release();
		synchronized (this) {
			if (closed.compareAndSet(false, true)) {
				if (transport != null) {
					transport.close();
					transport = null;
				}
				platformCache.close();
			}
		}
	}
}
