package dev.desktop.supervisor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigTest {
    @TempDir
    Path dir;

    private Path write(String text) throws Exception {
        Path file = dir.resolve("agent.properties");
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private String base() {
        return "serverUrl=https://rpa.example.invalid\nenrollmentKeyFile=" + slash(dir.resolve("enroll.key"))
                + "\nstateDir=" + slash(dir.resolve("state")) + "\n";
    }

    private static String slash(Path path) {
        return path.toString().replace('\\', '/');
    }

    @Test
    void loadsAllKeys() throws Exception {
        Config config = Config.load(write(base() + "serverCertFile=" + slash(dir.resolve("server.pem"))
                + "\nclaimedEquipmentId=\nworkerBackend=x11\nwaitSeconds=20\n"));
        assertEquals("https://rpa.example.invalid", config.serverUrl.toString());
        assertEquals(dir.resolve("enroll.key"), config.enrollmentKeyFile);
        assertEquals(dir.resolve("server.pem"), config.serverCertFile);
        assertEquals(dir.resolve("state"), config.stateDir);
        assertNull(config.claimedEquipmentId);
        assertEquals("x11", config.workerBackend);
        assertEquals(20, config.waitSeconds);
    }

    @Test
    void defaultsWaitSecondsTo30AndBackendToMulti() throws Exception {
        Config config = Config.load(write(base()));
        assertEquals(30, config.waitSeconds);
        assertEquals("multi", config.workerBackend);
        assertNull(config.serverCertFile);
    }

    @Test
    void rejectsHttpUrl() throws Exception {
        Path file = write(base().replace("https://", "http://"));
        assertTrue(assertThrows(ConfigException.class, () -> Config.load(file)).getMessage().contains("serverUrl"));
    }

    @Test
    void rejectsWaitSecondsOutside0To60() throws Exception {
        Path high = write(base() + "waitSeconds=61\n");
        assertTrue(assertThrows(ConfigException.class, () -> Config.load(high)).getMessage().contains("waitSeconds"));
        Path text = write(base() + "waitSeconds=soon\n");
        assertThrows(ConfigException.class, () -> Config.load(text));
    }

    @Test
    void rejectsMissingStateDir() throws Exception {
        Path file = write("serverUrl=https://x.invalid\nenrollmentKeyFile=k\n");
        assertTrue(assertThrows(ConfigException.class, () -> Config.load(file)).getMessage().contains("stateDir"));
    }

    @Test
    void rejectsUnknownKey() throws Exception {
        Path file = write(base() + "verifyTls=false\n");
        assertTrue(assertThrows(ConfigException.class, () -> Config.load(file)).getMessage().contains("verifyTls"));
    }

    @Test
    void enrollmentKeyIsTrimmedAndLengthChecked() throws Exception {
        Config config = Config.load(write(base()));
        Files.write(config.enrollmentKeyFile, "  key-0123456789abcdef\n".getBytes(StandardCharsets.UTF_8));
        assertEquals("key-0123456789abcdef", config.enrollmentKey());
        Files.write(config.enrollmentKeyFile, "short\n".getBytes(StandardCharsets.UTF_8));
        assertThrows(ConfigException.class, config::enrollmentKey);
    }

    @Test
    void toStringHasNoKey() throws Exception {
        Config config = Config.load(write(base()));
        Files.write(config.enrollmentKeyFile, "key-0123456789abcdef".getBytes(StandardCharsets.UTF_8));
        assertFalse(config.toString().contains("key-0123456789abcdef"));
    }
}
