package com.ubp.rgd.proxy.rest;

import com.ubp.rgd.proxy.transform.config.EndPointTransformConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpProxyRegistryTest {

    private static final String DEFAULT_SPN = "HTTP/default.example.com";

    @TempDir
    Path dir;

    @Test
    @DisplayName("Every enabled server is loaded with its own target and transform configuration")
    void loadsEveryEnabledServer() throws IOException {
        Map<String, HttpProxyTarget> targets = HttpProxyRegistry.load(config(validProxies()), DEFAULT_SPN);

        assertEquals(2, targets.size());
        HttpProxyTarget wdx = targets.get("wdx1");
        assertEquals("WDX1", wdx.name());
        assertEquals("https://wdx.example.com:8443/api/v2", wdx.baseUri().toString());
        assertEquals("HTTP/wdx.example.com", wdx.servicePrincipal());

        HttpProxyTarget persons = targets.get("persons");
        assertEquals("http://localhost:37200", persons.baseUri().toString());
        assertEquals(DEFAULT_SPN, persons.servicePrincipal(), "the SPN falls back to the global one");
        assertFalse(targets.containsKey("off"), "a disabled server is not proxied");
    }

    @Test
    @DisplayName("Without a global SPN a server without its own has none")
    void noServicePrincipal() throws IOException {
        Map<String, HttpProxyTarget> targets = HttpProxyRegistry.load(config(validProxies()), null);

        assertNull(targets.get("persons").servicePrincipal());
    }

    @Test
    @DisplayName("Each server is transformed with its own rules, for the same path")
    void rulesArePerServer() throws IOException {
        HttpProxyRegistry registry = HttpProxyRegistry.of(
                HttpProxyRegistry.load(config(validProxies()), DEFAULT_SPN).values());

        EndPointTransformConfig wdx = registry.target("wdx1").orElseThrow()
                .findTransformConfig("GET", "/persons/1", "AFTER");
        EndPointTransformConfig persons = registry.target("persons").orElseThrow()
                .findTransformConfig("GET", "/persons/1", "AFTER");

        assertEquals("WDX1", wdx.getProcessingContextEvidences().get("Target"));
        assertEquals("PERSONS", persons.getProcessingContextEvidences().get("Target"));
        assertNull(registry.target("persons").orElseThrow().findTransformConfig("POST", "/persons/1", "AFTER"));
    }

    @Test
    @DisplayName("A request path is split into its server and the path below it")
    void resolvesRequestPaths() throws IOException {
        HttpProxyRegistry registry = HttpProxyRegistry.of(
                HttpProxyRegistry.load(config(validProxies()), DEFAULT_SPN).values());

        ProxiedRequest request = registry.resolve("/proxy/WDX1/Persons/1").orElseThrow();
        assertEquals("WDX1", request.target().name());
        assertEquals("/Persons/1", request.path(), "the case of the forwarded path is kept");
        assertEquals("", registry.resolve("/proxy/persons").orElseThrow().path());
        assertEquals("/", registry.resolve("/proxy/persons/").orElseThrow().path());

        assertEquals("/persons/1", registry.resolve("//proxy//wdx1///persons//1").orElseThrow().path(),
                "repeated slashes are collapsed");
        assertTrue(registry.resolve("/proxy/unknown/persons").isEmpty());
        assertTrue(registry.resolve("/proxy/off/persons").isEmpty(), "a disabled server is unknown");
        assertTrue(registry.resolve("/transform").isEmpty());
        assertFalse(HttpProxyRegistry.isProxyPath("/proxyfoo/persons"));
        assertTrue(HttpProxyRegistry.isProxyPath("/proxy/unknown"));
    }

    @Test
    @DisplayName("The forwarded URL is the base URI of the server followed by the path")
    void buildsTargetUrls() throws IOException {
        HttpProxyTarget wdx = HttpProxyRegistry.load(config(validProxies()), DEFAULT_SPN).get("wdx1");

        assertEquals("https://wdx.example.com:8443/api/v2/persons/1", wdx.targetUrl("/persons/1"));
        assertEquals("https://wdx.example.com:8443/api/v2", wdx.targetUrl(""));
    }

    @Test
    @DisplayName("An invalid configuration stops the application")
    void rejectsInvalidConfigurations() throws IOException {
        String rules = rules("X");
        assertInvalid("only '/proxy'", "{\"root-context\": \"/api\", \"proxies\": []}");
        assertInvalid("used more than once", proxies(
                proxy("A", "/same", "localhost", 80, rules), proxy("B", "same/", "localhost", 81, rules)));
        assertInvalid("used more than once", proxies(
                proxy("A", "/a", "localhost", 80, rules), proxy("a", "/b", "localhost", 81, rules)));
        assertInvalid("single path segment", proxies(proxy("A", "/a/b", "localhost", 80, rules)));
        assertInvalid("does not exist", proxies(proxy("A", "/a", "localhost", 80, "missing.json")));
        assertInvalid("between 1 and 65535", proxies(proxy("A", "/a", "localhost", 0, rules)));
        assertInvalid("'target-server' is missing", proxies(proxy("A", "/a", " ", 80, rules)));
        assertInvalid("http or https", proxies("""
                {"name": "A", "root-path-context": "/a", "target-scheme": "ftp", "target-server": "localhost",
                 "target-server-port": 21, "target-api-transform-config-file": "%s"}""".formatted(rules)));
        assertThrows(IllegalStateException.class,
                () -> HttpProxyRegistry.load(dir.resolve("absent.json").toString(), null));
    }

    private void assertInvalid(String expected, String json) throws IOException {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> HttpProxyRegistry.load(config(json), DEFAULT_SPN));
        assertTrue(e.getMessage().contains(expected), e.getMessage());
    }

    private String validProxies() throws IOException {
        return proxies("""
                {"name": "WDX1", "root-path-context": "/wdx1/", "target-server": "wdx.example.com",
                 "target-server-port": 8443, "target-base-path": "/api/v2/",
                 "target-service-principal": "HTTP/wdx.example.com", "target-api-transform-config-file": "%s"}"""
                        .formatted(rules("WDX1")),
                proxy("PersonServer", "/persons", "localhost", 37200, rules("PERSONS"))
                        .replace("\"name\"", "\"target-scheme\": \"http\", \"name\""),
                proxy("Off", "/off", "localhost", 1, "not-read.json").replace("\"name\"", "\"enabled\": false, \"name\""));
    }

    private static String proxies(String... proxies) {
        return "{\"root-context\": \"/proxy\", \"proxies\": [" + String.join(",", proxies) + "]}";
    }

    private static String proxy(String name, String context, String server, int port, String rules) {
        return """
                {"name": "%s", "root-path-context": "%s", "target-server": "%s", "target-server-port": %d,
                 "target-api-transform-config-file": "%s"}""".formatted(name, context, server, port, rules);
    }

    /** @return a transform configuration unprotecting {@code GET /persons/<id>} for the given target evidence */
    private String rules(String target) throws IOException {
        Path file = dir.resolve("rules-" + target + ".json");
        Files.writeString(file, """
                [{"endpoint-path": "/persons/\\\\d+", "endpoint-methods": ["GET"], "endpoint-transform-when": "AFTER",
                  "processing-context": {"Action": "Unprotect", "Target": "%s"}}]""".formatted(target));
        return file.toString().replace("\\", "/");
    }

    private String config(String json) throws IOException {
        Path file = Files.createTempFile(dir, "http_transform_config", ".json");
        Files.writeString(file, json);
        assertNotNull(file);
        return file.toString();
    }
}
