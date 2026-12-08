package com.ubp.rgd.proxy.rest;

import com.ubp.rgd.proxy.rest.filters.TransformBypass;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.jboss.resteasy.reactive.client.impl.ClientBuilderImpl;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.Map;

/**
 * Forwards the requests of {@code /proxy/<context>/**} to the server of their context, see
 * {@link HttpProxyRegistry}.
 * <p>
 * The outbound HTTPS client is configured by {@code proxy.ssl.*}: {@code trust-all} turns the certificate
 * and hostname validation off; otherwise the servers are trusted through {@code truststore.path}, or the
 * default JVM trust when that file does not exist. {@code keystore.path}, when the file exists, holds the
 * client certificate sent to the servers. It is built at startup, and a store that cannot be loaded
 * stops the application.
 */
@Startup
@ApplicationScoped
public class ProxyService {

    private static final Logger LOG = LoggerFactory.getLogger(ProxyService.class);

    @ConfigProperty(name = "proxy.ssl.trust-all", defaultValue = "true")
    boolean trustAllCertificates;

    @ConfigProperty(name = "proxy.ssl.keystore.path", defaultValue = "./config/certs/client-keystore.p12")
    String keystorePath;

    @ConfigProperty(name = "proxy.ssl.keystore.password", defaultValue = "changeit")
    String keystorePassword;

    @ConfigProperty(name = "proxy.ssl.keystore.type", defaultValue = "PKCS12")
    String keystoreType;

    @ConfigProperty(name = "proxy.ssl.truststore.path", defaultValue = "./config/certs/client-truststore.p12")
    String truststorePath;

    @ConfigProperty(name = "proxy.ssl.truststore.password", defaultValue = "changeit")
    String truststorePassword;

    @ConfigProperty(name = "proxy.ssl.truststore.type", defaultValue = "PKCS12")
    String truststoreType;

    /** Header selecting the RPS secrets manager: meant for the proxy only, never forwarded. */
    @ConfigProperty(name = "proxy.transform.http-secrets-manager-header", defaultValue = "X-Proxy-Jurisdiction")
    String secretsManagerHeader;

    /**
     * Prometheus metrics registry.
     */
    @Inject
    MeterRegistry metricsRegistry;

    /**
     * Computes the Authorization header sent to the proxied servers.
     */
    @Inject
    DownstreamAuthorization downstreamAuthorization;

    private Client client;

    /**
     * Per-endpoint (proxied server + method + path) forward-duration aggregates, exposed through the
     * {@code ubp_proxy_forward} gauges (stat = min|max|avg). Keyed by "proxy METHOD path".
     */
    private final ConcurrentHashMap<String, DurationStats> forwardDurationStats = new ConcurrentHashMap<>();

    /** Builds the outbound client once the configuration is injected. */
    @PostConstruct
    void init() {
        client = createHttpsClient();
    }

    @PreDestroy
    void close() {
        if (client != null) {
            client.close();
        }
    }

    /**
     * @return the outbound client configured by {@code proxy.ssl.*}
     * @throws IllegalStateException when a configured store cannot be loaded
     */
    Client createHttpsClient() {
        // The Quarkus REST client supports neither SSLContext nor HostnameVerifier: it has its own TLS switches.
        ClientBuilder jaxrsBuilder = ClientBuilder.newBuilder();
        if (!(jaxrsBuilder instanceof ClientBuilderImpl builder)) {
            throw new IllegalStateException("proxy.ssl.* need the Quarkus REST client, not "
                    + jaxrsBuilder.getClass().getName());
        }

        if (trustAllCertificates) {
            LOG.warn("WARNING: SSL certificate and hostname validation of the proxied servers is disabled"
                    + " (proxy.ssl.trust-all=true).");
            builder.trustAll(true).verifyHost(false);
        } else {
            KeyStore trustStore = loadKeyStoreIfPresent(truststorePath, truststorePassword, truststoreType,
                    "proxy.ssl.truststore.path");
            if (trustStore != null) {
                builder.trustStore(trustStore, truststorePassword.toCharArray());
                LOG.info("Proxied servers trusted through {}", truststorePath);
            } else {
                LOG.info("No truststore {}: the proxied servers are trusted through the default JVM trust (cacerts)",
                        truststorePath);
            }
        }

        KeyStore keyStore = loadKeyStoreIfPresent(keystorePath, keystorePassword, keystoreType,
                "proxy.ssl.keystore.path");
        if (keyStore != null) {
            builder.keyStore(keyStore, keystorePassword.toCharArray());
            LOG.info("Client certificate for the proxied servers loaded from {}", keystorePath);
        } else {
            LOG.info("No keystore {}: no client certificate is sent to the proxied servers", keystorePath);
        }

        return builder.build();
    }

    /**
     * @return the store, or {@code null} when no file is configured or the file does not exist
     * @throws IllegalStateException when the file exists but cannot be loaded
     */
    static KeyStore loadKeyStoreIfPresent(String path, String password, String type, String property) {
        if (path == null || path.isBlank() || !new File(path).isFile()) {
            return null;
        }
        try (FileInputStream fis = new FileInputStream(path)) {
            KeyStore keyStore = KeyStore.getInstance(type);
            keyStore.load(fis, password == null ? null : password.toCharArray());
            return keyStore;
        } catch (Exception e) {
            throw new IllegalStateException(String.format("Cannot load %s %s (type %s): %s",
                    property, path, type, e.getMessage()), e);
        }
    }

