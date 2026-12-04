package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.loader.FileInspection;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.PinnedMods;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.protocol.CertificateTrustCancelledException;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ReviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.automodpack_core.utils.WorkStatus;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The player-facing review of a planned update: the one approve-or-cancel decision, the first-install consent, the
 * welcome/preview payloads, and every screen action a review offers. Apply and restart decisions stay with
 * {@link ModpackApply}; the session drives them through it and owns when the review is open at all.
 */
final class ReviewSession {
	private static final Logger LOGGER = LogManager.getLogger(ReviewSession.class);

	/**
	 * One decision per review. OPEN awaits the player; APPROVED is the yes while the plan prepares; STARTED is the
	 * point of no return where a commit has begun; CANCELLED ends the review without applying. The OPEN compare-and-set
	 * is the load-bearing guard that rejects a second confirm click, and STARTED refuses a cancel that arrives after the
	 * commit began.
	 */
	private enum Decision {
		OPEN, APPROVED, STARTED, CANCELLED
	}

	private enum PreviewRequestResult {
		PREVIEW_SHOWN, PREVIEW_NOT_SHOWN, APPLIED, DEFERRED, FAILED
	}

	private final ModpackUpdater updater;
	private final ModpackApply apply;
	private final ClientStorage storage;
	private final AtomicReference<Decision> decision = new AtomicReference<>();
	private InstallKind installKind = InstallKind.INSTALLED;
	private Set<String> firstInstallLocalModPaths = Set.of();
	private ExistingMods existingMods = ExistingMods.NONE;
	private boolean archiveLocalMods;
	private Boolean launchConsent;

	ReviewSession(ModpackUpdater updater, ModpackApply apply, ClientStorage storage) {
		this.updater = updater;
		this.apply = apply;
		this.storage = storage;
	}

	InstallKind installKind() {
		return installKind;
	}

	void installKind(InstallKind value) {
		installKind = value;
	}

	/** Clears any earlier review's leftover consent so a launch apply can never inherit it. */
	void resetLocalModConsent() {
		existingMods = ExistingMods.NONE;
		archiveLocalMods = false;
	}

	/** The first-install answer the confirm screen collected, carried into the plan this review commits. */
	ExistingMods existingMods() {
		return existingMods;
	}

	boolean effectiveLaunchWritesUnverified() {
		return launchConsent != null ? launchConsent : apply.launchWritesUnverified();
	}

	boolean localModArchive() {
		return archiveLocalMods;
	}

	Boolean stagedLaunchConsent() {
		return launchConsent;
	}

	/** The pack-change preview's checkbox: archive means move the unowned files aside before the switch commits. */
	void setLocalModCleanup(boolean archive) {
		archiveLocalMods = archive;
	}

	/** A new preview starts from keep; the last action's archive choice must never leak into this one. */
	void resetLocalModCleanup() {
		archiveLocalMods = false;
	}

	/** The confirm screens' checkbox holds the player's answer until the update it belongs to commits. */
	void setLaunchWritesUnverified(boolean allowed) {
		launchConsent = allowed;
	}

	/** A new review starts from the stored consent; an earlier dialog's answer is never written by this one. */
	void resetLaunchConsent() {
		launchConsent = null;
	}

	/** The actions and live polls a review-backed screen may drive; the seam type, backed by this session. */
	ReviewConsent reviewConsent() {
		return new ReviewConsent(this::setFirstInstallLocalModCleanup, this::setLocalModCleanup, this::localModArchive, this::startConfirmedUpdate, this::reselectAndPreview, this::setLaunchWritesUnverified,
				this::cancelConfirmation, this::cancelFromPlayer, this::reviewActive, this::reviewClosed, apply::sourceAvailability);
	}

	/** The first-install welcome snapshot; everything is settled before the screen opens, so the review never moves under it. */
	private ReviewPayload reviewPayload() {
		long uncached;
		try {
			uncached = apply.uncachedSelectedTargetBytes();
		} catch (IOException e) {
			// The stat is informational; the acquisition after confirm reports a real failure if the store is unreadable.
			LOGGER.warn("Cannot measure the first-install download cost", e);
			uncached = -1;
		}
		return new ReviewPayload(apply.target(), apply.catalogue(), apply.firstInstallPatchNotes(), apply.joinOrigin(), apply.unverifiedSelectedJarPaths(), apply.selectedJarSourceCounts(),
				firstInstallLocalModPaths(), uncached < 0 ? OptionalLong.empty() : OptionalLong.of(uncached), existingMods.keepExisting(), effectiveLaunchWritesUnverified(),
				apply.unreachableProviders(), reviewConsent());
	}

