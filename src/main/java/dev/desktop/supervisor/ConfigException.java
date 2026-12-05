package dev.desktop.supervisor;

/** The configuration file cannot be used. The message names the key and never holds a secret. */
final class ConfigException extends Exception {
    private static final long serialVersionUID = 1L;

    ConfigException(String message) {
        super(message);
    }
}
