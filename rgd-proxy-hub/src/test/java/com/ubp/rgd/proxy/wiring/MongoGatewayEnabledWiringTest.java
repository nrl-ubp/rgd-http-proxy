package com.ubp.rgd.proxy.wiring;

import com.ubp.rgd.proxy.mongo.MongoGatewayHealthCheck;
import com.ubp.rgd.proxy.mongo.MongoGatewayService;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code proxy.mongo.enabled=true} starts the MongoDB gateway, without TLS towards its clients. */
@QuarkusTest
@TestProfile(MongoGatewayEnabledWiringTest.MongoEnabledProfile.class)
class MongoGatewayEnabledWiringTest {

    public static class MongoEnabledProfile extends FuzzySearchDisabledWiringTest.NoMongoHealthProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> props = super.getConfigOverrides();
            props.put("proxy.mongo.enabled", "true");
            props.put("proxy.mongo.host", "localhost");
            props.put("proxy.mongo.tls.mode", "disabled");
            props.put("proxy.mongo.backend.port", Integer.toString(com.ubp.rgd.proxy.services.TestProfile.freePort()));
            return props;
        }
    }

    @Inject
    MongoGatewayService service;

    @Inject
    @Readiness
    MongoGatewayHealthCheck readiness;

    @ConfigProperty(name = "proxy.mongo.port")
    int port;

    @Test
    @DisplayName("proxy.mongo.enabled=true starts the gateway on the configured port")
    void gatewayIsListening() {
        assertTrue(service.isRunning());
        assertEquals(port, service.port());
        assertTrue(FlightSqlWiringTest.listening(port), "nothing listens on port " + port);
        assertEquals(HealthCheckResponse.Status.UP, readiness.call().getStatus());
    }
}
