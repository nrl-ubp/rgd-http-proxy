package com.ubp.rgd.proxy.wiring;

import com.sun.net.httpserver.HttpsServer;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.hamcrest.Matchers.equalTo;

/** {@code proxy.ssl.trust-all=true}: any certificate of the proxied servers is accepted. */
@QuarkusTest
@TestProfile(HttpProxyTlsTrustAllTest.Profile.class)
class HttpProxyTlsTrustAllTest {

    public static class Profile extends com.ubp.rgd.proxy.services.TestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> props = super.getConfigOverrides();
            props.put("proxy.http.config-file", "./src/test/resources/http_tls_config.json");
            props.put("proxy.ssl.trust-all", "true");
            props.put("proxy.ssl.keystore.path", "./src/test/resources/no-client-keystore.p12");
            return props;
        }
    }

    private static HttpsServer untrusted;

    @BeforeAll
    static void startServer() throws Exception {
        untrusted = TlsBackends.untrusted("untrusted");
    }

    @AfterAll
    static void stopServer() {
        untrusted.stop(0);
    }

    @Test
    @DisplayName("A server with a certificate trusted by nobody is reached")
    void untrustedServerIsReached() {
        RestAssured.given().get("/proxy/untrusted/hello")
                .then().statusCode(200).body("hello", equalTo("tls"));
    }
}
