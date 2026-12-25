package pl.skidam.automodpack_core.loader.hotwire;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import dev.moon.hotwire.api.ApiStatus;
import dev.moon.hotwire.api.ChangePlan;
import dev.moon.hotwire.api.ChangeRequest;
import dev.moon.hotwire.api.HotwireApi;
import dev.moon.hotwire.api.Reason;
import dev.moon.hotwire.api.SwitchProgress;
import dev.moon.hotwire.api.SwitchResult;

import pl.skidam.automodpack_core.loader.LiveModService;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * {@link LiveModService} over Hotwire's public API. Only {@link HotwireLookup} loads this class, after it found the API,
 * so a game without Hotwire never resolves a Hotwire type. Every change asks Hotwire to own no file, so AutoModpack's
 * commit stays the only writer.
 */
public final class HotwireApiService implements LiveModService {
	/** The first revision with {@code ChangeRequest.ownFiles()} and {@code ChangePlan.getBlockers()}. */
	static final int OWN_FILES_REVISION = 6;
	// Tripwire, not a measurement: Hotwire's futures always complete, so only a stuck Hotwire reaches this; a plan reads
	// and copies every jar it is given, and a switch waits on the game thread between frames.
	private static final long ANSWER_MINUTES = 10;
	private static final long PROGRESS_MILLIS = 50;

	private final HotwireApi api;
	private final BooleanSupplier onGameThread;

	HotwireApiService(HotwireApi api, BooleanSupplier onGameThread) {
		this.api = api;
		this.onGameThread = onGameThread;
	}

	public static LiveModService connect(BooleanSupplier onGameThread) {
		return new HotwireApiService(HotwireApi.getInstance(), onGameThread);
	}

	// Methods newer than revision 4 run only after this check: the JVM links a call when it first runs, so an older
	// Hotwire never meets one it lacks.
	private boolean supported() {
		return api.hasRevision(OWN_FILES_REVISION);
	}

	@Override
	public String refusal() {
		if (!supported()) return "Hotwire API revision " + OWN_FILES_REVISION + " or newer is required";
		ApiStatus status = api.getStatus();
		if (status.state() == ApiStatus.State.BUSY) {
			await(api.awaitIdle());
			status = api.getStatus();
		}
		if (status.state() == ApiStatus.State.READY) return "";
		String message = status.message();
		if (message == null || message.isBlank()) return "Hotwire is " + status.state().name().toLowerCase(Locale.ROOT);
		return message;
	}

	@Override
	public OpeningPrompt openingPrompt() {
		if (!supported()) return null;
		var prompt = api.findOpeningPrompt();
		if (prompt == null) return null;
		List<String> lines = new ArrayList<>();
		for (String line : prompt.getLines()) {
			if (line != null && !line.isBlank()) lines.add(line);
		}
		return new OpeningPrompt(
				prompt.getTitle(), lines, prompt.getWaitSeconds(), prompt.getAcceptText(), prompt::accept);
	}

	@Override
	public Plan plan(List<String> off, List<String> on, List<Path> jars) {
		if (onGameThread.getAsBoolean()) {
			throw new IllegalStateException(
					"Hotwire's answers complete on the game thread, so it is never asked from it");
		}
		String refusal = refusal();
		if (!refusal.isEmpty()) return refused(refusal);
		ChangeRequest change = new ChangeRequest();
		if (!off.isEmpty()) change = change.off(off);
		if (!on.isEmpty()) change = change.on(on);
		for (Path jar : jars) change = change.jar(jar);
		ChangePlan plan = await(api.planChange(change.ownFiles()));
		String blockers = joined(plan.getBlockers());
		// Only what stands in the way: the lines of what the rest would do never happen when the restart is asked.
		if (!plan.canApply() || plan.getReason() != Reason.NONE || plan.needsReopen() || !blockers.isEmpty()) {
			return refused(blockers.isEmpty() ? plan.getReason().name() : blockers);
		}
		return new Plan() {
			@Override
			public String refusal() {
				return "";
			}

			@Override
			public Result accept() {
				SwitchResult result = awaitCounting(plan.accept(), jars.size());
				boolean loaded = result.kind() == SwitchResult.Kind.DONE && result.reason() == Reason.NONE
						&& result.atNextStart().isEmpty();
				return new Result(loaded, result.message());
			}
		};
	}

	private static Plan refused(String why) {
		return new Plan() {
			@Override
			public String refusal() {
				return why;
			}

			@Override
			public Result accept() {
				throw new IllegalStateException("A refused plan is never accepted");
			}
		};
	}

	private static String joined(List<String> lines) {
		StringBuilder joined = new StringBuilder();
		for (String line : lines) {
			if (line == null || line.isBlank()) continue;
			if (!joined.isEmpty()) joined.append(' ');
			joined.append(line.strip());
		}
		return joined.toString();
	}

	/** Waits for a change and counts the arriving jars for the wait screen: Hotwire names each one while it loads it. */
	private SwitchResult awaitCounting(CompletableFuture<SwitchResult> change, int jars) {
		if (jars == 0) return await(change);
		int started = 0;
		String last = "";
		WorkStatus.progress(0, jars);
		long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(ANSWER_MINUTES);
		while (!change.isDone()) {
			if (System.nanoTime() - deadline > 0) throw unanswered(null);
			SwitchProgress now = api.getProgress();
			String subject = now == null || now.subject() == null ? "" : now.subject();
			if (!subject.isEmpty() && !subject.equals(last)) {
				last = subject;
				started = Math.min(started + 1, jars);
				WorkStatus.progress(started - 1, jars);
			}
			try {
				change.get(PROGRESS_MILLIS, TimeUnit.MILLISECONDS);
			} catch (TimeoutException running) {
				continue;
			} catch (InterruptedException | ExecutionException ended) {
				break;
			}
		}
		return await(change);
	}

	private static <T> T await(CompletableFuture<T> future) {
		try {
			return future.get(ANSWER_MINUTES, TimeUnit.MINUTES);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted while waiting for Hotwire", e);
		} catch (ExecutionException e) {
			throw new IllegalStateException("Hotwire failed", e.getCause());
		} catch (TimeoutException e) {
			throw unanswered(e);
		}
	}

	private static IllegalStateException unanswered(TimeoutException e) {
		return new IllegalStateException("Hotwire did not answer within " + ANSWER_MINUTES + " minutes", e);
	}
}
