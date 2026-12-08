package com.ubp.rgd.proxy.wiring;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import com.ubp.rgd.proxy.tools.KeyAndCertificateGenerator;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The certificates and HTTPS backends of the tests of the outbound TLS of the proxy ({@code proxy.ssl.*}).
 * The stores are generated once by {@link KeyAndCertificateGenerator} into {@link #DIR}.
 */
final class TlsBackends {

    static final Path DIR = Path.of("target", "proxy-tls-certs");
    static final int TRUSTED_PORT = 37204;
    static final int UNTRUSTED_PORT = 37205;

    /** The subject of the client certificate seen by each backend, keyed by backend name. */
    static final Map<String, String> CLIENT_SUBJECTS = new ConcurrentHashMap<>();

    private TlsBackends() {
    }

    /** @return the directory of the generated stores, generated on first use */
    static synchronized Path certs() {
        try {
            if (!Files.exists(DIR.resolve(KeyAndCertificateGenerator.CLIENT_TRUSTSTORE))) {
                KeyAndCertificateGenerator.generate(DIR);
            }
            return DIR;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot generate the TLS test stores", e);
        }
    }

    static String path(String store) {
        return certs().resolve(store).toString();
    }

    /**
     * Start an HTTPS backend with the server certificate of the generated stores, which asks for a client
     * certificate and trusts the generated client certificate.
     */
    static HttpsServer trusted(String name) throws Exception {
        KeyStore clientTrust = KeyStore.getInstance("PKCS12");
        clientTrust.load(null, null);
        clientTrust.setCertificateEntry("client", load(KeyAndCertificateGenerator.CLIENT_KEYSTORE)
                .getCertificate("client-cert"));
        return start(name, TRUSTED_PORT, load(KeyAndCertificateGenerator.SERVER_KEYSTORE), clientTrust);
    }

    /** Start an HTTPS backend with a certificate of its own, trusted by nobody. */
    static HttpsServer untrusted(String name) throws Exception {
        KeyPair keyPair = KeyAndCertificateGenerator.generateKeyPair();
        X509Certificate certificate = KeyAndCertificateGenerator.generateCertificate(keyPair, "localhost");
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry("server", keyPair.getPrivate(), KeyAndCertificateGenerator.PASSWORD.toCharArray(),
                new X509Certificate[]{certificate});
        return start(name, UNTRUSTED_PORT, keyStore, null);
    }

    private static HttpsServer start(String name, int port, KeyStore keyStore, KeyStore clientTrust) throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, KeyAndCertificateGenerator.PASSWORD.toCharArray());
        TrustManagerFactory tmf = null;
        if (clientTrust != null) {
            tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(clientTrust);
        }
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(kmf.getKeyManagers(), tmf == null ? null : tmf.getTrustManagers(), null);

        HttpsServer server = HttpsServer.create(new InetSocketAddress("localhost", port), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(sslContext) {
            @Override
            public void configure(HttpsParameters params) {
                SSLParameters parameters = sslContext.getDefaultSSLParameters();
                parameters.setWantClientAuth(clientTrust != null);
                params.setSSLParameters(parameters);
            }
        });
        server.createContext("/", exchange -> {
            try {
                CLIENT_SUBJECTS.put(name, ((X509Certificate) ((HttpsExchange) exchange).getSSLSession()
                        .getPeerCertificates()[0]).getSubjectX500Principal().getName());
            } catch (SSLPeerUnverifiedException e) {
                CLIENT_SUBJECTS.put(name, "none");
            }
            byte[] body = "{\"hello\":\"tls\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return server;
    }

    private static KeyStore load(String store) {
        try (InputStream in = Files.newInputStream(certs().resolve(store))) {
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            keyStore.load(in, KeyAndCertificateGenerator.PASSWORD.toCharArray());
            return keyStore;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
