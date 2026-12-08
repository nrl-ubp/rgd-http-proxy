package com.ubp.rgd.proxy.rest.filters;

import com.ubp.rgd.proxy.rest.HttpProxyRegistry;
import com.ubp.rgd.proxy.rest.ProxiedRequest;
import com.ubp.rgd.proxy.rest.secrets.SecretsManagerResolver;
import com.ubp.rgd.proxy.rest.secrets.UnknownSecretsManagerException;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import com.ubp.rgd.proxy.transform.TransformException;
import com.ubp.rgd.proxy.transform.config.EndPointTransformConfig;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;

/**
 * Transforms the requests to the proxied servers ({@code /proxy/<context>/**}) with the BEFORE endpoint
 * configurations of the server of the request, see {@link HttpProxyRegistry}, before they are forwarded.
 * <p>
 * It runs after the authentication of the application (priority {@code USER}, the default): an
 * unauthenticated request never gets here.
 */
@Provider
public class ProxyRequestFilter implements ContainerRequestFilter {

    private static final Logger LOG = LoggerFactory.getLogger(ProxyRequestFilter.class);

    /** The largest request body accepted, in bytes. */
    static final long MAX_CONTENT_LENGTH = 10_000_000;

    /**
     * Whether a caller is allowed to skip the RPS transformation with the
     * {@value TransformBypass#HEADER_NAME} header.
     */
    @ConfigProperty(name = "proxy.transform.allow-ignore-header", defaultValue = "true")
    boolean allowIgnoreTransformHeader;

    /**
     * Endpoint transformer bean to transform payload depending of the request method and path
     */
    @Inject
    EndPointTransformer endpointTransformer;

    /**
     * The proxied servers and their transform configurations.
     */
    @Inject
    HttpProxyRegistry registry;

    /**
     * Selects the RPS secrets manager from the request header.
     */
    @Inject
    SecretsManagerResolver secretsManagerResolver;

    @Override
    public void filter(ContainerRequestContext requestContext) throws IOException {
        String requestPath = HttpProxyRegistry.normalize(requestContext.getUriInfo().getPath());

        // if request is not a sub path of the proxy path then do nothing
        if (!HttpProxyRegistry.isProxyPath(requestPath)) {
            LOG.info("PRE-FILTER: Not the proxied path. Skipping filtering.");
            return;
        }

        Optional<ProxiedRequest> proxied = registry.resolve(requestPath);
        if (proxied.isEmpty()) {
            LOG.warn("PRE-FILTER: No proxied server for {}", requestPath);
            requestContext.abortWith(Response.status(Response.Status.NOT_FOUND)
                    .type(MediaType.TEXT_PLAIN_TYPE)
                    .entity(String.format("No proxied server for %s", requestPath))
                    .build());
            return;
        }
        String targetName = proxied.get().target().name();

        // Personalized validation, eg authZ or any business related validation can occur in this method
        if (!validateRequest(requestContext)) {
            return;
        }

        // a caller may ask for the payloads to be forwarded without any RPS transformation
        if (!allowIgnoreTransformHeader && TransformBypass.isPresent(requestContext)) {
            LOG.warn("PRE-FILTER: {} was sent while the transform bypass is disabled by configuration."
                    + " See the proxy.transform.allow-ignore-header property.", TransformBypass.HEADER_NAME);
            requestContext.abortWith(Response.status(Response.Status.FORBIDDEN)
                    .entity(String.format("The %s header is not allowed on this proxy.",
                            TransformBypass.HEADER_NAME))
                    .build());
            return;
        }

        if (TransformBypass.isRequested(requestContext)) {
            LOG.info("PRE-FILTER: {} is set, forwarding {} > {} without any transformation.",
                    TransformBypass.HEADER_NAME, requestContext.getMethod(), requestPath);
            return;
        }

        // Resolved even when nothing is transformed BEFORE: an unknown value must never reach the
        // proxied API, whose response may have to be transformed AFTER with that secrets manager.
        UUID secretsManager;
        try {
            secretsManager = secretsManagerResolver.resolve(requestContext);
        } catch (UnknownSecretsManagerException e) {
            requestContext.abortWith(e.getResponse());
            return;
        }
        requestContext.setProperty(SecretsManagerResolver.REQUEST_PROPERTY, secretsManager);

        // now check if we should transform payload BEFORE invoking proxified target url
        String proxyUrlPath = proxied.get().path().toLowerCase();
        LOG.info("PRE-FILTER: Comparing if we need to transform url path: BEFORE: {} {} > {}",
                targetName, requestContext.getMethod(), proxyUrlPath);
        EndPointTransformConfig cfg = proxied.get().target()
                .findTransformConfig(requestContext.getMethod(), proxyUrlPath, "BEFORE");
        if (cfg == null) {
            LOG.info("PRE-FILTER: No need to transform: {} > {}", requestContext.getMethod(), requestPath);
            return;
        }

        LOG.info("PRE-FILTER: Transforming {} {} > {}", targetName, requestContext.getMethod(), requestPath);
        try {
            InputStream is = requestContext.getEntityStream();
            String originalBody = new String(is.readAllBytes(), StandardCharsets.UTF_8);

            // TODO can we have a pre filter without transforming the body?
            if (originalBody.isEmpty()) {
                throw new TransformException(String.format("Cannot transform BEFORE: %s : %s. Request's body is empty.",
                        requestContext.getMethod(), proxyUrlPath));
            }

            // request headers to transform
            MultivaluedMap<String, String> requestHeaders = requestContext.getHeaders();

            // we can also transform the values of the query parameters
            MultivaluedMap<String, String> requestParams = requestContext.getUriInfo().getQueryParameters();

            // perform actual transformation
            String finalJson = endpointTransformer.transform(originalBody, requestHeaders, requestParams, cfg, secretsManager);

            InputStream modifiedInputStream = new ByteArrayInputStream(finalJson.getBytes(StandardCharsets.UTF_8));
            requestContext.setEntityStream(modifiedInputStream);
        } catch (TransformException e) {
            LOG.error("PRE-FILTER: Cannot transform response to tokenizer.", e);
            requestContext.abortWith(Response.status(500).entity(e.getMessage()).build());
        }
    }

    /**
     * Validate the request, for instance filtering user agents or checking that the content length is
     * acceptable. If anything goes wrong then the request context is aborted.
     *
     * @param requestContext the container request context to validate
     * @return {@code false} when the request has been aborted
     */
    private boolean validateRequest(ContainerRequestContext requestContext) {
        String userAgent = requestContext.getHeaderString("User-Agent");
        if (userAgent != null && userAgent.toLowerCase().contains("bot")) {
            LOG.warn("Suspicious request (bot): {}", userAgent);
        }

        String contentLength = requestContext.getHeaderString("Content-Length");
        if (contentLength != null) {
            try {
                long length = Long.parseLong(contentLength);
                if (length > MAX_CONTENT_LENGTH) {
                    LOG.warn("Request with too large body contents: {} bytes", length);
                    requestContext.abortWith(
                            Response.status(Response.Status.REQUEST_ENTITY_TOO_LARGE)
                                    .entity("Too large entity size")
                                    .build()
                    );
                    return false;
                }
            } catch (NumberFormatException e) {
                LOG.warn("Content-Length is invalid: {}", contentLength);
            }
        }
        return true;
    }
}
