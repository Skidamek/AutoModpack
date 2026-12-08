package pl.skidam.automodpack_core.client;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.message.ParameterizedMessage;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * Errors this process hit before the game started. The game still closes when a restart is due; the preload restart
 * window lists these so the player sees why, instead of only the log.
 */
public final class PreloadErrors {
	private static final List<String> ERRORS = new CopyOnWriteArrayList<>();

	private PreloadErrors() {}

	/** Logs at error level, and before the game starts also keeps the message, with its cause's own words, for the restart window. */
	public static void error(Logger logger, String message, Object... args) {
		logger.error(message, args);
		if (!Environment.isPrelaunching()) return;
		ParameterizedMessage formatted = new ParameterizedMessage(message, args);
		Throwable cause = formatted.getThrowable();
		ERRORS.add(
				cause == null ? formatted.getFormattedMessage()
						: formatted.getFormattedMessage() + ": " + Throwables.detail(Throwables.unwrap(cause)));
	}

	static List<String> recorded() {
		return List.copyOf(ERRORS);
	}
}