    /**
     * @param target  the proxied server
     * @param method  the HTTP method
     * @param path    the path of the request below {@code /proxy/<context>}
     * @param body    the body of the request, {@code null} for none
     * @param uriInfo the inbound request, for its query parameters
     * @param headers the inbound request headers
     * @return the response of the proxied server, or a 502 when it cannot be reached
     */
    public Response forwardRequest(HttpProxyTarget target, String method, String path, String body,
                                   UriInfo uriInfo, HttpHeaders headers) {
        try {
            // Build target URL
            String targetUrl = target.targetUrl(path);
            LOG.info("Forwarding {} request to {}: {}", method, target.name(), targetUrl);

            WebTarget webTarget = client.target(targetUrl);

            // Add request parameters
            for (Map.Entry<String, List<String>> param : uriInfo.getQueryParameters().entrySet()) {
                for (String value : param.getValue()) {
                    webTarget = webTarget.queryParam(param.getKey(), value);
                }
            }

            // Prepare the request
            var requestBuilder = webTarget.request();

            // Copy headers (system headers filtered out)
            copyHeaders(headers, requestBuilder);

            // Resolve and set the downstream Authorization header explicitly (the inbound
            // Authorization header is excluded from copyHeaders so we fully control it here).
            String downstreamAuth = downstreamAuthorization.resolve(headers.getHeaderString("Authorization"),
                    target.servicePrincipal());
            if (downstreamAuth != null) {
                requestBuilder.header("Authorization", downstreamAuth);
            }

            long startTime = System.currentTimeMillis();

            // Execute request ising indicated method and body
            Response response = executeRequest(method, requestBuilder, body);

            long duration = System.currentTimeMillis() - startTime;

            // Record per-endpoint (proxy + method + path) duration for the ubp_proxy_forward metrics.
            recordForwardDuration(target.name(), method, path, duration);

            LOG.info("Forwarded request took {} ms with return code: {} - {}", duration, response.getStatusInfo().getStatusCode(), response.getStatusInfo().getReasonPhrase());

            // Now build the proxy response
            return buildProxyResponse(response);

        } catch (Exception e) {
            LOG.error("Erreur lors du proxy de la requÃƒÂªte {} {} {}", target.name(), method, path, e);
            return Response.status(Response.Status.BAD_GATEWAY)
                    .entity("Erreur du proxy: " + e.getMessage())
                    .build();
        }
    }

    void copyHeaders(HttpHeaders headers,
                     jakarta.ws.rs.client.Invocation.Builder requestBuilder) {

        // Headers a exclure du proxy
        // "authorization" is excluded here because the downstream Authorization header is set
        // explicitly by the DownstreamAuthorization (basic-auth client-to-service ticket,
        // Kerberos delegation, or pass-through).
        List<String> excludedHeaders = List.of(
                "host", "content-length", "connection", "transfer-encoding",
                "authorization", "x-proxy-processed", "x-proxy-timestamp",
                TransformBypass.HEADER_NAME.toLowerCase(),
                Objects.requireNonNullElse(secretsManagerHeader, "X-Proxy-Jurisdiction").toLowerCase()
        );

        for (Map.Entry<String, List<String>> header : headers.getRequestHeaders().entrySet()) {
            String headerName = header.getKey().toLowerCase();

            if (!excludedHeaders.contains(headerName)) {
                for (String value : header.getValue()) {
                    requestBuilder.header(header.getKey(), value);
                }
            }
        }
    }

    protected Response executeRequest(String method,
                                    jakarta.ws.rs.client.Invocation.Builder requestBuilder,
                                    String body) {
        return switch (method.toUpperCase()) {
            case "GET" -> requestBuilder.get();
            case "POST" -> requestBuilder.post(body != null ? Entity.json(body) : Entity.json(""));
            case "PUT" -> requestBuilder.put(body != null ? Entity.json(body) : Entity.json(""));
            case "DELETE" -> requestBuilder.delete();
            case "HEAD" -> requestBuilder.head();
            case "OPTIONS" -> requestBuilder.options();
            case "PATCH" -> requestBuilder.method("PATCH", body != null ? Entity.json(body) : Entity.json(""));
            default -> throw new IllegalArgumentException("Unsupported HTTP method: " + method);
        };
    }

