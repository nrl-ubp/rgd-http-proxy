package com.ubp.rgd.proxy.rest;

import io.quarkus.arc.Arc;
import io.quarkus.arc.InstanceHandle;
import io.quarkus.smallrye.openapi.OpenApiFilter;
import org.eclipse.microprofile.openapi.OASFactory;
import org.eclipse.microprofile.openapi.OASFilter;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.eclipse.microprofile.openapi.models.Operation;
import org.eclipse.microprofile.openapi.models.PathItem;
import org.eclipse.microprofile.openapi.models.media.Schema;
import org.eclipse.microprofile.openapi.models.parameters.Parameter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Declares, in the OpenAPI document and thus in the Swagger UI, the accepted values of the {@code context}
 * parameter of {@code /proxy}: the enabled servers of {@link HttpProxyRegistry}, rendered as a dropdown.
 * <p>
 * The servers come from {@code proxy.http.config-file}, so they cannot be declared with an annotation. This
 * filter runs when the application starts.
 */
@OpenApiFilter(OpenApiFilter.RunStage.RUN)
public class ProxyContextOpenApiFilter implements OASFilter {

    private static final Logger LOG = LoggerFactory.getLogger(ProxyContextOpenApiFilter.class);

    static final String CONTEXT_PARAMETER = "context";

    @Override
    public void filterOpenAPI(OpenAPI openAPI) {
        try (InstanceHandle<HttpProxyRegistry> handle = Arc.container().instance(HttpProxyRegistry.class)) {
            if (!handle.isAvailable()) {
                LOG.debug("No HttpProxyRegistry, the proxied servers are not declared");
                return;
            }
            addContexts(openAPI, handle.get().targets());
        }
    }

    /**
     * Set the enabled servers as the accepted values of the {@code context} parameter of every operation of
     * {@value HttpProxyRegistry#ROOT_CONTEXT}.
     */
    static void addContexts(OpenAPI openAPI, Collection<HttpProxyTarget> targets) {
        if (openAPI.getPaths() == null || openAPI.getPaths().getPathItems() == null || targets.isEmpty()) {
            return;
        }
        List<HttpProxyTarget> sorted = targets.stream().sorted(Comparator.comparing(HttpProxyTarget::context)).toList();
        List<Object> contexts = new ArrayList<>(sorted.stream().map(HttpProxyTarget::context).toList());
        String servers = sorted.stream()
                .map(target -> target.context() + " (" + target.name() + ")")
                .collect(Collectors.joining(", "));

        for (Map.Entry<String, PathItem> entry : openAPI.getPaths().getPathItems().entrySet()) {
            if (!entry.getKey().startsWith(HttpProxyRegistry.ROOT_CONTEXT + "/{" + CONTEXT_PARAMETER + "}")
                    || entry.getValue().getOperations() == null) {
                continue;
            }
            for (Operation operation : entry.getValue().getOperations().values()) {
                if (operation.getParameters() == null) {
                    continue;
                }
                for (Parameter parameter : operation.getParameters()) {
                    if (parameter.getIn() == Parameter.In.PATH && CONTEXT_PARAMETER.equals(parameter.getName())) {
                        Schema schema = parameter.getSchema() != null ? parameter.getSchema()
                                : OASFactory.createSchema().addType(Schema.SchemaType.STRING);
                        schema.setEnumeration(contexts);
                        parameter.setSchema(schema);
                        parameter.setExample(contexts.getFirst());
                        parameter.setDescription("The proxied server: " + servers + ".");
                    }
                }
            }
        }
    }
}
