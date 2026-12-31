package pl.skidam.automodpack_core.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

import pl.skidam.automodpack_core.screen.Prompt;

/**
 * What this session must tell the player once a world exists to show it in, such as failed hosting or an update that
 * keeps booting unfinished. A notice is either literal text or a translation key with its arguments, so the game layer
 * can render it in the player's language.
 */
public final class SessionNotices {
	public record Notice(String title, String message, boolean translated, List<String> args) {
		public Notice {
			args = args == null ? List.of() : List.copyOf(args);
		}

		public Notice(String title, String message) {
			this(title, message, false, List.of());
		}
	}

	/** A prompt queued during preload to be shown once the title screen is up. */
	public record PendingPrompt(Prompt prompt, Consumer<String> onAnswer) {}

	private static final Queue<Notice> PENDING = new ConcurrentLinkedQueue<>();
	private static final Queue<PendingPrompt> PENDING_PROMPTS = new ConcurrentLinkedQueue<>();
	private static final Set<Notice> POSTED_KEYS = ConcurrentHashMap.newKeySet();

	private SessionNotices() {}

	public static void post(String title, String message) {
		PENDING.add(new Notice(title, message));
	}

	/** Posts a translated notice under its lang keys; the same notice is queued at most once per session. */
	public static void postKey(String titleKey, String messageKey, String... args) {
		List<String> arguments = args == null ? List.of() : List.of(args);
		Notice notice = new Notice(titleKey, messageKey, true, arguments);
		if (POSTED_KEYS.add(notice)) PENDING.add(notice);
	}

	/** Queues a prompt to show once the title screen is visible. */
	public static void postPrompt(Prompt prompt, Consumer<String> onAnswer) {
		PENDING_PROMPTS.add(new PendingPrompt(prompt, onAnswer == null ? answer -> {} : onAnswer));
	}

	public static PendingPrompt takePrompt() {
		return PENDING_PROMPTS.poll();
	}

	/** Test seam: one unit test stands in for several boots of the same process. */
	static void reset() {
		PENDING.clear();
		PENDING_PROMPTS.clear();
		POSTED_KEYS.clear();
	}

	/** The pending notices; taking them clears them, so the player is told each once per session. */
	public static List<Notice> take() {
		List<Notice> taken = new ArrayList<>();
		for (Notice notice; (notice = PENDING.poll()) != null;) taken.add(notice);
		return taken;
	}
}
