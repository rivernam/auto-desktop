package dev.desktop.supervisor;

import java.io.IOException;
import java.io.Reader;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;
import java.util.Set;

/** The supervisor's settings file. There is no setting that turns certificate checking off. */
final class Config {
    private static final Set<String> KEYS = Set.of("serverUrl", "enrollmentKeyFile", "serverCertFile", "stateDir",
            "claimedEquipmentId", "workerBackend", "waitSeconds");

    final URI serverUrl;
    final Path enrollmentKeyFile;
    /** Null: the JVM's default trust store is used. */
    final Path serverCertFile;
    final Path stateDir;
    /** Null when not given. */
    final String claimedEquipmentId;
    final String workerBackend;
    final int waitSeconds;

    Config(URI serverUrl, Path enrollmentKeyFile, Path serverCertFile, Path stateDir, String claimedEquipmentId,
            String workerBackend, int waitSeconds) {
        this.serverUrl = serverUrl;
        this.enrollmentKeyFile = enrollmentKeyFile;
        this.serverCertFile = serverCertFile;
        this.stateDir = stateDir;
        this.claimedEquipmentId = claimedEquipmentId;
        this.workerBackend = workerBackend;
        this.waitSeconds = waitSeconds;
    }

    static Config load(Path file) throws IOException, ConfigException {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IllegalArgumentException e) {
            throw new ConfigException("The configuration file is not a properties file.");
        }
        for (String key : properties.stringPropertyNames())
            if (!KEYS.contains(key)) throw new ConfigException("Unknown setting: " + key);
        String url = required(properties, "serverUrl");
        URI serverUrl;
        try {
            serverUrl = new URI(url.endsWith("/") ? url.substring(0, url.length() - 1) : url);
        } catch (URISyntaxException e) {
            throw new ConfigException("serverUrl is not a URL.");
        }
        if (!"https".equalsIgnoreCase(serverUrl.getScheme()) || serverUrl.getHost() == null)
            throw new ConfigException("serverUrl must start with https://");
        int waitSeconds;
        try {
            waitSeconds = Integer.parseInt(optional(properties, "waitSeconds", "30"));
        } catch (NumberFormatException e) {
            throw new ConfigException("waitSeconds must be a number from 0 to 60.");
        }
        if (waitSeconds < 0 || waitSeconds > 60) throw new ConfigException("waitSeconds must be a number from 0 to 60.");
        String cert = optional(properties, "serverCertFile", null);
        String claimed = optional(properties, "claimedEquipmentId", null);
        if (claimed != null && claimed.length() > 64) throw new ConfigException("claimedEquipmentId is too long.");
        return new Config(serverUrl, Paths.get(required(properties, "enrollmentKeyFile")),
                cert == null ? null : Paths.get(cert), Paths.get(required(properties, "stateDir")), claimed,
                optional(properties, "workerBackend", "multi"), waitSeconds);
    }

    private static String required(Properties properties, String key) throws ConfigException {
        String value = optional(properties, key, null);
        if (value == null) throw new ConfigException("Missing setting: " + key);
        return value;
    }

    private static String optional(Properties properties, String key, String fallback) {
        String value = properties.getProperty(key);
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    /** Read each time it is needed, so the key does not stay in memory. */
    String enrollmentKey() throws IOException, ConfigException {
        String key = new String(Files.readAllBytes(enrollmentKeyFile), StandardCharsets.UTF_8).trim();
        if (key.length() < 16 || key.length() > 256)
            throw new ConfigException("The enrollment key file must hold a key of 16 to 256 characters.");
        return key;
    }

    @Override
    public String toString() {
        return "Config[serverUrl=" + serverUrl + ", stateDir=" + stateDir + "]";
    }
}
