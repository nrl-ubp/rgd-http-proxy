package com.ubp.rgd.proxy.rest;

import com.ubp.rgd.proxy.transform.config.EndPointTransformConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A proxied server: where its requests are forwarded and which of them are transformed.
 *
 * @param name                the name of the server, for the logs and the metrics
 * @param context             its sub-path of {@code /proxy}, lower-cased, without slash, e.g. {@code wdx1}
 * @param baseUri             the URI every forwarded path is appended to, without trailing slash,
 *                            e.g. {@code https://wdx.example.com:443/api}
 * @param servicePrincipal    the Kerberos SPN of the server, {@code null} when none is configured
 * @param transformConfigFile where {@code transformConfigs} were read from, for the logs
 * @param transformConfigs    the endpoint transform configuration of the server
 */
public record HttpProxyTarget(String name, String context, URI baseUri, String servicePrincipal,
                              String transformConfigFile, List<EndPointTransformConfig> transformConfigs) {

    private static final Logger LOG = LoggerFactory.getLogger(HttpProxyTarget.class);

    public HttpProxyTarget {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(baseUri, "baseUri");
        transformConfigs = transformConfigs == null ? List.of() : List.copyOf(transformConfigs);
    }

    /**
     * @param path the path of the request below {@code /proxy/<context>}, e.g. {@code /api/v1/persons/1}
     * @return the URL to forward it to, without the query string
     */
    public String targetUrl(String path) {
        if (path == null || path.isEmpty()) {
            return baseUri.toString();
        }
        return baseUri + (path.startsWith("/") ? path : "/" + path);
    }

    /**
     * Get the transform configuration matching an endpoint of this server.
     * <p>
     * WARNING: if more than one configuration matches, the FIRST one is returned. Be sure to have one
     * configuration per method, path and when (BEFORE, AFTER) triplet.
     *
     * @param method the HTTP method of the request
     * @param path   the path of the request below {@code /proxy/<context>}, lower-cased
     * @param when   {@code BEFORE} (request) or {@code AFTER} (response)
     * @return the matching configuration, or {@code null} when nothing has to be transformed
     */
    public EndPointTransformConfig findTransformConfig(String method, String path, String when) {
        List<EndPointTransformConfig> matched = transformConfigs.stream()
                .filter(cfg -> cfg.getEndpointMethods().contains(method.toUpperCase())
                        && Pattern.matches(cfg.getEndpointPath().toLowerCase(), path)
                        && cfg.getEndpointTransformWhen().equalsIgnoreCase(when))
                .toList();

        if (matched.size() > 1) {
            LOG.warn("DUPLICATE endpoint transformation configuration detected for {} {} > {} > {}",
                    name, method, when, path);
            LOG.warn("Using first configuration encountered. You must fix the configuration file: {}",
                    transformConfigFile);
        }
        return matched.isEmpty() ? null : matched.getFirst();
    }
}
