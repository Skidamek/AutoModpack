package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionStore;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.loader.FileInspection;
import pl.skidam.automodpack_core.loader.LoaderServicePaths;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.ClientSelectionStore;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientProjectionView;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.JournalMirror;
import pl.skidam.automodpack_core.update.ReviewedUpdatePlan;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePreview;
import pl.skidam.automodpack_core.update.UpdateReplanRequiredException;
import pl.skidam.automodpack_core.update.UpdateReviewPolicy;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.JarUtils;
import pl.skidam.automodpack_core.utils.WorkStatus;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * One reviewed update attempt: prepares the plan for its bound target, carries the player's review of it, and commits
 * it exactly once. The session is created after the target is resolved and owns the plan from then on, so the prepared
 * side effects, the review state, and the replan can never drift apart the way separate fields could.
 */
final class UpdateSession implements UpdateAttempt {
	private static final Logger LOGGER = LogManager.getLogger(UpdateSession.class);

	private final ClientStorage storage;
	private final ClientUpdatePlanBuilder planBuilder;
	private final ModpackObjectAcquisition objectAcquisition;
	private final SourceCatalogue sourceCatalogue;
	private final Changelogs changelogs;
	private final ConnectionJsons.ConnectionInfo connectionInfo;
	private final SelectedModpackTarget target;
	private final boolean firstConnection;
	private final ExistingMods firstConnectionMods;
	private final boolean attaching;
	private ExistingMods switchMods = ExistingMods.NONE;
	private boolean preparedObjects;
	private ClientUpdatePlanBuilder.PreparedPlan prepared;
	private ReviewedUpdatePlan review;
	private UpdatePlan appliedPlan;
	private ClientStateJournal.Kind stateKind;

