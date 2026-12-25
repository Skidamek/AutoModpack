package pl.skidam.automodpack_core.storage;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;

/** The lines one class logs at a level or above while a test holds this open. */
public final class LogCapture extends AbstractAppender implements AutoCloseable {
	private final List<String> messages = new CopyOnWriteArrayList<>();
	private final Logger logger;
	private final Level level;

	private LogCapture(Logger logger, Level level) {
		super("log-capture", null, null, true, null);
		this.logger = logger;
		this.level = level;
	}

	public static LogCapture attach(Class<?> type, Level level) {
		LoggerContext context = (LoggerContext) LogManager.getContext(false);
		LogCapture capture = new LogCapture(context.getLogger(type.getName()), level);
		capture.start();
		capture.logger.addAppender(capture);
		return capture;
	}

	@Override
	public void append(LogEvent event) {
		if (event.getLevel().isMoreSpecificThan(level)) messages.add(event.getMessage().getFormattedMessage());
	}

	public List<String> messages() {
		return List.copyOf(messages);
	}

	public void clear() {
		messages.clear();
	}

	@Override
	public void close() {
		logger.removeAppender(this);
		stop();
	}
}
