package com.ubp.rgd.proxy.rest;

import org.eclipse.microprofile.openapi.OASFactory;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.eclipse.microprofile.openapi.models.Operation;
import org.eclipse.microprofile.openapi.models.media.Schema;
import org.eclipse.microprofile.openapi.models.parameters.Parameter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProxyContextOpenApiFilterTest {

    @Test
    @DisplayName("The context of /proxy accepts the enabled servers only, the other operations are left alone")
    void contextsAreDeclaredOnTheProxyOperations() {
        Operation proxyGet = operation();
        Operation other = operation();
        OpenAPI openAPI = OASFactory.createOpenAPI().paths(OASFactory.createPaths()
                .addPathItem("/proxy/{context}{path}", OASFactory.createPathItem().GET(proxyGet))
                .addPathItem("/other/{context}", OASFactory.createPathItem().GET(other)));

        ProxyContextOpenApiFilter.addContexts(openAPI, List.of(target("wdx1", "WDX1"), target("persons", "PersonServer")));

        Parameter context = proxyGet.getParameters().getFirst();
        assertEquals(List.of("persons", "wdx1"), context.getSchema().getEnumeration());
        assertEquals("persons", context.getExample());
        assertTrue(context.getDescription().contains("wdx1 (WDX1)"), context.getDescription());
        assertNull(other.getParameters().getFirst().getSchema().getEnumeration());
    }

    private static Operation operation() {
        return OASFactory.createOperation().addParameter(OASFactory.createParameter()
                .name(ProxyContextOpenApiFilter.CONTEXT_PARAMETER)
                .in(Parameter.In.PATH)
                .schema(OASFactory.createSchema().addType(Schema.SchemaType.STRING)));
    }

    private static HttpProxyTarget target(String context, String name) {
        return new HttpProxyTarget(name, context, URI.create("https://" + context + ".example.com"), null,
                "rules.json", List.of());
    }
}
