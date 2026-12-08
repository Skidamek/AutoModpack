package pl.skidam.automodpack_core.client;

import java.util.List;

import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.text.L10n;

/**
 * The preload restart window's text. Minecraft's own translations are not loaded yet, and the window runs in its own
 * process, so the language comes from the options file and every string is resolved before the window is spawned.
 */
final class PreloadText {
	private static final int SHOWN_ERRORS = 5;
	private static final int SHOWN_ERROR_LENGTH = 240;

	private PreloadText() {}

	/** The window shown after an update applied before the game started. */
	static RestartWindowText restart(UpdateType updateType) {
		String language = language();
		return new RestartWindowText(
				L10n.get(language, "automodpack.preload.windowTitle"),
				L10n.get(language, "automodpack.restart.description"), L10n.get(language, "automodpack.preload.ok"),
				L10n.get(language, "automodpack.restart." + (updateType == null ? "update" : updateType)));
	}

	/** The window shown when a file stayed open and the update could not finish in this boot. */
	static RestartWindowText deferred(String held) {
		String language = language();
		String message = held == null || held.isBlank() ? L10n.get(language, "automodpack.preload.deferred")
				: L10n.get(language, "automodpack.preload.deferredWithFile", held);
		return new RestartWindowText(
				L10n.get(language, "automodpack.preload.windowTitle"),
				L10n.get(language, "automodpack.restart.description"), L10n.get(language, "automodpack.preload.ok"),
				message);
	}

	/**
	 * Adds the errors this boot hit below the window's message. Five entries are shown, each capped at 240 code points;
	 * the window scrolls the block and the log keeps every one.
	 */
	static RestartWindowText withErrors(RestartWindowText text, List<String> errors) {
		if (errors.isEmpty()) return text;
		StringBuilder message = new StringBuilder(text.message()).append("\n\n")
				.append(L10n.get(language(), "automodpack.preload.errors"));
		for (String error : errors.subList(0, Math.min(errors.size(), SHOWN_ERRORS))) {
			message.append("\n- ").append(truncate(error));
		}
		if (errors.size() > SHOWN_ERRORS) message.append("\n...");
		return new RestartWindowText(text.title(), text.heading(), text.confirm(), message.toString());
	}

	private static String truncate(String error) {
		if (error.codePointCount(0, error.length()) <= SHOWN_ERROR_LENGTH) return error;
		return error.substring(0, error.offsetByCodePoints(0, SHOWN_ERROR_LENGTH)) + "...";
	}

	private static String language() {
		return L10n.languageFromOptions(GameDirectory.current().resolve(ModpackPathPolicy.MINECRAFT_OPTIONS_FILE));
	}
}
