package pl.skidam.automodpack_core.client;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import pl.skidam.automodpack_core.screen.ScreenManager;

/** The login that waits for one session, when there is one. It ends once: into the world, or by leaving the server. */
final class HeldJoin {
	private record Login(CompletableFuture<JoinOutcome> future, Runnable disconnect, AtomicBoolean ended) {
		void end(JoinOutcome outcome, boolean leaveServer) {
			if (!ended.compareAndSet(false, true)) return;
			if (leaveServer && disconnect != null) disconnect.run();
			future.complete(outcome);
		}
	}

	private volatile Login login;

	CompletableFuture<JoinOutcome> hold(Runnable disconnect) {
		CompletableFuture<JoinOutcome> future = new CompletableFuture<>();
		login = new Login(future, disconnect, new AtomicBoolean());
		return future;
	}

	/** Whether this session runs for a login, also one that already ended. */
	boolean isHeld() {
		return login != null;
	}

	void finish(JoinOutcome outcome, boolean disconnect) {
		Login held = login;
		if (held != null) held.end(outcome, disconnect);
	}

	/** Gives the login to a screen whose Continue enters the world without a reconnect; null when there is none. */
	Runnable takeOver() {
		Login held = login;
		login = null;
		if (held == null) return null;
		return () -> {
			ScreenManager.restore();
			held.end(JoinOutcome.CONTINUE, false);
		};
	}
}