    private Response buildProxyResponse(Response originalResponse) {
        try {
            // Read the downstream body as raw bytes and decompress it if it is gzip-encoded.
            // The proxy always emits an uncompressed body to the client (see copyResponseHeaders,
            // which drops the stale Content-Encoding header), which also lets the ProxyResponseFilter
            // AFTER-tokenization operate on readable text.
            byte[] rawBytes = originalResponse.readEntity(byte[].class);
            byte[] bodyBytes = gunzipIfNeeded(rawBytes);
            String responseBody = bodyBytes == null ? "" : new String(bodyBytes, StandardCharsets.UTF_8);

            // log response body for debug if not SUCCESS family
            if (originalResponse.getStatusInfo().getFamily() != Response.Status.Family.SUCCESSFUL) {
                LOG.debug("Forwarded request failed: {} - {}.\n{}",
                        originalResponse.getStatus(),
                        originalResponse.getStatusInfo().getReasonPhrase(),
                        responseBody);
            }

            // Build the new response
            Response.ResponseBuilder responseBuilder = Response
                    .status(originalResponse.getStatus())
                    .entity(responseBody);

            // Copy response headers while filtering some to align with eg content encoding
            copyResponseHeaders(originalResponse, responseBuilder);

            return responseBuilder.build();

        } catch (Exception e) {
            LOG.error("Error while building proxy response: {}", e.getMessage(), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity(String.format("Error while building proxy response: %s", e.getMessage()))
                    .build();
        }
    }

    /**
     * Decompress the given bytes when they are GZIP-encoded, otherwise return them unchanged.
     * <p>
     * Detection relies on the GZIP magic number ({@code 0x1f 0x8b}) rather than the
     * {@code Content-Encoding} header, so it works whether or not the underlying HTTP client already
     * decoded the stream (avoiding a double-decompression).
     *
     * @param data the raw response body bytes (may be null)
     * @return the decompressed bytes if gzip-encoded, otherwise the original bytes
     */
    static byte[] gunzipIfNeeded(byte[] data) {
        if (data == null || data.length < 2) {
            return data;
        }

        boolean isGzip = (data[0] == (byte) 0x1f) && (data[1] == (byte) 0x8b);
        if (!isGzip) {
            return data;
        }

        try (GZIPInputStream gzipStream = new GZIPInputStream(new ByteArrayInputStream(data));
             ByteArrayOutputStream out = new ByteArrayOutputStream(data.length * 2)) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = gzipStream.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (Exception e) {
            LOG.warn("Failed to gunzip response body; returning raw bytes.", e);
            return data;
        }
    }

    private void copyResponseHeaders(Response originalResponse,
                                     Response.ResponseBuilder responseBuilder) {

        // Headers ÃƒÂ  exclure.
        // "content-encoding" is dropped because the proxy always emits an uncompressed body
        // (see buildProxyResponse / gunzipIfNeeded); advertising gzip would break the client.
        List<String> excludedHeaders = List.of(
                "content-length", "transfer-encoding", "connection", "content-encoding"
        );

        for (Map.Entry<String, List<Object>> header : originalResponse.getHeaders().entrySet()) {
            String headerName = header.getKey().toLowerCase();

            if (!excludedHeaders.contains(headerName)) {
                for (Object value : header.getValue()) {
                    responseBuilder.header(header.getKey(), value);
                }
            }
        }
    }

    /**
     * Record a forward-request duration for the given proxied server, HTTP method and (query-string-free)
     * path, and expose it through the {@code ubp_proxy_forward} gauges.
     * <p>
     * On the first call for a (proxy, method, path) key, three gauges are registered under the same name
     * {@code ubp_proxy_forward}, differentiated by the {@code stat} tag ({@code min}, {@code max},
     * {@code avg}) and both bound to the same {@link DurationStats}; subsequent calls only update
     * the aggregate, which the gauges reflect automatically.
     *
     * @param proxy the name of the proxied server
     * @param method the HTTP method (GET, POST, ...)
     * @param path the proxified path below {@code /proxy/<context>}, without the query string
     * @param durationMs the forward duration in milliseconds
     */
    void recordForwardDuration(String proxy, String method, String path, long durationMs) {
        String key = proxy + " " + method + " " + path;
        DurationStats stats = forwardDurationStats.computeIfAbsent(key, k -> {
            DurationStats created = new DurationStats();
            Tags baseTags = Tags.of("proxy", proxy, "method", method, "uri", path);
            metricsRegistry.gauge("ubp_proxy_forward", baseTags.and("stat", "min"), created, DurationStats::getMin);
            metricsRegistry.gauge("ubp_proxy_forward", baseTags.and("stat", "max"), created, DurationStats::getMax);
            metricsRegistry.gauge("ubp_proxy_forward", baseTags.and("stat", "avg"), created, DurationStats::getAvg);
            return created;
        });
        stats.record(durationMs);
    }

    /**
     * Thread-safe accumulator of forward-request durations (milliseconds) tracking the minimum,
     * maximum, count and running sum, from which the average is derived. All values are 0 until the
     * first duration is recorded.
     */
    static final class DurationStats {
        private long min = 0;
        private long max = 0;
        private long count = 0;
        private long sum = 0;

        synchronized void record(long durationMs) {
            if (count == 0) {
                min = durationMs;
                max = durationMs;
            } else {
                if (durationMs < min) {
                    min = durationMs;
                }
                if (durationMs > max) {
                    max = durationMs;
                }
            }
            count++;
            sum += durationMs;
        }

        synchronized double getMin() {
            return min;
        }

        synchronized double getMax() {
            return max;
        }

        synchronized double getAvg() {
            return count == 0 ? 0.0 : (double) sum / count;
        }
    }
}
