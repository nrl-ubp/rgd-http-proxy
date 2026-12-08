package com.ubp.rgd.proxy.tools;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeyAndCertificateGeneratorTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("The client stores are created next to the server keystore, the truststore trusting the server")
    void createsTheClientStores() throws Exception {
        KeyAndCertificateGenerator.generate(dir);

        KeyStore server = load(KeyAndCertificateGenerator.SERVER_KEYSTORE);
        KeyStore client = load(KeyAndCertificateGenerator.CLIENT_KEYSTORE);
        KeyStore trust = load(KeyAndCertificateGenerator.CLIENT_TRUSTSTORE);

        assertTrue(client.isKeyEntry(KeyAndCertificateGenerator.CLIENT_ALIAS));
        assertEquals("CN=rgd-proxy-client",
                ((X509Certificate) client.getCertificate(KeyAndCertificateGenerator.CLIENT_ALIAS))
                        .getSubjectX500Principal().getName());
        assertNotNull(trust.getCertificateAlias(server.getCertificate(KeyAndCertificateGenerator.SERVER_ALIAS)),
                "the truststore trusts the server certificate");
    }

    @Test
    @DisplayName("Existing stores are kept, and the truststore trusts the certificate the server really uses")
    void keepsExistingStores() throws Exception {
        KeyAndCertificateGenerator.generate(dir);
        byte[] serverKeystore = Files.readAllBytes(dir.resolve(KeyAndCertificateGenerator.SERVER_KEYSTORE));
        byte[] clientKeystore = Files.readAllBytes(dir.resolve(KeyAndCertificateGenerator.CLIENT_KEYSTORE));
        Files.delete(dir.resolve(KeyAndCertificateGenerator.CLIENT_TRUSTSTORE));

        KeyAndCertificateGenerator.generate(dir);

        assertArrayEquals(serverKeystore, Files.readAllBytes(dir.resolve(KeyAndCertificateGenerator.SERVER_KEYSTORE)));
        assertArrayEquals(clientKeystore, Files.readAllBytes(dir.resolve(KeyAndCertificateGenerator.CLIENT_KEYSTORE)));
        KeyStore server = load(KeyAndCertificateGenerator.SERVER_KEYSTORE);
        assertNotNull(load(KeyAndCertificateGenerator.CLIENT_TRUSTSTORE)
                .getCertificateAlias(server.getCertificate(KeyAndCertificateGenerator.SERVER_ALIAS)));
    }

    private KeyStore load(String name) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(dir.resolve(name))) {
            keyStore.load(in, KeyAndCertificateGenerator.PASSWORD.toCharArray());
        }
        return keyStore;
    }
}
