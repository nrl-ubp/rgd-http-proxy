package com.ubp.rgd.proxy.mongo;

import com.ubp.rgd.proxy.mongo.config.MongoTransformConfigLoader;
import com.ubp.rgd.proxy.mongo.gateway.GatewaySettings;
import com.ubp.rgd.proxy.mongo.gateway.MongoGateway;
import com.ubp.rgd.proxy.mongo.gateway.ReplyTransformer;
import com.ubp.rgd.proxy.mongo.gateway.RequestTransformer;
import com.ubp.rgd.proxy.mongo.gateway.Rules;
import com.ubp.rgd.proxy.mongo.protocol.Wire;
import com.ubp.rgd.proxy.mongo.transport.ClientTlsMode;
import com.ubp.rgd.proxy.sqlgateway.TlsMaterialLoader;
import com.ubp.rgd.proxy.transform.DefaultSecretsManagerProvider;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.time.Duration;
import java.util.Optional;

/**
 * Starts the MongoDB gateway when {@code proxy.mongo.enabled=true}: MongoDB clients connect to it as to
 * a MongoDB server, and it relays them to the real one, protecting the documents of the collections
 * configured in {@code proxy.mongo.transform-config-file}.
 */
@ApplicationScoped
public class MongoGatewayService {

    private static final Logger LOG = LoggerFactory.getLogger(MongoGatewayService.class);

    public static final String FEATURE_LABEL = "MongoDB gateway";

    static final TlsMaterialLoader.Feature TLS_FEATURE = new TlsMaterialLoader.Feature(FEATURE_LABEL, "proxy.mongo.tls.");

    @ConfigProperty(name = "proxy.mongo.enabled", defaultValue = "false")
    boolean enabled;

    @ConfigProperty(name = "proxy.mongo.host", defaultValue = "0.0.0.0")
    String host;

    @ConfigProperty(name = "proxy.mongo.port", defaultValue = "27018")
    int port;

    @ConfigProperty(name = "proxy.mongo.backend.host", defaultValue = "localhost")
    String backendHost;

    @ConfigProperty(name = "proxy.mongo.backend.port", defaultValue = "27017")
    int backendPort;

    @ConfigProperty(name = "proxy.mongo.backend.tls", defaultValue = "false")
    boolean backendTls;

    @ConfigProperty(name = "proxy.mongo.backend.tls-allow-invalid-certificates", defaultValue = "false")
    boolean backendAllowInvalidCertificates;

    @ConfigProperty(name = "proxy.mongo.backend.trust-store-file")
    Optional<String> backendTrustStoreFile;

    @ConfigProperty(name = "proxy.mongo.backend.trust-store-password")
    Optional<String> backendTrustStorePassword;

    @ConfigProperty(name = "proxy.mongo.backend.connect-timeout", defaultValue = "10s")
    Duration connectTimeout;

    @ConfigProperty(name = "proxy.mongo.tls.mode", defaultValue = "requireTLS")
    String tlsMode;

    @ConfigProperty(name = "proxy.mongo.tls.key-store-file")
    Optional<String> tlsKeyStoreFile;

    @ConfigProperty(name = "proxy.mongo.tls.key-store-password")
    Optional<String> tlsKeyStorePassword;

    @ConfigProperty(name = "proxy.mongo.tls.key-store-alias")
    Optional<String> tlsKeyStoreAlias;

    @ConfigProperty(name = "proxy.mongo.tls.cert-chain-file")
    Optional<String> tlsCertChainFile;

    @ConfigProperty(name = "proxy.mongo.tls.private-key-file")
    Optional<String> tlsPrivateKeyFile;

    @ConfigProperty(name = "proxy.mongo.transform-config-file", defaultValue = "./config/mongo_transform_config.json")
    String transformConfigFile;

    @ConfigProperty(name = "proxy.mongo.max-connections", defaultValue = "500")
    int maxConnections;

    @ConfigProperty(name = "proxy.mongo.idle-timeout", defaultValue = "30m")
    Duration idleTimeout;

    @ConfigProperty(name = "proxy.mongo.max-message-size", defaultValue = "" + Wire.DEFAULT_MAX_MESSAGE_SIZE)
    int maxMessageSize;

    @Inject
    EndPointTransformer transformer;

