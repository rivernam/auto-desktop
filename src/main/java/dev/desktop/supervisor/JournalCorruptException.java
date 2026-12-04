package dev.desktop.supervisor;

/** A line before the last one cannot be read, or the line numbers do not continue. */
final class JournalCorruptException extends Exception {
    private static final long serialVersionUID = 1L;

    JournalCorruptException(String message) {
        super(message);
    }
}
