package com.ubp.rgd.proxy.rest;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProxyResourceTest {

    private final HttpProxyTarget echo = new HttpProxyTarget("Echo", "echo", URI.create("http://localhost:1"),
            null, "rules.json", List.of());
    private final HttpHeaders headers = mock(HttpHeaders.class);
    private final UriInfo uriInfo = mock(UriInfo.class);
    private ProxyResource resource;

    @BeforeEach
    void setUp() {
        resource = new ProxyResource();
        resource.registry = HttpProxyRegistry.of(List.of(echo));
        resource.proxyService = mock(ProxyService.class);
        resource.metricsRegistry = new SimpleMeterRegistry();
    }

    @Test
    @DisplayName("The encoded slashes of the Swagger UI are routed like real ones")
    void encodedSlashesAreRoutedOnTheDecodedPath() {
        // GET /proxy/echo%2Fopenapi%2Fv1: JAX-RS matches the whole as the context, the decoded path is right
        when(uriInfo.getPath()).thenReturn("/proxy/echo/openapi/v1");

        resource.proxyGet("echo/openapi/v1", "", uriInfo, headers);

        verify(resource.proxyService).forwardRequest(echo, "GET", "/openapi/v1", null, uriInfo, headers);
    }

    @Test
    @DisplayName("Repeated slashes are collapsed in the forwarded path")
    void repeatedSlashesAreCollapsed() {
        // GET /proxy/echo/%2Fopenapi%2Fv1
        when(uriInfo.getPath()).thenReturn("/proxy/echo//openapi/v1");

        resource.proxyPost("echo", "//openapi/v1", "{}", uriInfo, headers);

        verify(resource.proxyService).forwardRequest(echo, "POST", "/openapi/v1", "{}", uriInfo, headers);
    }

    @Test
    @DisplayName("An unknown server is answered 404")
    void unknownServerIsNotFound() {
        when(uriInfo.getPath()).thenReturn("/proxy/unknown/openapi/v1");

        Response response = resource.proxyGet("unknown", "/openapi/v1", uriInfo, headers);

        assertEquals(404, response.getStatus());
        verify(resource.proxyService, never()).forwardRequest(any(), any(), any(), any(), any(), any());
    }
}
