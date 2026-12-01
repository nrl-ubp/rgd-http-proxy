package com.ubp.rgd.proxy.wiring;

import com.mongodb.client.MongoClient;
import com.ubp.rgd.proxy.mongo.MongoGatewayService;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.util.Date;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/** The MongoDB gateway of the application with {@code proxy.transform.impl=FPE}. */
@QuarkusTest
@TestProfile(MongoGatewayFpeEndToEndTest.Profile.class)
class MongoGatewayFpeEndToEndTest {

    public static class Profile extends FPETransformerWiringTest.FpeProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return MongoGatewayEndToEndScenario.enable(super.getConfigOverrides());
        }
    }

    @Inject
    MongoGatewayService gateway;

    @Inject
    MongoClient direct;

    @Test
    void documentsAreProtectedThroughTheApplicationWiring() {
        MongoGatewayEndToEndScenario.assumeReachable(direct);
        Document stored = MongoGatewayEndToEndScenario.run(gateway.port(), direct);
        assertInstanceOf(Date.class, stored.get("birthDate"), "an FPE date stays a date");
    }
}
