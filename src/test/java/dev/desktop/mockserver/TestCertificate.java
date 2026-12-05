package dev.desktop.mockserver;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/** A self-signed certificate for localhost, made with the JDK's keytool. */
public final class TestCertificate {
    private static final char[] PASSWORD = "mock-server".toCharArray();
    private static TestCertificate shared;

    private final Path store;
    private final Path pem;

    private TestCertificate(Path store, Path pem) {
        this.store = store;
        this.pem = pem;
    }

    /** One certificate for the whole JVM: making one takes about a second. */
    public static synchronized TestCertificate shared() throws Exception {
        if (shared == null) shared = create(Files.createTempDirectory("mock-server-cert"));
        return shared;
    }

    public static TestCertificate create(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path store = dir.resolve("mock-server.p12");
        Path pem = dir.resolve("mock-server.pem");
        Files.deleteIfExists(store);
        Files.deleteIfExists(pem);
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        run(keytool, "-genkeypair", "-alias", "mock", "-keyalg", "EC", "-validity", "3650", "-dname", "CN=localhost",
                "-ext", "san=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12", "-keystore", store.toString(),
                "-storepass", new String(PASSWORD), "-keypass", new String(PASSWORD));
        run(keytool, "-exportcert", "-rfc", "-alias", "mock", "-keystore", store.toString(), "-storepass",
                new String(PASSWORD), "-file", pem.toString());
        return new TestCertificate(store, pem);
    }

    private static void run(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        byte[] output = process.getInputStream().readAllBytes();
        if (process.waitFor() != 0) throw new IllegalStateException("keytool failed: " + new String(output));
    }

    public SSLContext serverContext() throws Exception {
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keys.load(in, PASSWORD);
        }
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keys, PASSWORD);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(factory.getKeyManagers(), null, null);
        return context;
    }

    /** The certificate alone, for the agent's serverCertFile setting. */
    public Path pem() {
        return pem;
    }
}
