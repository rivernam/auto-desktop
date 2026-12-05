package dev.desktop.supervisor;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.FileHandler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

/** The operations log: logs/supervisor-N.log, five files of five MiB, written in turn. */
final class SupervisorLog implements Closeable {
    private static final int FILE_BYTES = 5 * 1024 * 1024;
    private static final int FILES = 5;

    private final Logger logger;
    private final FileHandler handler;
    private final boolean parentBefore;

    private SupervisorLog(Logger logger, FileHandler handler, boolean parentBefore) {
        this.logger = logger;
        this.handler = handler;
        this.parentBefore = parentBefore;
    }

    static SupervisorLog install(Path directory) throws IOException {
        Files.createDirectories(directory);
        // In a handler pattern "%" starts an escape, so a "%" in the directory name is doubled.
        String pattern = directory.toString().replace("%", "%%") + java.io.File.separator + "supervisor-%g.log";
        FileHandler handler = new FileHandler(pattern, FILE_BYTES, FILES, true);
        handler.setFormatter(new SimpleFormatter());
        handler.setLevel(Level.INFO);
        Logger logger = Logger.getLogger("dev.desktop.supervisor");
        boolean parentBefore = logger.getUseParentHandlers();
        // A background process has no console worth writing to.
        logger.setUseParentHandlers(false);
        logger.addHandler(handler);
        return new SupervisorLog(logger, handler, parentBefore);
    }

    @Override
    public void close() {
        logger.removeHandler(handler);
        logger.setUseParentHandlers(parentBefore);
        handler.close();
    }
}
