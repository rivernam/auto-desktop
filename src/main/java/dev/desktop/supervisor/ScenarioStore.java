package dev.desktop.supervisor;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Scenario files as the server sent them, kept by scenario ID and version. */
final class ScenarioStore {
    static final int MAX_BYTES = 256 * 1024;

    private static final Pattern SCENARIO_ID = Pattern.compile("[a-z0-9-]{1,64}");
    private static final Pattern FILE = Pattern.compile("([1-9][0-9]{0,9})\\.json");
    private final Path dir;

    ScenarioStore(Path dir) {
        this.dir = dir;
    }

    static String sha256Hex(byte[] bytes) {
        try {
            StringBuilder hex = new StringBuilder(64);
            for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Path path(String scenarioId, int version) {
        if (scenarioId == null || !SCENARIO_ID.matcher(scenarioId).matches() || version < 1)
            throw new IllegalArgumentException("Not a scenario ID and version.");
        return dir.resolve(scenarioId).resolve(version + ".json");
    }

    Optional<byte[]> read(String scenarioId, int version) throws IOException {
        Path file = path(scenarioId, version);
        return Files.isRegularFile(file) ? Optional.of(Files.readAllBytes(file)) : Optional.empty();
    }

    /** Saves only when the bytes have the expected fingerprint and fit the size limit. */
    boolean save(String scenarioId, int version, byte[] bytes, String expectedSha256) throws IOException {
        Path file = path(scenarioId, version);
        if (bytes.length > MAX_BYTES || !sha256Hex(bytes).equals(expectedSha256)) return false;
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(temporary, bytes);
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return true;
    }

    /** "id@version" to fingerprint, for every stored scenario. */
    Map<String, String> list() throws IOException {
        Map<String, String> out = new TreeMap<>();
        if (!Files.isDirectory(dir)) return out;
        try (DirectoryStream<Path> ids = Files.newDirectoryStream(dir, Files::isDirectory)) {
            for (Path id : ids) {
                if (!SCENARIO_ID.matcher(id.getFileName().toString()).matches()) continue;
                try (DirectoryStream<Path> versions = Files.newDirectoryStream(id)) {
                    for (Path file : versions) {
                        Matcher matcher = FILE.matcher(file.getFileName().toString());
                        if (matcher.matches())
                            out.put(id.getFileName() + "@" + matcher.group(1), sha256Hex(Files.readAllBytes(file)));
                    }
                }
            }
        }
        return out;
    }

    void retainOnly(Set<String> idAtVersion) throws IOException {
        for (String key : list().keySet()) {
            if (idAtVersion.contains(key)) continue;
            int at = key.lastIndexOf('@');
            Path file = dir.resolve(key.substring(0, at)).resolve(key.substring(at + 1) + ".json");
            Files.deleteIfExists(file);
            try (DirectoryStream<Path> rest = Files.newDirectoryStream(file.getParent())) {
                if (!rest.iterator().hasNext()) Files.delete(file.getParent());
            }
        }
    }
}
