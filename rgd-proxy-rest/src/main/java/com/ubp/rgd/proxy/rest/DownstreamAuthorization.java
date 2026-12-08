package com.ubp.rgd.proxy.rest;

/**
 * Computes the {@code Authorization} header the proxy sends to a proxied server.
 * <p>
 * Every proxied server uses the same authentication scheme; only its Kerberos service principal differs.
 * The application provides the implementation (Kerberos ticket of the caller, constrained delegation...);
 * without one, {@link PassThroughDownstreamAuthorization} forwards the inbound header unchanged.
 */
public interface DownstreamAuthorization {

    /**
     * @param inboundAuthorization    the {@code Authorization} header of the inbound request, {@code null} when absent
     * @param targetServicePrincipal  the Kerberos SPN of the proxied server, {@code null} when none is configured
     * @return the {@code Authorization} header to send to the proxied server, {@code null} for none
     */
    String resolve(String inboundAuthorization, String targetServicePrincipal);
}
