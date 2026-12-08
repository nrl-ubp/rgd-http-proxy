package com.ubp.rgd.proxy.rest;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.*;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * {@code /proxy/<context>/<path>}: forwards the request to {@code <path>} of the server of {@code <context>},
 * see {@link HttpProxyRegistry}. An unknown or disabled context is answered 404.
 * <p>
 * The server and the forwarded path are read from the decoded request path rather than from the
 * {@code context} and {@code path} parameters: the Swagger UI encodes the slashes of {@code path}
 * ({@code /proxy/wdx1%2Fapi%2Fv1}), which JAX-RS matches as part of {@code context}. Both parameters are
 * declared for the OpenAPI document and the logs only.
 */
@Path(HttpProxyRegistry.ROOT_CONTEXT)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Proxy Resource", description = "Check authz and forward request to the server of the context.")
public class ProxyResource {
    private static final Logger LOG = LoggerFactory.getLogger(ProxyResource.class);

    /** The context of the proxied server, then the path below it: empty or starting with a slash. */
    static final String PROXIED_PATH = "/{context:[^/]+}{path:(/.*)?}";

    static final String CONTEXT_DOC = "The proxied server: its root-path-context in http_transform_config.json.";
    static final String PATH_DOC = "The path forwarded to the server, starting with a slash, e.g. /api/v1/persons/1."
            + " Its slashes may be encoded (%2F), as the Swagger UI does.";

    /**
     * Service implementation of the resource.
     */
    @Inject
    ProxyService proxyService;

    /**
     * The proxied servers.
     */
    @Inject
    HttpProxyRegistry registry;

    /**
     * Prometheus metrics registry.
     */
    @Inject
    MeterRegistry metricsRegistry;

    @GET
    @Path(PROXIED_PATH)
    public Response proxyGet(@Parameter(description = CONTEXT_DOC, example = "persons")
                             @PathParam("context") String context,
                             @Parameter(description = PATH_DOC, example = "/api/v1/persons/1")
                             @PathParam("path") String path,
                             @Context UriInfo uriInfo,
                             @Context HttpHeaders headers) {
        LOG.info("Proxy GET request for {}: {}", context, path);
        Objects.requireNonNull(metricsRegistry.counter("ubp_proxy_counter", Tags.of("name", "get"))).increment();
        return forward("GET", null, uriInfo, headers);
    }

    @POST
    @Path(PROXIED_PATH)
    public Response proxyPost(@Parameter(description = CONTEXT_DOC, example = "persons")
                              @PathParam("context") String context,
                              @Parameter(description = PATH_DOC, example = "/api/v1/persons/1")
                              @PathParam("path") String path,
                              String body,
                              @Context UriInfo uriInfo,
                              @Context HttpHeaders headers) {
        LOG.info("Proxy POST request for {}: {}", context, path);
        Objects.requireNonNull(metricsRegistry.counter("ubp_proxy_counter", Tags.of("name", "post"))).increment();
        return forward("POST", body, uriInfo, headers);
    }

    @PUT
    @Path(PROXIED_PATH)
    public Response proxyPut(@Parameter(description = CONTEXT_DOC, example = "persons")
                             @PathParam("context") String context,
                             @Parameter(description = PATH_DOC, example = "/api/v1/persons/1")
                             @PathParam("path") String path,
                             String body,
                             @Context UriInfo uriInfo,
                             @Context HttpHeaders headers) {
        LOG.info("Proxy PUT request for {}: {}", context, path);
        Objects.requireNonNull(metricsRegistry.counter("ubp_proxy_counter", Tags.of("name", "put"))).increment();
        return forward("PUT", body, uriInfo, headers);
    }

    @DELETE
    @Path(PROXIED_PATH)
    public Response proxyDelete(@Parameter(description = CONTEXT_DOC, example = "persons")
                                @PathParam("context") String context,
                                @Parameter(description = PATH_DOC, example = "/api/v1/persons/1")
                                @PathParam("path") String path,
                                @Context UriInfo uriInfo,
                                @Context HttpHeaders headers) {
        LOG.info("Proxy DELETE request for {}: {}", context, path);
        Objects.requireNonNull(metricsRegistry.counter("ubp_proxy_counter", Tags.of("name", "delete"))).increment();
        return forward("DELETE", null, uriInfo, headers);
    }

    @PATCH
    @Path(PROXIED_PATH)
    public Response proxyPatch(@Parameter(description = CONTEXT_DOC, example = "persons")
                               @PathParam("context") String context,
                                @Parameter(description = PATH_DOC, example = "/api/v1/persons/1")
                                @PathParam("path") String path,
                                String body,
                                @Context UriInfo uriInfo,
                                @Context HttpHeaders headers) {
        LOG.info("Proxy PATCH request for {}: {}", context, path);
        Objects.requireNonNull(metricsRegistry.counter("ubp_proxy_counter", Tags.of("name", "patch"))).increment();
        return forward("PATCH", body, uriInfo, headers);
    }

    private Response forward(String method, String body, UriInfo uriInfo, HttpHeaders headers) {
        // The decoded request path, see the class documentation
        return registry.resolve(uriInfo.getPath())
                .map(request -> proxyService.forwardRequest(request.target(), method, request.path(), body,
                        uriInfo, headers))
                .orElseGet(() -> notFound(uriInfo.getPath()));
    }

    static Response notFound(String requestPath) {
        return Response.status(Response.Status.NOT_FOUND)
                .type(MediaType.TEXT_PLAIN_TYPE)
                .entity(String.format("No proxied server for %s", requestPath))
                .build();
    }
}