	/** Direct regular files currently visible in the loader's standard mods directory during first install. */
	List<String> firstInstallLocalModPaths() {
		return List.copyOf(firstInstallLocalModPaths);
	}

	/** Sets the first-install cleanup consent represented in the canonical update plan. */
	void setFirstInstallLocalModCleanup(boolean archive) {
		if (installKind != InstallKind.FIRST_INSTALL || !reviewActive()) return;
		existingMods = archive ? ExistingMods.archive(firstInstallLocalModPaths) : ExistingMods.keep();
	}

	/**
	 * Opens the first-install review: scans the loader-visible mods for the cleanup consent, arms the decision, and
	 * shows the welcome screen. The caller has already established that the pack has no local state.
	 */
	void beginFirstInstallReview() throws IOException, InterruptedException {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		installKind = InstallKind.FIRST_INSTALL;
		LOGGER.info("First-time install; scanning existing mods before the review screen");
		apply.startSourceLookup();
		if (apply.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		refreshFirstInstallLocalMods();
		resetLaunchConsent();
		if (apply.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		if (!decision.compareAndSet(null, Decision.OPEN)) throw new IllegalStateException("Modpack confirmation is already active");
		ScreenManager.welcome(reviewPayload());
	}

	/** The mods the cleanup answer applies to, and the default answer the confirm screen shows: archive them all. */
	private void refreshFirstInstallLocalMods() throws IOException {
		firstInstallLocalModPaths = apply.storedTarget() == null ? scanFirstInstallLocalMods() : Set.of();
		existingMods = ExistingMods.archive(firstInstallLocalModPaths);
	}

	private Set<String> scanFirstInstallLocalMods() throws IOException {
		Path modsDirectory = storage.modsDirectory();
		if (Files.notExists(modsDirectory, LinkOption.NOFOLLOW_LINKS)) return Set.of();
		FileTrees.requirePlayerDirectory(modsDirectory, "Loader-visible mods directory");
		Environment environment = Environment.installed();
		Path thisModJar = environment == null ? null : environment.thisModJar();
		Path loadedMod = thisModJar == null ? null : thisModJar.toAbsolutePath().normalize();
		TreeSet<String> observed = new TreeSet<>();
		ClientConfigJsons.ClientConfigFieldsV3 currentConfig = storage.clientConfig().current();
		Set<String> listedPins = PinnedMods.index(currentConfig == null ? List.of() : currentConfig.pinnedModIds);
		try (var cache = FileCache.open(storage.fileCacheFile()); var modCache = ModFileCache.open(storage.modCacheFile()); Stream<Path> stream = Files.list(modsDirectory)) {
			for (Path path : stream.toList()) {
				if (FileTrees.isRedirectingLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
				Path normalized = path.toAbsolutePath().normalize();
				if (loadedMod != null && normalized.equals(loadedMod)) continue;
				if (!listedPins.isEmpty()) {
					FileInspection.Mod inspected = modCache.getModOrNull(normalized, cache);
					if (inspected != null && PinnedMods.matches(listedPins, inspected.IDs())) continue;
				}
				observed.add(LogicalPath.normalize(storage.gameDirectory().relativize(normalized).toString()));
			}
		}
		return Collections.unmodifiableSortedSet(observed);
	}

	public void startConfirmedUpdate() {
		if (!decision.compareAndSet(Decision.OPEN, Decision.APPROVED)) {
			LOGGER.info("Ignoring modpack download confirmation while another confirmation run is still active");
			return;
		}
		ModpackUpdater.executor().execute(() -> startUpdate(true));
	}

	public void cancelConfirmation() {
		if (!decision.compareAndSet(Decision.OPEN, Decision.CANCELLED)) return;
		updater.close();
	}

	/**
	 * Stops the in-flight update work after the player backed out of the preparing screen. The review ends cancelled
	 * unless a commit already began, in which case the click is ignored; the draining work closes the engine without
	 * reopening the review.
	 */
	public void cancelFromPlayer() {
		if (decision.get() == Decision.STARTED) {
			LOGGER.info("Ignoring modpack update cancellation because the commit already began");
			return;
		}
		if (!apply.cancelFromPlayer()) return;
		LOGGER.info("Modpack update cancelled by the player");
		Decision current = decision.get();
		if (current == Decision.OPEN) {
			if (decision.compareAndSet(Decision.OPEN, Decision.CANCELLED)) updater.close();
		} else if (current == Decision.APPROVED) {
			decision.compareAndSet(Decision.APPROVED, Decision.CANCELLED);
		}
	}

	public boolean isCancelledByPlayer() {
		return apply.isCancelled();
	}

	boolean abortedByPlayer(Throwable cause) {
		return isCancelledByPlayer() || CertificateTrustCancelledException.is(cause) || Throwables.findCause(cause, InterruptedException.class) != null;
	}

	/** Applies a new group selection and re-enters the preview path from confirm or preview customize. */
	public void reselectAndPreview(SelectionIntent intent) {
		if (!reviewActive()) throw new IllegalStateException("Modpack review is no longer open");
		apply.reselectTarget(intent);
		apply.discardCurrent();
		if (installKind == InstallKind.FIRST_INSTALL) {
			ScreenManager.welcome(reviewPayload());
			return;
		}
		ScreenManager.waiting(this::cancelFromPlayer);
		ModpackUpdater.executor().execute(() -> startUpdate(true));
	}

	/** Returns {@link ModpackUpdater.UpdateOutcome#REVIEW_OPENED} only when the review preview was accepted for display; every other outcome still owns the screen. */
	ModpackUpdater.UpdateOutcome startUpdate(boolean showWaitingScreen) {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		decision.compareAndSet(null, Decision.OPEN);
		Decision current = decision.get();
		if ((current != Decision.OPEN && current != Decision.APPROVED) || isCancelledByPlayer()) {
			updater.close();
			return ModpackUpdater.UpdateOutcome.INCOMPLETE;
		}
		try {
			apply.requireLiveConnection();
			if (showWaitingScreen) ScreenManager.waiting(this::cancelFromPlayer);
			ModpackUpdater.UpdateOutcome outcome = switch (requestUpdatePreview()) {
				case PREVIEW_SHOWN -> ModpackUpdater.UpdateOutcome.REVIEW_OPENED;
				case APPLIED -> {
					LOGGER.info("Applied an already-authorized no-op update without opening a review screen");
					yield ModpackUpdater.UpdateOutcome.APPLIED;
				}
				case DEFERRED -> {
					LOGGER.info("Already-authorized no-op update was deferred to the detached helper");
					yield ModpackUpdater.UpdateOutcome.INCOMPLETE;
				}
				case FAILED -> {
					if (!isCancelledByPlayer()) LOGGER.error("Already-authorized no-op update failed; the installed generation was not advanced");
					yield ModpackUpdater.UpdateOutcome.INCOMPLETE;
				}
				case PREVIEW_NOT_SHOWN -> {
					if (!isCancelledByPlayer()) LOGGER.warn("Update preview could not be shown; leaving the installed generation unchanged");
					yield ModpackUpdater.UpdateOutcome.INCOMPLETE;
				}
			};
			if (outcome == ModpackUpdater.UpdateOutcome.REVIEW_OPENED) return outcome; // the updater stays open; the review flow owns it now
			updater.close();
			return outcome;
		} catch (Exception e) {
			updater.close();
			if (abortedByPlayer(e)) return ModpackUpdater.UpdateOutcome.INCOMPLETE;
			ModpackUpdater.showUpdateFailure(e);
			return ModpackUpdater.UpdateOutcome.INCOMPLETE;
		}
	}

	private PreviewRequestResult requestUpdatePreview() throws Exception {
		apply.target(); // the engine's requireNonNull states the unavailable-target error
		resetLocalModCleanup();
		if (installKind != InstallKind.FIRST_INSTALL) resetLaunchConsent();
		if (isCancelledByPlayer()) return PreviewRequestResult.PREVIEW_NOT_SHOWN;
		apply.startSourceLookup();
		if (isCancelledByPlayer()) return PreviewRequestResult.PREVIEW_NOT_SHOWN;
		apply.requireLiveConnection();
		ModpackApply.Prepared prepared = apply.planUpdate(installKind, installKind == InstallKind.FIRST_INSTALL ? existingMods : ExistingMods.NONE, true, false);
		if (isCancelledByPlayer()) return PreviewRequestResult.PREVIEW_NOT_SHOWN;
		if (installKind == InstallKind.FIRST_INSTALL) {
			if (!decision.compareAndSet(Decision.APPROVED, Decision.STARTED)) return PreviewRequestResult.PREVIEW_NOT_SHOWN;
			ModpackApply.Prepared approved = apply.consent(prepared, new ModpackApply.Consent(false, launchConsent));
			return applyApprovedPlan(approved, System.currentTimeMillis());
		}
		if (apply.decide(prepared) == ModpackApply.Decision.APPLY) {
			if (!decision.compareAndSet(Decision.OPEN, Decision.STARTED)) return PreviewRequestResult.PREVIEW_NOT_SHOWN;
			ModpackApply.Prepared approved = apply.consent(prepared, new ModpackApply.Consent(false, launchConsent));
			return applyApprovedPlan(approved, System.currentTimeMillis());
		}
		Runnable continueAction = () -> {
			if (!apply.isCurrent(prepared)) return;
			if (!decision.compareAndSet(Decision.OPEN, Decision.APPROVED)) return;
			try {
				ModpackApply.Prepared approved = apply.consent(prepared, new ModpackApply.Consent(localModArchive(), launchConsent));
				if (!decision.compareAndSet(Decision.APPROVED, Decision.STARTED)) return;
				applyApprovedPlan(approved, System.currentTimeMillis());
			} catch (Exception e) {
				if (isCancelledByPlayer()) return;
				updater.close();
				ModpackUpdater.showUpdateFailure(e);
			}
		};
		Runnable cancelAction = () -> {
			if (apply.isCurrent(prepared)) apply.discardCurrent();
			detachOnDeclinedUpdate();
			updater.close();
		};
		return requestPreparedPlanPreview(prepared, continueAction, cancelAction) ? PreviewRequestResult.PREVIEW_SHOWN : PreviewRequestResult.PREVIEW_NOT_SHOWN;
	}

	private boolean requestPreparedPlanPreview(ModpackApply.Prepared prepared, Runnable continueAction, Runnable cancelAction) throws IOException {
		return ScreenManager.preview(apply.previewPayload(prepared, prepared.modpackName(), reviewConsent(), (Runnable) () -> ModpackUpdater.executor().execute(continueAction), cancelAction));
	}

	private PreviewRequestResult applyApprovedPlan(ModpackApply.Prepared prepared, long start) {
		if (isCancelledByPlayer()) {
			updater.close();
			return PreviewRequestResult.FAILED;
		}
		try {
			InGameApply.Outcome outcome = InGameApply.run(apply, prepared, ModpackApply.RestartMode.IN_GAME_UPDATE, UpdateType.UPDATE, this::abortedByPlayer);
			return switch (outcome.result()) {
				case NO_RESTART, RESTART_ASKED -> {
					if (outcome.result() == InGameApply.Result.NO_RESTART) InGameApply.completeWithoutRestart(outcome.applied());
					LOGGER.info("Update completed! Took: {}ms", System.currentTimeMillis() - start);
					yield PreviewRequestResult.APPLIED;
				}
				case FORGOTTEN -> PreviewRequestResult.APPLIED;
				case DEFERRED -> PreviewRequestResult.DEFERRED;
				case FAILED -> PreviewRequestResult.FAILED;
			};
		} finally {
			updater.close();
		}
	}

	/**
	 * Declining a reviewed advance of the active generation is local sovereignty: the pack stops syncing until the
	 * player attaches again. Declines without an active generation, or of the already-active generation, change nothing.
	 */
	private void detachOnDeclinedUpdate() {
		try {
			new ClientGenerationStore(storage).detachOnDeclinedAdvance(apply.target().manifest().modpackId(), apply.target().document().contentToken());
		} catch (IOException e) {
			LOGGER.warn("The declined update could not be recorded as detachment", e);
		}
	}

	private boolean reviewActive() {
		return decision.get() == Decision.OPEN;
	}

	private boolean reviewClosed() {
		return decision.get() == Decision.CANCELLED;
	}

	/** The review closes with the updater; a commit that already began is a durable fact and is never cancelled here. */
	void confirmationClosed() {
		decision.compareAndSet(Decision.OPEN, Decision.CANCELLED);
		decision.compareAndSet(Decision.APPROVED, Decision.CANCELLED);
	}
}