    /** The secrets manager mapping file of the application, absent in a module test without the hub. */
    @Inject
    jakarta.enterprise.inject.Instance<DefaultSecretsManagerProvider> secretsManagers;

    private volatile Rules rules = Rules.empty();
    private MongoGateway gateway;
    private volatile int boundPort = -1;
    private volatile String failure;

    void onStart(@Observes StartupEvent event) {
        if (!enabled) {
            LOG.info("MongoDB gateway is disabled (proxy.mongo.enabled=false).");
            return;
        }
        try {
            start();
        } catch (IOException | RuntimeException e) {
            failure = e.getMessage();
            LOG.error("Failed to start the MongoDB gateway", e);
            stop();
        }
    }

    void start() throws IOException {
        DefaultSecretsManagerProvider provider = secretsManagers.isResolvable() ? secretsManagers.get() : null;
        rules = new Rules(MongoTransformConfigLoader.load(transformConfigFile, true), label -> {
            if (provider != null) {
                return provider.secretsManager(label);
            }
            if (label != null && !label.isBlank()) {
                throw new IllegalArgumentException("no secrets manager mapping file is available to resolve '" + label + "'");
            }
            return null;
        });
        ClientTlsMode mode = ClientTlsMode.parse(tlsMode);
        SSLContext serverTls = serverTls(mode);
        GatewaySettings settings = new GatewaySettings(backendHost, backendPort, backendTls, !backendAllowInvalidCertificates,
                mode, connectTimeout, maxMessageSize);
        SSLContext clientTls = backendTls ? TlsMaterialLoader.clientContext(backendAllowInvalidCertificates,
                backendTrustStoreFile, backendTrustStorePassword, "proxy.mongo.backend.trust-store-file") : null;
        gateway = new MongoGateway(settings, serverTls, clientTls, new RequestTransformer(transformer, () -> rules),
                new ReplyTransformer(transformer, () -> rules), maxConnections, idleTimeout);
        boundPort = gateway.start(host, port);
        LOG.info("MongoDB gateway listening on {}:{} (client TLS {}), relaying to {}:{} ({}), {} protected collection set(s)",
                host, boundPort, mode, backendHost, backendPort, backendTls ? "TLS" : "plain", rules.size());
    }

    /**
     * @throws IllegalStateException when TLS is required or allowed without a certificate: a gateway
     *                               starting in clear text would receive the credentials of its clients
     */
    private SSLContext serverTls(ClientTlsMode mode) {
        TlsMaterialLoader.Settings tls = new TlsMaterialLoader.Settings(tlsKeyStoreFile, tlsKeyStorePassword,
                tlsKeyStoreAlias, tlsCertChainFile, tlsPrivateKeyFile);
        boolean configured = tls.keyStoreFile().isPresent() || tls.certChainFile().isPresent() || tls.privateKeyFile().isPresent();
        if (mode == ClientTlsMode.DISABLED) {
            LOG.warn("MongoDB gateway TLS is disabled (proxy.mongo.tls.mode=disabled): the credentials and documents of"
                    + " the clients travel in clear text.");
            return null;
        }
        if (!configured) {
            throw new IllegalStateException("proxy.mongo.tls.mode=" + tlsMode + " needs a certificate (proxy.mongo.tls.*),"
                    + " or proxy.mongo.tls.mode=disabled");
        }
        TlsMaterialLoader.TlsMaterial material = TlsMaterialLoader.load(tls, TLS_FEATURE);
        LOG.info("MongoDB gateway TLS certificate loaded from {}: {} (valid until {})", material.description(),
                material.leaf().getSubjectX500Principal().getName(), material.leaf().getNotAfter());
        return material.sslContext();
    }

    void onStop(@Observes ShutdownEvent event) {
        stop();
    }

    synchronized void stop() {
        if (gateway != null) {
            LOG.info("Shutting down the MongoDB gateway");
            gateway.close();
            gateway = null;
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isRunning() {
        MongoGateway current = gateway;
        return current != null && current.isRunning();
    }

    public int port() {
        return boundPort;
    }

    public int activeSessions() {
        MongoGateway current = gateway;
        return current == null ? 0 : current.activeSessions();
    }

    public String failure() {
        return failure;
    }
}
