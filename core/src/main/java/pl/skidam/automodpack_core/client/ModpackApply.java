package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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

	static final class Prepared {
		private final SelectedModpackTarget target;
		private final ApplyPlan.PreparedPlan update;
		private final ApplyPlan.Removal removal;
		private final boolean objectsPrepared;
		private final UpdatePreview.Mode mode;
		private final boolean mirrorHeadFallback;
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

		private Prepared(SelectedModpackTarget target, ApplyPlan.PreparedPlan update, ApplyPlan.Removal removal, boolean objectsPrepared, UpdatePreview.Mode mode, boolean mirrorHeadFallback,
				InstallKind installKind, ExistingMods localMods, String modpackName) {
			this.target = target;
			this.update = update;
			this.removal = removal;
			this.objectsPrepared = objectsPrepared;
			this.mode = mode;
			this.mirrorHeadFallback = mirrorHeadFallback;
			this.installKind = installKind;
			this.localMods = localMods == null ? ExistingMods.NONE : localMods;
			this.modpackName = modpackName == null ? "" : modpackName;
		}

		UpdatePlan plan() {
			return update != null ? update.plan() : removal.plan();
		}

		ApplyPlan.PreparedPlan update() {
			return update;
		}

		ModpackJsons.ModpackContentFields installed() {
			return update != null ? update.installed() : removal.installed();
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
		this.updateLoopDetector = UpdateLoopDetector.forRestart(storage);
		this.transport = transport;
		this.storedModpackId = storedModpackId;
		this.storedMayAskUser = storedMayAskUser;
		this.updateSession = new UpdateSession(this.storage, this.platformCache, () -> selectedTarget, this::requireTransferTransport, this.cancelled, this::modpackName,
				this::cancelFromPlayer, selectedTarget == null ? "" : selectedTarget.document().waitingMusicSha1(), Objects.requireNonNull(modpackLoader, "modpackLoader"));
		this.plans = new ApplyPlan(this.storage, modpackLoader, Environment.current().loader(), this.updateSession);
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
		return target == null ? "" : target.flatTarget().modpackName;
	}

	String joinOrigin() {
		ConnectionJsons.ConnectionInfo current = connectionInfo;
		return current == null ? "" : current.origin.getHostString() + ":" + current.origin.getPort();
	}

	void reselectTarget(SelectionIntent intent) {
		SelectedModpackTarget current = requireTarget();
		selectedTarget = SelectedModpackTarget.prepare(current.document(), current.expectedPriorIntent(), Objects.requireNonNull(intent, "intent"), ClientPlatform.effective(intent));
	}

	UpdateSession sources() {
		return updateSession;
	}

	boolean isCancelled() {
		return cancelled.get();
	}

	/** Sets the player's cancellation once; the flow has already refused a cancel past the commit gate. */
	boolean cancelFromPlayer() {
		if (!cancelled.compareAndSet(false, true)) return false;
		updateSession.cancelIfRunning();
		updateSession.interrupt();
		return true;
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
	private Prepared prepare(SelectedModpackTarget target, ExistingMods localMods, boolean playerFacing, boolean prepareObjects, UpdatePreview.Mode mode, boolean mirrorHeadFallback,
			InstallKind installKind, String modpackName) throws Exception {
		try (var cache = FileCache.open(storage.fileCacheFile()); var modCache = ModFileCache.open(storage.modCacheFile())) {
			ApplyPlan.PreparedPlan observed = plans.observe(target, localMods, true, playerFacing, cache, modCache);
			if (prepareObjects) plans.preparePlanObjects(observed.plan(), target.flatTarget(), cache);
			InstallKind kind = installKind != null ? installKind : new ClientGenerationStore(storage).hasLocalState(target.manifest().modpackId()) ? InstallKind.INSTALLED : InstallKind.FIRST_INSTALL;
			return new Prepared(target, observed, null, prepareObjects, mode, mirrorHeadFallback, kind, localMods, modpackName);
		}
	}

	private Prepared begin(Prepared next) {
		Prepared previous = prepared.getAndSet(next);
		if (previous != null) previous.cancel();
		return next;
	}

	Prepared planUpdate(InstallKind installKind, ExistingMods localMods, boolean playerFacing, boolean prepareObjects) throws Exception {
		SelectedModpackTarget target = requireTarget();
		return begin(prepare(target, localMods, playerFacing, prepareObjects, UpdatePreview.Mode.UPDATE, false, installKind, target.flatTarget().modpackName));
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
		return Optional.of(begin(prepare(target, ExistingMods.NONE, true, true, UpdatePreview.Mode.UPDATE, true, InstallKind.INSTALLED, target.flatTarget().modpackName)));
	}

	/**
	 * Reconstructs a rollback plan for one older generation. The rollback declares the pack detached; the server hosts
	 * only head objects, so a generation whose bytes the client no longer holds fails loudly instead of syncing.
	 */
	Optional<Prepared> planRollback() throws Exception {
		SelectedModpackTarget target = requireTarget();
		if (switchAlreadyApplied(target)) return Optional.empty();
		try (var cache = FileCache.open(storage.fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(target, storage.clientConfig().current(), ClientGenerationDiff.Scope.OBJECTS), cache, null, plans.loader());
			if (!observed.objects().fetchItems().isEmpty()) throw new IOException("This version's files are no longer kept on this computer, so it cannot be restored");
		}
		updateSession.startSourceFetch();
		return Optional.of(begin(prepare(target, ExistingMods.NONE, true, true, UpdatePreview.Mode.ROLLBACK, true, InstallKind.INSTALLED, target.flatTarget().modpackName)));
	}

	Prepared planRemoval(RemovalKind kind, String modpackName) throws Exception {
		try (var cache = FileCache.open(storage.fileCacheFile())) {
			ApplyPlan.Removal removal = plans.prepareRemoval(cache);
			UpdatePreview.Mode mode = kind == RemovalKind.REMOVAL ? UpdatePreview.Mode.REMOVAL : UpdatePreview.Mode.DEACTIVATION;
			return begin(new Prepared(null, null, removal, true, mode, false, InstallKind.INSTALLED, ExistingMods.NONE, modpackName));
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
		if (consent.archiveLocalMods() && plan.update != null && !plan.update.unownedLocalMods().isEmpty()
				&& (plan.installed() == null || !plan.installed().modpackId.equals(plan.target.manifest().modpackId()))) {
			ExistingMods archived = ExistingMods.archive(plan.update.unownedLocalMods().keySet());
			approved = prepare(plan.target, archived, true, plan.objectsPrepared, plan.mode, plan.mirrorHeadFallback, plan.installKind, plan.modpackName);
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
		recordChangelogs(plan, plan.update);
		storage.selections().put(modpackId, target.selection().intent());
		UpdatePlan committed = storage.clientConfig().critical(writer -> {
			plan.beginExecution();
			UpdatePlan applied = new UpdateCommit(storage).commit(() -> commitPlanObjects(plan, plan.update), cause -> commitPlanObjects(plan, replan(plan, cause)));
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
		if (allowed != null) LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, modpackId, allowed);
		ModpackUpdater.recordStandardModsFingerprint(storage);
		updateSession.reconcileStaging();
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

	/** Whether the plan needs a player review: a missing projection or any plan impact. */
	boolean needsReview(Prepared plan) {
		if (plan.installKind == InstallKind.FIRST_INSTALL) return true;
		boolean planImpact = hasPlanImpact(plan);
		ModpackJsons.ModpackContentFields installed = plan.installed();
		if (installed != null && !planImpact) return false;
		var installedTarget = installed == null ? null : PackTarget.fromFlat(installed);
		return UpdateReviewPolicy.requiresPlayerReview(false, installedTarget, plan.plan().packTarget(), planImpact);
	}

	private boolean hasPlanImpact(Prepared plan) {
		UpdatePlan applied = plan.plan();
		return applied.hasWork() || !applied.conflicts().isEmpty() || !applied.restartReasons().isEmpty()
				|| !Objects.equals(applied.plannedClientConfig(), plan.update != null ? plan.update.logicalConfig() : null);
	}

	UpdatePreview preview(Prepared plan) throws IOException {
		if (plan.removal != null) return removalPreview(plan);
		UpdatePreview preview = previewFor(plan, plan.mirrorHeadFallback).withReferences(updateSession.resolveMainPageReferences(plan.update));
		return plan.mode == UpdatePreview.Mode.ROLLBACK ? preview.withMode(UpdatePreview.Mode.ROLLBACK) : preview;
	}

	private UpdatePreview previewFor(Prepared plan, boolean mirrorHeadFallback) throws IOException {
		SelectedModpackTarget target = plan.target;
		String modpackId = target.manifest().modpackId();
		List<JournalEntry> journal = new ClientGenerationStore(storage).journalEntries(modpackId);
		// Acquisition's completion check has already thrown unless every target object is locally present.
		return UpdatePreview.forUpdate(plan.update.plan(), target.selection(), journal, installedToken(modpackId, mirrorHeadFallback))
				.withFeatureManifest(target.manifest()).withNewGroups(newlyAddedChoosableGroups(target))
				.withUnownedLocalMods(plan.update.unownedLocalMods().keySet().stream().sorted().toList()).withRemainingWireBytes(0);
	}

	/** The installed bookmark that cuts a preview's journal tail, or the mirror's last entry as the switch flow's fallback. */
	private String installedToken(String modpackId, boolean mirrorHeadFallback) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = storage.readActiveState();
		if (state != null && modpackId.equals(state.modpackId)) return state.contentToken;
		return mirrorHeadFallback ? new ClientGenerationStore(storage).lastJournalToken(modpackId).orElse("") : "";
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
		UpdatePreview applied = previewFor(plan, false).withReferences(updateSession.resolveMainPageReferences(update));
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
			ApplyPlan.PreparedPlan observed;
			try {
				observed = plans.observe(target, plan.localMods, false, false, cache, modCache);
			} catch (IOException e) {
				throw e;
			} catch (Exception e) {
				throw new IOException("Pending modpack update could not be replanned", e);
			}
			if (!plan.plan().sameOutcome(observed.plan())) {
				LOGGER.error("The rebuilt update plan no longer matches the reviewed outcome; the first apply failed with: {}", cause.message());
				throw new UpdateReplanRequiredException(cause.blockedPath(), "Mutable input changed the reviewed update consequences");
			}
			recordChangelogs(plan, observed);
			return observed;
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

	RestartPlan restartPlan(Applied applied, RestartMode mode) {
		Set<String> changedPaths = applied.changelogs().changedOrRemovedPaths();
		if (mode == RestartMode.LAUNCH) {
			RestartDemand demand = RestartPolicy.atPreload(applied.restartReasons(), canAbsorbStandardModsMutations(applied));
			return new RestartPlan(demand, launchRestartType(applied.installKind(), applied.restartReasons()), demand == RestartDemand.REQUIRED && suppressRestart(applied));
		}
		RestartPlan inGame = inGameRestart(applied, changedPaths);
		return mode == RestartMode.IN_GAME || inGame.demand() == RestartDemand.REQUIRED ? inGame : new RestartPlan(RestartDemand.NONE, inGame.type(), false);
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
		updateSession.cancelIfRunning();
		updateSession.interrupt();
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
