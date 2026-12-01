package com.ubp.rgd.proxy.mongo.gateway;

import org.bson.BsonDocument;
import org.bson.BsonValue;

import java.util.List;

/**
 * Makes the clients see the gateway as a single server: a replica set member announces the other
 * members, which a driver would then connect to directly, bypassing the gateway. Compression is never
 * negotiated, the gateway reads every message.
 */
final class HelloRewriter {

    /** What tells a driver about the other servers, or makes it look for them. */
    static final List<String> TOPOLOGY_FIELDS = List.of("setName", "setVersion", "hosts", "passives", "arbiters",
            "primary", "me", "electionId", "tags", "secondary", "arbiterOnly", "passive", "hidden", "isreplicaset",
            "compression");

    private HelloRewriter() {
    }

    /**
     * Rewrite the hello of a client.
     *
     * @return whether it changed
     * @throws GatewayRefusal when the client asks for the load balanced mode
     */
    static boolean rewriteRequest(BsonDocument hello) throws GatewayRefusal {
        BsonValue loadBalanced = hello.get("loadBalanced");
        if (loadBalanced != null && loadBalanced.isBoolean() && loadBalanced.asBoolean().getValue()) {
            throw new GatewayRefusal("The MongoDB gateway does not support the load balanced mode (loadBalanced=true)");
        }
        return hello.remove("compression") != null;
    }

    /** Rewrite the hello reply of the server. @return whether it changed */
    static boolean rewriteReply(BsonDocument reply) {
        boolean changed = false;
        for (String field : TOPOLOGY_FIELDS) {
            changed |= reply.remove(field) != null;
        }
        return changed;
    }
}
