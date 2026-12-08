package com.ubp.rgd.proxy.rest;

/**
 * A request to a proxied server.
 *
 * @param target the server, from the {@code /proxy/<context>} part of the request path
 * @param path   the rest of the request path, starting with {@code /}, or empty
 */
public record ProxiedRequest(HttpProxyTarget target, String path) {
}
