package com.ubp.rgd.proxy.wiring;

import com.sun.net.httpserver.HttpServer;
import com.ubp.rgd.proxy.rest.HttpProxyRegistry;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code /proxy/<context>/**} forwards each request to the server of its context and transforms it with the
 * configuration of that server ({@code http_multi_target_config.json}), with {@code proxy.transform.impl=FPE}
 * so that no RPS engine is needed: server A protects the last name, server B the first name.
 */
@QuarkusTest
@TestProfile(HttpProxyMultiTargetTest.Profile.class)
class HttpProxyMultiTargetTest {

    private static final String PERSON = "{\"firstName\":\"Jean\",\"lastName\":\"Dupont\"}";

    public static class Profile extends FPETransformerWiringTest.FpeProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> props = super.getConfigOverrides();
            props.put("proxy.http.config-file", "./src/test/resources/http_multi_target_config.json");
            return props;
        }
    }

    /** The last request received by each backend: its path, and its Authorization header. */
    private static final Map<String, String> received = new ConcurrentHashMap<>();

    private static HttpServer serverA;
    private static HttpServer serverB;

    @Inject
    HttpProxyRegistry registry;

    @BeforeAll
    static void startServers() throws IOException {
        serverA = backend("A", 37201);
        serverB = backend("B", 37202);
    }

    @AfterAll
    static void stopServers() {
        serverA.stop(0);
        serverB.stop(0);
    }

    @Test
    @DisplayName("The enabled servers of the configuration are proxied, the disabled one is not")
    void registryIsConfigured() {
        assertEquals(2, registry.targets().size());
        assertEquals("HTTP/a.example.com", registry.target("a").orElseThrow().servicePrincipal());
        assertTrue(registry.target("off").isEmpty());
    }

    @Test
    @DisplayName("Each server receives its own requests and its responses are transformed with its own rules")
    void eachServerHasItsOwnTargetAndRules() {
        Response a = RestAssured.given().header("Authorization", "Basic dGVzdA==").get("/proxy/a/persons/1");
        a.then().statusCode(200);
        assertEquals("/persons/1", received.get("A.path"));
        assertEquals("Basic dGVzdA==", received.get("A.authorization"), "the same authentication for every server");
        assertEquals("Jean", a.jsonPath().getString("firstName"));
        assertTrue(a.jsonPath().getString("lastName").startsWith("RG{"), a.asString());

        Response b = RestAssured.given().get("/proxy/b/persons/1");
        b.then().statusCode(200);
        assertEquals("/base/persons/1", received.get("B.path"), "the base path of the server is prefixed");
        assertEquals("Dupont", b.jsonPath().getString("lastName"));
        assertTrue(b.jsonPath().getString("firstName").startsWith("RG{"), b.asString());
    }

    @Test
    @DisplayName("A request of the Swagger UI, whose path slashes are encoded, is routed like any other")
    void swaggerUiEncodedSlashes() {
        Response a = RestAssured.given().urlEncodingEnabled(false).get("/proxy/a%2Fpersons%2F1");
        a.then().statusCode(200);
        assertEquals("/persons/1", received.get("A.path"));
        assertTrue(a.jsonPath().getString("lastName").startsWith("RG{"), "transformed with the rules of A");
    }

    @Test
    @DisplayName("The OpenAPI document lists the enabled servers as the values of the context")
    void openApiDeclaresTheContexts() {
        List<String> contexts = RestAssured.given().accept("application/json").get("/openapi?format=json")
                .then().statusCode(200)
                .extract().jsonPath().getList("paths.find { it.key.startsWith('/proxy/') }.value.get.parameters"
                        + ".find { it.name == 'context' }.schema.enum", String.class);
        assertEquals(List.of("a", "b"), contexts);
    }

    @Test
    @DisplayName("An unknown or disabled server is answered 404")
    void unknownServerIsNotFound() {
        RestAssured.given().get("/proxy/unknown/persons/1").then().statusCode(404);
        RestAssured.given().get("/proxy/off/persons/1").then().statusCode(404);
    }

    private static HttpServer backend(String name, int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", port), 0);
        server.createContext("/", exchange -> {
            received.put(name + ".path", exchange.getRequestURI().getPath());
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (authorization != null) {
                received.put(name + ".authorization", authorization);
            }
            byte[] body = PERSON.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return server;
    }
}
