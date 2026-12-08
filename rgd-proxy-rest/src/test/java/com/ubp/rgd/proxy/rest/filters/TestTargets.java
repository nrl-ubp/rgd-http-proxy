package com.ubp.rgd.proxy.rest.filters;

import com.ubp.rgd.proxy.rest.HttpProxyRegistry;
import com.ubp.rgd.proxy.rest.HttpProxyTarget;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A proxied server mock under {@code /proxy/api}, whose transform configurations the tests stub. */
final class TestTargets {

    /** The path of the server: a request to {@code /proxy/api/persons} is one to {@code /persons} of it. */
    static final String PROXY_PATH = "/proxy/api";

    private TestTargets() {
    }

    static HttpProxyTarget target() {
        HttpProxyTarget target = mock(HttpProxyTarget.class);
        when(target.name()).thenReturn("API");
        when(target.context()).thenReturn("api");
        return target;
    }

    static HttpProxyRegistry registry(HttpProxyTarget target) {
        return HttpProxyRegistry.of(List.of(target));
    }
}
