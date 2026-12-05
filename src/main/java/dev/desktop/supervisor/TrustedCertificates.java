package dev.desktop.supervisor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/** Which server certificates the agent accepts. Checking cannot be turned off. */
final class TrustedCertificates {
    private TrustedCertificates() { }

    /** Trusts only the certificates in the PEM file; with null, the JVM's default trust store. */
    static SSLContext fromPem(Path pemOrNull) throws IOException, GeneralSecurityException {
        if (pemOrNull == null) return SSLContext.getDefault();
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        int count = 0;
        try (InputStream in = Files.newInputStream(pemOrNull)) {
            for (Certificate certificate : CertificateFactory.getInstance("X.509").generateCertificates(in))
                trust.setCertificateEntry("server-" + count++, certificate);
        }
        if (count == 0) throw new GeneralSecurityException("The certificate file holds no certificate.");
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }
}
