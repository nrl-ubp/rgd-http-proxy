package com.ubp.rgd.proxy.rest;

import com.ubp.rgd.proxy.rest.filters.TransformBypass;
import com.ubp.rgd.proxy.rest.secrets.TestSecretsManagers;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProxyServiceHeadersTest {

    @Test
    @DisplayName("The headers meant for the proxy are not forwarded to the proxied server")
    void proxyServiceStripsTheProxyHeaders() {
        ProxyService proxyService = new ProxyService();
        proxyService.secretsManagerHeader = TestSecretsManagers.HEADER;

        MultivaluedMap<String, String> requestHeaders = new MultivaluedHashMap<>();
        requestHeaders.add("x-proxy-jurisdiction", "CH");
        requestHeaders.add(TransformBypass.HEADER_NAME, "true");
        requestHeaders.add("Authorization", "Negotiate abc");
        requestHeaders.add("Accept", "application/json");
        HttpHeaders headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(requestHeaders);
        Invocation.Builder builder = mock(Invocation.Builder.class);

        proxyService.copyHeaders(headers, builder);

        verify(builder).header("Accept", "application/json");
        verify(builder, never()).header(eq("x-proxy-jurisdiction"), anyString());
        verify(builder, never()).header(eq(TransformBypass.HEADER_NAME), anyString());
        verify(builder, never()).header(eq("Authorization"), anyString());
    }
}
