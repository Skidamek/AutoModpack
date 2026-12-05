package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.auth.ConnectionStore;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.launchers.PrismMeta;
import pl.skidam.automodpack_core.loader.FileInspection;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.ClientSelectionStore;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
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
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.InstanceTree;
import pl.skidam.automodpack_core.update.PendingUpdateView;
import pl.skidam.automodpack_core.update.PlannedAgainst;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.RestartPolicy;
import pl.skidam.automodpack_core.update.ReviewedUpdatePlan;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdateLoopDetector;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlanner;
import pl.skidam.automodpack_core.update.UpdatePreview;
import pl.skidam.automodpack_core.update.UpdateReplanRequiredException;
import pl.skidam.automodpack_core.update.UpdateReviewPolicy;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.VerifiedFileTransfer;
import pl.skidam.automodpack_core.utils.WorkStatus;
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

	/** One in-game review decision: apply silently or ask the player. */
	enum Decision {
		APPLY, REVIEW
	}

	/** What the launch flow does with one resolution; the launch apply is the only caller. */
	enum LaunchAction {
		APPLY, REUSE_ACTIVE, WAIT_FOR_REVIEW, NEEDS_PLAN, SKIP_NO_TARGET, SKIP_MANUAL_VERSION, SKIP_UNVERIFIED_JARS
	}

	record LaunchDecision(LaunchAction action, Prepared prepared, boolean planned, UpdateType restartType) {}

	/** The player's answers at the one consent moment; {@code launchWritesUnverified} null when the dialog was untouched. */
	record Consent(boolean archiveLocalMods, Boolean launchWritesUnverified) {
		static final Consent APPROVE = new Consent(false, null);
	}

	/** What one committed apply produced: the plan that landed, its changelog, and its restart consequences. */
	record Applied(Changelogs changelogs, InstallKind installKind, Set<UpdatePlan.RestartReason> restartReasons, boolean touchedStandardEarlyServiceMod) {}

	/** The restart the flow should execute; {@code suppressed} is the loop guard's verdict for a preload relaunch. */
	record RestartPlan(RestartDemand demand, UpdateType type, boolean suppressed, List<String> reasonDescriptions) {}

	/** How the flow will use the restart plan; the mode is the flow's only restart choice. */
	enum RestartMode {
		LAUNCH,
		IN_GAME_UPDATE,
		IN_GAME_SWITCH,
		IN_GAME_REMOVAL,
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

	record PreparedPlan(UpdatePlan plan, Map<FileKey, FileState> originalFiles, Map<String, FileState> unownedLocalMods, String overlayDigest, PlannedAgainst plannedAgainst) {
		PreparedPlan {
			originalFiles = Map.copyOf(originalFiles);
			unownedLocalMods = Map.copyOf(unownedLocalMods);
			if (!HashUtils.isCanonicalSha1(overlayDigest)) throw new IllegalArgumentException("Prepared overlay digest is invalid");
			plannedAgainst = Objects.requireNonNull(plannedAgainst, "plannedAgainst");
		}
	}

	record RemovalPreparation(UpdatePlan plan, ModpackJsons.ModpackContentFields installed, Map<String, InstanceTree.TrackedFile> priorGameDir, SelectionIntent expectedPriorIntent,
			ClientConfigJsons.ClientConfigFieldsV3 currentConfig, ClientConfigJsons.ClientConfigFieldsV3 plannedConfig, Map<FileKey, FileState> files, PlannedAgainst plannedAgainst) {
		RemovalPreparation {
			files = Map.copyOf(files);
			plannedAgainst = Objects.requireNonNull(plannedAgainst, "plannedAgainst");
		}
	}

	/** One prepared plan for update, switch, rollback, or removal, with the review that stands behind it. */
	static final class Prepared {
		private final SelectedModpackTarget target;
		private final PreparedPlan update;
		private final RemovalPreparation removal;
		private final ReviewedUpdatePlan review;
		private final boolean objectsPrepared;
		private final UpdatePreview.Mode mode;
		private final InstalledTokenRule tokenRule;
		private final boolean rollback;
		private final InstallKind installKind;
		private final ExistingMods localMods;
		private final String modpackName;
		private final ClientStateJournal.Kind stateKind;
		private final Changelogs changelogs = new Changelogs();
		private Boolean launchWritesUnverified;
		private boolean touchedStandardEarlyServiceMod;

		private Prepared(SelectedModpackTarget target, PreparedPlan update, RemovalPreparation removal, ReviewedUpdatePlan review,
				boolean objectsPrepared, UpdatePreview.Mode mode, InstalledTokenRule tokenRule, boolean rollback, InstallKind installKind, ExistingMods localMods, String modpackName,
				ClientStateJournal.Kind stateKind) {
			this.target = target;
			this.update = update;
			this.removal = removal;
			this.review = review;
			this.objectsPrepared = objectsPrepared;
			this.mode = mode;
			this.tokenRule = tokenRule;
			this.rollback = rollback;
			this.installKind = installKind;
			this.localMods = localMods == null ? ExistingMods.NONE : localMods;
			this.modpackName = modpackName == null ? "" : modpackName;
			this.stateKind = stateKind;
		}

		UpdatePlan plan() {
			return update != null ? update.plan() : removal.plan();
		}

		String modpackName() {
			return modpackName;
		}

	}

	/** Supplies the stored route's transfer session on first need, without resolving an advertised head. */
	@FunctionalInterface
	public interface TransferSessionOpener {
		StoredModpackConnection open() throws Exception;
	}

	private final ClientStorage storage;
	private final ModpackLoaderService modpackLoader;
	private final PlatformCache platformCache;
	private final UpdateSession updateSession;
	private final String loaderType;
	private final UpdateLoopDetector updateLoopDetector;
	private final TransferSessionOpener transferSessionOpener;
	private final AtomicBoolean cancelled = new AtomicBoolean();
	private final AtomicBoolean closed = new AtomicBoolean();
	private final AtomicReference<Prepared> prepared = new AtomicReference<>();
	private SelectedModpackTarget selectedTarget;
	private ConnectionJsons.ConnectionInfo connectionInfo;
	private PackTransport transport;
	private boolean attaching;

	private ModpackApply(SelectedModpackTarget selectedTarget, ConnectionJsons.ConnectionInfo connectionInfo, Secrets.Secret secret, ClientStorage storage, PackTransport transport,
			TransferSessionOpener transferSessionOpener, ModpackLoaderService modpackLoader) {
		this.selectedTarget = selectedTarget;
		this.connectionInfo = connectionInfo;
		this.storage = Objects.requireNonNull(storage, "storage");
		this.modpackLoader = Objects.requireNonNull(modpackLoader, "modpackLoader");
		this.platformCache = openPlatformCache(storage);
		this.loaderType = Environment.current().loader();
		this.updateLoopDetector = UpdateLoopDetector.forRestart(storage);
		this.transport = transport;
		this.transferSessionOpener = transferSessionOpener;
		this.updateSession = new UpdateSession(this.storage, this.platformCache, this::selectedTargetOrNull, this::requireTransferTransport, this.cancelled, this::modpackName,
				this::cancelFromPlayer, selectedTarget == null ? "" : selectedTarget.document().waitingMusicSha1());
	}

	static ModpackApply open(SelectedModpackTarget target, ClientStorage storage, ConnectionJsons.ConnectionInfo connectionInfo, Secrets.Secret secret, PackTransport transport,
			TransferSessionOpener transferSessionOpener, ModpackLoaderService modpackLoader) {
		return new ModpackApply(target, connectionInfo, secret, storage, transport, transferSessionOpener, modpackLoader);
	}

	private static PlatformCache openPlatformCache(ClientStorage storage) {
		try {
			return PlatformCache.open(storage.platformCacheFile());
		} catch (IOException e) {
			throw new IllegalStateException("Cannot open platform cache for " + storage.gameDirectory(), e);
		}
	}

	private SelectedModpackTarget selectedTargetOrNull() {
		return selectedTarget;
	}

	private SelectedModpackTarget requireTarget() {
		if (selectedTarget == null) throw new IllegalStateException("Selected modpack target is unavailable");
		return selectedTarget;
	}

	SelectedModpackTarget target() {
		return requireTarget();
	}

	ClientStorage storage() {
		return storage;
	}

	ModpackLoaderService modpackLoader() {
		return modpackLoader;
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

	/** Applies a new group selection to the installed target on an explicit review reselect. */
	void reselectTarget(SelectionIntent intent) {
		Objects.requireNonNull(intent, "intent");
		SelectedModpackTarget current = requireTarget();
		SelectedModpackTarget replacement = SelectedModpackTarget.prepare(current.document(), current.expectedPriorIntent(), intent, ClientPlatform.effective(intent));
		selectedTarget = replacement;
	}

	boolean hasLocalState() throws IOException {
		return new ClientGenerationStore(storage).hasLocalState(requireTarget().manifest().modpackId());
	}

	boolean activeProjectionMissing() throws IOException {
		return storage.readActiveState() == null || !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS);
	}

	ModpackJsons.ModpackContentFields storedTarget() throws IOException {
		PendingUpdateView pending = PendingUpdateView.observe(storage);
		ModpackJsons.ModpackContentFields committed = new ClientGenerationStore(storage).readActiveTarget().map(SelectedModpackTarget::flatTarget).orElse(null);
		return pending.installed(committed);
	}

	/** The selected target's remaining wire cost: missing objects minus finished staging slices. */
	long uncachedSelectedTargetBytes() throws IOException {
		return updateSession.remainingBytes(missingSelectedTargetObjects());
	}

	/** Returns whether the selected installed target needs an authenticated object-transfer session. */
	boolean requiresSelectedTargetDownload() throws IOException {
		return !missingSelectedTargetObjects().fetchItems().isEmpty();
	}

	private ClientGenerationDiff.ObjectCensus missingSelectedTargetObjects() throws IOException {
		SelectedModpackTarget target = requireTarget();
		if (target.flatTarget() == null) throw new IOException("Selected modpack target is unavailable");
		try (var cache = FileCache.open(storage.fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(target, storage.clientConfig().current(), ClientGenerationDiff.Scope.OBJECTS), cache, null, modpackLoader);
			return observed.objects();
		}
	}

	/** The first-install welcome's price tag: target objects the local store still misses. */
	ChangeSet catalogue() {
		SelectedModpackTarget target = requireTarget();
		return ChangeSet.catalogue(target.manifest(), ChangeSet.Kind.ADDED, target.selection().selectedGroups()).withReferences(updateSession::mainPageUrlsForCatalogue);
	}

	/** The journal tail the welcome screen shows as patch notes. */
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

	private boolean launchMayWriteUnverified(boolean applyFirstInstall) {
		if (selectedTarget == null) return false;
		if (applyFirstInstall) return true;
		return LaunchApplyState.allowsUnverifiedLaunchWrites(storage, selectedTarget.manifest().modpackId());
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
	 * Refuses a pack this client cannot run, plans the launcher-metadata switch (with its restart demand) when it can, and
	 * marks the manual switches. Every action plans on top of the result of the ones before it: each version the pack
	 * leaves blank is the one an owed switch still lands, and a switch that ends up the owed one is carried on as it was
	 * planned, so a removal, a deactivation, or a pack advertising no versions needs no launcher or network check.
	 */
	static UpdatePlan withSwitchConsequences(ClientStorage storage, String loaderType, UpdatePlan plan, LauncherVersionSwapper.Versions advertised, PendingUpdateView pending,
			ModpackJsons.ModpackContentFields installed, boolean syncVersions) throws IOException {
		return withSwitchConsequences(storage, loaderType, plan, advertised, pending, installed, syncVersions, PrismMeta::isVersionResolvable);
	}

	static UpdatePlan withSwitchConsequences(ClientStorage storage, String loaderType, UpdatePlan plan, LauncherVersionSwapper.Versions advertised, PendingUpdateView pending,
			ModpackJsons.ModpackContentFields installed, boolean syncVersions, BiPredicate<String, String> launcherVersionKnown) throws IOException {
		LauncherVersionSwapper.Switch owed = pending.owedLauncherSwitch(installed);
		LauncherVersionSwapper.Versions target = LauncherVersionSwapper.Versions.merge(advertised, owed == null ? null : owed.versions());
		if (target == null) return plan;
		if (owed != null && target.equals(owed.versions())) return plan.withLauncherSwitch(owed);
		BiPredicate<String, String> versionKnown = (uid, version) -> owed != null && owed.vouchesFor(uid, version) || launcherVersionKnown.test(uid, version);
		LauncherVersionSwapper.SwitchPlan switchPlan = LauncherVersionSwapper.planSwitch(target.loader(), target.loaderVersion(), target.mcVersion(), syncVersions, loaderType, Environment.current().mcVersion(),
				LauncherVersionSwapper.detect(storage.gameDirectory()), versionKnown);
		if (switchPlan.refused()) throw new IOException(switchPlan.refusedReason());
		if (!switchPlan.required()) return plan;
		if (switchPlan.manual()) return plan.withRestartReason(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH);
		return plan.withLauncherSwitch(new LauncherVersionSwapper.Switch(switchPlan.axes(), target));
	}

	/**
	 * Every game-directory path the plan names must hold a file or nothing, reached without a symbolic link, exactly as the
	 * commit will require: anything else refuses the plan before a single byte moves.
	 */
	static void requireFileSlots(ClientStorage storage, UpdatePlan plan) throws IOException {
		FileTrees.Confinement confinement = FileTrees.Confinement.under(storage.gameDirectory(), FileTrees.RootTrust.PLAYER_CONFIGURED, storage.playerRedirects());
		for (UpdatePlan.ProjectedFile file : plan.projectedFinalState()) {
			if (file.root() != UpdatePlan.Root.GAME_DIR) continue;
			Path path = confinement.resolve(file.relativePath(), "Pack path");
			if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
				throw new IOException("Pack path is taken by a directory or another non-file, move it away to sync: " + path);
		}
	}

	/** The switch/timeline prebuild: every install operation's object must already be in CAS, its overlay, or a verified live source. */
	static void preparePlanObjects(ClientStorage storage, UpdatePlan plan, ModpackJsons.ModpackContentFields targetManifest, FileCache cache) throws IOException {
		PendingUpdateView pending = PendingUpdateView.observe(storage);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> itemsByHash = null;
		for (UpdatePlan.Operation operation : plan.operations()) {
			if (operation.operation() != UpdatePlan.OperationType.INSTALL_OBJECT) continue;
			Path storeFile = storage.objectFile(operation.expectedObjectHash());
			if (FileIntegrity.matchesNamed(storeFile, operation.expectedSize(), operation.expectedObjectHash(), cache)) continue;
			if (operation.root() == UpdatePlan.Root.OVERLAY) {
				Path overlay = storage.overlayFile(targetManifest.modpackId, operation.relativePath());
				if (FileIntegrity.matches(overlay, operation.expectedSize(), operation.expectedObjectHash(), cache)) {
					VerifiedFileTransfer.copyAtomicImmutable(overlay, storeFile, operation.expectedSize(), operation.expectedObjectHash(), cache);
					continue;
				}
				throw new IOException("Required editable overlay object is unavailable: " + operation.expectedObjectHash());
			}
			if (itemsByHash == null)
				itemsByHash = targetManifest.list.stream()
						.collect(Collectors.toMap(item -> item.sha1.toLowerCase(Locale.ROOT), item -> item, (first, second) -> first));
			var item = itemsByHash.get(operation.expectedObjectHash().toLowerCase(Locale.ROOT));
			if (item == null) throw new IOException("Planned CAS object is unavailable: " + operation.expectedObjectHash());
			List<Path> candidates = new ArrayList<>();
			candidates.add(storage.activePath(item.file));
			candidates.add(storage.gamePath(item.file));
			UpdateTransaction transaction = pending.pending();
			if (transaction != null && transaction.plan().projectedFinalState() != null) {
				String relative = LogicalPath.normalize(item.file);
				for (UpdatePlan.ProjectedFile projected : transaction.plan().projectedFinalState()) {
					if (projected == null || projected.root() != UpdatePlan.Root.PROJECTION || !projected.present() || !HashUtils.isSha1(projected.expectedHash())) continue;
					if (!relative.equals(LogicalPath.normalize(projected.relativePath()))) continue;
					candidates.add(storage.objectFile(projected.expectedHash()));
				}
			}
			if (ClientObjectStore.acquireVerified(storeFile, operation.expectedObjectHash(), operation.expectedSize(), candidates, cache, ClientObjectStore.CorruptObjectPolicy.KEEP).missing())
				throw new IOException("Required object is absent from CAS and verified live locations: " + operation.expectedObjectHash());
		}
	}

	/**
	 * The shared preparation pipeline: acquire the target's mutable objects, reconcile editable state, and build the
	 * plan. The switch flow prepares its plan objects up front and runs without a live connection; the flows that need
	 * one call the connection guard themselves.
	 */
	private Prepared prepare(SelectedModpackTarget target, ExistingMods localMods, boolean playerFacing, boolean prepareObjects, UpdatePreview.Mode mode, InstalledTokenRule tokenRule,
			boolean rollback, ClientStateJournal.Kind stateKind, InstallKind installKind, String modpackName) throws Exception {
		try (var cache = FileCache.open(storage.fileCacheFile()); var modCache = ModFileCache.open(storage.modCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(target, storage.clientConfig().current(), ClientGenerationDiff.Scope.PLAN), cache, modCache, modpackLoader);
			updateSession.acquire(observed.objects(), cache, playerFacing);
			// A review presented to the player must not have its unverified verdict flipped by a late platform lookup; the preload path never waits on platform APIs.
			if (playerFacing) updateSession.awaitSourceLookup();
			observed = ClientGenerationDiff.reconcile(storage, observed, cache);
			observed = ClientGenerationDiff.afterAcquisition(storage, observed, cache, modCache, modpackLoader);
			WorkStatus.phase(WorkStatus.Phase.PREPARING);
			UpdatePlan plan = UpdatePlanner.plan(observed.plannerInput(observed.plannedConfig(), localMods));
			requireFileSlots(storage, plan);
			plan = withSwitchConsequences(storage, loaderType, plan, LauncherVersionSwapper.Versions.advertisedBy(target.flatTarget()), observed.pending(), observed.installed(), observed.logicalConfig().syncVersions);
			if (prepareObjects) preparePlanObjects(storage, plan, target.flatTarget(), cache);
			PreparedPlan prepared = new PreparedPlan(plan, observed.files(),
					UnownedLocalMods.of(storage, observed.installed(), observed.files(), plan, observed.mods().standardMods(), storage.clientConfig().current()),
					observed.overlay().digest(), new PlannedAgainst(observed.expectedConfig(), observed.installed() == null ? null : observed.installed().ownershipLedger));
			return new Prepared(target, prepared, null, ReviewedUpdatePlan.pending(prepared.plan()), prepareObjects, mode, tokenRule, rollback,
					installKind == null ? installKind(target) : installKind, localMods, modpackName, stateKind);
		}
	}

	private InstallKind installKind(SelectedModpackTarget target) throws IOException {
		return new ClientGenerationStore(storage).hasLocalState(target.manifest().modpackId()) ? InstallKind.INSTALLED : InstallKind.FIRST_INSTALL;
	}

	private Prepared begin(Prepared next) {
		Prepared previous = prepared.getAndSet(next);
		if (previous != null) previous.review.cancel();
		return next;
	}

	/** Plans one update of the bound target and returns the plan a flow may decide on. */
	Prepared planUpdate(InstallKind installKind, ExistingMods localMods, boolean playerFacing, boolean prepareObjects) throws Exception {
		SelectedModpackTarget target = requireTarget();
		return begin(prepare(target, localMods, playerFacing, prepareObjects, UpdatePreview.Mode.UPDATE, InstalledTokenRule.ACTIVE_BOOKMARK, false, null, installKind,
				target.flatTarget().modpackName));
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
		return Optional.of(begin(prepare(target, ExistingMods.NONE, true, true, UpdatePreview.Mode.UPDATE, InstalledTokenRule.ACTIVE_OR_MIRROR_HEAD, false, null, InstallKind.INSTALLED,
				target.flatTarget().modpackName)));
	}

	/**
	 * Reconstructs a rollback plan for one older generation. The rollback declares the pack detached; the server hosts
	 * only head objects, so a generation whose bytes the client no longer holds fails loudly instead of syncing.
	 */
	Optional<Prepared> planRollback() throws Exception {
		SelectedModpackTarget target = requireTarget();
		if (switchAlreadyApplied(target)) return Optional.empty();
		if (requiresSelectedTargetDownload()) throw new IOException("This version's files are no longer kept on this computer, so it cannot be restored");
		updateSession.startSourceFetch();
		return Optional.of(begin(prepare(target, ExistingMods.NONE, true, true, UpdatePreview.Mode.ROLLBACK, InstalledTokenRule.ACTIVE_OR_MIRROR_HEAD, true, ClientStateJournal.Kind.ROLLBACK,
				InstallKind.INSTALLED, target.flatTarget().modpackName)));
	}

	Prepared planRemoval(RemovalKind kind, String modpackName) throws Exception {
		RemovalPreparation removal = prepareRemoval();
		UpdatePreview.Mode mode = kind == RemovalKind.REMOVAL ? UpdatePreview.Mode.REMOVAL : UpdatePreview.Mode.DEACTIVATION;
		return begin(new Prepared(null, null, removal, ReviewedUpdatePlan.pending(removal.plan()), true, mode, null, false, InstallKind.INSTALLED, ExistingMods.NONE, modpackName, null));
	}

	/** Plans the installed generation's removal; the baseline is observed before reconcile, exactly as removal restores it. */
	private RemovalPreparation prepareRemoval() throws Exception {
		return prepareRemoval(storage, modpackLoader, loaderType);
	}

	private static RemovalPreparation prepareRemoval(ClientStorage storage, ModpackLoaderService modpackLoader, String loaderType) throws Exception {
		try (var cache = FileCache.open(storage.fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(null, storage.clientConfig().current(), ClientGenerationDiff.Scope.REMOVAL), cache, null, modpackLoader);
			if (observed.active() == null || observed.installed() == null) throw new IOException("Active modpack generation state is missing");
			ClientGenerationDiff.Result reconciled = ClientGenerationDiff.reconcile(storage, observed, cache);
			UpdatePlan plan = UpdatePlanner.planRemoval(reconciled.removalInput(reconciled.plannedConfig()));
			requireFileSlots(storage, plan);
			plan = withSwitchConsequences(storage, loaderType, plan, null, reconciled.pending(), reconciled.installed(), reconciled.logicalConfig().syncVersions);
			SelectionIntent expectedPriorIntent = new ClientGenerationStore(storage).appliedSelection(reconciled.installed().modpackId).orElse(null);
			PlannedAgainst plannedAgainst = new PlannedAgainst(reconciled.expectedConfig(), reconciled.installed().ownershipLedger);
			return new RemovalPreparation(plan, reconciled.installed(), reconciled.baseline().priorGameDir(), expectedPriorIntent, reconciled.logicalConfig(), reconciled.plannedConfig(),
					reconciled.files(), plannedAgainst);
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
		if (plan.update == null) return false;
		try {
			UpdatePreview preview = preview(plan);
			return updateSession.planUnverifiedJarCount(preview.plan()) > 0 && !launchWritesUnverified() || !preview.unownedLocalMods().isEmpty();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Declining a reviewed advance of the active generation is local sovereignty: the pack stops syncing until the player attaches again. */
	void detachOnDeclinedUpdate() {
		SelectedModpackTarget target = requireTarget();
		try {
			new ClientGenerationStore(storage).detachOnDeclinedAdvance(target.manifest().modpackId(), target.document().contentToken());
		} catch (IOException e) {
			LOGGER.warn("The declined update could not be recorded as detachment", e);
		}
	}

	/** Cancels a not-yet-executing review; an executing plan is a durable fact and stays that way. */
	void discardCurrent() {
		Prepared current = prepared.getAndSet(null);
		if (current != null) current.review.cancel();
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
		if (consent.archiveLocalMods() && plan.update != null && !plan.update.unownedLocalMods().isEmpty() && !ownsInstalledGeneration(plan)) {
			ExistingMods archived = ExistingMods.archive(plan.update.unownedLocalMods().keySet());
			approved = prepare(plan.target, archived, true, plan.objectsPrepared, plan.mode, plan.tokenRule, plan.rollback, plan.stateKind, plan.installKind, plan.modpackName);
			begin(approved);
		}
		approved.review.approve();
		approved.launchWritesUnverified = consent.launchWritesUnverified();
		return approved;
	}

	private boolean ownsInstalledGeneration(Prepared plan) throws IOException {
		ModpackJsons.ModpackContentFields installed = storedTarget();
		return installed != null && installed.modpackId.equals(plan.target.manifest().modpackId());
	}

	/** Applies one consented plan exactly once through the atomic transaction and returns what landed. */
	Applied apply(Prepared plan) throws Exception {
		if (!isCurrent(plan)) throw new IllegalStateException("The modpack plan is no longer current");
		return plan.removal != null ? applyRemoval(plan) : applyUpdate(plan);
	}

	private Applied applyUpdate(Prepared plan) throws Exception {
		SelectedModpackTarget target = plan.target;
		String modpackId = target.manifest().modpackId();
		if (plan.rollback) new ClientGenerationStore(storage).declareDetached(modpackId);
		recordChangelogs(plan, plan.update);
		storage.selections().put(modpackId, target.selection().intent());
		UpdatePlan committed = storage.clientConfig().critical(writer -> {
			plan.review.beginExecution();
			UpdatePlan applied = new UpdateCommit(storage).commit(() -> commitPlanObjects(plan, plan.update), cause -> commitPlanObjects(plan, replan(plan, cause)));
			plan.review.complete();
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
		applyLaunchConsent(plan);
		recordStandardModsFingerprint();
		reconcileStaging();
		return new Applied(plan.changelogs, plan.installKind, committed.restartReasons(), plan.touchedStandardEarlyServiceMod);
	}

	private Applied applyRemoval(Prepared plan) throws Exception {
		boolean remove = plan.mode == UpdatePreview.Mode.REMOVAL;
		String modpackId = plan.removal.installed().modpackId;
		if (remove) storage.selections().remove(modpackId);
		UpdatePreview appliedPreview = removalPreview(plan);
		UpdateCommit.Outcome outcome = storage.clientConfig().critical(writer -> {
			plan.review.beginExecution();
			UpdateCommit.Outcome result = new UpdateCommit(storage)
					.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(transactionOf(plan.removal, remove, storage.overlayDigest(modpackId))), null));
			writer.land(plan.removal.plannedConfig());
			return result;
		});
		if (outcome instanceof UpdateCommit.ReplanRequired replan) throw new UpdateReplanRequiredException(replan.blockedPath(), replan.message());
		if (outcome instanceof UpdateCommit.Deferred deferred) throw new UpdateDeferredException(deferred.transaction().transactionId, deferred.blockedPath(), deferred.message());
		if (!(outcome instanceof UpdateCommit.Applied)) throw new IOException(remove ? "Modpack removal did not complete" : "Modpack deactivation did not complete");
		plan.review.complete();
		if (storage.clientConfig().current().autoPruneStorage) {
			try {
				StateHistory.autoPrune(storage);
			} catch (IOException e) {
				LOGGER.warn("The modpack was {}, but automatic storage pruning failed", remove ? "removed" : "deactivated", e);
			}
		}
		plan.changelogs.replaceWith(appliedPreview);
		recordStandardModsFingerprint();
		return new Applied(plan.changelogs, InstallKind.INSTALLED, plan.removal.plan().restartReasons(), false);
	}

	private void applyLaunchConsent(Prepared plan) {
		Boolean allowed = plan.launchWritesUnverified;
		if (allowed == null) return;
		plan.launchWritesUnverified = null;
		SelectedModpackTarget target = plan.target;
		if (target == null) return;
		LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, target.manifest().modpackId(), allowed);
	}

	/** The one review decision for an in-game apply: first install already has its welcome consent, everything else follows the review policy. */
	Decision decide(Prepared plan) throws IOException {
		if (plan.installKind == InstallKind.FIRST_INSTALL) return Decision.APPLY;
		return requiresPlayerReview(plan) ? Decision.REVIEW : Decision.APPLY;
	}

	/**
	 * A review is required for a missing projection or any plan impact. A content-identical generation advance - only
	 * the installed bookmark lags the advertised identity, with zero consequences - applies silently.
	 */
	private boolean requiresPlayerReview(Prepared plan) throws IOException {
		boolean planImpact = hasPlanImpact(plan);
		ModpackJsons.ModpackContentFields installed = storedTarget();
		if (installed != null && !planImpact) return false;
		PackTarget installedTarget = installed == null ? null : PackTarget.fromFlat(installed);
		return UpdateReviewPolicy.requiresPlayerReview(plan.installKind == InstallKind.FIRST_INSTALL, installedTarget, plan.plan().packTarget(), planImpact);
	}

	/** Login reconciliation must also advance a newly advertised generation, even when its files are unchanged. */
	private boolean requiresReconciliation(Prepared plan) throws IOException {
		ModpackJsons.ModpackContentFields installed = storedTarget();
		PackTarget installedTarget = installed == null ? null : PackTarget.fromFlat(installed);
		return UpdateReviewPolicy.requiresPlayerReview(false, installedTarget, plan.plan().packTarget(), hasPlanImpact(plan));
	}

	private boolean hasPlanImpact(Prepared plan) throws IOException {
		UpdatePlan applied = plan.plan();
		return !applied.operations().isEmpty() || !applied.conflicts().isEmpty() || !applied.preservations().isEmpty() || !applied.baselineCaptures().isEmpty()
				|| !applied.restartReasons().isEmpty()
				|| !Objects.equals(applied.plannedClientConfig(), logicalConfigNow());
	}

	/** The player-facing preview of one prepared plan: journal tail, featured notes, and feature manifest. */
	UpdatePreview preview(Prepared plan) throws IOException {
		if (plan.removal != null) return removalPreview(plan);
		UpdatePreview preview = previewFor(plan, plan.update, plan.tokenRule).withReferences(updateSession.resolveMainPageReferences(plan.update));
		return plan.mode == UpdatePreview.Mode.ROLLBACK ? preview.withMode(UpdatePreview.Mode.ROLLBACK) : preview;
	}

	/** The one preview payload builder: every flow states only its name, its screen actions, and what continue/cancel do. */
	PreviewPayload previewPayload(Prepared plan, String modpackName, ReviewConsent actions, Runnable continueAction, Runnable cancelAction) throws IOException {
		UpdatePreview preview = preview(plan);
		if (plan.removal != null) return PreviewPayload.storageRemoval(preview, modpackName, joinOrigin(), actions, continueAction, cancelAction);
		boolean updateOrRollback = preview.mode() == UpdatePreview.Mode.UPDATE || preview.mode() == UpdatePreview.Mode.ROLLBACK;
		int unverifiedPlanJarCount = updateOrRollback ? updateSession.planUnverifiedJarCount(preview.plan()) : 0;
		return PreviewPayload.review(preview, modpackName, joinOrigin(), unverifiedPlanJarCount, plan.target, updateSession.unverifiedSelectedJarPaths(), updateSession.selectedJarSourceCounts(), launchWritesUnverified(),
				updateSession.unreachableProviders(), actions, continueAction, cancelAction);
	}

	private ClientConfigJsons.ClientConfigFieldsV3 logicalConfigNow() throws IOException {
		ClientConfigJsons.ClientConfigFieldsV3 expected = TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
				.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
		return PendingUpdateView.observe(storage).logicalConfig(storage.clientConfig().current(), expected);
	}

	private UpdatePreview previewFor(Prepared plan, PreparedPlan update, InstalledTokenRule tokenRule) throws IOException {
		SelectedModpackTarget target = plan.target;
		List<JournalEntry> journal = new ClientGenerationStore(storage).journalEntries(target.manifest().modpackId());
		// Acquisition's completion check has already thrown unless every target object is locally present.
		long remaining = 0;
		return UpdatePreview.forUpdate(update.plan(), target.selection(), journal, tokenRule.installedToken(storage, target.manifest().modpackId()))
				.withFeatureManifest(target.manifest()).withNewGroups(newlyAddedChoosableGroups(target))
				.withUnownedLocalMods(update.unownedLocalMods().keySet().stream().sorted().toList()).withRemainingWireBytes(remaining);
	}

	private Set<String> newlyAddedChoosableGroups(SelectedModpackTarget target) throws IOException {
		PackDocument installed = newest(new ClientGenerationStore(storage), target.manifest().modpackId());
		if (installed == null) return Set.of();
		Set<String> known = installed.manifest().groups().keySet();
		Set<String> added = new TreeSet<>();
		target.manifest().groups().forEach((id, group) -> {
			if (group.selection().choosable() && !known.contains(id)) added.add(id);
		});
		return added;
	}

	private void recordChangelogs(Prepared plan, PreparedPlan update) throws IOException {
		UpdatePreview applied = previewFor(plan, update, InstalledTokenRule.ACTIVE_BOOKMARK).withReferences(updateSession.resolveMainPageReferences(update));
		plan.changelogs.replaceWith(applied);
		if (update.plan().restartReasons().contains(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH)) {
			ModpackJsons.ModpackContentFields pack = plan.target.flatTarget();
			plan.changelogs.setRequiredLauncherVersions(pack.mcVersion, pack.loader, pack.loaderVersion);
		}
		LOGGER.info("Prepared update changes: {} changed, {} removed", plan.changelogs.changedFiles().size(), plan.changelogs.removedFiles().size());
	}

	private UpdateCommit.Built commitPlanObjects(Prepared plan, PreparedPlan update) throws IOException {
		// A retried commit re-reads the journal on purpose: the plan's ownership proofs ride on the ledger it recorded.
		SelectedModpackTarget target = plan.target;
		try (var cache = FileCache.open(storage.fileCacheFile()); var modCache = ModFileCache.open(storage.modCacheFile())) {
			if (!plan.objectsPrepared) preparePlanObjects(storage, update.plan(), target.flatTarget(), cache);
			plan.touchedStandardEarlyServiceMod = touchesStandardEarlyServiceMod(update.plan(), cache, modCache);
			UpdateTransaction transaction = UpdateTransaction.create(update.plan(), target, update.overlayDigest(), update.plannedAgainst());
			transaction.stateKind = plan.stateKind == null ? "" : plan.stateKind.name();
			return new UpdateCommit.Built(transaction, target);
		}
	}

	/** Early-service jars in {@code mods/} are already loaded on the service layer before {@code Preload} runs, so mutating one still requires a restart. */
	private boolean touchesStandardEarlyServiceMod(UpdatePlan update, FileCache cache, ModFileCache modCache) {
		for (UpdatePlan.Operation op : update.operations()) {
			if (op.root() != UpdatePlan.Root.GAME_DIR || !ModpackPathPolicy.isModPath(op.relativePath())) continue;
			if (op.operation() == UpdatePlan.OperationType.INSTALL_OBJECT
					&& hasEarlyServiceOrUnreadable(storage.objectFile(op.expectedObjectHash()), op.expectedObjectHash(), cache, modCache))
				return true;
			if (op.expectedExistingHash() != null && hasEarlyServiceOrUnreadable(storage.gamePath(op.relativePath()), op.expectedExistingHash(), cache, modCache)) return true;
		}
		return false;
	}

	private static boolean hasEarlyServiceOrUnreadable(Path file, String knownSha1, FileCache cache, ModFileCache modCache) {
		if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return true;
		FileInspection.Inspection cached = modCache.getCachedInspectionOrNull(knownSha1, file);
		if (cached != null) return !cached.services().isEmpty();
		try {
			FileInspection.Inspection inspected = modCache.inspect(file, knownSha1, cache);
			return !inspected.services().isEmpty();
		} catch (IOException | RuntimeException e) {
			return true;
		}
	}

	private PreparedPlan replan(Prepared plan, UpdateCommit.Cause cause) throws IOException {
		SelectedModpackTarget target = plan.target;
		try (var cache = FileCache.open(storage.fileCacheFile()); var modCache = ModFileCache.open(storage.modCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(target, storage.clientConfig().current(), ClientGenerationDiff.Scope.PLAN), cache, modCache, modpackLoader);
			observed = ClientGenerationDiff.reconcile(storage, observed, cache);
			observed = ClientGenerationDiff.afterAcquisition(storage, observed, cache, modCache, modpackLoader);
			UpdatePlan replannedPlan = UpdatePlanner.plan(observed.plannerInput(observed.plannedConfig(), plan.localMods));
			requireFileSlots(storage, replannedPlan);
			replannedPlan = withSwitchConsequences(storage, loaderType, replannedPlan, LauncherVersionSwapper.Versions.advertisedBy(target.flatTarget()), observed.pending(),
					observed.installed(), observed.logicalConfig().syncVersions);
			PreparedPlan replanned = new PreparedPlan(replannedPlan, observed.files(),
					UnownedLocalMods.of(storage, observed.installed(), observed.files(), replannedPlan, observed.mods().standardMods(), storage.clientConfig().current()),
					observed.overlay().digest(), new PlannedAgainst(observed.expectedConfig(), observed.installed() == null ? null : observed.installed().ownershipLedger));
			try {
				plan.review.requireCompatible(replanned.plan());
			} catch (IllegalStateException e) {
				LOGGER.error("The rebuilt update plan no longer matches the reviewed outcome; the first apply failed with: {}", cause.message(), e);
				throw new UpdateReplanRequiredException(cause.blockedPath(), "Mutable input changed the reviewed update consequences", e);
			}
			recordChangelogs(plan, replanned);
			return replanned;
		}
	}

	private UpdatePreview removalPreview(Prepared plan) throws IOException {
		return UpdatePreview.create(plan.removal.plan(), removalSelection(plan.removal), plan.mode).withFeatureManifest(removalManifest(plan.removal));
	}

	private static ResolvedSelection removalSelection(RemovalPreparation preparation) {
		SelectionIntent intent = preparation.expectedPriorIntent();
		if (intent == null) return null;
		Set<String> selected = preparation.installed().selectedGroups == null ? Set.of() : preparation.installed().selectedGroups;
		Set<String> stale = new TreeSet<>(intent.enabled());
		stale.removeAll(selected);
		return new ResolvedSelection(intent, new TreeSet<>(selected), new TreeSet<>(stale));
	}

	private GroupManifest removalManifest(RemovalPreparation preparation) throws IOException {
		return new ClientGenerationStore(storage).policyDocument(preparation.installed().policySha1);
	}

	private static UpdateTransaction transactionOf(RemovalPreparation preparation, boolean removal, String overlayDigest) {
		if (removal) return UpdateTransaction.createRemoval(preparation.plan(), ClientPlatform.current(), preparation.expectedPriorIntent(), overlayDigest, preparation.plannedAgainst());
		return UpdateTransaction.createDeactivation(preparation.plan(), ClientPlatform.current(), preparation.expectedPriorIntent(), overlayDigest, preparation.plannedAgainst());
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

	/** The restart the flow executes: policy, type, player-facing reasons, and the preload loop verdict. */
	RestartPlan restartPlan(Applied applied, RestartMode mode) {
		Set<UpdatePlan.RestartReason> reasons = applied.restartReasons();
		List<String> descriptions = reasons.stream().map(ModpackApply::describe).toList();
		Set<String> changedPaths = applied.changelogs().changedOrRemovedPaths();
		return switch (mode) {
			case LAUNCH -> {
				RestartDemand demand = RestartPolicy.atPreload(reasons, canAbsorbStandardModsMutations(applied));
				UpdateType type = launchRestartType(applied.installKind(), reasons);
				yield new RestartPlan(demand, type, demand == RestartDemand.REQUIRED && suppressRestart(applied), descriptions);
			}
			case IN_GAME_UPDATE -> inGameRestart(applied, changedPaths, inGameRestartType(applied.installKind(), reasons), descriptions);
			case IN_GAME_SWITCH -> inGameRestart(applied, changedPaths, UpdateType.SELECT, descriptions);
			case IN_GAME_REMOVAL -> inGameRestart(applied, changedPaths, inGameRestartType(applied.installKind(), reasons), descriptions);
			case IN_GAME_SILENT_CORRECTION -> {
				RestartPlan inGame = inGameRestart(applied, changedPaths, inGameRestartType(applied.installKind(), reasons), descriptions);
				yield inGame.demand() == RestartDemand.REQUIRED ? inGame : new RestartPlan(RestartDemand.NONE, inGame.type(), false, descriptions);
			}
		};
	}

	private RestartPlan inGameRestart(Applied applied, Set<String> changedPaths, UpdateType type, List<String> descriptions) {
		RestartDemand demand = RestartPolicy.inGame(applied.restartReasons(), changedPaths);
		if (demand == RestartDemand.NONE) updateLoopDetector.clear();
		return new RestartPlan(demand, type, false, descriptions);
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

	/** Player-facing description of one restart reason, shown with the changelogs. */
	private static String describe(UpdatePlan.RestartReason reason) {
		return switch (reason) {
			case REMOVED_LOCAL_MODS -> "player-approved local mods were preserved and removed from the game directory";
			case CORRECTED_FILE_LOCATIONS -> "standard-directory mods were copied or updated";
			case FIXED_NESTED_MODS -> "conflicting nested mods were copied to the standard mods directory";
			case REMOVED_DUPLICATE_MODS -> "duplicate standard-directory mods were removed";
			case REMOVED_STANDARD_MODS -> "modpack-owned mods were removed from the standard mods directory";
			case CHANGED_LOADER_VERSION -> "launcher loader-version metadata changed";
			case CHANGED_LOADER_TYPE -> "launcher modloader metadata changed";
			case CHANGED_GAME_VERSION -> "launcher Minecraft-version metadata changed";
			case MANUAL_VERSION_SWITCH -> "the pack needs a different Minecraft version or modloader than this instance runs - change them in your launcher before the next start";
			case CHANGED_GROUP_SELECTION -> "the selected modpack groups changed";
			case SELECTED_MODPACK -> "the selected stable modpack changed";
		};
	}

	/** The cheap pre-plan gate: only work this boot can see forces a plan. */
	private boolean launchCanReuse(Callable<Boolean> needsWork) throws Exception {
		return !hasPendingProjectionWork() && !isDetachedActive() && standardModsUnchanged() && !needsWork.call();
	}

	/** One launch resolution before a plan exists: wait for the welcome, reuse the installed projection, or plan. */
	LaunchDecision gateLaunch(boolean trustedBootstrap, boolean offline, Callable<Boolean> needsWork) throws Exception {
		SelectedModpackTarget target = selectedTarget;
		if (target == null) return new LaunchDecision(LaunchAction.SKIP_NO_TARGET, null, false, null);
		if (!offline) requireLiveConnection();
		InstallKind installKind = new ClientGenerationStore(storage).hasLocalState(target.manifest().modpackId()) ? InstallKind.INSTALLED : InstallKind.FIRST_INSTALL;
		if (installKind == InstallKind.FIRST_INSTALL && !trustedBootstrap) {
			preacquire(target);
			LOGGER.info("Launch apply is waiting for first-install review");
			return new LaunchDecision(LaunchAction.WAIT_FOR_REVIEW, null, false, null);
		}
		if (installKind == InstallKind.INSTALLED && launchCanReuse(needsWork)) {
			LOGGER.info("Launch apply reused the active projection");
			return new LaunchDecision(LaunchAction.REUSE_ACTIVE, null, false, null);
		}
		return new LaunchDecision(LaunchAction.NEEDS_PLAN, null, false, null);
	}

	/** One launch resolution with the plan in hand: skip what this boot cannot write, reuse an unchanged projection, or apply. */
	LaunchDecision decideLaunch(Prepared prepared, boolean trustedBootstrap) throws IOException {
		SelectedModpackTarget target = Objects.requireNonNull(prepared.target, "prepared target");
		if (prepared.plan().restartReasons().contains(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH)) {
			LOGGER.warn(
					"Launch apply skipped: the selected pack needs Minecraft {} ({}) and this launcher cannot switch versions automatically - join the server in-game to sync it, then set the instance's version manually",
					target.flatTarget().mcVersion, target.flatTarget().loader);
			return new LaunchDecision(LaunchAction.SKIP_MANUAL_VERSION, prepared, true, null);
		}
		if (updateSession.planWritesUnverifiedJar(prepared.plan()) && !launchMayWriteUnverified(trustedBootstrap)) {
			LOGGER.warn("Launch apply aborted: unverified jars will not be written during preload; leaving the live pack unchanged");
			return new LaunchDecision(LaunchAction.SKIP_UNVERIFIED_JARS, prepared, true, null);
		}
		if (prepared.installKind == InstallKind.INSTALLED && !requiresReconciliation(prepared)) {
			LOGGER.info("Launch apply reused the active projection");
			return new LaunchDecision(LaunchAction.REUSE_ACTIVE, prepared, true, null);
		}
		return new LaunchDecision(LaunchAction.APPLY, prepared, true, launchRestartType(prepared.installKind, prepared.plan().restartReasons()));
	}

	private void preacquire(SelectedModpackTarget target) throws Exception {
		try (var cache = FileCache.open(storage.fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(target, storage.clientConfig().current(), ClientGenerationDiff.Scope.OBJECTS), cache, null, modpackLoader);
			updateSession.acquire(observed.objects(), cache, false);
		}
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

	private boolean standardModsUnchanged() {
		try {
			String recorded = storage.standardModsFingerprint();
			return !recorded.isEmpty() && recorded.equals(standardModsFingerprint());
		} catch (IOException | RuntimeException e) {
			return false;
		}
	}

	void recordStandardModsFingerprint() {
		try {
			storage.writeStandardModsFingerprint(standardModsFingerprint());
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

	void requireLiveConnection() throws IOException {
		if (connectionInfo == null || !connectionInfo.isComplete()) throw new IOException("Modpack connection is unavailable");
		updateSession.requireTransferSession();
	}

	/** The stored route's transfer session, opened on first need; a switch never resolves a head to get one. */
	private PackTransport requireTransferTransport() throws IOException {
		synchronized (this) {
			if (closed.get()) throw new IOException("Modpack transfer session is unavailable");
			if (transport != null) return transport;
			if (transferSessionOpener == null) throw new IOException("Modpack transfer session is unavailable");
		}
		StoredModpackConnection opened;
		try {
			opened = transferSessionOpener.open();
		} catch (IOException e) {
			throw e;
		} catch (Exception e) {
			throw new IOException("Could not open the modpack transfer session", e);
		}
		synchronized (this) {
			try {
				if (closed.get()) throw new IOException("Modpack transfer session is unavailable");
				if (transport != null) return transport;
				connectionInfo = opened.connectionInfo();
				transport = opened.takeTransport();
				return transport;
			} finally {
				opened.close();
			}
		}
	}

	/** Rebuilds a pending mutation from current mutable inputs, refusing when the approved outcome no longer holds. */
	static UpdateCommit.Built pendingRebuild(ClientStorage storage, UpdateTransaction pending, ModpackLoaderService modpackLoader, String loaderType) throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(pending, "pending");
		Objects.requireNonNull(modpackLoader, "modpack loader");
		Objects.requireNonNull(loaderType, "loader type");
		try {
			return switch (pending.purpose) {
				case MODPACK_UPDATE -> rebuildUpdate(storage, pending, modpackLoader, loaderType);
				case MODPACK_REMOVAL, MODPACK_DEACTIVATION -> rebuildRemoval(storage, pending, modpackLoader, loaderType);
				case TIMELINE_RESTORE -> UpdateCommit.Built.of(StateHistory.buildRestoreTransaction(storage, pending.restoreSeq));
			};
		} catch (IOException e) {
			throw e;
		} catch (Exception e) {
			throw new IOException("Pending modpack update could not be replanned", e);
		}
	}

	private static UpdateCommit.Built rebuildUpdate(ClientStorage storage, UpdateTransaction pending, ModpackLoaderService modpackLoader, String loaderType) throws Exception {
		SelectedModpackTarget target = targetFor(storage, pending);
		try (FileCache cache = FileCache.open(storage.fileCacheFile()); ModFileCache modCache = ModFileCache.open(storage.modCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(target, storage.clientConfig().current(), ClientGenerationDiff.Scope.PLAN), cache, modCache, modpackLoader);
			observed = ClientGenerationDiff.reconcile(storage, observed, cache);
			observed = ClientGenerationDiff.afterAcquisition(storage, observed, cache, modCache, modpackLoader);
			UpdatePlan plan = UpdatePlanner.plan(observed.plannerInput(observed.plannedConfig(), ExistingMods.NONE));
			if (!ReviewedUpdatePlan.outcomeCompatible(pending.plan(), plan))
				throw new UpdateReplanRequiredException(null, "Mutable inputs changed the pending update outcome; a new review is required");
			requireFileSlots(storage, plan);
			plan = withSwitchConsequences(storage, loaderType, plan, LauncherVersionSwapper.Versions.advertisedBy(target.flatTarget()), observed.pending(), observed.installed(),
					observed.logicalConfig().syncVersions);
			preparePlanObjects(storage, plan, target.flatTarget(), cache);
			// The rebuilt transaction must keep the pending one's state-history story, or a resumed rollback lands mislabeled.
			UpdateTransaction transaction = UpdateTransaction.create(plan, target, observed.overlay().digest(),
					new PlannedAgainst(observed.expectedConfig(), observed.installed() == null ? null : observed.installed().ownershipLedger));
			transaction.stateKind = pending.stateKind;
			return new UpdateCommit.Built(transaction, target);
		}
	}

	private static UpdateCommit.Built rebuildRemoval(ClientStorage storage, UpdateTransaction pending, ModpackLoaderService modpackLoader, String loaderType) throws Exception {
		RemovalPreparation preparation = prepareRemoval(storage, modpackLoader, loaderType);
		boolean remove = pending.purpose == UpdateTransaction.Purpose.MODPACK_REMOVAL;
		UpdateTransaction transaction = transactionOf(preparation, remove, storage.overlayDigest(preparation.installed().modpackId));
		if (!ReviewedUpdatePlan.outcomeCompatible(pending.plan(), preparation.plan()))
			throw new UpdateReplanRequiredException(null, "Mutable inputs changed the pending removal outcome; a new review is required");
		return UpdateCommit.Built.of(transaction);
	}

	private static SelectedModpackTarget targetFor(ClientStorage storage, UpdateTransaction pending) throws IOException {
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		PackDocument pendingDocument = generations.document(pending);
		PackDocument record = newer(pendingDocument, newest(generations, pending.plan().modpackId()));
		ClientSelectionStore selections = storage.selections();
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

	@Override
	public void close() {
		Prepared current = prepared.getAndSet(null);
		if (current != null) current.review.cancel();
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
