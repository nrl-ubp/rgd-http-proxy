package com.ubp.rgd.proxy.mongo.gateway;

import com.ubp.rgd.proxy.mongo.transport.ClientTlsMode;

import java.time.Duration;

/**
 * The settings of the sessions of the gateway.
 *
 * @param backendTls        whether the connection to the server uses TLS
 * @param backendVerifyHost whether the certificate of the server must name its host
 * @param clientTls         what the gateway asks of the clients
 * @param maxMessageSize    the largest message accepted from either side
 */
public record GatewaySettings(String backendHost, int backendPort, boolean backendTls, boolean backendVerifyHost,
                              ClientTlsMode clientTls, Duration connectTimeout, int maxMessageSize) {
}
