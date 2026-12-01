package com.ubp.rgd.proxy.mongo.gateway;

import com.jayway.jsonpath.InvalidJsonException;
import com.jayway.jsonpath.spi.json.AbstractJsonProvider;
import org.bson.BsonValue;

import java.io.InputStream;

/**
 * Lets JsonPath walk a {@link BsonDocument} tree as it is: documents are maps, arrays are lists, and
 * the leaves keep their BSON type. Only used to locate values; it never parses nor prints JSON.
 */
final class BsonJsonProvider extends AbstractJsonProvider {

    @Override
    public Object parse(String json) throws InvalidJsonException {
        throw new UnsupportedOperationException("BSON trees only");
    }

    @Override
    public Object parse(InputStream jsonStream, String charset) throws InvalidJsonException {
        throw new UnsupportedOperationException("BSON trees only");
    }

    @Override
    public String toJson(Object obj) {
        return String.valueOf(obj);
    }

    /** JsonPath collects its results in it: plain Java, it holds paths rather than BSON values. */
    @Override
    public Object createArray() {
        return new java.util.ArrayList<>();
    }

    @Override
    public Object createMap() {
        return new java.util.LinkedHashMap<>();
    }

    /** The leaves are compared as Java values in the filters of a path, such as {@code [?(@.type == 'home')]}. */
    @Override
    public Object unwrap(Object obj) {
        if (!(obj instanceof BsonValue value) || value.isDocument() || value.isArray()) {
            return obj;
        }
        return switch (value.getBsonType()) {
            case STRING -> value.asString().getValue();
            case INT32 -> value.asInt32().getValue();
            case INT64 -> value.asInt64().getValue();
            case DOUBLE -> value.asDouble().getValue();
            case DECIMAL128 -> value.asDecimal128().getValue().bigDecimalValue();
            case BOOLEAN -> value.asBoolean().getValue();
            case NULL -> null;
            default -> obj;
        };
    }
}
