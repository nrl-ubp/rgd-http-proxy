package com.ubp.rgd.proxy.filters;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Covers {@link AuthFilter} with the authentication switched off through {@code proxy.prefilter.auth-enabled}:
 * the authentication itself needs a live KDC.
 */
class AuthFilterTest {

    @Test
    void shouldAddTheProxyDebugHeadersOnEveryRequest() throws Exception {
        AuthFilter filter = new AuthFilter();
        filter.preFilterAuthEnabled = "false";
        ContainerRequestContext requestContext = mock(ContainerRequestContext.class);
        MultivaluedMap<String, String> headers = new MultivaluedHashMap<>();
        when(requestContext.getHeaders()).thenReturn(headers);
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getPath()).thenReturn("/proxy/persons/api/v1/persons/1");
        when(requestContext.getUriInfo()).thenReturn(uriInfo);

        filter.filter(requestContext);

        assertTrue(headers.containsKey("X-Proxy-Processed"));
        verify(requestContext, never()).abortWith(any());
    }
}
