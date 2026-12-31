package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.launchers.PrismMeta;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.update.ActivePointerView;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.OwedFiles;
import pl.skidam.automodpack_core.update.PackMirror;
import pl.skidam.automodpack_core.update.PackVisit;
import pl.skidam.automodpack_core.update.ProjectionOwnership;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.StateRestore;
import pl.skidam.automodpack_core.update.StorageCleanUp;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.RestartReason;
import pl.skidam.automodpack_core.update.UpdatePreview;
import pl.skidam.automodpack_core.update.UpdateReplanRequiredException;
import pl.skidam.automodpack_core.update.UpdateTransaction;

/**
 * The client apply engine: plan, one decision, preview, consent and commit for an update, switch, rollback, removal, or
 * timeline restore. It returns data; every flow turns that into a screen, a relaunch, or an exit. One prepared plan
 * carries the consent it was approved under, so a review can never apply another plan's work. {@link Acquisition} gets
 * the files a plan needs, {@link SourceLookup} says what the platforms know about them, and {@link PackConnection} is
 * the way to the server.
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
			Set<RestartReason> restartReasons,
			boolean touchedStandardEarlyServiceMod,
			Set<String> changedPaths,
			Set<String> handledPaths,
			Set<String> newGroups) {}

	/**
	 * One planned move of the instance. Each kind builds its own transaction, builds it again after a refused commit, and
	 * describes itself for the summary; {@link #apply} is the same for all of them.
	 */
	abstract static sealed class Prepared permits Update, Leaving, Restoring {
		abstract UpdatePlan plan();

		InstallKind installKind() {
			return InstallKind.INSTALLED;
		}

		/** The optional groups this move brings that the player has not seen offered. */
		Set<String> newGroups() {
			return Set.of();
		}

		/** Fills in what the player reads about this move once it is applied. */
		abstract void describe(Changelogs changelogs) throws IOException;

		abstract UpdateCommit.Built build() throws IOException;

		/** Builds the move again from what is on disk now; one the player reviewed must come out the same. */
		abstract UpdateCommit.Built rebuild(UpdateCommit.Cause cause, Changelogs changelogs) throws IOException;

		/** The bookkeeping after the commit, also when files of it still wait for a restart. */
		void committed() {}

		/** Whether it changed a jar of the player's own mods that the loader already runs services from. */
		boolean touchedStandardEarlyServiceMod() {
			return false;
		}
	}

	/** An update, a switch, or a rollback to {@link #target}. */
	final class Update extends Prepared {
		private final ApplyPlan.PlannedUpdate planned;
		private final boolean rollback;
		/** Whether every object is in the store; a preview is planned before anything is fetched. */
		private final boolean acquired;
		/** What the plan still had to download when it was made. */
		private final long remainingBytes;
		private final InstallKind installKind;
		private final ExistingMods localMods;
		/** Where fetching for this plan shows itself. */
		private final AcquisitionView view;
		/** Read as the plan is made, because a commit that is retried may already have moved the active pointer. */
		private final List<JournalEntry> news;
		private final Set<String> addedGroups;
		/** The player's answer, set as they consent; null leaves what the pack already has. */
		private Boolean launchWritesUnverified;
		private boolean touchedStandardEarlyServiceMod;

		private Update(ApplyPlan.PlannedUpdate planned, boolean rollback, boolean acquired, long remainingBytes,
				InstallKind installKind, ExistingMods localMods, AcquisitionView view) throws IOException {
			this.planned = planned;
			this.rollback = rollback;
			this.acquired = acquired;
			this.remainingBytes = remainingBytes;
			this.installKind = installKind;
			this.localMods = localMods;
			this.view = view;
			// Going back installs nothing the server published since, so there is no news to show.
			this.news = rollback ? List.of() : newsFor(planned.target().manifest().modpackId());
			this.addedGroups = newlyAddedChoosableGroups(planned.target());
		}

		@Override
		UpdatePlan plan() {
			return planned.plan();
		}

		@Override
		InstallKind installKind() {
			return installKind;
		}

		SelectedModpackTarget target() {
			return planned.target();
		}

		String modpackId() {
			return target().manifest().modpackId();
		}

		/** The pack version the plan starts from; null when no pack is active. */
		ModpackContentFields installed() {
			return planned.installed();
		}

		Map<String, FileState> unownedLocalMods() {
			return planned.unownedLocalMods();
		}

		/** Whether it leaves local mods beside the pack that were not there when it last ran, so only the player can say. */
		boolean leavesNewLocalMods() throws IOException {
			return !StateHistory.lastRanWith(storage, modpackId(), unownedLocalMods());
		}

		@Override
		Set<String> newGroups() {
			return rollback ? Set.of() : addedGroups;
		}

		UpdatePreview preview() {
			UpdatePreview preview = previewWith(planned);
			return rollback ? preview.withMode(UpdatePreview.Mode.ROLLBACK) : preview;
		}

		private UpdatePreview previewWith(ApplyPlan.PlannedUpdate pages) {
			return UpdatePreview.forUpdate(planned.plan(), target().selection(), news)
					.withFeatureManifest(target().manifest())
					.withNewGroups(addedGroups)
					.withUnownedLocalMods(List.copyOf(unownedLocalMods().keySet()))
					.withRemainingWireBytes(remainingBytes)
					.withReferences(sources.pagesOf(pages));
		}

		@Override
		void describe(Changelogs changelogs) {
			describe(changelogs, planned);
		}

		/** {@code latest} is what the commit runs; what the player reviewed stays what they read. */
		private void describe(Changelogs changelogs, ApplyPlan.PlannedUpdate latest) {
			changelogs.replaceWith(previewWith(latest));
			if (latest.plan().restartReasons().contains(RestartReason.MANUAL_VERSION_SWITCH)) {
				ModpackContentFields pack = target().flatTarget();
				changelogs.setRequiredLauncherVersions(pack.mcVersion, pack.loader, pack.loaderVersion);
			}
			ChangeSet.Summary summary = changelogs.changeSet().summary();
			LOGGER.info(
					"Prepared update changes: {} changed, {} removed", summary.addedFiles() + summary.modifiedFiles(),
					summary.removedFiles());
		}

		@Override
		UpdateCommit.Built build() throws IOException {
			return build(planned);
		}

		@Override
		UpdateCommit.Built rebuild(UpdateCommit.Cause cause, Changelogs changelogs) throws IOException {
			return replanned(cause, () -> {
				ApplyPlan.PlannedUpdate latest = plans.replan(planned, localMods, cause.blockedPath());
				describe(changelogs, latest);
				return build(latest);
			});
		}

		private UpdateCommit.Built build(ApplyPlan.PlannedUpdate latest) throws IOException {
			// A retried commit re-reads the journal on purpose: the plan's ownership proofs ride on the ledger it recorded.
			plans.requireObjects(latest);
			touchedStandardEarlyServiceMod = plans.touchesStandardEarlyServiceMod(latest.plan());
			UpdateCommit.Built built = plans.transaction(latest, rollback);
			built.transaction().detached = detached;
			return built;
		}

		@Override
		void committed() {
			connection.remember(modpackId());
			prune();
			if (launchWritesUnverified != null) {
				LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, modpackId(), launchWritesUnverified);
			}
			LaunchApplyState.renewTrustLease(storage, modpackId());
			if (!newGroups().isEmpty()) LaunchApplyState.recordNewGroups(storage, modpackId(), newGroups());
			acquisition.dropUnneededSlices(target());
		}

		@Override
		boolean touchedStandardEarlyServiceMod() {
			return touchedStandardEarlyServiceMod;
		}
	}

	/** The way out of the active pack. */
	final class Leaving extends Prepared {
		private final ApplyPlan.PlannedLeave planned;
		private final RemovalKind kind;

		private Leaving(ApplyPlan.PlannedLeave planned, RemovalKind kind) {
			this.planned = planned;
			this.kind = kind;
		}

		@Override
		UpdatePlan plan() {
			return planned.plan();
		}

		String modpackId() {
			return planned.installed() == null ? null : planned.installed().modpackId;
		}

		UpdatePreview preview() throws IOException {
			UpdatePreview.Mode mode = kind == RemovalKind.REMOVAL ? UpdatePreview.Mode.REMOVAL
					: UpdatePreview.Mode.DEACTIVATION;
			return UpdatePreview.create(planned.plan(), planned.removed(), mode)
					.withFeatureManifest(new PackMirror(storage).policyDocument(planned.installed().policySha1));
		}

		@Override
		void describe(Changelogs changelogs) throws IOException {
			changelogs.replaceWith(preview());
		}

		@Override
		UpdateCommit.Built build() throws IOException {
			return plans.transaction(planned, kind == RemovalKind.REMOVAL);
		}

		@Override
		UpdateCommit.Built rebuild(UpdateCommit.Cause cause, Changelogs changelogs) throws IOException {
			return replanned(
					cause,
					() -> plans.transaction(plans.replan(planned, cause.blockedPath()), kind == RemovalKind.REMOVAL));
		}

		@Override
		void committed() {
			prune();
		}
	}

	/**
	 * Going back to one timeline snapshot. It has no preview, because the timeline's own screen already asked the player,
	 * and stores nothing new, so there is nothing to make room for.
	 */
	final class Restoring extends Prepared {
		private final UpdateTransaction transaction;

		private Restoring(UpdateTransaction transaction) {
			this.transaction = transaction;
		}

		@Override
		UpdatePlan plan() {
			return transaction.plan();
		}

		@Override
		void describe(Changelogs changelogs) throws IOException {
			describe(changelogs, transaction);
		}

		private void describe(Changelogs changelogs, UpdateTransaction latest) throws IOException {
			changelogs.replaceWith(latest.plan().consequences());
			if (!latest.plan().restartReasons().contains(RestartReason.MANUAL_VERSION_SWITCH)) return;
			LauncherVersionSwapper.Versions ran = StateRestore.versionsAt(storage, latest.restoreSeq);
			changelogs.setRestartReasons(List.of(RestartReason.MANUAL_VERSION_SWITCH.name()));
			changelogs.setRequiredLauncherVersions(ran.mcVersion(), ran.loader(), ran.loaderVersion());
		}

		@Override
		UpdateCommit.Built build() {
			return UpdateCommit.Built.of(transaction);
		}

		@Override
		UpdateCommit.Built rebuild(UpdateCommit.Cause cause, Changelogs changelogs) throws IOException {
			UpdateTransaction rebuilt = StateRestore.buildRestoreTransaction(storage, transaction.restoreSeq);
			describe(changelogs, rebuilt);
			return UpdateCommit.Built.of(rebuilt);
		}
	}

	private interface Rebuild {
		UpdateCommit.Built run() throws IOException;
	}

	private static UpdateCommit.Built replanned(UpdateCommit.Cause cause, Rebuild rebuild) throws IOException {
		try {
			return rebuild.run();
		} catch (UpdateReplanRequiredException e) {
			LOGGER.error(
					"The rebuilt plan no longer matches the reviewed outcome; the first apply failed with: {}",
					cause.message());
			throw e;
		}
	}

	private final ClientStorage storage;
	private final ApplyPlan plans;
	final PackConnection connection;
	final SourceLookup sources;
	final Acquisition acquisition;
	private final AtomicBoolean closed = new AtomicBoolean();
	/** What the change being applied tells the player; a deferred commit hands it to the restart. */
	private volatile Changelogs lastChangelogs = new Changelogs();
	private volatile SelectedModpackTarget selectedTarget;
	/** Whether this session's commit detaches its pack or attaches it again; null leaves that as it is. */
	private Boolean detached;

	ModpackApply(SelectedModpackTarget selectedTarget, ClientStorage storage, PackSession.Source source,
			ModpackLoaderService modpackLoader) {
		this.selectedTarget = selectedTarget;
		this.storage = Objects.requireNonNull(storage, "storage");
		this.plans = new ApplyPlan(storage, modpackLoader, Environment.current().loader());
		this.connection = new PackConnection(storage, source);
		this.sources = new SourceLookup(storage.identity().platforms);
		this.acquisition = new Acquisition(storage, connection, sources);
	}

	SelectedModpackTarget target() {
		if (selectedTarget == null) throw new IllegalStateException("Selected modpack target is unavailable");
		return selectedTarget;
	}

	SelectedModpackTarget targetOrNull() {
		return selectedTarget;
	}

	String modpackName() {
		SelectedModpackTarget target = selectedTarget;
		return target == null ? "" : target.flatTarget().modpackName;
	}

	void reselectTarget(SelectionIntent intent) {
		SelectedModpackTarget current = target();
		selectedTarget = SelectedModpackTarget.prepare(
				current.document(), current.expectedPriorIntent(), Objects.requireNonNull(intent, "intent"),
				ClientPlatform.effective(intent));
	}

	/** Declares the attaching intent of an explicitly requested sync; an attached pack simply stays attached. */
	void requestAttach() {
		detached = false;
	}

	/** The one attach exit: clears the pack's detach flag and re-links its projection files. */
	public static void attach(ClientStorage storage, String modpackId) throws IOException {
		storage.apply(() -> {
			boolean wasDetached = storage.isDetached(modpackId);
			storage.setDetached(modpackId, false);
			// Landing the owed files ends with reconcile, which seals the finished projection instead of the one about to go.
			if (!UpdateCommit.transactionPending(storage)) new ProjectionOwnership(storage).reconcile();
			if (wasDetached) {
				LOGGER.info("Modpack {} is attached again: syncing to the server's current generation", modpackId);
			}
		});
	}

	/** Asks the platforms about every file the target's pack can install, and waits for their answer. */
	void lookUpSources() throws InterruptedException {
		sources.lookUp(selectedTarget);
	}

	/** Plans the target without fetching anything, for a review or a decision that comes before the download. */
	Update previewUpdate(ExistingMods localMods, AcquisitionView view) throws Exception {
		return prepare(target(), localMods, false, false, view);
	}

	/** Plans the target with every object it needs in the store. */
	Update planUpdate(ExistingMods localMods, AcquisitionView view) throws Exception {
		return prepare(target(), localMods, false, true, view);
	}

	private Update prepare(
			SelectedModpackTarget target,
			ExistingMods localMods,
			boolean rollback,
			boolean acquire,
			AcquisitionView view) throws Exception {
		ClientGenerationDiff.Result observed = ClientGenerationDiff.plan(storage, target);
		observed.requireWritable(storage);
		if (acquire) acquisition.acquire(observed.objects(), view);
		if (view.facesPlayer()) sources.await();
		ApplyPlan.PlannedUpdate planned = plans
				.plan(target, localMods, observed, acquire, PrismMeta::isVersionResolvable);
		if (acquire) plans.requireObjects(planned);
		InstallKind kind = new ClientGenerationStore(storage).hasLocalState(target.manifest().modpackId())
				? InstallKind.INSTALLED
				: InstallKind.FIRST_INSTALL;
		long remainingBytes = acquire ? 0 : acquisition.remainingBytes(observed.objects());
		return new Update(planned, rollback, acquire, remainingBytes, kind, localMods, view);
	}

	/** Starts fetching what a preview of an installed pack needs, so its approval has less to wait for. */
	void fetchAhead(Update preview) {
		if (!preview.acquired && preview.installKind == InstallKind.INSTALLED) {
			acquisition.startBackground(preview.target());
		}
	}

	/** Stops what {@link #fetchAhead} started, for a preview that will not be approved. */
	void stopFetchingAhead() {
		acquisition.stopBackground();
	}

	/** Turns a preview into a plan with every object in the store and its jars read; any other plan is ready as it is. */
	Update complete(Update prepared) throws Exception {
		if (prepared.acquired) return prepared;
		acquisition.finishBackground(prepared.view);
		if (acquisition.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		return prepare(prepared.target(), prepared.localMods, prepared.rollback, true, prepared.view);
	}

	/**
	 * Builds the switch plan for an installed generation, acquiring selected objects when necessary, or returns empty
	 * when the desired state already is the applied one. Identity compares the target against what the pointer says was
	 * applied; intent equality ignores the platform override on purpose, so the applied intent's platform is compared
	 * separately: a platform-only rechoice changes the projection and must switch.
	 */
	Optional<Update> planSwitch(AcquisitionView view) throws Exception {
		if (switchAlreadyApplied(target())) return Optional.empty();
		lookUpSources();
		return Optional.of(planUpdate(ExistingMods.NONE, view));
	}

	/**
	 * Plans and approves the way back to what was active before a visit: the target, or no pack without one. Its files
	 * are on this computer and it was active before, so nothing is asked or shown.
	 */
	Prepared planVisitEnd(PackVisit visit) throws Exception {
		if (selectedTarget == null) return consent(planRemoval(RemovalKind.DEACTIVATION), Consent.APPROVE);
		if (visit.previousDetached()) detached = true;
		return consent(planUpdate(ExistingMods.NONE, AcquisitionView.SILENT), Consent.APPROVE);
	}

	/**
	 * Reconstructs a rollback plan for one older generation. Its commit detaches the pack; the server hosts
	 * only head objects, so a generation whose bytes the client no longer holds fails loudly instead of syncing.
	 */
	Optional<Update> planRollback(AcquisitionView view) throws Exception {
		SelectedModpackTarget target = target();
		if (switchAlreadyApplied(target)) return Optional.empty();
		if (!ClientGenerationDiff.kept(storage, target)) {
			throw new IOException("This version's files are no longer kept on this computer, so it cannot be restored");
		}
		lookUpSources();
		return Optional.of(prepare(target, ExistingMods.NONE, true, true, view));
	}

	Leaving planRemoval(RemovalKind kind) throws Exception {
		return new Leaving(plans.planLeave(), kind);
	}

	/** Plans going back to one timeline snapshot, whichever pack, or none, the instance had then. */
	Restoring planRestore(long seq) throws IOException {
		return new Restoring(StateRestore.buildRestoreTransaction(storage, seq));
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

	/** Whether the player lets this pack write jars no platform lists without asking again. */
	boolean launchWritesUnverified() {
		SelectedModpackTarget target = selectedTarget;
		return target != null && LaunchApplyState.allowsUnverifiedLaunchWrites(storage, target.manifest().modpackId());
	}

	Changelogs lastChangelogs() {
		return lastChangelogs;
	}

	/**
	 * The one consent entry: archives the chosen local mods (rebuilding the plan against that answer), stages the launch
	 * consent on the plan it returns. It never refuses a second call: {@link PackSession} admits one commit per review.
	 */
	Prepared consent(Prepared plan, Consent consent) throws Exception {
		if (!(plan instanceof Update update)) return plan;
		Update approved = update;
		if (consent.archiveLocalMods() && !update.unownedLocalMods().isEmpty()) {
			ExistingMods archived = ExistingMods.archive(update.unownedLocalMods().keySet());
			approved = prepare(update.target(), archived, update.rollback, true, update.view);
		}
		approved.launchWritesUnverified = consent.launchWritesUnverified();
		return approved;
	}

	Applied apply(Prepared plan) throws Exception {
		return apply(plan, () -> {});
	}

	/**
	 * The one way an instance moves, whether it takes an update, switches or rolls back, drops its pack, or goes back on
	 * the timeline: the moves differ only in how their transaction is built and rebuilt. {@code beforeProjection} runs
	 * once the pack's files outside the projection are written, before any jar changes.
	 */
	Applied apply(Prepared plan, Runnable beforeProjection) throws Exception {
		Changelogs changelogs = new Changelogs();
		lastChangelogs = changelogs;
		plan.describe(changelogs);
		// What an unfinished earlier change wrote is not in the running game either, so it still counts for the restart.
		Set<String> changedPaths = new LinkedHashSet<>(OwedFiles.observe(storage).changedPaths());
		UpdateCommit.Outcome outcome = new UpdateCommit(storage).beforeProjection(beforeProjection)
				.run(new UpdateCommit.Fresh(plan::build, cause -> plan.rebuild(cause, changelogs)));
		UpdateCommit.Deferred deferred = outcome instanceof UpdateCommit.Deferred waiting ? waiting : null;
		UpdateCommit.Applied applied = deferred == null ? outcome.requireApplied() : null;
		// The change counts as done, even while files of it wait for a restart, so these are bookkeeping tails: a failure
		// must warn, not invert a durable commit into a reported failure.
		plan.committed();
		LaunchApplyState.recordStandardModsFingerprint(storage);
		if (deferred != null) throw deferred.exception();
		UpdatePlan landed = applied.transaction().plan();
		changedPaths.addAll(landed.changedPaths());
		return new Applied(
				changelogs, plan.installKind(), landed.restartReasons(), plan.touchedStandardEarlyServiceMod(),
				changedPaths, applied.handledPaths(), plan.newGroups());
	}

	private void prune() {
		if (!storage.clientConfig().current().autoPruneStorage) return;
		try {
			StorageCleanUp.autoPrune(storage);
		} catch (IOException e) {
			LOGGER.warn("The modpack change is committed, but automatic storage pruning failed", e);
		}
	}

	/**
	 * What the server published after the version of the pack this instance has, or had last while another pack is active;
	 * everything for a pack that never ran here. The mirror cannot say which one that is: fetching the target already made
	 * it the newest entry there.
	 */
	private List<JournalEntry> newsFor(String modpackId) throws IOException {
		ActivePointerView active = storage.activePointer();
		String had = active != null && modpackId.equals(active.modpackId()) ? active.contentToken()
				: StateHistory.lastContentToken(storage, modpackId).orElse("");
		return UpdatePreview.journalTail(new PackMirror(storage).journalEntries(modpackId), had);
	}

	/**
	 * The optional groups this target offers that the applied generation did not. The mirror cannot answer: fetching the
	 * target already made it the newest entry there.
	 */
	private Set<String> newlyAddedChoosableGroups(SelectedModpackTarget target) throws IOException {
		ActivePointerView active = storage.activePointer();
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

	@Override
	public void close() {
		lastChangelogs = new Changelogs();
		acquisition.close();
		connection.close();
		if (!closed.compareAndSet(false, true)) return;
		saveCaches(storage);
	}

	static void saveCaches(ClientStorage storage) {
		try {
			storage.identity().checkpoint();
		} catch (IOException e) {
			LOGGER.warn(
					"Could not persist the identity caches for {}; they are rebuilt next launch",
					storage.gameDirectory(), e);
		}
	}
}
