package com.ubp.rgd.proxy.rest.config;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * One proxied server of {@code http_transform_config.json}.
 *
 * @param name                    the name of the server, for the logs and the metrics
 * @param rootPathContext         its sub-path of the root context, e.g. {@code /wdx1} for {@code /proxy/wdx1/**}
 * @param enabled                 {@code false} to answer 404 on its sub-path; {@code true} when absent
 * @param targetScheme            {@code http} or {@code https}; {@code https} when absent
 * @param targetServer            the host of the server
 * @param targetServerPort        the port of the server
 * @param targetBasePath          a path prefixed to every forwarded path, e.g. {@code /api}; none when absent
 * @param targetServicePrincipal  the Kerberos SPN of the server; {@code proxy.kerberos.target-service-principal}
 *                                when absent
 * @param transformConfigFile     the endpoint transform configuration of the server
 */
@RegisterForReflection
public record HttpProxyTargetConfig(
        @JsonProperty("name") String name,
        @JsonProperty("root-path-context") String rootPathContext,
        @JsonProperty("enabled") Boolean enabled,
        @JsonProperty("target-scheme") String targetScheme,
        @JsonProperty("target-server") String targetServer,
        @JsonProperty("target-server-port") Integer targetServerPort,
        @JsonProperty("target-base-path") String targetBasePath,
        @JsonProperty("target-service-principal") String targetServicePrincipal,
        @JsonProperty("target-api-transform-config-file") String transformConfigFile) {

    /** @return whether the server is proxied, {@code true} when not configured */
    public boolean isEnabled() {
        return enabled == null || enabled;
    }
}
