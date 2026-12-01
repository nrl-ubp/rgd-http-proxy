package com.ubp.rgd.proxy.wiring;

import com.mongodb.client.MongoClient;
import com.ubp.rgd.proxy.mongo.MongoGatewayService;
import com.ubp.rgd.proxy.rps.TokenSecretsManagerResolver;
import com.ubp.rgd.proxy.transform.DefaultSecretsManagerProvider;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.util.Map;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The MongoDB gateway of the application with {@code proxy.transform.impl=RPS}, against the RPS engine
 * the application is configured with ({@code proxy.transform.engine-url}, and the client of the test
 * profile). Skipped when the engine is not reachable.
 * <p>
 * The tokens of the test are protected with the CH secrets manager: the resolution of the secrets
 * manager of a token, which needs the lookup databases, is mocked to it.
 */
@QuarkusTest
@TestProfile(MongoGatewayRpsEndToEndTest.Profile.class)
class MongoGatewayRpsEndToEndTest {

    public static class Profile extends RPSTransformerWiringTest.RPSWithoutFpeKeyProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return MongoGatewayEndToEndScenario.enable(super.getConfigOverrides());
        }
    }

    @Inject
    MongoGatewayService gateway;

    @Inject
    MongoClient direct;

    @Inject
    DefaultSecretsManagerProvider secretsManagers;

    @InjectMock
    TokenSecretsManagerResolver tokenSecretsManagers;

    @ConfigProperty(name = "proxy.transform.engine-url")
    String engineUrl;

    @Test
    void documentsAreProtectedThroughTheRpsEngine() {
        URI engine = URI.create(engineUrl);
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(engine.getHost(), engine.getPort() > 0 ? engine.getPort()
                    : "https".equals(engine.getScheme()) ? 443 : 80), 2000);
        } catch (Exception e) {
            Assumptions.abort("The RPS engine " + engineUrl + " is not reachable: " + e.getMessage());
        }
        MongoGatewayEndToEndScenario.assumeReachable(direct);
        when(tokenSecretsManagers.secretsManagerIdResolve(anyString(), anyString(), anyString()))
                .thenReturn(secretsManagers.secretsManager("CH"));
        MongoGatewayEndToEndScenario.run(gateway.port(), direct);
    }
}
