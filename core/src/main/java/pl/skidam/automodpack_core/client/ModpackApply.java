package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.LinkedHashSet;
import java.util.List;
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
import pl.skidam.automodpack_core.update.ClientStateJournal;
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

	static final class Prepared {
		private final SelectedModpackTarget target;
		/** The planned update, or the planned way out of the active pack when there is no {@link #target}; null for a restore. */
		private final ApplyPlan.PreparedPlan planned;
		private final UpdateTransaction restore;
		/** Whether every object is in the store; a preview is planned before anything is fetched. */
		private final boolean acquired;
		/** What the plan still had to download when it was made. */
		private final long remainingBytes;
		private final UpdatePreview.Mode mode;
		private final InstallKind installKind;
		private final ExistingMods localMods;
		/** Where fetching for this plan shows itself. */
		private final AcquisitionView view;
		private final Changelogs changelogs = new Changelogs();
		private Boolean launchWritesUnverified;
		private boolean touchedStandardEarlyServiceMod;

		private Prepared(ApplyPlan.PreparedPlan planned, UpdateTransaction restore, boolean acquired,
				long remainingBytes, UpdatePreview.Mode mode, InstallKind installKind, ExistingMods localMods,
				AcquisitionView view) {
			this.target = planned == null ? null : planned.target();
			this.planned = planned;
			this.restore = restore;
			this.acquired = acquired;
			this.remainingBytes = remainingBytes;
			this.mode = mode;
			this.installKind = installKind;
			this.localMods = localMods;
			this.view = view;
		}

		private static Prepared leaving(ApplyPlan.PreparedPlan planned, UpdatePreview.Mode mode) {
			return new Prepared(
					planned, null, true, 0, mode, InstallKind.INSTALLED, ExistingMods.NONE, AcquisitionView.SILENT);
		}

		/** A timeline restore: no preview mode, because the timeline's own screen already asked the player. */
		private static Prepared restoring(UpdateTransaction restore) {
			return new Prepared(
					null, restore, true, 0, null, InstallKind.INSTALLED, ExistingMods.NONE, AcquisitionView.SILENT);
		}

		UpdatePlan plan() {
			return restore != null ? restore.plan() : planned.plan();
		}

		/** The planned update to {@link #target}; null when this leaves a pack or goes back on the timeline. */
		ApplyPlan.PreparedPlan update() {
			return target == null ? null : planned;
		}

		ModpackContentFields installed() {
			return planned == null ? null : planned.installed();
		}

		SelectedModpackTarget target() {
			return target;
		}

		InstallKind installKind() {
			return installKind;
		}
	}

	private final ClientStorage storage;
	private final ApplyPlan plans;
	final PackConnection connection;
	final SourceLookup sources;
	final Acquisition acquisition;
	private final AtomicBoolean closed = new AtomicBoolean();
	private volatile Prepared last;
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
	Prepared previewUpdate(ExistingMods localMods, AcquisitionView view) throws Exception {
		return prepare(target(), localMods, UpdatePreview.Mode.UPDATE, false, view);
	}

	/** Plans the target with every object it needs in the store. */
	Prepared planUpdate(ExistingMods localMods, AcquisitionView view) throws Exception {
		return prepare(target(), localMods, UpdatePreview.Mode.UPDATE, true, view);
	}

	private Prepared prepare(
			SelectedModpackTarget target,
			ExistingMods localMods,
			UpdatePreview.Mode mode,
			boolean acquire,
			AcquisitionView view) throws Exception {
		ClientGenerationDiff.Result observed = ClientGenerationDiff.plan(storage, target);
		if (acquire) acquisition.acquire(observed.objects(), view);
		if (view.facesPlayer()) sources.await();
		ApplyPlan.PreparedPlan planned = plans
				.plan(target, localMods, observed, acquire, PrismMeta::isVersionResolvable);
		if (acquire) plans.requireObjects(planned);
		InstallKind kind = new ClientGenerationStore(storage).hasLocalState(target.manifest().modpackId())
				? InstallKind.INSTALLED
				: InstallKind.FIRST_INSTALL;
		long remainingBytes = acquire ? 0 : acquisition.remainingBytes(observed.objects());
		return track(new Prepared(planned, null, acquire, remainingBytes, mode, kind, localMods, view));
	}

	private Prepared track(Prepared next) {
		last = next;
		return next;
	}

	/** Starts fetching what a preview of an installed pack needs, so its approval has less to wait for. */
	void fetchAhead(Prepared preview) {
		if (!preview.acquired && preview.installKind == InstallKind.INSTALLED) {
			acquisition.startBackground(preview.target);
		}
	}

	/** Turns a preview into a plan with every object in the store and its jars read; any other plan is ready as it is. */
	Prepared complete(Prepared prepared) throws Exception {
		if (prepared.acquired) return prepared;
		acquisition.finishBackground(prepared.view);
		if (acquisition.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		return prepare(prepared.target, prepared.localMods, prepared.mode, true, prepared.view);
	}

	/**
	 * Builds the switch plan for an installed generation, acquiring selected objects when necessary, or returns empty
	 * when the desired state already is the applied one. Identity compares the target against what the pointer says was
	 * applied; intent equality ignores the platform override on purpose, so the applied intent's platform is compared
	 * separately: a platform-only rechoice changes the projection and must switch.
	 */
	Optional<Prepared> planSwitch(AcquisitionView view) throws Exception {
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
	Optional<Prepared> planRollback(AcquisitionView view) throws Exception {
		SelectedModpackTarget target = target();
		if (switchAlreadyApplied(target)) return Optional.empty();
		if (!ClientGenerationDiff.kept(storage, target)) {
			throw new IOException("This version's files are no longer kept on this computer, so it cannot be restored");
		}
		lookUpSources();
		return Optional.of(prepare(target, ExistingMods.NONE, UpdatePreview.Mode.ROLLBACK, true, view));
	}

	Prepared planRemoval(RemovalKind kind) throws Exception {
		return track(
				Prepared.leaving(
						plans.prepareRemoval(),
						kind == RemovalKind.REMOVAL ? UpdatePreview.Mode.REMOVAL : UpdatePreview.Mode.DEACTIVATION));
	}

	/** Plans going back to one timeline snapshot, whichever pack, or none, the instance had then. */
	Prepared planRestore(long seq) throws IOException {
		return track(Prepared.restoring(StateRestore.buildRestoreTransaction(storage, seq)));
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

	/** Whether the plan leaves local mods beside the pack that were not there when it last ran, so only the player can say. */
	boolean leavesNewLocalMods(Prepared prepared) throws IOException {
		return !StateHistory
				.lastRanWith(storage, prepared.target.manifest().modpackId(), prepared.planned.unownedLocalMods());
	}

	Changelogs lastChangelogs() {
		Prepared current = last;
		return current == null ? new Changelogs() : current.changelogs;
	}

	/**
	 * The one consent entry: archives the chosen local mods (rebuilding the plan against that answer), stages the launch
	 * consent on the plan it returns. It never refuses a second call: {@link PackSession} admits one commit per review.
	 */
	Prepared consent(Prepared plan, Consent consent) throws Exception {
		Prepared approved = plan;
		if (consent.archiveLocalMods() && plan.target != null && !plan.planned.unownedLocalMods().isEmpty()) {
			ExistingMods archived = ExistingMods.archive(plan.planned.unownedLocalMods().keySet());
			approved = prepare(plan.target, archived, plan.mode, true, plan.view);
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
		recordChangelogs(plan);
		Set<String> newGroups = plan.mode == UpdatePreview.Mode.UPDATE ? newlyAddedChoosableGroups(plan.target)
				: Set.of();
		// What an unfinished earlier change wrote is not in the running game either, so it still counts for the restart.
		Set<String> changedPaths = new LinkedHashSet<>(OwedFiles.observe(storage).changedPaths());
		UpdateCommit.Outcome outcome = new UpdateCommit(storage).beforeProjection(beforeProjection)
				.run(new UpdateCommit.Fresh(() -> build(plan), cause -> rebuild(plan, cause)));
		UpdateCommit.Deferred deferred = outcome instanceof UpdateCommit.Deferred waiting ? waiting : null;
		UpdateCommit.Applied applied = deferred == null ? outcome.requireApplied() : null;
		// The change counts as done, even while files of it wait for a restart, so these are bookkeeping tails: a failure
		// must warn, not invert a durable commit into a reported failure.
		if (plan.target != null) connection.remember(plan.target.manifest().modpackId());
		// Going back stores nothing new, so there is nothing to make room for.
		if (plan.restore == null) prune();
		if (plan.target != null) recordUpdate(plan, newGroups);
		LaunchApplyState.recordStandardModsFingerprint(storage);
		if (deferred != null) throw deferred.exception();
		UpdatePlan landed = applied.transaction().plan();
		changedPaths.addAll(landed.changedPaths());
		return new Applied(
				plan.changelogs, plan.installKind, landed.restartReasons(), plan.touchedStandardEarlyServiceMod,
				changedPaths, applied.handledPaths(), newGroups);
	}

	private UpdateCommit.Built build(Prepared plan) throws IOException {
		if (plan.restore != null) return UpdateCommit.Built.of(plan.restore);
		return commitPlanObjects(plan, plan.planned);
	}

	/** Builds the move again from what is on disk now; one the player reviewed must come out the same. */
	private UpdateCommit.Built rebuild(Prepared plan, UpdateCommit.Cause cause) throws IOException {
		if (plan.restore != null) {
			UpdateTransaction rebuilt = StateRestore.buildRestoreTransaction(storage, plan.restore.restoreSeq);
			recordRestoreChangelogs(plan, rebuilt);
			return UpdateCommit.Built.of(rebuilt);
		}
		try {
			ApplyPlan.PreparedPlan observed = plans.replan(plan.planned, plan.localMods, cause.blockedPath());
			if (plan.target != null) recordUpdateChangelogs(plan, observed);
			return commitPlanObjects(plan, observed);
		} catch (UpdateReplanRequiredException e) {
			LOGGER.error(
					"The rebuilt plan no longer matches the reviewed outcome; the first apply failed with: {}",
					cause.message());
			throw e;
		}
	}

	private void prune() {
		if (!storage.clientConfig().current().autoPruneStorage) return;
		try {
			StorageCleanUp.autoPrune(storage);
		} catch (IOException e) {
			LOGGER.warn("The modpack change is committed, but automatic storage pruning failed", e);
		}
	}

	private void recordUpdate(Prepared plan, Set<String> newGroups) {
		String modpackId = plan.target.manifest().modpackId();
		Boolean allowed = plan.launchWritesUnverified;
		plan.launchWritesUnverified = null;
		if (allowed != null) LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, modpackId, allowed);
		LaunchApplyState.renewTrustLease(storage, modpackId);
		if (!newGroups.isEmpty()) LaunchApplyState.recordNewGroups(storage, modpackId, newGroups);
		acquisition.dropUnneededSlices(plan.target);
	}

	UpdatePreview preview(Prepared plan) throws IOException {
		if (plan.target == null) return removalPreview(plan);
		UpdatePreview preview = previewFor(plan).withReferences(sources.pagesOf(plan.planned));
		return plan.mode == UpdatePreview.Mode.ROLLBACK ? preview.withMode(UpdatePreview.Mode.ROLLBACK) : preview;
	}

	private UpdatePreview previewFor(Prepared plan) throws IOException {
		SelectedModpackTarget target = plan.target;
		String modpackId = target.manifest().modpackId();
		// Going back installs nothing the server published since, so there is no news to show.
		List<JournalEntry> journal = plan.mode == UpdatePreview.Mode.ROLLBACK ? List.of()
				: new PackMirror(storage).journalEntries(modpackId);
		return UpdatePreview.forUpdate(plan.planned.plan(), target.selection(), journal, installedToken(modpackId))
				.withFeatureManifest(target.manifest())
				.withNewGroups(newlyAddedChoosableGroups(target))
				.withUnownedLocalMods(plan.planned.unownedLocalMods().keySet().stream().sorted().toList())
				.withRemainingWireBytes(plan.remainingBytes);
	}

	/**
	 * The version of the pack this instance has, or had last while another pack is active; what the server published
	 * after it is news. Empty for a pack that never ran here. The mirror cannot answer: fetching the target already made
	 * it the newest entry there.
	 */
	private String installedToken(String modpackId) throws IOException {
		ActivePointerView active = storage.activePointer();
		if (active != null && modpackId.equals(active.modpackId())) return active.contentToken();
		return StateHistory.lastContentToken(storage, modpackId).orElse("");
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

	private void recordChangelogs(Prepared plan) throws IOException {
		if (plan.target != null) {
			recordUpdateChangelogs(plan, plan.planned);
		} else if (plan.planned != null) {
			plan.changelogs.replaceWith(removalPreview(plan));
		} else {
			recordRestoreChangelogs(plan, plan.restore);
		}
	}

	private void recordRestoreChangelogs(Prepared plan, UpdateTransaction restore) throws IOException {
		plan.changelogs.replaceWith(restore.plan().consequences());
		if (!restore.plan().restartReasons().contains(RestartReason.MANUAL_VERSION_SWITCH)) return;
		LauncherVersionSwapper.Versions ran = StateRestore.versionsAt(storage, restore.restoreSeq);
		plan.changelogs.setRestartReasons(List.of(RestartReason.MANUAL_VERSION_SWITCH.name()));
		plan.changelogs.setRequiredLauncherVersions(ran.mcVersion(), ran.loader(), ran.loaderVersion());
	}

	private void recordUpdateChangelogs(Prepared plan, ApplyPlan.PreparedPlan update) throws IOException {
		UpdatePreview applied = previewFor(plan).withReferences(sources.pagesOf(update));
		plan.changelogs.replaceWith(applied);
		if (update.plan().restartReasons().contains(RestartReason.MANUAL_VERSION_SWITCH)) {
			ModpackContentFields pack = plan.target.flatTarget();
			plan.changelogs.setRequiredLauncherVersions(pack.mcVersion, pack.loader, pack.loaderVersion);
		}
		ChangeSet.Summary summary = plan.changelogs.changeSet().summary();
		LOGGER.info(
				"Prepared update changes: {} changed, {} removed", summary.addedFiles() + summary.modifiedFiles(),
				summary.removedFiles());
	}

	private UpdateCommit.Built commitPlanObjects(Prepared plan, ApplyPlan.PreparedPlan update) throws IOException {
		if (plan.target == null) return plans.transaction(update, plan.mode == UpdatePreview.Mode.REMOVAL, null);
		// A retried commit re-reads the journal on purpose: the plan's ownership proofs ride on the ledger it recorded.
		plans.requireObjects(update);
		plan.touchedStandardEarlyServiceMod = plans.touchesStandardEarlyServiceMod(update.plan());
		UpdateCommit.Built built = plans.transaction(
				update, false,
				plan.mode == UpdatePreview.Mode.ROLLBACK ? ClientStateJournal.Kind.ROLLBACK.name() : null);
		built.transaction().detached = detached;
		return built;
	}

	private UpdatePreview removalPreview(Prepared plan) throws IOException {
		return UpdatePreview.create(plan.planned.plan(), plan.planned.removed(), plan.mode)
				.withFeatureManifest(new PackMirror(storage).policyDocument(plan.planned.installed().policySha1));
	}

	@Override
	public void close() {
		last = null;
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
