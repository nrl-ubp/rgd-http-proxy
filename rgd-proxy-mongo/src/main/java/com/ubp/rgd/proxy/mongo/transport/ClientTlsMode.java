package com.ubp.rgd.proxy.mongo.transport;

import java.util.Locale;

/** What the gateway asks of its clients, as the {@code net.tls.mode} of a mongod. */
public enum ClientTlsMode {
    /** TLS only. */
    REQUIRE,
    /** TLS or plain, as the client opens the connection. */
    ALLOW,
    /** Plain only. */
    DISABLED;

    /** @param value {@code requireTLS}, {@code allowTLS} or {@code disabled} */
    public static ClientTlsMode parse(String value) {
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "requiretls", "require", "required" -> REQUIRE;
            case "allowtls", "allow", "prefertls" -> ALLOW;
            case "disabled", "off" -> DISABLED;
            default -> throw new IllegalArgumentException("proxy.mongo.tls.mode must be requireTLS, allowTLS or disabled: "
                    + value);
        };
    }
}
