package com.ubp.rgd.proxy.mongo.protocol;

import org.bson.BsonDocument;
import org.bson.BsonDouble;
import org.bson.BsonInt32;
import org.bson.BsonString;

/** The command errors the gateway answers itself, in the form a server would. */
public final class Replies {

    /** A request the gateway refuses: a malformed transform(), an operation it cannot protect... */
    public static final int GATEWAY_ERROR = 50000;
    public static final String GATEWAY_ERROR_NAME = "RgdGatewayError";
    /** The transformer failed on the values of a request: nothing was sent to the server. */
    public static final int TRANSFORM_ERROR = 50001;
    public static final String TRANSFORM_ERROR_NAME = "RgdTransformError";
    /** A reply of the server could not be unprotected: it is replaced by this error. */
    public static final int REPLY_ERROR = 50002;
    public static final String REPLY_ERROR_NAME = "RgdReplyTransformError";

    private Replies() {
    }

    public static BsonDocument error(int code, String codeName, String message) {
        return new BsonDocument("ok", new BsonDouble(0))
                .append("errmsg", new BsonString(message))
                .append("code", new BsonInt32(code))
                .append("codeName", new BsonString(codeName));
    }
}
