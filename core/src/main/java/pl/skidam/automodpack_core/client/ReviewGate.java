package pl.skidam.automodpack_core.client;

import java.util.concurrent.Callable;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Admits one commit per review. A review waits for the player; a newer one replaces it, a second confirm click is
 * refused, and a cancel wins until the commit starts and loses from then on.
 */
final class ReviewGate {
	private static final Logger LOGGER = LogManager.getLogger(ReviewGate.class);

	/** The player's explicit answer to the unverified jar gate. */
	enum Confirmation {
		ACCEPT, ACCEPT_UNVERIFIED
	}

	enum CancelOutcome {
		CANCELLED_REVIEW, CANCELLED_IDLE, IGNORED
	}

	/** One review the player may confirm; its plan is absent until a confirmed first install plans it. */
	static final class Review {
		private volatile ModpackApply.Prepared plan;
		private boolean confirmed;
		private boolean started;

		private Review(ModpackApply.Prepared plan) {
			this.plan = plan;
		}
	}

	@FunctionalInterface
	interface CommitAction<T> {
		T run(ModpackApply.Prepared approved) throws Exception;
	}

	private final ModpackApply apply;
	private Review current;

	ReviewGate(ModpackApply apply) {
		this.apply = apply;
	}

	/** Opens a review whose plan is built once the player confirmed it. */
	Review open() {
		return open(null);
	}

	synchronized Review open(ModpackApply.Prepared plan) {
		if (current != null && current.started) throw new IllegalStateException("The modpack commit already began");
		return current = new Review(plan);
	}

	synchronized Review current() {
		return current;
	}

	/** Whether the player can still answer: nothing is confirmed yet. */
	synchronized boolean isActive() {
		return current != null && !current.confirmed;
	}

	synchronized boolean isClosed() {
		return current == null;
	}

	synchronized boolean isStarted() {
		return current != null && current.started;
	}

	/**
	 * Claims the review, builds its plan with {@code preparation} unless it already has one, records the consent, and runs
	 * the action. Null, without running it, when the review was already confirmed, replaced or cancelled.
	 */
	<T> T commit(
			Review review,
			Callable<? extends ModpackApply.Prepared> preparation,
			ModpackApply.Consent consent,
			Confirmation confirmation,
			CommitAction<T> action) throws Exception {
		if (!isWaiting(review)) return null;
		if (preparation == null) requireAcknowledged(review.plan, consent, confirmation);
		synchronized (this) {
			if (!isWaiting(review) || review.confirmed) return null;
			review.confirmed = true;
		}
		if (preparation != null) {
			review.plan = preparation.call();
			if (!isWaiting(review)) return null;
			requireAcknowledged(review.plan, consent, confirmation);
		}
		// Moving local mods aside plans again, so a cancel can still land before the start.
		ModpackApply.Prepared approved = apply.consent(review.plan, consent);
		review.plan = approved;
		synchronized (this) {
			if (!isWaiting(review) || review.started) return null;
			review.started = true;
		}
		return action.run(approved);
	}

	private synchronized boolean isWaiting(Review review) {
		return current == review && !isCancelled();
	}

	/** The previews ask {@link #allowsUnverified} first, so a refusal here is a bug that must surface, not a quiet no-op. */
	private void requireAcknowledged(
			ModpackApply.Prepared plan,
			ModpackApply.Consent consent,
			Confirmation confirmation) {
		if (plan == null) throw new IllegalStateException("The modpack review has no plan to commit");
		if (allowsUnverified(plan, consent, confirmation)) return;
		throw new IllegalStateException(
				"Refusing to commit an unverified jar without an explicit acknowledgement or stored launch consent");
	}

	/** Whether the plan writes no jar the platforms do not list, or the player accepted those, now or for this pack before. */
	boolean allowsUnverified(ModpackApply.Prepared plan, ModpackApply.Consent consent, Confirmation confirmation) {
		boolean acknowledged = confirmation == Confirmation.ACCEPT_UNVERIFIED
				|| Boolean.TRUE.equals(consent.launchWritesUnverified());
		return ApplyPolicy.allowsUnverifiedJarWrite(
				apply.sources.unlistedJars(plan.plan()) > 0, acknowledged, apply.launchWritesUnverified());
	}

	/** Whether the plan may be committed though nobody was asked about it. */
	boolean allowsWithoutAsking(ModpackApply.Prepared plan) {
		return allowsUnverified(plan, ModpackApply.Consent.APPROVE, Confirmation.ACCEPT);
	}

	/** The player's cancel of the open review or of a session without one; a started commit is a durable fact and refuses it. */
	synchronized CancelOutcome cancel() {
		Review review = current;
		if (review != null && review.started) {
			LOGGER.info("Ignoring modpack update cancellation because the commit already began");
			return CancelOutcome.IGNORED;
		}
		current = null;
		if (!apply.acquisition.cancel()) return CancelOutcome.IGNORED;
		return review != null ? CancelOutcome.CANCELLED_REVIEW : CancelOutcome.CANCELLED_IDLE;
	}

	/** Whether the player cancelled this session; that is for good. */
	boolean isCancelled() {
		return apply.acquisition.isCancelled();
	}

	/** Drops an open review without cancelling the session; one that is committing refuses. */
	synchronized boolean drop() {
		if (current == null || current.started) return false;
		current = null;
		return true;
	}

	/** Ends whatever review is left when the session closes. */
	synchronized void close() {
		current = null;
	}
}
