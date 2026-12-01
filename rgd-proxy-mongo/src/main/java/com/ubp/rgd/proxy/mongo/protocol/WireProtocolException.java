package com.ubp.rgd.proxy.mongo.protocol;

import java.io.IOException;

/** A wire protocol stream the gateway cannot understand: the connection is closed rather than corrupted. */
public class WireProtocolException extends IOException {

    public WireProtocolException(String message) {
        super(message);
    }
}
