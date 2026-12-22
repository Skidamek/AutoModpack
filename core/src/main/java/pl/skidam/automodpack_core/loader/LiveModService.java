package pl.skidam.automodpack_core.loader;

import java.nio.file.Path;
import java.util.List;

/**
 * Changes the mods of the running game: Hotwire's API when it is installed, on whatever loader it runs. The files stay
 * AutoModpack's; the service only changes what runs, so a restart always lands on what the commit wrote.
 */
public interface LiveModService {
	/**
	 * Plans turning {@code off} off, turning {@code on} back on, and adding or updating to {@code jars}, which go in
	 * one by one in the given order. {@code on} names mods an accepted plan turned off earlier in this game and whose
	 * jar has not changed since. Called off the game thread before the commit, while the running jars are still in
	 * place; it blocks until the plan is made.
	 */
	Plan plan(List<String> off, List<String> on, List<Path> jars);

	/**
	 * Why live loading cannot be attempted right now, else empty. Runs before any opening prompt so a not-ready service
	 * never makes the player answer a prompt and then still take a restart.
	 */
	default String refusal() {
		return "";
	}

	/** Hotwire's opening prompt while the player still has to accept it, else null. */
	default OpeningPrompt openingPrompt() {
		return null;
	}

	interface Plan {
		/** Empty when the whole change can go into the running game, else why not. */
		String refusal();

		/** Applies the planned change once the commit wrote the configs and before it replaces running jars; blocks. */
		Result accept();
	}

	/** {@code loaded} only when every mod went in or out and nothing waits for the next start. */
	record Result(boolean loaded, String message) {}

	/** The text and actions of Hotwire's one-time opening prompt, to draw in the integrating mod's own screen. */
	record OpeningPrompt(String title, List<String> lines, int waitSeconds, String acceptText, Runnable accept) {
		public OpeningPrompt {
			title = title == null ? "" : title;
			lines = lines == null ? List.of() : List.copyOf(lines);
			waitSeconds = Math.max(0, waitSeconds);
			acceptText = acceptText == null ? "" : acceptText;
		}
	}
}