	UpdateSession(ClientStorage storage, ClientUpdatePlanBuilder planBuilder, ModpackObjectAcquisition objectAcquisition, SourceCatalogue sourceCatalogue,
			Changelogs changelogs, ConnectionJsons.ConnectionInfo connectionInfo, SelectedModpackTarget target, boolean firstConnection,
			ExistingMods localMods, boolean attaching) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.planBuilder = Objects.requireNonNull(planBuilder, "planBuilder");
		this.objectAcquisition = Objects.requireNonNull(objectAcquisition, "objectAcquisition");
		this.sourceCatalogue = Objects.requireNonNull(sourceCatalogue, "sourceCatalogue");
		this.changelogs = changelogs;
		this.connectionInfo = connectionInfo;
		this.target = Objects.requireNonNull(target, "target");
		this.firstConnection = firstConnection;
		this.firstConnectionMods = localMods == null ? ExistingMods.NONE : localMods;
		this.attaching = attaching;
	}

	/**
	 * The shared preparation pipeline of every review: acquire the target's mutable objects, reconcile editable state,
	 * and build the plan the player will review. The switch flow prepares the plan objects up front and runs without a
	 * live connection; the flows that need one call the updater's connection guard themselves.
	 */
	void prepare(boolean playerFacing, boolean prepareObjects) throws Exception {
		this.preparedObjects = prepareObjects;
		try (var cache = FileCache.open(storage.fileCacheDirectory()); var modCache = ModFileCache.open(storage.modCacheDirectory())) {
			objectAcquisition.acquireTargetObjects(target.flatTarget(), cache, playerFacing);
			// A review presented to the player must not have its unverified verdict flipped by a late platform lookup; the preload path never waits on platform APIs.
			if (playerFacing) sourceCatalogue.awaitSourceLookup();
			ClientProjectionView projectionView = ClientProjectionView.observe(storage);
			planBuilder.reconcileEditableState(cache, projectionView, target.flatTarget());
			WorkStatus.phase(WorkStatus.Phase.PREPARING);
			prepared = planBuilder.buildPlan(planInput(), projectionView, cache, modCache);
			if (prepareObjects) planBuilder.preparePlanObjects(prepared.plan(), target.flatTarget(), projectionView, cache);
			review = ReviewedUpdatePlan.pending(prepared.plan());
		}
	}

	ClientUpdatePlanBuilder.PreparedPlan prepared() {
		return Objects.requireNonNull(prepared, "The session's plan has not been prepared");
	}

	ReviewedUpdatePlan review() {
		return Objects.requireNonNull(review, "The session's plan has not been prepared");
	}

	@Override
	public boolean isApproved() {
		return review != null && review.isApproved();
	}

	@Override
	public void approve() {
		review().approve();
	}

	/** Cancels a not-yet-executing review; an executing plan is a durable fact and stays that way. */
	@Override
	public void cancel() {
		if (review != null) review.cancel();
	}

	boolean requiresPlayerReview() throws IOException {
		return requiresPlayerReview(prepared(), firstConnection);
	}

	/**
	 * A review is required for first install, a missing projection, or any plan impact. A content-identical
	 * generation advance - only the installed bookmark lags the advertised identity, with zero consequences -
	 * applies silently through the authorized no-op path instead of prompting.
	 */
	private boolean requiresPlayerReview(ClientUpdatePlanBuilder.PreparedPlan prepared, boolean firstInstall) throws IOException {
		boolean planImpact = hasPlanImpact(prepared);
		ModpackJsons.ModpackContentFields installed = storedTarget();
		if (!firstInstall && !planImpact && installed != null) return false;
		PackTarget installedTarget = installed == null ? null : PackTarget.fromFlat(installed);
		return UpdateReviewPolicy.requiresPlayerReview(firstInstall, installedTarget, prepared.plan().packTarget(), planImpact);
	}

	/** Login reconciliation must also advance a newly advertised generation, even when its files are unchanged. */
	boolean requiresReconciliation(ModpackJsons.ModpackContentFields installed) throws IOException {
		return requiresReconciliation(prepared(), installed);
	}

	private boolean requiresReconciliation(ClientUpdatePlanBuilder.PreparedPlan prepared, ModpackJsons.ModpackContentFields installed) throws IOException {
		PackTarget installedTarget = installed == null ? null : PackTarget.fromFlat(installed);
		return UpdateReviewPolicy.requiresPlayerReview(false, installedTarget, prepared.plan().packTarget(), hasPlanImpact(prepared));
	}

	boolean requiresUpdateBeforeLogin(ModpackUtils.UpdateCheckResult result) throws Exception {
		if (result == null || result.requiresUpdate()) return true;
		if (storage.readActiveState() == null || !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)) return true;
		try (var cache = FileCache.open(storage.fileCacheDirectory())) {
			ClientProjectionView projectionView = ClientProjectionView.observe(storage);
			planBuilder.reconcileEditableState(cache, projectionView, target.flatTarget());
			// The estimate plan this check used to build answered three questions, and the byte-level verdict above
			// already proved the live tree equals the target, so no plan is needed to answer them: is there an
			// installed target, does its identity equal the advertised one, and would the selection-driven client
			// config move - the only plan impact left when the bytes already match. A no-update join must not do more
			// planning work than an updating one.
			ModpackJsons.ModpackContentFields installed = storedTarget();
			if (installed == null) return true;
			if (!PackTarget.fromFlat(installed).equals(PackTarget.fromFlat(target.flatTarget()))) return true;
			ClientConfigJsons.ClientConfigFieldsV3 expectedClientConfig = TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
					.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
			ClientConfigJsons.ClientConfigFieldsV3 logicalConfig = projectionView.logicalConfig(storage.clientConfig().current(), expectedClientConfig);
			ClientConfigJsons.ClientConfigFieldsV3 plannedConfig = connectionInfo != null && connectionInfo.isComplete()
					? ModpackUtils.planModpackSelection(target.manifest().modpackId(), connectionInfo, logicalConfig)
					: ModpackUtils.planCachedModpackSelection(target.manifest().modpackId(), logicalConfig);
			return !Objects.equals(plannedConfig, logicalConfig);
		}
	}

	boolean hasPlanImpact() throws IOException {
		return hasPlanImpact(prepared());
	}

	private boolean hasPlanImpact(ClientUpdatePlanBuilder.PreparedPlan prepared) throws IOException {
		UpdatePlan plan = prepared.plan();
		return !plan.operations().isEmpty() || !plan.conflicts().isEmpty() || !plan.preservations().isEmpty() || !plan.baselineCaptures().isEmpty()
				|| !plan.restartReasons().isEmpty() || !Objects.equals(plan.plannedClientConfig(), ClientProjectionView.observe(storage).logicalConfig(storage.clientConfig().current()));
	}

	/** Which installed state cuts a preview's journal tail: only a matching active bookmark, or the mirror's last entry as the switch flow's fallback. */
	enum InstalledTokenRule {
		ACTIVE_BOOKMARK, ACTIVE_OR_MIRROR_HEAD;

		String installedToken(ClientStorage storage, String modpackId) throws IOException {
			ClientStorageJsons.ClientGenerationStateFields state = storage.readActiveState();
			if (state != null && modpackId.equals(state.modpackId)) return state.contentToken;
			return this == ACTIVE_OR_MIRROR_HEAD ? new JournalMirror(storage).lastEntryToken(modpackId).orElse("") : "";
		}
	}

	/** Assembles the player-facing preview of this session's target advance: journal tail, featured notes, and feature manifest. */
	UpdatePreview preview(InstalledTokenRule tokenRule) throws IOException {
		return previewFor(prepared(), tokenRule);
	}

	private UpdatePreview previewFor(ClientUpdatePlanBuilder.PreparedPlan prepared, InstalledTokenRule tokenRule) throws IOException {
		List<JournalEntry> journal = new JournalMirror(storage).entries(target.manifest().modpackId());
		// The preview is only ever built from a prepared session, and acquisition's completion check
		// (ModpackObjectAcquisition) has already thrown unless every target object is locally present,
		// so nothing of the target is still uncached wire bytes here.
		long remaining = 0;
		return UpdatePreview.forUpdate(prepared.plan(), target.selection(), journal, tokenRule.installedToken(storage, target.manifest().modpackId()))
				.withFeatureManifest(target.manifest()).withNewGroups(newlyAddedChoosableGroups()).withUnownedLocalMods(prepared.unownedLocalMods().keySet().stream().sorted().toList())
				.withRemainingWireBytes(remaining);
	}

	private Set<String> newlyAddedChoosableGroups() throws IOException {
		PackDocument installed = newest(new ClientGenerationStore(storage), target.manifest().modpackId());
		if (installed == null) return Set.of();
		Set<String> known = installed.manifest().groups().keySet();
		Set<String> added = new TreeSet<>();
		target.manifest().groups().forEach((id, group) -> {
			if (group.selection().choosable() && !known.contains(id)) added.add(id);
		});
		return added;
	}

	/**
	 * The one commit of the reviewed plan: changelogs, then the transactional commit with its restart decision. The
	 * confirm is the consent moment, so the commit begins by recording the desire it was approved under; an executing
	 * plan is a durable fact, so it then seals the review; the commit engine's own validation and replan budget carry
	 * every drift decision from here.
	 */
	@Override
	public RestartDecision.ApplyResult commit() throws Exception {
		recordChangelogs(prepared());
		new ClientSelectionStore(storage.selectionFile()).put(target.manifest().modpackId(), target.selection().intent());
		review().beginExecution();
		UpdatePlan plan = new UpdateCommit(storage).commit(() -> commitPlanObjects(prepared()), cause -> commitPlanObjects(replanFromMutableInputs(prepared(), cause)));
		review().complete();
		this.appliedPlan = plan;
		// The transaction is committed and its journal retired, so these are bookkeeping tails: a failure must warn,
		// not invert a durable commit into a reported failure - that would
		// skip the restart ask for a generation that did land and show a failure screen over applied bytes.
		if (connectionInfo != null && connectionInfo.isComplete()) {
			try {
				ConnectionStore.saveConnection(storage, target.manifest().modpackId(), connectionInfo);
			} catch (IOException e) {
				LOGGER.warn("Modpack generation committed, but the connection record could not be saved; the next sync rewrites it", e);
			}
		}
		// One of the two attach exits: an explicitly requested sync ends attached at its commit.
		if (attaching) {
			try {
				String modpackId = target.manifest().modpackId();
				storage.setDetached(modpackId, false);
				new ClientGenerationStore(storage).reconcileProjectionOwnership();
				LOGGER.info("Modpack {} is attached again: the applied sync ends detachment", modpackId);
			} catch (IOException e) {
				LOGGER.warn("Modpack generation committed, but the pack could not be attached again; it still reads as detached until the next sync", e);
			}
		}
		return RestartDecision.applyResult(plan, lastCommitTouchedStandardEarlyServiceMod);
	}

	private boolean lastCommitTouchedStandardEarlyServiceMod;

	/** The plan the commit actually applied, after any replan; the flow applies its config snapshot at completion. */
	UpdatePlan appliedPlan() {
		return Objects.requireNonNull(appliedPlan, "The session has not committed");
	}

	@Override
	public ClientConfigJsons.ClientConfigFieldsV3 plannedClientConfig() {
		return appliedPlan().plannedClientConfig();
	}

	private void recordChangelogs(ClientUpdatePlanBuilder.PreparedPlan prepared) throws IOException {
		UpdatePreview applied = previewFor(prepared, InstalledTokenRule.ACTIVE_BOOKMARK);
		changelogs.replaceWith(applied.withReferences(sourceCatalogue.resolveMainPageReferences(prepared)));
		if (prepared.plan().restartReasons().contains(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH)) {
			ModpackJsons.ModpackContentFields pack = target.flatTarget();
			changelogs.setRequiredLauncherVersions(pack.mcVersion, pack.loader, pack.loaderVersion);
		}
		LOGGER.info("Prepared update changes: {} changed, {} removed", changelogs.changedFiles().size(), changelogs.removedFiles().size());
	}

	private UpdateCommit.Built commitPlanObjects(ClientUpdatePlanBuilder.PreparedPlan prepared) throws IOException {
		// A retried commit re-reads the journal on purpose: the plan's ownership proofs ride on the ledger it recorded,
		// so where the plan's bytes are read from is the only thing this observation decides.
		try (var cache = FileCache.open(storage.fileCacheDirectory())) {
			planBuilder.preparePlanObjects(prepared.plan(), target.flatTarget(), ClientProjectionView.observe(storage), cache);
			lastCommitTouchedStandardEarlyServiceMod = touchesStandardEarlyServiceMod(prepared.plan());
			UpdateTransaction transaction = UpdateTransaction.create(prepared.plan(), target, prepared.overlayDigest(), prepared.plannedAgainst());
			transaction.stateKind = stateKind == null ? "" : stateKind.name();
			return new UpdateCommit.Built(transaction, target);
		}
	}

	/** Early-service jars in {@code mods/} are already loaded on the service layer before {@code Preload} runs, so mutating one still requires a restart. */
	private boolean touchesStandardEarlyServiceMod(UpdatePlan plan) {
		for (UpdatePlan.Operation op : plan.operations()) {
			if (op.root() != UpdatePlan.Root.GAME_DIR || !ModpackPathPolicy.isModPath(op.relativePath())) continue;
			if (op.operation() == UpdatePlan.OperationType.INSTALL_OBJECT && hasEarlyServiceOrUnreadable(storage.objectFile(op.expectedObjectHash()))) return true;
			if (op.expectedExistingHash() != null && hasEarlyServiceOrUnreadable(storage.gamePath(op.relativePath()))) return true;
		}
		return false;
	}

	private static boolean hasEarlyServiceOrUnreadable(Path file) {
		if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return true;
		try (FileSystem fs = JarUtils.openJar(file)) {
			return !FileInspection.getServices(fs, LoaderServicePaths.ALL_SERVICES).isEmpty();
		} catch (IOException | RuntimeException e) {
			return true;
		}
	}

	/**
	 * Declares this session's state-history story for the entry its commit will append: the flow that knows the
	 * mutation's meaning better than the purpose mapping - the generation rollback - labels it here, and the label
	 * survives replans because it rides the session, not the plan.
	 */
	void declareStateKind(ClientStateJournal.Kind kind) {
		this.stateKind = Objects.requireNonNull(kind, "kind");
	}

	/** Rebuilds the reviewed plan from the mutable inputs after a replan-required commit, and rechecks it against the player's review. */
	private ClientUpdatePlanBuilder.PreparedPlan replanFromMutableInputs(ClientUpdatePlanBuilder.PreparedPlan prepared, UpdateCommit.Cause cause) throws IOException {
		ensureSelectedModpackUnchanged(prepared);
		try (var cache = FileCache.open(storage.fileCacheDirectory()); var modCache = ModFileCache.open(storage.modCacheDirectory())) {
			ClientProjectionView projectionView = ClientProjectionView.observe(storage);
			planBuilder.reconcileEditableState(cache, projectionView, target.flatTarget());
			ClientUpdatePlanBuilder.PreparedPlan replanned = planBuilder.buildPlan(planInput(), projectionView, cache, modCache);
			try {
				review().requireCompatible(replanned.plan());
			} catch (IllegalStateException e) {
				LOGGER.error("The rebuilt update plan no longer matches the reviewed outcome; the first apply failed with: {}", cause.message(), e);
				throw new UpdateReplanRequiredException(cause.blockedPath(), "Mutable input changed the reviewed update consequences", e);
			}
			recordChangelogs(replanned);
			return replanned;
		}
	}

	private void ensureSelectedModpackUnchanged(ClientUpdatePlanBuilder.PreparedPlan prepared) throws IOException {
		if (!Objects.equals(storage.selectedModpackId(), prepared.plannedAgainst().selectedModpackId()))
			throw new UpdateReplanRequiredException(null, "Selected modpack changed while the update was being applied");
	}

	private ClientUpdatePlanBuilder.Input planInput() {
		return new ClientUpdatePlanBuilder.Input(target, connectionInfo, storage.clientConfig().current(), firstConnection ? firstConnectionMods : switchMods);
	}

	/**
	 * The archive answer from a pack-change preview: the unowned files the preview offered get moved aside, and the
	 * plan is rebuilt against that consent before the commit. Updates of the installed pack's own generation never
	 * reach here; the planner rejects consent for them as a tripwire.
	 */
	void applyLocalModConsent(boolean archive) throws Exception {
		if (!archive || prepared == null || prepared.unownedLocalMods().isEmpty()) return;
		ModpackJsons.ModpackContentFields installed = storedTarget();
		if (installed != null && installed.modpackId.equals(target.manifest().modpackId())) return;
		switchMods = ExistingMods.archive(prepared.unownedLocalMods().keySet());
		prepare(true, preparedObjects);
	}

	private ModpackJsons.ModpackContentFields storedTarget() throws IOException {
		return ClientProjectionView.observe(storage).target();
	}

	/** Rebuilds a pending update from current mutable inputs, refusing when the approved outcome no longer holds; the commit engine applies what this returns. */
	static UpdateCommit.Built rebuildPending(ClientStorage storage, UpdateTransaction pending, ModpackLoaderService modpackLoader, String loaderType) throws Exception {
		ClientUpdatePlanBuilder builder = new ClientUpdatePlanBuilder(storage, modpackLoader, loaderType);
		ClientConfigJsons.ClientConfigFieldsV3 currentConfig = TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
				.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
		SelectedModpackTarget target = targetFor(storage, pending);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory()); ModFileCache modCache = ModFileCache.open(storage.modCacheDirectory())) {
			ClientProjectionView projectionView = ClientProjectionView.observe(storage);
			builder.reconcileEditableState(cache, projectionView, target.flatTarget());
			ClientUpdatePlanBuilder.PreparedPlan prepared = builder.buildPlan(new ClientUpdatePlanBuilder.Input(target, null, currentConfig), projectionView, cache, modCache);
			if (!ReviewedUpdatePlan.outcomeCompatible(pending.plan(), prepared.plan()))
				throw new UpdateReplanRequiredException(null, "Mutable inputs changed the pending update outcome; a new review is required");
			builder.preparePlanObjects(prepared.plan(), target.flatTarget(), projectionView, cache);
			// The rebuilt transaction must keep the pending one's state-history story, or a resumed rollback lands mislabeled.
			UpdateTransaction transaction = UpdateTransaction.create(prepared.plan(), target, prepared.overlayDigest(), prepared.plannedAgainst());
			transaction.stateKind = pending.stateKind;
			return new UpdateCommit.Built(transaction, target);
		}
	}

	private static SelectedModpackTarget targetFor(ClientStorage storage, UpdateTransaction pending) throws IOException {
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		PackDocument pendingDocument = generations.document(pending);
		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		String followId = storage.selectedModpackId();
		boolean configStillDescribesThePendingInput = active == null ? followId.isBlank() : Objects.equals(followId, active.modpackId);
		PackDocument record;
		if (configStillDescribesThePendingInput || pending.plan().modpackId().equals(followId))
			record = newer(pendingDocument, newest(generations, pending.plan().modpackId()));
		else {
			if (!ModpackId.isValid(followId))
				throw new IOException("Selected modpack changed to an invalid or empty ID while replanning the pending update");
			record = newest(generations, followId);
			if (record == null) throw new IOException("Selected modpack generation is not installed: " + followId);
		}
		// The desire is what a resume can trust: intact consent means the pending target still stands, a moved one
		// replans from what the player now wants, and the prior is always the selection the pointer says was applied.
		ClientSelectionStore selections = new ClientSelectionStore(storage.selectionFile());
		SelectionIntent desired = selections.get(record.manifest().modpackId()).orElse(null);
		SelectionIntent applied = new ClientGenerationStore(storage).appliedSelection(record.manifest().modpackId()).orElse(null);
		ClientPlatform effective = desired != null && desired.platform() != null ? desired.platform() : pending.platform();
		if (record.manifest().modpackId().equals(pending.plan().modpackId()) && Objects.equals(desired, pending.targetIntent()) && Objects.equals(effective, pending.platform()))
			return SelectedModpackTarget.prepare(record, applied, pending.targetIntent(), pending.platform());
		if (desired == null) return SelectedModpackTarget.prepareDefault(record, effective);
		return SelectedModpackTarget.prepare(record, applied, desired, effective);
	}

	private static PackDocument newest(ClientGenerationStore generations, String modpackId) throws IOException {
		if (!ModpackId.isValid(modpackId)) return null;
		return generations.newestDocument(modpackId);
	}

	private static PackDocument newer(PackDocument first, PackDocument second) {
		if (second == null) return first;
		if (first == null) return second;
		return Comparator.comparing(PackDocument::createdAt).thenComparing(PackDocument::contentToken).compare(first, second) >= 0 ? first : second;
	}
}
