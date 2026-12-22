package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.delta.DeltaBases;
import pl.skidam.automodpack_core.delta.ZipDelta;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.launchers.PrismMeta;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.loader.PreloadProgress;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.ManualDownloadView;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.SourceAvailability;
import pl.skidam.automodpack_core.screen.SourceCounts;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.update.ActivePointerView;
import pl.skidam.automodpack_core.update.ActiveState;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientGenerationInventory;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.PackMirror;
import pl.skidam.automodpack_core.update.ProjectionOwnership;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePreview;
import pl.skidam.automodpack_core.update.UpdateReplanRequiredException;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * The client apply engine: acquire, plan, one decision, preview, consent, commit, and the restart plan for an update,
 * switch, rollback, removal, or timeline restore. It owns no screen and no process; every flow turns its data into a
 * screen, a relaunch, or an exit. One prepared plan carries the consent it was approved under, so a review can never
 * apply another plan's work. It also owns acquisition: the platform source lookup, the verified local copies, and the
 * missing-object downloads, so no second object wires the same callbacks.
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

	record Applied(
			Changelogs changelogs,
			InstallKind installKind,
			Set<UpdatePlan.RestartReason> restartReasons,
			boolean touchedStandardEarlyServiceMod,
			Set<String> handledPaths,
			Set<String> newGroups) {}

	static final class Prepared {
		private final SelectedModpackTarget target;
		private final ApplyPlan.PreparedPlan update;
		private final ApplyPlan.Removal removal;
		private final UpdateTransaction restore;
		private final boolean objectsPrepared;
		private final boolean acquired;
		private final UpdatePreview.Mode mode;
		private final boolean mirrorHeadFallback;
		private final InstallKind installKind;
		private final ExistingMods localMods;
		private final String modpackName;
		private final Changelogs changelogs = new Changelogs();
		private Boolean launchWritesUnverified;
		private boolean touchedStandardEarlyServiceMod;

		private Prepared(SelectedModpackTarget target, ApplyPlan.PreparedPlan update, ApplyPlan.Removal removal,
				boolean objectsPrepared, boolean acquired, UpdatePreview.Mode mode, boolean mirrorHeadFallback,
				InstallKind installKind, ExistingMods localMods, String modpackName) {
			this(target, update, removal, null, objectsPrepared, acquired, mode, mirrorHeadFallback, installKind,
					localMods, modpackName);
		}

		/** A timeline restore: no preview mode, because the timeline's own screen already asked the player. */
		private Prepared(UpdateTransaction restore) {
			this(null, null, null, restore, true, true, null, false, InstallKind.INSTALLED, ExistingMods.NONE, "");
		}

		private Prepared(SelectedModpackTarget target, ApplyPlan.PreparedPlan update, ApplyPlan.Removal removal,
				UpdateTransaction restore, boolean objectsPrepared, boolean acquired, UpdatePreview.Mode mode,
				boolean mirrorHeadFallback, InstallKind installKind, ExistingMods localMods, String modpackName) {
			this.target = target;
			this.update = update;
			this.removal = removal;
			this.restore = restore;
			this.objectsPrepared = objectsPrepared;
			this.acquired = acquired;
			this.mode = mode;
			this.mirrorHeadFallback = mirrorHeadFallback;
			this.installKind = installKind;
			this.localMods = localMods == null ? ExistingMods.NONE : localMods;
			this.modpackName = modpackName == null ? "" : modpackName;
		}

		UpdatePlan plan() {
			if (restore != null) return restore.plan();
			return update != null ? update.plan() : removal.plan();
		}

		ApplyPlan.PreparedPlan update() {
			return update;
		}

		ModpackJsons.ModpackContentFields installed() {
			if (restore != null) return null;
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
	}

	private final ClientStorage storage;
	private final ApplyPlan plans;
	private final String storedModpackId;
	private final boolean storedMayAskUser;
	private final boolean fromServer;
	private final String waitingMusicSha1;
	private final PlatformCache platformCache;
	private final AtomicBoolean cancelled = new AtomicBoolean();
	private final AtomicBoolean closed = new AtomicBoolean();
	private final Map<ModpackJsons.ModpackContentFields.ModpackContentItem, DownloadManager.FailureCategory> failed = new ConcurrentHashMap<>();
	private volatile FetchManager sourceFetchManager;
	private volatile DownloadManager downloadManager;
	private ManualDownloadSession manualDownload;
	private volatile Prefetch prefetch;
	private volatile Prepared last;
	private volatile SelectedModpackTarget selectedTarget;
	private ConnectionJsons.ConnectionInfo connectionInfo;
	private PackTransport transport;
	private SharedObjectOwnership.Lease reservedObjectLease;
	private boolean attaching;
	private PreloadProgress preloadProgress = PreloadProgress.NOOP;

	/** The running background download and the flag that tells it not to start fetching. */
	private record Prefetch(Thread worker, AtomicBoolean stopped) {}

	private ModpackApply(SelectedModpackTarget selectedTarget, ConnectionJsons.ConnectionInfo connectionInfo,
			ClientStorage storage, PackTransport transport, String storedModpackId, boolean storedMayAskUser,
			ModpackLoaderService modpackLoader) {
		this.selectedTarget = selectedTarget;
		this.connectionInfo = connectionInfo;
		this.fromServer = connectionInfo != null;
		this.storage = Objects.requireNonNull(storage, "storage");
		this.transport = transport;
		this.storedModpackId = storedModpackId;
		this.storedMayAskUser = storedMayAskUser;
		this.waitingMusicSha1 = selectedTarget == null ? "" : selectedTarget.document().waitingMusicSha1();
		this.platformCache = storage.identity().platforms;
		this.plans = new ApplyPlan(
				this.storage, Objects.requireNonNull(modpackLoader, "modpackLoader"), Environment.current().loader(),
				new ApplyPlan.Acquisition() {
					@Override
					public void acquire(
							ClientGenerationDiff.ObjectCensus objects,
							FileCache cache,
							boolean playerFacing) throws Exception {
						ModpackApply.this.acquire(objects, cache, playerFacing);
					}

					@Override
					public void awaitSourceLookup() throws InterruptedException {
						ModpackApply.this.awaitSourceLookup();
					}
				});
	}

	static ModpackApply open(
			SelectedModpackTarget target,
			ClientStorage storage,
			ConnectionJsons.ConnectionInfo connectionInfo,
			PackTransport transport,
			String storedModpackId,
			boolean storedMayAskUser,
			ModpackLoaderService modpackLoader) {
		return new ModpackApply(
				target, connectionInfo, storage, transport, storedModpackId, storedMayAskUser, modpackLoader);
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

	/** Whether a server this client is joining, or is on, asked for this session; the player's own switch never counts. */
	boolean fromServer() {
		return fromServer;
	}

	String joinOrigin() {
		ConnectionJsons.ConnectionInfo current = connectionInfo;
		return current == null ? "" : current.origin.getHostString() + ":" + current.origin.getPort();
	}

	void reselectTarget(SelectionIntent intent) {
		SelectedModpackTarget current = requireTarget();
		selectedTarget = SelectedModpackTarget.prepare(
				current.document(), current.expectedPriorIntent(), Objects.requireNonNull(intent, "intent"),
				ClientPlatform.effective(intent));
	}

	boolean isCancelled() {
		return cancelled.get();
	}

	/** Sets the player's cancellation once; the flow has already refused a cancel past the commit gate. */
	boolean cancelFromPlayer() {
		if (!cancelled.compareAndSet(false, true)) return false;
		cancelBackgroundPrefetch();
		cancelSourceFetch();
		drainDownload();
		cancelManualDownload();
		return true;
	}

	/** Declares the attaching intent of an explicitly requested sync; an attached pack simply stays attached. */
	void requestAttach() {
		attaching = true;
	}

	/** The one attach exit: clears the pack's detach flag and re-links its projection files. */
	public static void attach(ClientStorage storage, String modpackId) throws IOException {
		storage.apply(() -> {
			boolean wasDetached = storage.isDetached(modpackId);
			storage.setDetached(modpackId, false);
			new ProjectionOwnership(storage).reconcile();
			if (wasDetached) {
				LOGGER.info("Modpack {} is attached again: syncing to the server's current generation", modpackId);
			}
			return null;
		});
	}

	/**
	 * The shared preparation pipeline: acquire the target's mutable objects, reconcile editable state, and build the
	 * plan. The switch flow prepares its plan objects up front and runs without a live connection; the flows that need
	 * one call the connection guard themselves.
	 */
	private Prepared prepare(
			SelectedModpackTarget target,
			ExistingMods localMods,
			boolean playerFacing,
			boolean prepareObjects,
			boolean acquire,
			UpdatePreview.Mode mode,
			boolean mirrorHeadFallback,
			InstallKind installKind,
			String modpackName) throws Exception {
		ApplyPlan.PreparedPlan observed = plans
				.observe(target, localMods, acquire, playerFacing, PrismMeta::isVersionResolvable);
		if (acquire && prepareObjects) {
			plans.preparePlanObjects(observed.plan(), target.flatTarget(), observed.mergeResolution());
		}
		InstallKind kind = installKind;
		if (kind == null) {
			kind = new ClientGenerationStore(storage).hasLocalState(target.manifest().modpackId())
					? InstallKind.INSTALLED
					: InstallKind.FIRST_INSTALL;
		}
		return new Prepared(
				target, observed, null, prepareObjects, acquire, mode, mirrorHeadFallback, kind, localMods,
				modpackName);
	}

	private Prepared track(Prepared next) {
		last = next;
		return next;
	}

	Prepared planUpdate(InstallKind installKind, ExistingMods localMods, boolean playerFacing, boolean prepareObjects)
			throws Exception {
		return planUpdate(installKind, localMods, playerFacing, prepareObjects, true);
	}

	Prepared planUpdate(
			InstallKind installKind,
			ExistingMods localMods,
			boolean playerFacing,
			boolean prepareObjects,
			boolean acquire) throws Exception {
		SelectedModpackTarget target = requireTarget();
		return track(
				prepare(
						target, localMods, playerFacing, prepareObjects, acquire, UpdatePreview.Mode.UPDATE, false,
						installKind, target.flatTarget().modpackName));
	}

	/**
	 * Downloads an installed pack's missing objects in the background while its update preview is open. The player sees
	 * nothing until they approve the update, when {@link #completeAcquiredPlan} shows the running download.
	 */
	void startBackgroundPrefetch(Prepared prepared) {
		if (prepared == null || prepared.acquired || prepared.installKind != InstallKind.INSTALLED
				|| prepared.target == null || cancelled.get() || closed.get()) {
			return;
		}
		cancelBackgroundPrefetch();
		SelectedModpackTarget target = prepared.target;
		AtomicBoolean stopped = new AtomicBoolean();
		Thread worker = new Thread(() -> {
			try {
				ClientGenerationDiff.Result diff = ClientGenerationInventory
						.plan(storage, target, storage.clientConfig().current());
				acquire(diff.objects(), storage.identity().files, false, stopped);
			} catch (Exception e) {
				LOGGER.debug("Background update download stopped; the approved update downloads what is left", e);
			}
		}, "AutoModpack-Prefetch");
		worker.setDaemon(true);
		prefetch = new Prefetch(worker, stopped);
		worker.start();
	}

	/** Stops the background download without waiting, so the player's Cancel never blocks the game. */
	void cancelBackgroundPrefetch() {
		Prefetch running = prefetch;
		prefetch = null;
		if (running != null) stop(running);
	}

	/**
	 * Never interrupts the thread: one interrupted while it loads a class closes the mod's jar for the whole game on
	 * Forge 1.18.2 to 1.20.1.
	 */
	private void stop(Prefetch running) {
		running.stopped().set(true);
		drainDownload();
	}

	/**
	 * Turns a preview-only plan into one with every object acquired and its jars inspected. A background download
	 * already running gets the download screen; one that has not started downloading yet is stopped. Either way it is
	 * awaited before the foreground acquire, so the two never share the download slot.
	 */
	Prepared completeAcquiredPlan(Prepared prepared, boolean playerFacing) throws Exception {
		if (prepared == null || prepared.acquired || prepared.target == null) return prepared;
		Prefetch running = prefetch;
		prefetch = null;
		if (running != null) {
			if (playerFacing && !showDownload()) stop(running);
			joinUninterruptibly(running.worker());
		}
		if (cancelled.get()) throw new InterruptedException("Modpack update cancelled by the player");
		return track(
				prepare(
						prepared.target, prepared.localMods, playerFacing, prepared.objectsPrepared, true,
						prepared.mode, prepared.mirrorHeadFallback, prepared.installKind, prepared.modpackName));
	}

	private static void joinUninterruptibly(Thread worker) {
		boolean interrupted = false;
		while (worker.isAlive()) {
			try {
				worker.join();
			} catch (InterruptedException e) {
				interrupted = true;
			}
		}
		if (interrupted) Thread.currentThread().interrupt();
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
		startSourceFetch();
		return Optional.of(
				track(
						prepare(
								target, ExistingMods.NONE, true, true, true, UpdatePreview.Mode.UPDATE, true,
								InstallKind.INSTALLED, target.flatTarget().modpackName)));
	}

	/** Plans the way back to a pack that was active before; its files are on this computer, so nothing is asked or shown. */
	Prepared planReturn() throws Exception {
		SelectedModpackTarget target = requireTarget();
		return track(
				prepare(
						target, ExistingMods.NONE, false, true, true, UpdatePreview.Mode.UPDATE, true,
						InstallKind.INSTALLED, target.flatTarget().modpackName));
	}

	/**
	 * Reconstructs a rollback plan for one older generation. The rollback declares the pack detached; the server hosts
	 * only head objects, so a generation whose bytes the client no longer holds fails loudly instead of syncing.
	 */
	Optional<Prepared> planRollback() throws Exception {
		SelectedModpackTarget target = requireTarget();
		if (switchAlreadyApplied(target)) return Optional.empty();
		if (!ClientGenerationInventory.kept(storage, target)) {
			throw new IOException("This version's files are no longer kept on this computer, so it cannot be restored");
		}
		startSourceFetch();
		return Optional.of(
				track(
						prepare(
								target, ExistingMods.NONE, true, true, true, UpdatePreview.Mode.ROLLBACK, true,
								InstallKind.INSTALLED, target.flatTarget().modpackName)));
	}

	Prepared planRemoval(RemovalKind kind, String modpackName) throws Exception {
		ApplyPlan.Removal removal = plans.prepareRemoval();
		UpdatePreview.Mode mode = kind == RemovalKind.REMOVAL ? UpdatePreview.Mode.REMOVAL
				: UpdatePreview.Mode.DEACTIVATION;
		return track(
				new Prepared(
						null, null, removal, true, true, mode, false, InstallKind.INSTALLED, ExistingMods.NONE,
						modpackName));
	}

	/** Plans going back to one timeline snapshot, whichever pack, or none, the instance had then. */
	Prepared planRestore(long seq) throws IOException {
		return track(new Prepared(StateHistory.buildRestoreTransaction(storage, seq)));
	}

	private boolean switchAlreadyApplied(SelectedModpackTarget target) throws IOException {
		ActivePointerView active = storage.activePointer();
		boolean projectionPresent = active != null
				&& Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS);
		SelectionIntent applied = new ClientGenerationStore(storage)
				.appliedSelection(active == null ? target.manifest().modpackId() : active.modpackId())
				.orElse(null);
		return projectionPresent && target.manifest().modpackId().equals(active.modpackId())
				&& target.document().contentToken().equals(active.contentToken())
				&& Objects.equals(applied, target.selection().intent())
				&& Objects.equals(ClientPlatform.effective(applied), target.platform());
	}

	Changelogs lastChangelogs() {
		Prepared current = last;
		return current == null ? new Changelogs() : current.changelogs;
	}

	/**
	 * The one consent entry: archives the chosen local mods (rebuilding the plan against that answer), stages the launch
	 * consent, and approves exactly once. A plan that already began execution refuses every later consent.
	 */
	Prepared consent(Prepared plan, Consent consent) throws Exception {
		Prepared approved = plan;
		if (consent.archiveLocalMods() && plan.update != null && !plan.update.unownedLocalMods().isEmpty()
				&& (plan.installed() == null
						|| !plan.installed().modpackId.equals(plan.target.manifest().modpackId()))) {
			ExistingMods archived = ExistingMods.archive(plan.update.unownedLocalMods().keySet());
			approved = track(
					prepare(
							plan.target, archived, true, plan.objectsPrepared, true, plan.mode, plan.mirrorHeadFallback,
							plan.installKind, plan.modpackName));
		}
		approved.launchWritesUnverified = consent.launchWritesUnverified();
		return approved;
	}

	Applied apply(Prepared plan) throws Exception {
		return apply(plan, () -> {});
	}

	/** {@code beforeProjection} runs once the pack's files outside the projection are written, before any jar changes. */
	Applied apply(Prepared plan, Runnable beforeProjection) throws Exception {
		if (plan.restore != null) return applyRestore(plan, beforeProjection);
		return plan.removal != null ? applyRemoval(plan, beforeProjection) : applyUpdate(plan, beforeProjection);
	}

	private void prune(String failureMessage) {
		if (!storage.clientConfig().current().autoPruneStorage) return;
		try {
			StateHistory.autoPrune(storage);
		} catch (IOException e) {
			LOGGER.warn(failureMessage, e);
		}
	}

	void preloadProgress(PreloadProgress preloadProgress) {
		this.preloadProgress = preloadProgress == null ? PreloadProgress.NOOP : preloadProgress;
	}

	private Applied applyUpdate(Prepared plan, Runnable beforeProjection) throws Exception {
		SelectedModpackTarget target = plan.target;
		String modpackId = target.manifest().modpackId();
		if (plan.mode == UpdatePreview.Mode.ROLLBACK) new ProjectionOwnership(storage).declareDetached(modpackId);
		recordChangelogs(plan, plan.update);
		Set<String> newGroups = plan.mode == UpdatePreview.Mode.UPDATE ? newlyAddedChoosableGroups(target) : Set.of();
		storage.selections().put(modpackId, target.selection().intent());
		if (Environment.isPrelaunching()) preloadProgress.stage("Applying updates...");
		UpdateCommit.Applied applied = new UpdateCommit(storage).beforeProjection(beforeProjection)
				.run(
						new UpdateCommit.Fresh(
								() -> commitPlanObjects(plan, plan.update), plan.update.plannedAgainst().supersedes(),
								cause -> commitPlanObjects(plan, replan(plan, cause))))
				.requireApplied();
		UpdatePlan committed = applied.transaction().plan();
		// The transaction is committed and its journal retired, so these are bookkeeping tails: a failure must warn,
		// not invert a durable commit into a reported failure.
		if (connectionInfo != null && connectionInfo.isComplete()) {
			try {
				ConnectionStore.saveConnection(storage, modpackId, connectionInfo);
			} catch (IOException e) {
				LOGGER.warn(
						"Modpack generation committed, but the connection record could not be saved; the next sync rewrites it",
						e);
			}
		}
		if (attaching) {
			try {
				attach(storage, modpackId);
			} catch (IOException e) {
				LOGGER.warn(
						"Modpack generation committed, but the pack could not be attached again; it still reads as detached until the next sync",
						e);
			}
		}
		prune("Modpack generation committed, but automatic storage pruning failed");
		Boolean allowed = plan.launchWritesUnverified;
		plan.launchWritesUnverified = null;
		if (allowed != null) LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, modpackId, allowed);
		LaunchApplyState.renewTrustLease(storage, modpackId);
		if (!newGroups.isEmpty()) LaunchApplyState.recordNewGroups(storage, modpackId, newGroups);
		LaunchApplyState.recordStandardModsFingerprint(storage);
		reconcileStaging();
		return new Applied(
				plan.changelogs, plan.installKind, committed.restartReasons(), plan.touchedStandardEarlyServiceMod,
				applied.handledPaths(), newGroups);
	}

	private Applied applyRemoval(Prepared plan, Runnable beforeProjection) throws Exception {
		boolean remove = plan.mode == UpdatePreview.Mode.REMOVAL;
		String modpackId = plan.removal.installed().modpackId;
		if (remove) storage.selections().remove(modpackId);
		UpdatePreview appliedPreview = removalPreview(plan);
		UpdateCommit.Applied applied = new UpdateCommit(storage).beforeProjection(beforeProjection)
				.run(
						new UpdateCommit.Fresh(
								() -> UpdateCommit.Built.of(
										plans.transactionOf(plan.removal, remove, storage.overlayDigest(modpackId))),
								plan.removal.plannedAgainst().supersedes(),
								cause -> rebuildRemoval(plan, remove, cause)))
				.requireApplied();
		prune("The modpack was " + (remove ? "removed" : "deactivated") + ", but automatic storage pruning failed");
		plan.changelogs.replaceWith(appliedPreview);
		LaunchApplyState.recordStandardModsFingerprint(storage);
		return new Applied(
				plan.changelogs, InstallKind.INSTALLED, plan.removal.plan().restartReasons(), false,
				applied.handledPaths(), Set.of());
	}

	private Applied applyRestore(Prepared plan, Runnable beforeProjection) throws IOException {
		long seq = plan.restore.restoreSeq;
		plan.changelogs.replaceWith(plan.plan().consequences());
		UpdateCommit.Applied applied = new UpdateCommit(storage).beforeProjection(beforeProjection)
				.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(plan.restore), cause -> {
					UpdateTransaction rebuilt = StateHistory.buildRestoreTransaction(storage, seq);
					plan.changelogs.replaceWith(rebuilt.plan().consequences());
					return UpdateCommit.Built.of(rebuilt);
				}))
				.requireApplied();
		LaunchApplyState.recordStandardModsFingerprint(storage);
		LOGGER.info(
				"Went back to timeline snapshot {} ({} changed paths)", seq,
				plan.changelogs.changedOrRemovedPaths().size());
		return new Applied(
				plan.changelogs, InstallKind.INSTALLED, applied.transaction().plan().restartReasons(), false,
				applied.handledPaths(), Set.of());
	}

	UpdatePreview preview(Prepared plan) throws IOException {
		if (plan.removal != null) return removalPreview(plan);
		UpdatePreview preview = previewFor(plan, plan.mirrorHeadFallback)
				.withReferences(resolveMainPageReferences(plan.update));
		return plan.mode == UpdatePreview.Mode.ROLLBACK ? preview.withMode(UpdatePreview.Mode.ROLLBACK) : preview;
	}

	private UpdatePreview previewFor(Prepared plan, boolean mirrorHeadFallback) throws IOException {
		SelectedModpackTarget target = plan.target;
		String modpackId = target.manifest().modpackId();
		List<JournalEntry> journal = new PackMirror(storage).journalEntries(modpackId);
		// Acquisition's completion check has already thrown unless every target object is locally present.
		return UpdatePreview
				.forUpdate(
						plan.update.plan(), target.selection(), journal, installedToken(modpackId, mirrorHeadFallback))
				.withFeatureManifest(target.manifest())
				.withNewGroups(newlyAddedChoosableGroups(target))
				.withUnownedLocalMods(plan.update.unownedLocalMods().keySet().stream().sorted().toList())
				.withRemainingWireBytes(0);
	}

	/** The installed bookmark that cuts a preview's journal tail, or the mirror's last entry as the switch flow's fallback. */
	private String installedToken(String modpackId, boolean mirrorHeadFallback) throws IOException {
		ActivePointerView state = storage.activePointer();
		if (state != null && modpackId.equals(state.modpackId())) return state.contentToken();
		return mirrorHeadFallback ? new PackMirror(storage).lastJournalToken(modpackId).orElse("") : "";
	}

	/**
	 * The optional groups this target offers that the applied generation did not. The mirror cannot answer: fetching the
	 * target already made it the newest entry there.
	 */
	private Set<String> newlyAddedChoosableGroups(SelectedModpackTarget target) throws IOException {
		ActiveState active = storage.activeState();
		if (active == null || active.manifest() == null || !active.modpackId().equals(target.manifest().modpackId())) {
			return Set.of();
		}
		Set<String> known = active.manifest().groups().keySet();
		Set<String> added = new TreeSet<>();
		target.manifest().groups().forEach((id, group) -> {
			if (group.selection().choosable() && !known.contains(id)) added.add(id);
		});
		return added;
	}

	private void recordChangelogs(Prepared plan, ApplyPlan.PreparedPlan update) throws IOException {
		UpdatePreview applied = previewFor(plan, false).withReferences(resolveMainPageReferences(update));
		plan.changelogs.replaceWith(applied);
		if (update.plan().restartReasons().contains(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH)) {
			ModpackJsons.ModpackContentFields pack = plan.target.flatTarget();
			plan.changelogs.setRequiredLauncherVersions(pack.mcVersion, pack.loader, pack.loaderVersion);
		}
		ChangeSet.Summary summary = plan.changelogs.changeSet().summary();
		LOGGER.info(
				"Prepared update changes: {} changed, {} removed", summary.addedFiles() + summary.modifiedFiles(),
				summary.removedFiles());
	}

	private UpdateCommit.Built commitPlanObjects(Prepared plan, ApplyPlan.PreparedPlan update) throws IOException {
		// A retried commit re-reads the journal on purpose: the plan's ownership proofs ride on the ledger it recorded.
		if (!plan.objectsPrepared) {
			plans.preparePlanObjects(update.plan(), plan.target.flatTarget(), update.mergeResolution());
		}
		plan.touchedStandardEarlyServiceMod = plans.touchesStandardEarlyServiceMod(update.plan());
		return plans.transaction(update, plan.target, plan.mode == UpdatePreview.Mode.ROLLBACK ? "ROLLBACK" : "");
	}

	private ApplyPlan.PreparedPlan replan(Prepared plan, UpdateCommit.Cause cause) throws IOException {
		try {
			ApplyPlan.PreparedPlan observed = plans.replanUpdate(
					plan.target, plan.localMods, plan.plan(), cause.blockedPath(),
					"Mutable input changed the reviewed update consequences", PrismMeta::isVersionResolvable);
			recordChangelogs(plan, observed);
			return observed;
		} catch (UpdateReplanRequiredException e) {
			LOGGER.error(
					"The rebuilt update plan no longer matches the reviewed outcome; the first apply failed with: {}",
					cause.message());
			throw e;
		}
	}

	private UpdateCommit.Built rebuildRemoval(Prepared plan, boolean remove, UpdateCommit.Cause cause)
			throws IOException {
		try {
			return plans.replanRemoval(
					plan.removal.plan(), remove, cause.blockedPath(),
					"Mutable input changed the reviewed removal consequences");
		} catch (UpdateReplanRequiredException e) {
			LOGGER.error(
					"The rebuilt removal plan no longer matches the reviewed outcome; the first apply failed with: {}",
					cause.message());
			throw e;
		}
	}

	private UpdatePreview removalPreview(Prepared plan) throws IOException {
		return UpdatePreview.create(plan.removal.plan(), plan.removal.selection(), plan.mode)
				.withFeatureManifest(new PackMirror(storage).policyDocument(plan.removal.installed().policySha1));
	}

	/** The selected target's remaining wire cost: missing objects minus finished staging slices. */
	long remainingSelectedBytes() throws IOException {
		SelectedModpackTarget target = requireTarget();
		if (target.flatTarget() == null) throw new IOException("Selected modpack target is unavailable");
		ClientGenerationDiff.Result observed = ClientGenerationInventory
				.objects(storage, target, storage.clientConfig().current());
		return remainingBytes(observed.objects().fetchItems());
	}

	/** Acquires the first install's target objects before the welcome, so the review does not move under the player. */
	void preacquire() throws Exception {
		SelectedModpackTarget target = requireTarget();
		ClientGenerationDiff.Result observed = ClientGenerationInventory
				.objects(storage, target, storage.clientConfig().current());
		acquire(observed.objects(), storage.identity().files, false);
	}

	// --- acquisition: verified local copies, platform lookup, and the missing-object downloads ---

	/** Remaining wire cost of the diff's missing objects, counting finished staging slices as already fetched. */
	long remainingBytes(Collection<ModpackJsons.ModpackContentFields.ModpackContentItem> items) throws IOException {
		long bytes = 0;
		for (var item : items) bytes += PartialResume.remainingBytes(storage.stagingDirectory(), item.sha1, item.size);
		return bytes;
	}

	void acquire(ClientGenerationDiff.ObjectCensus objects, FileCache cache, boolean playerFacing) throws Exception {
		acquire(objects, cache, playerFacing, cancelled);
	}

	private void acquire(
			ClientGenerationDiff.ObjectCensus objects,
			FileCache cache,
			boolean playerFacing,
			AtomicBoolean stopped) throws Exception {
		if (playerFacing) WorkStatus.phase(WorkStatus.Phase.CHECKING);
		failed.clear();
		reserveObjects(objects.targetHashes());
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> itemsByHash = objects.items();
		Set<ModpackJsons.ModpackContentFields.ModpackContentItem> missing = new LinkedHashSet<>();
		for (String hash : objects.unresolved()) {
			ModpackJsons.ModpackContentFields.ModpackContentItem item = itemsByHash.get(hash);
			if (item == null) continue;
			ClientObjectStore.Acquisition acquisition = ClientObjectStore.acquireVerified(
					storage.objectFile(hash), hash, item.size, objects.sources().getOrDefault(hash, List.of()), cache,
					ClientObjectStore.CorruptObjectPolicy.EVICT_AND_REPORT);
			if (acquisition.outcome() == ClientObjectStore.Acquisition.Outcome.EVICTION_FAILED) {
				LOGGER.error("Failed to evict corrupt store object {}", hash, acquisition.evictionFailure());
			}
			if (acquisition.missing()) missing.add(item);
		}
		if (missing.isEmpty()) {
			LOGGER.info("All {} selected modpack objects are already acquired locally", objects.targetHashes().size());
			if (playerFacing) WorkStatus.phase(WorkStatus.Phase.PREPARING);
			return;
		}

		PackTransport transport = requireTransferTransport();
		long start = System.currentTimeMillis();
		long totalBytes = remainingBytes(missing);
		FetchManager fetchManager = sourceFetch(missing);
		// Wait for the batched Modrinth/CurseForge lookup on every acquisition path (including first-install preacquire
		// and preload) so platform-listed mods download from MR/CF for author credit and export-http never 404s.
		if (fetchManager.totalFiles() > 0 && !fetchManager.isComplete() && !fetchManager.isCancelled()) {
			fetchManager.fetch();
		}
		try {
			if (!downloadModpack(missing, transport, start, totalBytes, fetchManager, playerFacing, cache, stopped)) {
				throw new IOException("One or more selected modpack objects could not be acquired");
			}
		} catch (Exception | Error e) {
			DownloadManager manager = downloadManager;
			if (manager != null && !manager.isCancelled()) manager.cancelAllAndShutdown();
			throw e;
		}
		if (playerFacing) WorkStatus.phase(WorkStatus.Phase.PREPARING);
	}

	/**
	 * Pins every target object the acquisition may touch for the whole apply session. The additive lease outlives a
	 * collection's receipt rewrite, so the same instance's own prune cannot unpin a download in flight.
	 */
	private synchronized void reserveObjects(Set<String> hashes) throws IOException {
		if (hashes.isEmpty()) return;
		if (reservedObjectLease == null) reservedObjectLease = ClientObjectStore.acquireLease(storage, hashes);
		else reservedObjectLease.add(hashes);
	}

	private boolean downloadModpack(
			Set<ModpackJsons.ModpackContentFields.ModpackContentItem> files,
			PackTransport transport,
			long startFetching,
			long totalBytes,
			FetchManager fetchManager,
			boolean playerFacing,
			FileCache cache,
			AtomicBoolean stopped) throws IOException, InterruptedException {
		if (files.isEmpty()) {
			LOGGER.info("No files to download.");
			return true;
		}

		LOGGER.info("In queue left {} files to download ({})", files.size(), ByteFormat.formatSize(totalBytes));
		if (fetchManager.totalFiles() > 0 && fetchManager.isComplete()) {
			LOGGER.info(
					"Third-party sources ready ({} of {} files matched)", fetchManager.resolvedFiles(),
					fetchManager.totalFiles());
		}

		DownloadManager manager = new DownloadManager(
				totalBytes, storage.dataLocation(), storage.stagingDirectory(), fetchManager, cache);
		if (!beginDownload(manager, stopped)) {
			// The player cancelled while the waiting track or the lookup was starting, so this run must never pump a body.
			fetchManager.cancel();
			manager.finish();
			LOGGER.info("Download canceled");
			return false;
		}
		try {
			if (playerFacing) showDownload();
			manager.attachTransport(transport);
			Map<String, Path> deltaBases = deltaBases(files);
			boolean prelaunching = Environment.isPrelaunching();
			int total = files.size();
			AtomicInteger completed = new AtomicInteger();
			if (prelaunching) preloadProgress.progress("Downloading 0 / " + total, 0, total);
			for (var serverItem : files) {
				List<DownloadSource> sources = fetchManager.sourcesFor(serverItem.sha1);
				Consumer<DownloadManager.FailureCategory> failureCallback = category -> failed
						.put(serverItem, category);
				Runnable successCallback = prelaunching ? () -> {
					int done = completed.incrementAndGet();
					preloadProgress.progress("Downloading " + done + " / " + total, done, total);
				} : () -> {};
				manager.enqueueOnly(
						serverItem.file, serverItem.sha1, serverItem.murmur,
						ModpackContentType.platformProjectKind(serverItem.file), sources, serverItem.size,
						deltaBases.get(serverItem.sha1), successCallback, failureCallback);
			}
			manager.startQueued();

			manager.joinAll();
			if (prelaunching && !manager.isCancelled() && failed.isEmpty()) {
				preloadProgress.stage("Applying updates...");
			}
			LOGGER.info("Finished downloading files in {}ms", System.currentTimeMillis() - startFetching);
			if (manager.isCancelled()) {
				LOGGER.info("Download canceled");
				return false;
			}
			if (failed.isEmpty()) return true;
			if (failed.values()
					.stream()
					.anyMatch(category -> category != DownloadManager.FailureCategory.REMOTE_SOURCE)) {
				LOGGER.error("Object acquisition failed locally; regeneration is not allowed: {}", failed);
				return false;
			}
			List<ManualDownloadView.Item> manual = manualDownloads(fetchManager);
			if (!manual.isEmpty()) {
				if (!playerFacing || !ScreenManager.hasScreen()) {
					throw new ManualDownloadRequiredException(manual.size());
				}
				return awaitManualDownloads(manual, cache);
			}
			LOGGER.error(
					"Remote object acquisition failed for {}; the advertised generation remains unchanged",
					failed.keySet());
			return false;
		} finally {
			manager.finish();
		}
	}

	/** The failed files as browser downloads, or nothing when any of them has no page to download it from. */
	private List<ManualDownloadView.Item> manualDownloads(FetchManager fetchManager) {
		List<ManualDownloadView.Item> items = new ArrayList<>();
		for (ModpackJsons.ModpackContentFields.ModpackContentItem item : failed.keySet()) {
			String url = fetchManager.manualDownloadUrlFor(item.sha1);
			if (url == null) return List.of();
			String cfName = fetchManager.curseForgeFileNameFor(item.sha1);
			String fileName = cfName != null ? cfName : fileNameOf(item.file);
			items.add(new ManualDownloadView.Item(item.file, fileName, item.sha1, item.size, url));
		}
		return items;
	}

	private boolean awaitManualDownloads(List<ManualDownloadView.Item> items, FileCache cache)
			throws InterruptedException {
		ManualDownloadSession session = new ManualDownloadSession(items, storage, cache);
		synchronized (this) {
			if (cancelled.get() || closed.get()) return false;
			manualDownload = session;
		}
		LOGGER.info("Waiting for manual browser download of {} CurseForge opt-out file(s)", items.size());
		ScreenManager.manualDownload(session, modpackName(), this::cancelFromPlayer);
		if (!session.awaitCompletion()) {
			LOGGER.info("Manual download canceled");
			return false;
		}
		ScreenManager.waiting(this::cancelFromPlayer);
		failed.clear();
		return true;
	}

	private synchronized void cancelManualDownload() {
		if (manualDownload != null) manualDownload.cancel();
	}

	private static String fileNameOf(String logicalPath) {
		if (logicalPath == null) return "";
		int slash = logicalPath.lastIndexOf('/');
		return slash >= 0 && slash + 1 < logicalPath.length() ? logicalPath.substring(slash + 1) : logicalPath;
	}

	/** The installed object each missing archive most likely updates: the active pack's files still in the store. */
	private Map<String, Path> deltaBases(Set<ModpackJsons.ModpackContentFields.ModpackContentItem> files) {
		Map<String, String> targets = new HashMap<>();
		for (var item : files) {
			if (ZipDelta.eligible(item.file, item.size)) targets.put(item.file, item.sha1);
		}
		if (targets.isEmpty()) return Map.of();
		Map<String, String> installed = new HashMap<>();
		try {
			Optional<PackDocument> active = new ClientGenerationStore(storage).activeDocument();
			if (active.isEmpty()) return Map.of();
			for (GroupManifest.Group group : active.get().manifest().groups().values()) {
				group.files().forEach((path, file) -> installed.put(path, file.sha1()));
			}
		} catch (IOException e) {
			LOGGER.warn("Could not read the installed pack, so every archive downloads whole", e);
			return Map.of();
		}
		Set<String> hashes = new HashSet<>(targets.values());
		hashes.addAll(installed.values());
		Map<String, String> projectKeys = new HashMap<>();
		platformCache.getAll(hashes).forEach((hash, record) -> {
			String key = platformProjectKey(record);
			if (key != null) projectKeys.put(hash, key);
		});
		Map<String, Path> bases = new HashMap<>();
		DeltaBases.choose(targets, installed, projectKeys).forEach((target, base) -> {
			Path object = storage.objectFile(base);
			if (Files.isRegularFile(object)) bases.put(target, object);
		});
		return bases;
	}

	private static String platformProjectKey(PlatformCache.Record record) {
		if (record.modrinth() != null && record.modrinth().mainPageUrl() != null
				&& !record.modrinth().mainPageUrl().isBlank()) {
			return "mr:" + record.modrinth().mainPageUrl();
		}
		if (record.curseforge() != null && record.curseforge().projectPageUrl() != null
				&& !record.curseforge().projectPageUrl().isBlank()) {
			return "cf:" + record.curseforge().projectPageUrl();
		}
		return null;
	}

	/**
	 * Claims the download slot only while the player has not cancelled, so a cancel that raced the lookup cannot be
	 * followed by a fresh run. {@code stopped} says the same about one background download.
	 */
	private synchronized boolean beginDownload(DownloadManager manager, AtomicBoolean stopped) {
		if (cancelled.get() || closed.get() || stopped.get()) return false;
		downloadManager = manager;
		return true;
	}

	/** Shows the running download with its screen, waiting music and status, and says whether one was running. */
	private boolean showDownload() {
		DownloadManager manager = downloadManager;
		if (manager == null || !manager.isRunning() || cancelled.get()) return false;
		try {
			WaitingMusic.start(requireTransferTransport(), storage, waitingMusicSha1);
		} catch (IOException e) {
			LOGGER.debug("No transport for the waiting music", e);
		}
		WorkStatus.phase(WorkStatus.Phase.DOWNLOADING);
		ScreenManager.download(manager, modpackName(), this::cancelFromPlayer);
		return true;
	}

	SourceAvailability sourceAvailability() {
		FetchManager manager = sourceFetchManager;
		if (manager == null) return new SourceAvailability(0, 0, true, false);
		return new SourceAvailability(
				manager.totalFiles(), manager.resolvedFiles(), manager.isComplete(), manager.isCancelled());
	}

	List<String> mainPageUrlsForCatalogue(String location, String path) {
		FetchManager manager = sourceFetchManager;
		SelectedModpackTarget target = selectedTarget;
		if (manager == null || target == null || path == null || path.isBlank()) return List.of();
		var items = target.completeTarget().list;
		if (items == null) return List.of();
		for (var item : items) {
			if (path.equals(item.file)) {
				return item.sha1 == null || item.sha1.isBlank() ? List.of() : manager.mainPageUrlsFor(item.sha1);
			}
		}
		return List.of();
	}

	void startSourceFetch() throws IOException, InterruptedException {
		if (sourceFetchManager != null && sourceFetchManager.isCancelled()) sourceFetchManager = null;
		if (sourceFetchManager == null) {
			SelectedModpackTarget target = selectedTarget;
			ModpackJsons.ModpackContentFields catalogue = target == null ? null : target.completeTarget();
			List<FetchManager.FetchData> fetchData = catalogue == null || catalogue.list == null ? List.of()
					: fetchData(catalogue.list);
			if (!fetchData.isEmpty()) beginSourceFetch(fetchData);
		}
		if (sourceFetchManager != null) sourceFetchManager.fetch();
	}

	/**
	 * Joins an in-flight Modrinth/CurseForge lookup, so a review presented afterwards carries the final unverified
	 * verdict instead of a late arrival flipping it. Bounded by the platform APIs' own HTTP timeouts. A cancelled
	 * lookup aborts; it is not a settled miss.
	 */
	void awaitSourceLookup() throws InterruptedException {
		FetchManager manager = sourceFetchManager;
		if (manager == null || (manager.isComplete() && !manager.isCancelled())) return;
		if (manager.isCancelled()) throw new InterruptedException("Third-party source lookup was cancelled");
		manager.fetch();
	}

	/** A sha1 counts as first-party when the running lookup confirmed it on a platform, downloadable or not, or the batch-read cache holds a resolution. */
	private record SelectedJarBreakdown(List<String> unverifiedPaths, SourceCounts counts) {
		private static final SelectedJarBreakdown EMPTY = new SelectedJarBreakdown(
				List.of(), new SourceCounts(0, 0, 0));
	}

	private SelectedJarBreakdown classifySelectedJars() {
		SelectedModpackTarget target = selectedTarget;
		FetchManager manager = sourceFetchManager;
		if (target == null || target.flatTarget().list == null
				|| manager != null && (!manager.isComplete() || manager.isCancelled())) {
			return SelectedJarBreakdown.EMPTY;
		}
		Set<String> hashes = new LinkedHashSet<>();
		for (var item : target.flatTarget().list) {
			if (JarUtils.hasJarExtension(item.file) && item.sha1 != null && !item.sha1.isBlank()) hashes.add(item.sha1);
		}
		Map<String, PlatformCache.Record> records = hashes.isEmpty() ? Map.of() : platformCache.getAll(hashes);
		List<String> unverified = new ArrayList<>();
		int modrinth = 0, curseforge = 0, serverOnly = 0;
		for (var item : target.flatTarget().list) {
			if (!JarUtils.hasJarExtension(item.file)) continue;
			boolean modrinthHit = platformHit(item.sha1, records, DownloadSource.Provider.MODRINTH);
			boolean curseforgeHit = platformHit(item.sha1, records, DownloadSource.Provider.CURSEFORGE);
			if (modrinthHit) modrinth++;
			if (curseforgeHit) curseforge++;
			if (!modrinthHit && !curseforgeHit) {
				serverOnly++;
				unverified.add(item.file);
			}
		}
		return new SelectedJarBreakdown(List.copyOf(unverified), new SourceCounts(modrinth, curseforge, serverOnly));
	}

	private boolean firstPartyHit(String sha1, Map<String, PlatformCache.Record> records) {
		return platformHit(sha1, records, DownloadSource.Provider.MODRINTH)
				|| platformHit(sha1, records, DownloadSource.Provider.CURSEFORGE);
	}

	List<String> unverifiedSelectedJarPaths() {
		return classifySelectedJars().unverifiedPaths();
	}

	/** Jar counts by lookup source over the target's selected files; the server-only count equals the unverified set. */
	SourceCounts selectedJarSourceCounts() {
		return classifySelectedJars().counts();
	}

	/** Same hit semantics as {@link #firstPartyHit}, narrowed to one platform: the running lookup or a persisted cache record. */
	private boolean platformHit(
			String sha1,
			Map<String, PlatformCache.Record> records,
			DownloadSource.Provider provider) {
		if (sha1 == null || sha1.isBlank()) return false;
		FetchManager manager = sourceFetchManager;
		if (manager != null && manager.listedOn(sha1, provider)) return true;
		PlatformCache.Record record = records.get(sha1.toLowerCase(Locale.ROOT));
		return record != null && (provider == DownloadSource.Provider.MODRINTH ? record.modrinth() != null
				: record.curseforge() != null);
	}

	int planUnverifiedJarCount(UpdatePlan plan) {
		if (plan == null) return 0;
		List<UpdatePlan.FileEdit> jarEdits = new ArrayList<>();
		Set<String> hashes = new LinkedHashSet<>();
		for (UpdatePlan.FileEdit operation : plan.files()) {
			if (operation.after() == null || !operation.hasWork() || operation.landed()) continue;
			if (!JarUtils.hasJarExtension(operation.relativePath())) continue;
			jarEdits.add(operation);
			if (operation.expectedHash() != null && !operation.expectedHash().isBlank()) {
				hashes.add(operation.expectedHash());
			}
		}
		Map<String, PlatformCache.Record> records = hashes.isEmpty() ? Map.of() : platformCache.getAll(hashes);
		int count = 0;
		for (UpdatePlan.FileEdit operation : jarEdits) {
			if (!firstPartyHit(operation.expectedHash(), records)) count++;
		}
		return count;
	}

	boolean planWritesUnverifiedJar(UpdatePlan plan) {
		return planUnverifiedJarCount(plan) > 0;
	}

	/** Platforms the running lookup could not reach; empty when no lookup ran or both answered. */
	Set<DownloadSource.Provider> unreachableProviders() {
		FetchManager manager = sourceFetchManager;
		return manager == null ? Set.of() : manager.unreachableProviders();
	}

	FetchManager sourceFetch(Collection<ModpackJsons.ModpackContentFields.ModpackContentItem> items) {
		List<FetchManager.FetchData> fetchData = fetchData(items);
		FetchManager current = sourceFetchManager;
		if (current != null && !current.isCancelled()
				&& fetchData.stream().allMatch(item -> current.tracks(item.sha1()))) {
			return current;
		}
		if (current != null) current.cancel();
		return beginSourceFetch(fetchData);
	}

	private static List<FetchManager.FetchData> fetchData(
			Collection<ModpackJsons.ModpackContentFields.ModpackContentItem> items) {
		Map<String, FetchManager.FetchData> unique = new LinkedHashMap<>();
		for (var item : items) addSourceFetchData(unique, item.file, item.sha1, item.murmur);
		return new ArrayList<>(unique.values());
	}

	private FetchManager beginSourceFetch(List<FetchManager.FetchData> fetchData) {
		sourceFetchManager = new FetchManager(fetchData, platformCache);
		sourceFetchManager.fetchAsync();
		return sourceFetchManager;
	}

	private static void addSourceFetchData(
			Map<String, FetchManager.FetchData> unique,
			String file,
			String sha1,
			String murmur) {
		if (!ModpackContentType.needsPlatformLookup(file) || sha1 == null || sha1.isBlank()) return;
		unique.putIfAbsent(
				sha1, new FetchManager.FetchData(file, sha1, murmur, ModpackContentType.platformProjectKind(file)));
	}

	ChangeSet.ReferenceProvider resolveMainPageReferences(ApplyPlan.PreparedPlan prepared) {
		FetchManager manager = sourceFetchManager;
		if (manager == null) return (location, path) -> List.of();
		Map<UpdatePlan.FileKey, String> hashes = new LinkedHashMap<>();
		for (UpdatePlan.FileEdit operation : prepared.plan().files()) {
			if (!operation.hasWork() || operation.landed()) continue;
			UpdatePlan.FileKey file = new UpdatePlan.FileKey(operation.root(), operation.relativePath());
			if (operation.after() != null) hashes.put(file, operation.expectedHash());
			else {
				UpdatePlan.FileState original = prepared.originalFiles().get(file);
				if (original != null && original.sha1() != null) hashes.put(file, original.sha1());
			}
		}
		Map<UpdatePlan.FileKey, List<String>> resolved = new LinkedHashMap<>();
		for (var entry : hashes.entrySet()) {
			List<String> mainPageUrls = manager.mainPageUrlsFor(entry.getValue());
			if (mainPageUrls.isEmpty()) continue;
			resolved.put(entry.getKey(), mainPageUrls);
		}
		Map<UpdatePlan.FileKey, List<String>> references = Map.copyOf(resolved);
		return (location, path) -> {
			try {
				return references
						.getOrDefault(new UpdatePlan.FileKey(UpdatePlan.Root.valueOf(location), path), List.of());
			} catch (IllegalArgumentException e) {
				return List.of();
			}
		};
	}

	/** Stops an incomplete lookup so a cancelled or closing session leaves no network work behind. */
	private void cancelSourceFetch() {
		FetchManager sourceFetch = sourceFetchManager;
		if (sourceFetch != null && !sourceFetch.isComplete()) sourceFetch.cancel();
	}

	private synchronized void drainDownload() {
		DownloadManager manager = downloadManager;
		if (manager != null && manager.isRunning()) manager.cancelAllAndShutdown();
	}

	private synchronized void releaseReservations() {
		SharedObjectOwnership.Lease lease = reservedObjectLease;
		reservedObjectLease = null;
		if (lease == null) return;
		try {
			lease.close();
		} catch (IOException e) {
			LOGGER.warn(
					"Could not release in-flight CAS ownership; its objects stay pinned until the process exits or the next receipt refresh",
					e);
		}
	}

	private void checkpointCaches() {
		try {
			storage.identity().checkpoint();
		} catch (IOException e) {
			LOGGER.warn(
					"Could not persist the identity caches for {}; they are rebuilt next launch",
					storage.gameDirectory(), e);
		}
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

	void requireLiveConnection() throws IOException {
		if (connectionInfo == null || !connectionInfo.isComplete()) {
			throw new IOException("Modpack connection is unavailable");
		}
		requireTransferTransport();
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
		last = null;
		cancelBackgroundPrefetch();
		cancelSourceFetch();
		drainDownload();
		cancelManualDownload();
		releaseReservations();
		synchronized (this) {
			if (closed.compareAndSet(false, true)) {
				if (transport != null) {
					transport.close();
					transport = null;
				}
				checkpointCaches();
			}
		}
	}
}
