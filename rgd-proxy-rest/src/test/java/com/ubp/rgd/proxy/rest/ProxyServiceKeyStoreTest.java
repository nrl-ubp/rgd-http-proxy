package com.ubp.rgd.proxy.rest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProxyServiceKeyStoreTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("A store whose file does not exist is not used")
    void missingStoreIsSkipped() {
        assertNull(ProxyService.loadKeyStoreIfPresent(dir.resolve("absent.p12").toString(), "changeit", "PKCS12",
                "proxy.ssl.keystore.path"));
        assertNull(ProxyService.loadKeyStoreIfPresent(" ", "changeit", "PKCS12", "proxy.ssl.keystore.path"));
    }

    @Test
    @DisplayName("A store that exists but cannot be loaded stops the application")
    void unreadableStoreFails() throws Exception {
        Path corrupt = Files.writeString(dir.resolve("corrupt.p12"), "not a keystore");

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> ProxyService.loadKeyStoreIfPresent(
                corrupt.toString(), "changeit", "PKCS12", "proxy.ssl.truststore.path"));
        assertTrue(e.getMessage().contains("proxy.ssl.truststore.path"), e.getMessage());
    }
}
