package com.ubp.rgd.proxy.rest;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.*;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * {@code /proxy/<context>/<path>}: forwards the request to {@code <path>} of the server of {@code <context>},
 * see {@link HttpProxyRegistry}. An unknown or disabled context is answered 404.
 */
@Path(HttpProxyRegistry.ROOT_CONTEXT)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Proxy Resource", description = "Check authz and forward request to the server of the context.")
public class ProxyResource {
    private static final Logger LOG = LoggerFactory.getLogger(ProxyResource.class);

    /** The context of the proxied server, then the path below it: empty or starting with a slash. */
    static final String PROXIED_PATH = "/{context:[^/]+}{path:(/.*)?}";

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
    public Response proxyGet(@PathParam("context") String context,
                             @PathParam("path") String path,
                             @Context UriInfo uriInfo,
                             @Context HttpHeaders headers) {
        LOG.info("Proxy GET request for {}: {}", context, path);
        Objects.requireNonNull(metricsRegistry.counter("ubp_proxy_counter", Tags.of("name", "get"))).increment();
        return forward(context, "GET", path, null, uriInfo, headers);
    }

    @POST
    @Path(PROXIED_PATH)
    public Response proxyPost(@PathParam("context") String context,
                              @PathParam("path") String path,
                              String body,
                              @Context UriInfo uriInfo,
                              @Context HttpHeaders headers) {
        LOG.info("Proxy POST request for {}: {}", context, path);
        Objects.requireNonNull(metricsRegistry.counter("ubp_proxy_counter", Tags.of("name", "post"))).increment();
        return forward(context, "POST", path, body, uriInfo, headers);
    }

    @PUT
    @Path(PROXIED_PATH)
    public Response proxyPut(@PathParam("context") String context,
                             @PathParam("path") String path,
                             String body,
                             @Context UriInfo uriInfo,
                             @Context HttpHeaders headers) {
        LOG.info("Proxy PUT request for {}: {}", context, path);
        Objects.requireNonNull(metricsRegistry.counter("ubp_proxy_counter", Tags.of("name", "put"))).increment();
        return forward(context, "PUT", path, body, uriInfo, headers);
    }

    @DELETE
    @Path(PROXIED_PATH)
    public Response proxyDelete(@PathParam("context") String context,
                                @PathParam("path") String path,
                                @Context UriInfo uriInfo,
                                @Context HttpHeaders headers) {
        LOG.info("Proxy DELETE request for {}: {}", context, path);
        Objects.requireNonNull(metricsRegistry.counter("ubp_proxy_counter", Tags.of("name", "delete"))).increment();
        return forward(context, "DELETE", path, null, uriInfo, headers);
    }

    @PATCH
    @Path(PROXIED_PATH)
    public Response proxyPatch(@PathParam("context") String context,
                                @PathParam("path") String path,
                                String body,
                                @Context UriInfo uriInfo,
                                @Context HttpHeaders headers) {
        LOG.info("Proxy PATCH request for {}: {}", context, path);
        Objects.requireNonNull(metricsRegistry.counter("ubp_proxy_counter", Tags.of("name", "patch"))).increment();
        return forward(context, "PATCH", path, body, uriInfo, headers);
    }

    private Response forward(String context, String method, String path, String body,
                             UriInfo uriInfo, HttpHeaders headers) {
        return registry.target(context)
                .map(target -> proxyService.forwardRequest(target, method, path == null ? "" : path, body,
                        uriInfo, headers))
                .orElseGet(() -> notFound(context));
    }

    static Response notFound(String context) {
        return Response.status(Response.Status.NOT_FOUND)
                .type(MediaType.TEXT_PLAIN_TYPE)
                .entity(String.format("No proxied server for %s/%s", HttpProxyRegistry.ROOT_CONTEXT, context))
                .build();
    }
}
