package com.ubp.rgd.proxy.wiring;

import com.sun.net.httpserver.HttpsServer;
import com.ubp.rgd.proxy.tools.KeyAndCertificateGenerator;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code proxy.ssl.trust-all=false}: the proxied servers are trusted through {@code proxy.ssl.truststore.*}, and the
 * client certificate of {@code proxy.ssl.keystore.*} is sent to them.
 */
@QuarkusTest
@TestProfile(HttpProxyTlsStoresTest.Profile.class)
class HttpProxyTlsStoresTest {

    public static class Profile extends com.ubp.rgd.proxy.services.TestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> props = super.getConfigOverrides();
            props.put("proxy.http.config-file", "./src/test/resources/http_tls_config.json");
            props.put("proxy.ssl.trust-all", "false");
            props.put("proxy.ssl.truststore.path", TlsBackends.path(KeyAndCertificateGenerator.CLIENT_TRUSTSTORE));
            props.put("proxy.ssl.keystore.path", TlsBackends.path(KeyAndCertificateGenerator.CLIENT_KEYSTORE));
            return props;
        }
    }

    private static HttpsServer trusted;
    private static HttpsServer untrusted;

    @BeforeAll
    static void startServers() throws Exception {
        trusted = TlsBackends.trusted("trusted");
        untrusted = TlsBackends.untrusted("untrusted");
    }

    @AfterAll
    static void stopServers() {
        trusted.stop(0);
        untrusted.stop(0);
    }

    @Test
    @DisplayName("A server of the truststore is reached, with the client certificate of the keystore")
    void trustedServerGetsTheClientCertificate() {
        RestAssured.given().get("/proxy/trusted/hello")
                .then().statusCode(200).body("hello", equalTo("tls"));
        assertEquals("CN=rgd-proxy-client", TlsBackends.CLIENT_SUBJECTS.get("trusted"));
    }

    @Test
    @DisplayName("A server missing from the truststore is refused")
    void untrustedServerIsRefused() {
        RestAssured.given().get("/proxy/untrusted/hello").then().statusCode(502);
    }
}
