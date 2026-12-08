package com.ubp.rgd.proxy.rest.filters;

import com.ubp.rgd.proxy.rest.HttpProxyRegistry;
import com.ubp.rgd.proxy.rest.ProxiedRequest;
import com.ubp.rgd.proxy.rest.secrets.SecretsManagerResolver;
import com.ubp.rgd.proxy.rest.secrets.UnknownSecretsManagerException;
import com.ubp.rgd.proxy.transform.config.EndPointTransformConfig;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import com.ubp.rgd.proxy.transform.TransformException;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Transforms the responses of the proxied servers ({@code /proxy/<context>/**}) with the AFTER endpoint
 * configurations of the server of the request, see {@link HttpProxyRegistry}.
 * Please note that there is no authorization management here since we trust the caller to apply restrictions
 * on the data being traversed by this proxy.
 */
@Provider
public class ProxyResponseFilter implements ContainerResponseFilter {
    private static final Logger LOG = LoggerFactory.getLogger(ProxyResponseFilter.class);

    @Inject
    EndPointTransformer endPointTransformer;

    /**
     * The proxied servers and their transform configurations.
     */
    @Inject
    HttpProxyRegistry registry;

    /**
     * Selects the RPS secrets manager when {@link ProxyRequestFilter} has not already done it.
     */
    @Inject
    SecretsManagerResolver secretsManagerResolver;

    /**
     * Whether a caller is allowed to skip the RPS transformation with the
     * {@value TransformBypass#HEADER_NAME} header. A request asking for a bypass while this is disabled
     * has already been rejected by {@link ProxyRequestFilter}; the property is read here as well so that both
     * filters stay independently correct.
     */
    @ConfigProperty(name = "proxy.transform.allow-ignore-header", defaultValue = "true")
    boolean allowIgnoreTransformHeader;

    @Override
    public void filter(ContainerRequestContext requestContext, ContainerResponseContext responseContext) {
        LOG.info("POST-FILTER: {} {}",
                requestContext.getMethod(),
                requestContext.getUriInfo().getPath());

        if (responseContext.getStatus() < 200 || responseContext.getStatus() > 299) {
            LOG.warn("Will not transform response since response code is not OK (only 2xx codes are accepted)");
            return;
        }

        String requestPath = HttpProxyRegistry.normalize(requestContext.getUriInfo().getPath());

        // if request is not a sub path of the proxy path
        Optional<ProxiedRequest> proxied = registry.resolve(requestPath);
        if (proxied.isEmpty()) {
            LOG.info("POST-FILTER: Not a proxied server path. Skipping filtering.");
            return;
        }

        String proxyUrlPath = proxied.get().path().toLowerCase();

        // the caller may have asked for the payloads to be returned without any RPS transformation
        if (allowIgnoreTransformHeader && TransformBypass.isRequested(requestContext)) {
            LOG.info("POST filter: {} is set, returning {} > {} without any transformation.",
                    TransformBypass.HEADER_NAME, requestContext.getMethod(), requestPath);
            // echo the header so that the caller can tell the payload was left untransformed
            responseContext.getHeaders().putSingle(TransformBypass.HEADER_NAME, "true");
            return;
        }

        LOG.info("POST filter: Comparing if we need to transform url path: AFTER: {} {} > {}",
                proxied.get().target().name(), requestContext.getMethod(), proxyUrlPath);
        EndPointTransformConfig cfg = proxied.get().target()
                .findTransformConfig(requestContext.getMethod(), proxyUrlPath, "AFTER");
        if (cfg != null) {
            LOG.info("POST filter: Transforming {} > {}", requestContext.getMethod(), requestContext.getUriInfo().getPath());

            UUID secretsManager;
            try {
                secretsManager = secretsManagerOf(requestContext);
            } catch (UnknownSecretsManagerException e) {
                LOG.error("POST filter: {}", e.getMessage());
                responseContext.setStatus(Response.Status.BAD_REQUEST.getStatusCode());
                responseContext.setEntity(e.getResponse().getEntity());
                return;
            }

            try {
                // entity of the response can be transformed
                String responseJson = responseContext.getEntity().toString();

                // headers may also be transformed
                // jakarta inconsistency between request and response headers that should be String in both cases ?
                MultivaluedMap<String, Object> responseHeaders = responseContext.getHeaders();
                MultivaluedMap<String, String> responseHeadersStr = new MultivaluedHashMap<>(responseHeaders.size());
                responseHeaders.keySet().forEach(header -> {
                    List<String> strValues = responseHeaders.get(header).stream().map(Object::toString).toList();
                    responseHeadersStr.put(header, strValues);
                });

                // we can also transform the values of the query parameters, this make little sense here since we should
                // transform the request parameters BEFORE the request is performed by proxy-ied REST api.
                // anyway, this is possible to do so here minimizing the configuration
                MultivaluedMap<String, String> requestParams = requestContext.getUriInfo().getQueryParameters();

                // perform actual transform
                String finalJson = endPointTransformer.transform(responseJson, responseHeadersStr, requestParams, cfg, secretsManager);

                // replacing the transformed values in the response
                responseContext.setEntity(finalJson);

            } catch (TransformException e) {
                LOG.error("POST filter: Cannot transform response to tokenizer.", e);
                responseContext.setStatus(Response.Status.INTERNAL_SERVER_ERROR.getStatusCode());
                responseContext.setEntity(e.getMessage());
            }
        } else {
            LOG.info("POST filter: No need to transform: {} > {}", requestContext.getMethod(), requestContext.getUriInfo().getPath());
        }
    }

    /**
     * @return the secrets manager {@link ProxyRequestFilter} resolved for this request, or a fresh resolution
     *         when it did not run
     * @throws UnknownSecretsManagerException when the header names an unknown secrets manager
     */
    private UUID secretsManagerOf(ContainerRequestContext requestContext) {
        Object resolved = requestContext.getProperty(SecretsManagerResolver.REQUEST_PROPERTY);
        if (resolved instanceof UUID uuid) {
            return uuid;
        }
        return secretsManagerResolver.resolve(requestContext);
    }
}
