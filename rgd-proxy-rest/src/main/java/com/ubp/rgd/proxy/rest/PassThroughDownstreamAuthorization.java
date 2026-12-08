package com.ubp.rgd.proxy.rest;

import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;

/** Forwards the inbound {@code Authorization} header unchanged, unless the application provides its own. */
@DefaultBean
@ApplicationScoped
public class PassThroughDownstreamAuthorization implements DownstreamAuthorization {

    @Override
    public String resolve(String inboundAuthorization, String targetServicePrincipal) {
        return inboundAuthorization;
    }
}
