package love.crysh.mixinta.testsupport;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;

import java.util.function.Consumer;

public final class LogCapture implements AutoCloseable {
    private static final String APPENDER_NAME = "mixinta-test-capture";

    private final LoggerContext context;
    private final LoggerConfig root;
    private final Level previousLevel;
    private final AbstractAppender appender;

    public LogCapture(Consumer<LogEvent> observer) {
        context = (LoggerContext) org.apache.logging.log4j.LogManager.getContext(false);
        root = context.getConfiguration().getRootLogger();
        previousLevel = root.getLevel();
        appender = new AbstractAppender(APPENDER_NAME, null, null, false) {
            @Override
            public void append(LogEvent event) {
                observer.accept(event.toImmutable());
            }
        };
        appender.start();
        root.setLevel(Level.DEBUG);
        root.addAppender(appender, Level.DEBUG, null);
        context.updateLoggers();
    }

    @Override
    public void close() {
        root.removeAppender(APPENDER_NAME);
        root.setLevel(previousLevel);
        context.updateLoggers();
        appender.stop();
    }
}
