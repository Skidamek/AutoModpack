package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.protocol.CertificateTrustCancelledException;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ReviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.automodpack_core.utils.WorkStatus;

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
				this::cancelConfirmation, this::cancelFromPlayer, this::reviewActive, this::reviewClosed, apply.sources()::sourceAvailability);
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
		return new ReviewPayload(apply.target(), apply.catalogue(), apply.firstInstallPatchNotes(), apply.joinOrigin(), apply.sources().unverifiedSelectedJarPaths(),
				firstInstallLocalModPaths(), uncached < 0 ? OptionalLong.empty() : OptionalLong.of(uncached), existingMods.keepExisting(), effectiveLaunchWritesUnverified(),
				apply.sources().unreachableProviders(), reviewConsent());
	}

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
		apply.sources().startSourceFetch();
		if (apply.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		refreshFirstInstallLocalMods();
		resetLaunchConsent();
		if (apply.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		if (!decision.compareAndSet(null, Decision.OPEN)) throw new IllegalStateException("Modpack confirmation is already active");
		ScreenManager.welcome(reviewPayload());
	}

	/** The mods the cleanup answer applies to, and the default answer the confirm screen shows: archive them all. */
	private void refreshFirstInstallLocalMods() throws IOException {
		firstInstallLocalModPaths = ExistingMods.scan(storage);
		existingMods = ExistingMods.archive(firstInstallLocalModPaths);
	}

	public void startConfirmedUpdate() {
		if (!decision.compareAndSet(Decision.OPEN, Decision.APPROVED)) {
			LOGGER.info("Ignoring modpack download confirmation while another confirmation run is still active");
			return;
		}
		ScreenManager.waiting(this::cancelFromPlayer);
		ModpackUpdater.executor().execute(() -> startUpdate());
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
		ModpackUpdater.executor().execute(() -> startUpdate());
	}

	/** Returns {@link ModpackUpdater.UpdateOutcome#REVIEW_OPENED} only when the review preview was accepted for display; every other outcome still owns the screen. */
	ModpackUpdater.UpdateOutcome startUpdate() {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		decision.compareAndSet(null, Decision.OPEN);
		Decision current = decision.get();
		if ((current != Decision.OPEN && current != Decision.APPROVED) || isCancelledByPlayer()) {
			updater.close();
			return ModpackUpdater.UpdateOutcome.INCOMPLETE;
		}
		try {
			apply.requireLiveConnection();
			ModpackUpdater.UpdateOutcome outcome = requestUpdatePreview();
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

	private ModpackUpdater.UpdateOutcome requestUpdatePreview() throws Exception {
		apply.target(); // the engine's requireNonNull states the unavailable-target error
		resetLocalModCleanup();
		if (installKind != InstallKind.FIRST_INSTALL) resetLaunchConsent();
		if (isCancelledByPlayer()) return ModpackUpdater.UpdateOutcome.INCOMPLETE;
		apply.sources().startSourceFetch();
		if (isCancelledByPlayer()) return ModpackUpdater.UpdateOutcome.INCOMPLETE;
		apply.requireLiveConnection();
		ModpackApply.Prepared prepared = apply.planUpdate(installKind, installKind == InstallKind.FIRST_INSTALL ? existingMods : ExistingMods.NONE, true, false);
		if (isCancelledByPlayer()) return ModpackUpdater.UpdateOutcome.INCOMPLETE;
		if (installKind == InstallKind.FIRST_INSTALL) {
			if (!decision.compareAndSet(Decision.APPROVED, Decision.STARTED)) return ModpackUpdater.UpdateOutcome.INCOMPLETE;
			ModpackApply.Prepared approved = apply.consent(prepared, new ModpackApply.Consent(false, launchConsent));
			return applyApprovedPlan(approved, System.currentTimeMillis());
		}
		if (apply.decide(prepared) == ModpackApply.Decision.APPLY) {
			if (!decision.compareAndSet(Decision.OPEN, Decision.STARTED)) return ModpackUpdater.UpdateOutcome.INCOMPLETE;
			ModpackApply.Prepared approved = apply.consent(prepared, new ModpackApply.Consent(false, launchConsent));
			return applyApprovedPlan(approved, System.currentTimeMillis());
		}
		Runnable continueAction = () -> {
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
		return updater.confirm(prepared, prepared.modpackName(), continueAction, cancelAction) ? ModpackUpdater.UpdateOutcome.REVIEW_OPENED : ModpackUpdater.UpdateOutcome.INCOMPLETE;
	}

	private ModpackUpdater.UpdateOutcome applyApprovedPlan(ModpackApply.Prepared prepared, long start) {
		if (isCancelledByPlayer()) {
			updater.close();
			return ModpackUpdater.UpdateOutcome.INCOMPLETE;
		}
		try {
			ModpackUpdater.Outcome outcome = updater.commit(prepared, ModpackApply.RestartMode.IN_GAME, UpdateType.UPDATE, this::abortedByPlayer);
			return switch (outcome.result()) {
				case NO_RESTART, RESTART_ASKED -> {
					if (outcome.result() == ModpackUpdater.Result.NO_RESTART) ModpackUpdater.completeWithoutRestart(outcome.applied());
					LOGGER.info("Update completed! Took: {}ms", System.currentTimeMillis() - start);
					yield ModpackUpdater.UpdateOutcome.APPLIED;
				}
				case FORGOTTEN -> ModpackUpdater.UpdateOutcome.APPLIED;
				case DEFERRED, FAILED -> ModpackUpdater.UpdateOutcome.INCOMPLETE;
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
