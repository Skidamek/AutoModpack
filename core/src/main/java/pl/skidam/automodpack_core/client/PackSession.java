package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.loader.LiveModService;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.protocol.CertificateTrustCancelledException;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.LiveReloaders;
import pl.skidam.automodpack_core.update.PackVisit;
import pl.skidam.automodpack_core.update.ProjectionOwnership;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * One in-game change of the installed pack over {@link ModpackApply}, from the player's or the join's request to its
 * end: which plan to make, whether to ask about it, and what follows each answer. {@link ReviewScreens} shows the plan,
 * {@link ReviewAnswers} holds what the player ticked, {@link ReviewGate} admits the commit, {@link InGameCommit} brings
 * it into the running game, and {@link HeldJoin} is the login that waits for all of it. The launch has no
 * screens and is {@link LaunchApply}'s.
 */
public final class PackSession implements AutoCloseable, JoinSession.JoinUpdater {
	private static final Logger LOGGER = LogManager.getLogger(PackSession.class);
	private static final ExecutorService APP_EXECUTOR = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "automodpack-update");
		t.setDaemon(true);
		return t;
	});

	public static ExecutorService executor() {
		return APP_EXECUTOR;
	}

	public record Source(
			ConnectionJsons.ConnectionInfo connection,
			PackTransport transport,
			String storedModpackId,
			boolean storedMayAskUser) {
		public static Source live(ConnectionJsons.ConnectionInfo connection, PackTransport transport) {
			return new Source(connection, transport, null, false);
		}

		public static Source offline() {
			return new Source(null, null, null, false);
		}
	}

	public enum UpdateOutcome {
		/** A first-install welcome or a review preview took the screen; completion belongs to that flow now. */
		REVIEW_OPENED,
		/** The update applied inline; nothing is pending and the pack is current. */
		APPLIED,
		/** Cancelled by the player, deferred to a restart, or failed; the wait episode is settled. */
		INCOMPLETE
	}

	private interface Body {
		void run() throws Exception;
	}

	final ModpackApply apply;
	private final ClientStorage storage;
	final ReviewGate gate;
	final ReviewAnswers answers = new ReviewAnswers();
	private final HeldJoin join = new HeldJoin();
	final InGameCommit commits;
	private final ReviewScreens reviews;

	public PackSession(ClientStorage storage, ModpackLoaderService modpackLoader, SelectedModpackTarget target,
			Source source) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.apply = new ModpackApply(target, storage, source, modpackLoader);
		this.gate = new ReviewGate(apply);
		this.commits = new InGameCommit(storage, apply, join, LoaderServices::liveModsOrNull);
		this.reviews = new ReviewScreens(storage, apply, answers, reviewConsent());
	}

	/** The actions and live polls a review-backed screen may drive; the seam type, backed by this session. */
	ReviewConsent reviewConsent() {
		return new ReviewConsent(
				this::setFirstInstallLocalModCleanup, answers::archiveLocalMods, answers::archiveLocalMods,
				this::startConfirmedUpdate, this::reselectAndPreview, answers::launchWritesUnverified,
				this::cancelConfirmation, this::cancelFromPlayer, gate::isActive, gate::isClosed,
				apply.sources::availability);
	}

	/** The game's screens for a run this session's player waits for. */
	AcquisitionView screens() {
		return new GameAcquisitionView(storage, apply.connection, apply.target());
	}

	public void cancelFromPlayer() {
		ReviewGate.CancelOutcome outcome = gate.cancel();
		if (outcome == ReviewGate.CancelOutcome.IGNORED) return;
		LOGGER.info("Modpack update cancelled by the player");
		join.finish(JoinOutcome.JOIN_CANCELLED, true);
		if (outcome == ReviewGate.CancelOutcome.CANCELLED_REVIEW) close();
	}

	@Override
	public CompletableFuture<JoinOutcome> processJoinUpdate(Runnable disconnectForRestart) {
		CompletableFuture<JoinOutcome> future = join.hold(disconnectForRestart);
		processModpackUpdate(true);
		return future;
	}

	/** What a play-state update did: whether it applied in place, whether a restart still owes part of it, and its changes. */
	public record InPlay(boolean applied, boolean restartNeeded, ChangeSet changes) {}

	/**
	 * Applies a play-state update in place when the player cannot notice it: an installed pack, the launch's trust
	 * gates, and every changed path either a pack mod the live mod service loads or a pack the game does not show. Any
	 * other update is left for the update stage; the returned changes describe it either way.
	 */
	public InPlay applyInPlay() {
		ChangeSet changes = ChangeSet.empty();
		try {
			apply.connection.requireLive();
			if (!new ClientGenerationStore(storage).hasLocalState(apply.target().manifest().modpackId())
					|| storage.activePointer() == null
					|| !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)) {
				return new InPlay(false, false, changes);
			}
			apply.lookUpSources();
			// Trust and noticeability are decided before any byte is fetched.
			ModpackApply.Update preview = apply.previewUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			changes = preview.plan().consequences();
			if (!preview.plan().conflicts().isEmpty() || preview.leavesNewLocalMods()
					|| ApplyPolicy.hasFatalVersionSwitch(preview.plan().restartReasons())
					|| !gate.allowsWithoutAsking(preview)) {
				return new InPlay(false, false, changes);
			}
			Set<String> liveClaimed = LiveReloaders
					.claim(storage.gameDirectory(), LiveReloaders.plannedGameDirChanges(preview.plan()));
			LiveModService service = LoaderServices.liveModsOrNull();
			boolean modsLive = LiveLoad.mayLoad(preview.plan(), service) && service.refusal().isEmpty()
					&& service.openingPrompt() == null;
			if (!modsLive && liveClaimed.size() < preview.plan().changedPaths().size()) {
				return new InPlay(false, false, changes);
			}
			ModpackApply.Update prepared = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			LiveLoad live = modsLive ? LiveLoad.plan(storage, prepared.plan(), service) : LiveLoad.NONE;
			Set<String> preparedClaimed = LiveReloaders
					.claim(storage.gameDirectory(), LiveReloaders.plannedGameDirChanges(prepared.plan()));
			Set<String> remaining = new LinkedHashSet<>(prepared.plan().changedPaths());
			remaining.removeAll(preparedClaimed);
			remaining.removeAll(live.handledPaths());
			if (live.isRefused()
					|| ApplyPolicy.inGameRestartPlan(InstallKind.INSTALLED, prepared.plan().restartReasons(), remaining)
							.demand() != RestartDemand.NONE) {
				return new InPlay(false, false, changes);
			}
			InGameCommit.Outcome outcome = commits.inPlay(apply.consent(prepared, ModpackApply.Consent.APPROVE), live);
			if (outcome.applied() != null) announceNewGroups(outcome.applied());
			boolean applied = outcome.result() == InGameCommit.Result.NO_RESTART
					|| outcome.result() == InGameCommit.Result.RESTART_ASKED
					|| outcome.result() == InGameCommit.Result.DEFERRED;
			return new InPlay(applied, applied && outcome.result() != InGameCommit.Result.NO_RESTART, changes);
		} catch (Exception e) {
			LOGGER.warn("The update could not apply in play; the player is told it is ready", e);
			return new InPlay(false, false, changes);
		} finally {
			// Play state owns the screen: only the apply session closes, never ScreenManager.restore().
			apply.close();
		}
	}

	public void attachAndSync() {
		requestAttach();
		processModpackUpdate(true);
	}

	public void requestAttach() {
		apply.requestAttach();
	}

	public UpdateOutcome processModpackUpdate(boolean showWaitingScreen) {
		try {
			apply.connection.requireLive();
			if (showWaitingScreen) ScreenManager.waiting(this::cancelFromPlayer);

			if (!new ClientGenerationStore(storage).hasLocalState(apply.target().manifest().modpackId())) {
				beginFirstInstallReview();
				return UpdateOutcome.REVIEW_OPENED;
			}
			if (storage.activePointer() == null
					|| !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)) {
				return reactivate();
			}
			return startUpdate();
		} catch (Exception e) {
			return failed(e);
		}
	}

	private UpdateOutcome failed(Exception e) {
		close();
		if (e instanceof UpdateDeferredException deferred) {
			if (!gate.isCancelled()) commits.handOff(deferred, UpdateType.UPDATE);
		} else if (!abortedByPlayer(e)) {
			showUpdateFailure(e);
		}
		return UpdateOutcome.INCOMPLETE;
	}

	/** The player pressed continue on a first-install welcome; the plan is built and committed under the same review. */
	void startConfirmedUpdate() {
		ReviewGate.Review review = gate.current();
		if (review == null) return;
		ScreenManager.waiting(this::cancelFromPlayer);
		executor().execute(
				() -> commitReviewed(review, this::prepareUpdatePlan, ReviewGate.Confirmation.ACCEPT_UNVERIFIED));
	}

	private void commitReviewed(
			ReviewGate.Review review,
			Callable<ModpackApply.Update> preparation,
			ReviewGate.Confirmation confirmation) {
		try {
			gate.commit(review, preparation, answers.consent(), confirmation, this::applyApproved);
		} catch (Exception e) {
			if (gate.isCancelled()) close();
			else failed(e);
		}
	}

	void reselectAndPreview(SelectionIntent intent) {
		if (!gate.isActive()) throw new IllegalStateException("Modpack review is no longer open");
		apply.stopFetchingAhead();
		apply.reselectTarget(intent);
		if (answers.firstInstall()) {
			gate.open();
			ScreenManager.welcome(reviews.welcome());
			return;
		}
		ScreenManager.waiting(this::cancelFromPlayer);
		executor().execute(this::startUpdate);
	}

	private ModpackApply.Update prepareUpdatePlan() throws Exception {
		apply.connection.requireLive();
		answers.beginPreview();
		if (gate.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		apply.lookUpSources();
		if (gate.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		return answers.firstInstall() ? apply.planUpdate(answers.existingMods(), screens())
				: apply.previewUpdate(ExistingMods.NONE, screens());
	}

	private UpdateOutcome startUpdate() {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		try {
			ReviewGate.Review review = gate.open();
			ModpackApply.Update preview = prepareUpdatePlan();
			boolean nothingToReview = !ApplyPolicy.needsReview(preview);
			// Reading the pack's jars can add changes the preview could not see, so the completed plan decides again.
			ModpackApply.Update prepared = nothingToReview || returnsUnchanged(preview) ? apply.complete(preview)
					: preview;
			if (gate.isCancelled()) {
				close();
				return UpdateOutcome.INCOMPLETE;
			}
			boolean unasked = nothingToReview
					? prepared.plan().conflicts().isEmpty() && gate.allowsWithoutAsking(prepared)
					: returnsUnchanged(prepared);
			if (!unasked) return openReview(prepared);
			UpdateOutcome outcome = gate.commit(
					review, () -> prepared, answers.consent(), ReviewGate.Confirmation.ACCEPT, this::applyApproved);
			return outcome == null ? UpdateOutcome.INCOMPLETE : outcome;
		} catch (Exception e) {
			return failed(e);
		}
	}

	private UpdateOutcome openReview(ModpackApply.Update shown) throws IOException {
		ReviewGate.Review review = gate.open(shown);
		// The player accepts unlisted jars only on a screen that names them.
		ReviewGate.Confirmation confirmation = gate.allowsWithoutAsking(shown) ? ReviewGate.Confirmation.ACCEPT
				: ReviewGate.Confirmation.ACCEPT_UNVERIFIED;
		apply.fetchAhead(shown);
		Runnable continueAction = () -> {
			WorkStatus.phase(WorkStatus.Phase.APPLYING);
			commitReviewed(review, () -> {
				ModpackApply.Update completed = apply.complete(shown);
				// The new review replaces this one, so nothing is committed until the player answers it.
				if (!gate.isCancelled() && (!gate.allowsUnverified(completed, answers.consent(), confirmation)
						|| removesUnshownMods(shown, completed))) {
					openReview(completed);
				}
				return completed;
			}, confirmation);
		};
		Runnable cancelAction = () -> {
			apply.stopFetchingAhead();
			gate.drop();
			detachOnDeclinedUpdate();
			join.finish(JoinOutcome.JOIN_CANCELLED, true);
			close();
		};
		if (reviews.confirm(shown, apply.modpackName(), continueAction, cancelAction)) {
			return UpdateOutcome.REVIEW_OPENED;
		}
		apply.stopFetchingAhead();
		close();
		return UpdateOutcome.INCOMPLETE;
	}

	/** Whether the pack's jars, read only after the review opened, replace a mod of the player's that the review did not name. */
	private boolean removesUnshownMods(ModpackApply.Update shown, ModpackApply.Update completed) {
		Set<String> named = new HashSet<>();
		for (UpdatePlan.Conflict conflict : shown.plan().conflicts()) named.add(conflict.sourcePath());
		if (answers.consent().archiveLocalMods()) named.addAll(shown.unownedLocalMods().keySet());
		return completed.plan().conflicts().stream().anyMatch(conflict -> !named.contains(conflict.sourcePath()));
	}

	private UpdateOutcome applyApproved(ModpackApply.Prepared prepared) throws IOException {
		if (gate.isCancelled()) {
			join.finish(JoinOutcome.JOIN_CANCELLED, true);
			close();
			return UpdateOutcome.INCOMPLETE;
		}
		try {
			if (!LiveLoad.mayLoad(prepared.plan(), LoaderServices.liveModsOrNull()) && ApplyPolicy
					.inGameRestartPlan(
							prepared.installKind(), prepared.plan().restartReasons(), prepared.plan().changedPaths())
					.demand() == RestartDemand.REQUIRED) {
				// A restart is owed whatever happens, so the server slot is not held through the download.
				join.finish(JoinOutcome.UPDATE_REQUIRED, true);
			}
			long start = System.currentTimeMillis();
			InGameCommit.Outcome outcome = commits.reviewed(prepared, UpdateType.UPDATE, this::abortedByPlayer);
			if (outcome.result() == InGameCommit.Result.NO_RESTART) {
				goOn();
			} else {
				join.finish(JoinOutcome.UPDATE_REQUIRED, true);
			}
			if (outcome.result() == InGameCommit.Result.DEFERRED || outcome.result() == InGameCommit.Result.FAILED) {
				return UpdateOutcome.INCOMPLETE;
			}
			LOGGER.info("Update completed! Took: {}ms", System.currentTimeMillis() - start);
			return UpdateOutcome.APPLIED;
		} finally {
			close();
		}
	}

	/** Nothing waits for a restart: a held join goes on into the world, any other flow returns to its screen. */
	private void goOn() {
		if (!join.isHeld()) {
			ScreenManager.completeWithoutRestart();
			return;
		}
		ScreenManager.restore();
		join.finish(JoinOutcome.CONTINUE, false);
	}

	/** Declining a reviewed advance of the active generation is local sovereignty: the pack stops syncing until the player attaches again. */
	private void detachOnDeclinedUpdate() {
		try {
			SelectedModpackTarget target = apply.target();
			new ProjectionOwnership(storage)
					.detachOnDeclinedAdvance(target.manifest().modpackId(), target.document().contentToken());
		} catch (IOException e) {
			LOGGER.warn("The declined update could not be recorded as detachment", e);
		}
	}

	/** What a commit inside the login did. */
	public enum SilentOutcome {
		/** Committed; the login continues. */
		CONTINUE,
		/** A demanded restart or a failure owns the screen; the connection is updating. */
		UPDATING,
		/** Nothing was committed and the session stays open: the plan needs the reviewed update. */
		NEEDS_REVIEW
	}

	/**
	 * Commits with no update screen: a write-back of a drifted projection, or a new generation that changes nothing the
	 * player would review. A plan that does need review, or writes a jar the pack's stored launch consent has not
	 * trusted, is handed back uncommitted.
	 */
	public SilentOutcome processSilentUpdate() {
		boolean handedBack = false;
		try {
			ModpackApply.Update prepared = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			if (ApplyPolicy.reviewsNewGeneration(prepared)) {
				handedBack = true;
				return SilentOutcome.NEEDS_REVIEW;
			}
			if (!gate.allowsWithoutAsking(prepared)) {
				// A platform hit missing from the local cache is not unverified: ask the lookup before blocking an untrusted write.
				apply.lookUpSources();
				if (!gate.allowsWithoutAsking(prepared)) {
					handedBack = true;
					return SilentOutcome.NEEDS_REVIEW;
				}
			}
			InGameCommit.Outcome outcome = commits.silent(apply.consent(prepared, ModpackApply.Consent.APPROVE));
			if (outcome.result() != InGameCommit.Result.NO_RESTART) return SilentOutcome.UPDATING;
			announceNewGroups(outcome.applied());
			LOGGER.info("Committed the modpack without an update screen");
			return SilentOutcome.CONTINUE;
		} catch (ManualDownloadRequiredException e) {
			LOGGER.info("The silent update needs the player: {}", e.getMessage());
			handedBack = true;
			return SilentOutcome.NEEDS_REVIEW;
		} catch (Exception e) {
			showUpdateFailure(e);
			return SilentOutcome.UPDATING;
		} finally {
			if (!handedBack) close();
		}
	}

	/** No screen showed this update, so a notice names the optional groups it brought. */
	private void announceNewGroups(ModpackApply.Applied applied) {
		if (!applied.newGroups().isEmpty()) {
			ProjectionLoader.postUpdatedNotice(storage, apply.target().manifest(), applied.newGroups());
		}
	}

	// --- the in-game flows ---

	public void removeOrDeactivate(boolean deactivation, String modpackName, Runnable released, Runnable removed) {
		inGame(
				released,
				() -> remove(
						deactivation ? ModpackApply.RemovalKind.DEACTIVATION : ModpackApply.RemovalKind.REMOVAL,
						modpackName, released, removed));
	}

	/** Goes back to one timeline snapshot; the timeline screen already showed what changes and asked the player. */
	public void restoreState(long seq, Runnable restoredLive) {
		inGame(null, () -> {
			ReviewGate.Review review = gate.open(apply.planRestore(seq));
			// The snapshot's files were all in this instance before, so no jar needs a new acknowledgement.
			InGameCommit.Outcome outcome = gate.commit(
					review, null, ModpackApply.Consent.APPROVE, ReviewGate.Confirmation.ACCEPT_UNVERIFIED,
					approved -> commits.reviewed(approved, UpdateType.UPDATE, e -> false));
			close();
			if (outcome != null && outcome.result() == InGameCommit.Result.NO_RESTART) {
				ScreenManager.clientThread(restoredLive);
			}
		});
	}

	@Override
	public void close() {
		gate.close();
		join.finish(gate.isCancelled() ? JoinOutcome.JOIN_CANCELLED : JoinOutcome.UPDATE_REQUIRED, true);
		apply.close();
		ScreenManager.restore();
	}

	/** Goes to another selection or version of an installed pack; whether a review preview took the screen. */
	boolean switchPack(String modpackName, Runnable released) throws Exception {
		return select(() -> apply.planSwitch(screens()), modpackName, released, this::switchNeedsPreview);
	}

	/** Goes to a version kept on this computer, always behind a preview, and leaves the pack detached. */
	boolean rollBack(String modpackName, Runnable released) throws Exception {
		return select(() -> apply.planRollback(screens()), modpackName, released, prepared -> true);
	}

	/** Plans and presents one switch or rollback; returns whether a review preview took the screen. */
	private boolean select(
			Callable<Optional<ModpackApply.Update>> plan,
			String modpackName,
			Runnable released,
			Predicate<ModpackApply.Update> needsPreview) throws Exception {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		answers.beginPreview();
		Optional<ModpackApply.Update> planned = plan.call();
		if (planned.isEmpty() || gate.isCancelled()) {
			closeAndRelease(released);
			return false;
		}
		ModpackApply.Update prepared = planned.get();
		ReviewGate.Review review = gate.open(prepared);
		if (!needsPreview.test(prepared)) {
			applySwitch(review, false, released);
			return false;
		}
		if (reviews.confirm(
				prepared, modpackName, () -> inGame(released, () -> applySwitch(review, true, released)),
				() -> closeAndRelease(released))) {
			return true;
		}
		closeAndRelease(released);
		return false;
	}

	/** A switch previews for a fatal version switch, a jar it would write without stored launch consent, or a local mod it would leave behind. */
	boolean switchNeedsPreview(ModpackApply.Update plan) {
		return ApplyPolicy.switchNeedsPreview(
				ApplyPolicy.hasFatalVersionSwitch(plan.plan().restartReasons()),
				apply.sources.unlistedJars(plan.plan()) > 0, apply.launchWritesUnverified(),
				!plan.unownedLocalMods().isEmpty());
	}

	void applySwitch(ReviewGate.Review review, boolean reviewed, Runnable released) throws Exception {
		InGameCommit.Outcome outcome = gate.commit(
				review, null, reviewed ? answers.consent() : ModpackApply.Consent.APPROVE,
				reviewed ? ReviewGate.Confirmation.ACCEPT_UNVERIFIED : ReviewGate.Confirmation.ACCEPT,
				approved -> commits.reviewed(approved, UpdateType.SELECT, this::abortedByPlayer));
		if (outcome == null) {
			closeAndRelease(released);
			return;
		}
		boolean committed = outcome.result() == InGameCommit.Result.NO_RESTART
				|| outcome.result() == InGameCommit.Result.RESTART_ASKED;
		if (!committed) {
			closeAndRelease(released);
			return;
		}
		if (outcome.result() == InGameCommit.Result.NO_RESTART) goOn();
		close();
	}

	private void remove(ModpackApply.RemovalKind kind, String modpackName, Runnable released, Runnable removed)
			throws Exception {
		ModpackApply.Leaving prepared = apply.planRemoval(kind);
		ReviewGate.Review review = gate.open(prepared);
		boolean shown = reviews.confirm(prepared, modpackName, () -> inGame(released, () -> {
			// Removal only restores files this instance already held before the pack, never pack jars.
			InGameCommit.Outcome outcome = gate.commit(
					review, null, ModpackApply.Consent.APPROVE, ReviewGate.Confirmation.ACCEPT_UNVERIFIED,
					approved -> commits.reviewed(approved, UpdateType.UPDATE, e -> false));
			if (outcome == null) {
				closeAndRelease(released);
				return;
			}
			if (kind == ModpackApply.RemovalKind.REMOVAL && prepared.modpackId() != null) {
				AcceptedHeadStore.clearForModpack(storage, prepared.modpackId());
			}
			close();
			boolean navigate = removed != null && outcome.result() == InGameCommit.Result.NO_RESTART;
			ScreenManager.clientThread(() -> {
				if (released != null) released.run();
				if (navigate) removed.run();
			});
		}), () -> closeAndRelease(released));
		if (!shown) closeAndRelease(released);
	}

	private UpdateOutcome reactivate() throws Exception {
		return select(
				() -> apply.planSwitch(screens()), apply.modpackName(), null, prepared -> !returnsUnchanged(prepared))
						? UpdateOutcome.REVIEW_OPENED
						: UpdateOutcome.INCOMPLETE;
	}

	// --- visits: a pack loaded only while the player is on its server ---

	/**
	 * Whether this join only brings back the exact pack version the player last had here, beside the same local mods, so
	 * there is nothing to review: packs load only on their server, the plan can go into the running game, and every jar it
	 * writes is trusted.
	 */
	private boolean returnsUnchanged(ModpackApply.Update prepared) {
		try {
			SelectedModpackTarget target = prepared.target();
			if (!commits.joinsOtherPack(prepared)) return false;
			String lastApplied = StateHistory.lastContentToken(storage, prepared.modpackId()).orElse("");
			return target.document().contentToken().equals(lastApplied) && prepared.plan().conflicts().isEmpty()
					&& !prepared.leavesNewLocalMods()
					&& RestartDemand.atPreload(prepared.plan().restartReasons(), false) == RestartDemand.NONE
					&& gate.allowsWithoutAsking(prepared);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Goes back to what was active before the visit; false, with nothing changed, when the running game cannot. */
	boolean leaveVisit(PackVisit visit) throws Exception {
		try {
			return commits.leaveVisit(apply.planVisitEnd(visit));
		} finally {
			// The player is elsewhere by now: only the apply session closes, never ScreenManager.restore().
			apply.close();
		}
	}

	private void inGame(Runnable released, Body body) {
		executor().execute(() -> {
			try {
				PackVisits.awaitLeave();
				body.run();
			} catch (Exception e) {
				close();
				if (released != null) ScreenManager.clientThread(released);
				if (!abortedByPlayer(e)) showUpdateFailure(e);
			}
		});
	}

	private void closeAndRelease(Runnable released) {
		close();
		if (released != null) ScreenManager.clientThread(released);
	}

	private void setFirstInstallLocalModCleanup(boolean archive) {
		if (answers.firstInstall() && gate.isActive()) answers.archiveExistingMods(archive);
	}

	boolean abortedByPlayer(Throwable cause) {
		return gate.isCancelled() || CertificateTrustCancelledException.is(cause)
				|| Throwables.findCause(cause, InterruptedException.class) != null;
	}

	private void cancelConfirmation() {
		if (gate.drop()) close();
	}

	/**
	 * Opens the first-install review: scans the loader-visible mods for the cleanup consent, installs the review, and
	 * shows the welcome screen. The caller has already established that the pack has no local state.
	 */
	void beginFirstInstallReview() throws IOException, InterruptedException {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
		LOGGER.info("First-time install; scanning existing mods before the review screen");
		apply.lookUpSources();
		if (gate.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		answers.beginFirstInstall(ExistingMods.scan(storage));
		if (gate.isCancelled()) throw new InterruptedException("Modpack update cancelled by the player");
		gate.open();
		ScreenManager.welcome(reviews.welcome());
	}

	static void showUpdateFailure(Exception e) {
		ScreenManager.failure(
				FailureRequest.of(
						e, "automodpack.error.update", FailureCategory.UPDATE, FailureDestination.CURRENT_SCREEN,
						null));
	}
}
