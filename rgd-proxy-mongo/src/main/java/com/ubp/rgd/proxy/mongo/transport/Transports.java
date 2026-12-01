package com.ubp.rgd.proxy.mongo.transport;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * The connections of a session. MongoDB uses TLS from the first byte, with no negotiation in the
 * protocol: a client either opens a TLS connection or a plain one.
 */
public final class Transports {

    private Transports() {
    }

    /** The streams of a connection, and the socket to close. */
    public record Connection(Socket socket, InputStream input, java.io.OutputStream output, boolean tls) {
    }

    /**
     * Accept a client: TLS when the policy requires it, or when the policy allows it and the client
     * opens with a TLS handshake.
     *
     * @param tls the server TLS context, {@code null} when the gateway has no certificate
     */
    public static Connection accept(Socket socket, SSLContext tls, ClientTlsMode mode) throws IOException {
        if (mode == ClientTlsMode.DISABLED || tls == null) {
            return new Connection(socket, socket.getInputStream(), socket.getOutputStream(), false);
        }
        if (mode == ClientTlsMode.REQUIRE) {
            return serverTls(socket, tls, null);
        }
        // A TLS record starts with 0x16 0x03; a MongoDB message with its length, a hello being short.
        byte[] first = socket.getInputStream().readNBytes(3);
        boolean handshake = first.length == 3 && first[0] == 0x16 && first[1] == 0x03 && (first[2] & 0xFF) <= 0x04;
        if (handshake) {
            return serverTls(socket, tls, new ByteArrayInputStream(first));
        }
        return new Connection(socket, new SequenceInputStream(new ByteArrayInputStream(first), socket.getInputStream()),
                socket.getOutputStream(), false);
    }

    private static Connection serverTls(Socket socket, SSLContext tls, InputStream consumed) throws IOException {
        SSLSocket ssl = consumed == null
                ? (SSLSocket) tls.getSocketFactory().createSocket(socket, null, socket.getPort(), true)
                : (SSLSocket) tls.getSocketFactory().createSocket(socket, consumed, true);
        ssl.setUseClientMode(false);
        ssl.startHandshake();
        return new Connection(ssl, ssl.getInputStream(), ssl.getOutputStream(), true);
    }

    /**
     * Connect to the server.
     *
     * @param tls        the client TLS context, {@code null} for a plain connection
     * @param verifyHost whether the certificate of the server must name its host
     */
    public static Connection connect(String host, int port, int timeoutMillis, SSLContext tls, boolean verifyHost)
            throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), timeoutMillis);
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            if (tls == null) {
                return new Connection(socket, socket.getInputStream(), socket.getOutputStream(), false);
            }
            SSLSocket ssl = (SSLSocket) tls.getSocketFactory().createSocket(socket, host, port, true);
            ssl.setUseClientMode(true);
            if (verifyHost) {
                SSLParameters parameters = ssl.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(parameters);
            }
            ssl.startHandshake();
            return new Connection(ssl, ssl.getInputStream(), ssl.getOutputStream(), true);
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }
}
