package com.ubp.rgd.proxy.mongo.gateway;

import com.ubp.rgd.proxy.mongo.protocol.Replies;

/** A request the gateway answers with an error instead of sending it to the server. */
public class GatewayRefusal extends Exception {

    private final int code;
    private final String codeName;

    public GatewayRefusal(String message) {
        this(Replies.GATEWAY_ERROR, Replies.GATEWAY_ERROR_NAME, message);
    }

    public GatewayRefusal(int code, String codeName, String message) {
        super(message);
        this.code = code;
        this.codeName = codeName;
    }

    public int code() {
        return code;
    }

    public String codeName() {
        return codeName;
    }
}
