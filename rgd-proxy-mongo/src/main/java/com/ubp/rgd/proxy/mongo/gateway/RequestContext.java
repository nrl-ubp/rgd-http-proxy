package com.ubp.rgd.proxy.mongo.gateway;

/**
 * What the reply to a request needs to be processed.
 *
 * @param command    the command name, such as {@code find}
 * @param database   the database of the command
 * @param collection the collection it applies to, {@code null} when none
 * @param key        the field of a {@code distinct}
 * @param hello      whether it is a {@code hello} / {@code isMaster}, whose reply is rewritten
 * @param legacy     whether the request was an OP_QUERY, answered by an OP_REPLY
 */
public record RequestContext(String command, String database, String collection, String key, boolean hello, boolean legacy) {

    static RequestContext hello(String database, boolean legacy) {
        return new RequestContext("hello", database, null, null, true, legacy);
    }
}
