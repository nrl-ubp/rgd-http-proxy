package com.ubp.rgd.proxy.rest;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ubp.rgd.proxy.rest.config.HttpProxyConfig;
import com.ubp.rgd.proxy.rest.config.HttpProxyTargetConfig;
import com.ubp.rgd.proxy.transform.config.EndPointTransformConfig;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The servers proxied under {@value #ROOT_CONTEXT}, read from {@code proxy.http.config-file}
 * ({@code http_transform_config.json}): a request to {@code /proxy/<context>/<path>} is forwarded to
 * {@code <path>} of the server of {@code <context>}, and transformed with the configuration of that server.
 * <p>
 * The file and the transform configuration of every enabled server are read and validated at startup, and
 * any defect stops the application.
 */
@Startup
@ApplicationScoped
public class HttpProxyRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(HttpProxyRegistry.class);

    /** The path every proxied server is exposed under. */
    public static final String ROOT_CONTEXT = "/proxy";

    private static final Pattern CONTEXT = Pattern.compile("[A-Za-z0-9._~-]+");

    @ConfigProperty(name = "proxy.http.config-file", defaultValue = "./config/http_transform_config.json")
    String configFile;

    /** The Kerberos SPN of the servers that do not configure their own. */
    @ConfigProperty(name = "proxy.kerberos.target-service-principal")
    Optional<String> defaultServicePrincipal;

    /** The enabled servers, keyed by their lower-cased context. */
    private Map<String, HttpProxyTarget> targets = Map.of();

    @PostConstruct
    void init() {
        targets = load(configFile, defaultServicePrincipal == null ? null : defaultServicePrincipal.orElse(null));
    }

    /** @return a registry of the given servers, outside CDI */
    public static HttpProxyRegistry of(Collection<HttpProxyTarget> servers) {
        HttpProxyRegistry registry = new HttpProxyRegistry();
        Map<String, HttpProxyTarget> byContext = new LinkedHashMap<>();
        servers.forEach(server -> byContext.put(server.context().toLowerCase(Locale.ROOT), server));
        registry.targets = Map.copyOf(byContext);
        return registry;
    }

    /** @return the enabled servers */
    public Collection<HttpProxyTarget> targets() {
        return targets.values();
    }

    /**
     * @param context the sub-path of {@value #ROOT_CONTEXT}, with or without slashes, any case
     * @return the enabled server of that context
     */
    public Optional<HttpProxyTarget> target(String context) {
        return context == null ? Optional.empty()
                : Optional.ofNullable(targets.get(trimSlashes(context).toLowerCase(Locale.ROOT)));
    }

    /**
     * @param requestPath the path of a request, e.g. {@code /proxy/wdx1/api/v1/persons/1}
     * @return whether it is a path of {@value #ROOT_CONTEXT}, whatever its server
     */
    public static boolean isProxyPath(String requestPath) {
        if (requestPath == null) {
            return false;
        }
        String path = normalize(requestPath).toLowerCase(Locale.ROOT);
        return path.equals(ROOT_CONTEXT) || path.startsWith(ROOT_CONTEXT + "/");
    }

    /**
     * @param requestPath the path of a request
     * @return the path with every run of slashes collapsed into one, {@code null} for {@code null}
     */
    public static String normalize(String requestPath) {
        return requestPath == null ? null : requestPath.replaceAll("/{2,}", "/");
    }

    /**
     * @param requestPath the decoded path of a request, e.g. {@code /proxy/wdx1/api/v1/persons/1}, repeated
     *                    slashes allowed
     * @return the server and the path below its context, e.g. {@code /api/v1/persons/1}; empty when the
     *         path is not one of {@value #ROOT_CONTEXT} or names no enabled server
     */
    public Optional<ProxiedRequest> resolve(String requestPath) {
        requestPath = normalize(requestPath);
        if (!isProxyPath(requestPath)) {
            return Optional.empty();
        }
        String rest = requestPath.substring(ROOT_CONTEXT.length());
        while (rest.startsWith("/")) {
            rest = rest.substring(1);
        }
        int slash = rest.indexOf('/');
        String context = slash < 0 ? rest : rest.substring(0, slash);
        String path = slash < 0 ? "" : rest.substring(slash);
        return target(context).map(server -> new ProxiedRequest(server, path));
    }

    /**
     * Read and validate a configuration file.
     *
     * @param configFile              the {@code http_transform_config.json} file
     * @param defaultServicePrincipal the SPN of the servers that do not configure one, may be {@code null}
     * @return the enabled servers, keyed by their lower-cased context
     * @throws IllegalStateException on any defect
     */
    static Map<String, HttpProxyTarget> load(String configFile, String defaultServicePrincipal) {
        ObjectMapper mapper = new ObjectMapper();
        File file = new File(configFile);
        if (!file.isFile()) {
            throw fail(configFile, "the file does not exist");
        }
        HttpProxyConfig config;
        try {
            config = mapper.readValue(file, HttpProxyConfig.class);
        } catch (IOException e) {
            throw fail(configFile, "the file cannot be read: %s", e.getMessage());
        }

        String rootContext = config.rootContext() == null ? ROOT_CONTEXT : config.rootContext().trim();
        if (!ROOT_CONTEXT.equalsIgnoreCase("/" + trimSlashes(rootContext))) {
            throw fail(configFile, "'root-context' is '%s', only '%s' is supported", rootContext, ROOT_CONTEXT);
        }

        Map<String, HttpProxyTarget> loaded = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        Set<String> contexts = new HashSet<>();
        List<HttpProxyTargetConfig> proxies = config.proxies() == null ? List.of() : config.proxies();
        for (int i = 0; i < proxies.size(); i++) {
            HttpProxyTargetConfig proxy = proxies.get(i);
            if (proxy == null) {
                throw fail(configFile, "proxy #%d is empty", i + 1);
            }
            String name = required(configFile, proxy.name(), "name", "proxy #" + (i + 1));
            if (!names.add(name.toLowerCase(Locale.ROOT))) {
                throw fail(configFile, "the name '%s' is used more than once", name);
            }
            String context = trimSlashes(required(configFile, proxy.rootPathContext(), "root-path-context", name));
            if (!CONTEXT.matcher(context).matches()) {
                throw fail(configFile, "the 'root-path-context' '%s' of %s must be a single path segment",
                        proxy.rootPathContext(), name);
            }
            if (!contexts.add(context.toLowerCase(Locale.ROOT))) {
                throw fail(configFile, "the 'root-path-context' '/%s' is used more than once", context);
            }
            if (!proxy.isEnabled()) {
                LOG.info("HTTP proxy {} ({}/{}) is disabled", name, ROOT_CONTEXT, context);
                continue;
            }

            HttpProxyTarget target = new HttpProxyTarget(name, context.toLowerCase(Locale.ROOT),
                    baseUri(configFile, proxy, name), servicePrincipal(proxy, defaultServicePrincipal),
                    required(configFile, proxy.transformConfigFile(), "target-api-transform-config-file", name),
                    transformConfigs(configFile, proxy.transformConfigFile(), name, mapper));
            loaded.put(target.context(), target);
            LOG.info("HTTP proxy {}: {}/{}/** -> {} (SPN {}), {} endpoint transformation(s) from {}", name,
                    ROOT_CONTEXT, target.context(), target.baseUri(), target.servicePrincipal(),
                    target.transformConfigs().size(), target.transformConfigFile());
        }
        if (loaded.isEmpty()) {
            LOG.warn("No HTTP proxy is enabled in {}: every {}/** request is answered 404", configFile, ROOT_CONTEXT);
        }
        return Map.copyOf(loaded);
    }

    private static URI baseUri(String configFile, HttpProxyTargetConfig proxy, String name) {
        String scheme = proxy.targetScheme() == null || proxy.targetScheme().isBlank()
                ? "https" : proxy.targetScheme().trim().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw fail(configFile, "the 'target-scheme' '%s' of %s must be http or https", proxy.targetScheme(), name);
        }
        String host = required(configFile, proxy.targetServer(), "target-server", name);
        Integer port = proxy.targetServerPort();
        if (port == null || port < 1 || port > 65535) {
            throw fail(configFile, "the 'target-server-port' '%s' of %s must be between 1 and 65535", port, name);
        }
        String basePath = proxy.targetBasePath() == null ? "" : trimSlashes(proxy.targetBasePath());
        try {
            return new URI(scheme, null, host, port, basePath.isEmpty() ? null : "/" + basePath, null, null);
        } catch (URISyntaxException e) {
            throw fail(configFile, "the target of %s is not a valid URL: %s", name, e.getMessage());
        }
    }

    private static String servicePrincipal(HttpProxyTargetConfig proxy, String defaultServicePrincipal) {
        if (proxy.targetServicePrincipal() != null && !proxy.targetServicePrincipal().isBlank()) {
            return proxy.targetServicePrincipal().trim();
        }
        return defaultServicePrincipal == null || defaultServicePrincipal.isBlank() ? null : defaultServicePrincipal.trim();
    }

    private static List<EndPointTransformConfig> transformConfigs(String configFile, String transformConfigFile,
                                                                  String name, ObjectMapper mapper) {
        File file = new File(transformConfigFile.trim());
        if (!file.isFile()) {
            throw fail(configFile, "the transform configuration %s of %s does not exist", transformConfigFile, name);
        }
        try {
            List<EndPointTransformConfig> configs = mapper.readValue(file, new TypeReference<>() { });
            return configs == null ? List.of() : configs;
        } catch (IOException e) {
            throw fail(configFile, "the transform configuration %s of %s cannot be read: %s",
                    transformConfigFile, name, e.getMessage());
        }
    }

    private static String required(String configFile, String value, String key, String owner) {
        if (value == null || value.isBlank()) {
            throw fail(configFile, "'%s' is missing for %s", key, owner);
        }
        return value.trim();
    }

    private static String trimSlashes(String value) {
        String trimmed = value.trim();
        int start = 0;
        int end = trimmed.length();
        while (start < end && trimmed.charAt(start) == '/') {
            start++;
        }
        while (end > start && trimmed.charAt(end - 1) == '/') {
            end--;
        }
        return trimmed.substring(start, end);
    }

    private static IllegalStateException fail(String configFile, String format, Object... args) {
        String message = "Invalid HTTP proxy configuration " + configFile + ": " + String.format(format, args);
        LOG.error(message);
        return new IllegalStateException(message);
    }
}
