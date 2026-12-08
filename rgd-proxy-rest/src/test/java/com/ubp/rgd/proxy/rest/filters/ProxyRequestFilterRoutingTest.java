package com.ubp.rgd.proxy.rest.filters;

import com.ubp.rgd.proxy.rest.HttpProxyTarget;
import com.ubp.rgd.proxy.rest.secrets.TestSecretsManagers;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ProxyRequestFilterRoutingTest {

    @Test
    @DisplayName("A request to an unknown proxied server is answered 404, before anything is transformed")
    void unknownServerIsNotFound() throws Exception {
        EndPointTransformer transformer = mock(EndPointTransformer.class);
        HttpProxyTarget target = TestTargets.target();
        ProxyRequestFilter filter = new ProxyRequestFilter();
        filter.endpointTransformer = transformer;
        filter.registry = TestTargets.registry(target);
        filter.secretsManagerResolver = TestSecretsManagers.resolver();

        ContainerRequestContext requestContext = mock(ContainerRequestContext.class);
        when(requestContext.getMethod()).thenReturn("POST");
        when(requestContext.getHeaders()).thenReturn(new MultivaluedHashMap<>());
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getPath()).thenReturn("/proxy/unknown/persons");
        when(requestContext.getUriInfo()).thenReturn(uriInfo);

        filter.filter(requestContext);

        ArgumentCaptor<Response> response = ArgumentCaptor.forClass(Response.class);
        verify(requestContext).abortWith(response.capture());
        assertEquals(404, response.getValue().getStatus());
        verify(target, never()).findTransformConfig(anyString(), anyString(), anyString());
        verifyNoInteractions(transformer);
    }
}
