package com.ubp.rgd.proxy.rest.config;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * The content of {@code proxy.http.config-file} ({@code http_transform_config.json}): the servers proxied
 * under {@code root-context}, each under its own sub-path.
 *
 * @param rootContext the path every proxied server is exposed under, must be {@code /proxy}
 * @param proxies     the proxied servers
 */
@RegisterForReflection
public record HttpProxyConfig(
        @JsonProperty("root-context") String rootContext,
        @JsonProperty("proxies") List<HttpProxyTargetConfig> proxies) {
}
