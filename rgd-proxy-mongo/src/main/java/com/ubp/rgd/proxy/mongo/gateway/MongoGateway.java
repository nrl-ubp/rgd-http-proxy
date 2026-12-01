package com.ubp.rgd.proxy.mongo.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * The MongoDB gateway server: accepts the clients and runs a {@link MongoSession} for each of them on
 * a virtual thread, within a connection limit. Idle sessions are closed by a watchdog.
 */
public final class MongoGateway implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(MongoGateway.class);

    private final GatewaySettings settings;
    private final SSLContext serverTls;
    private final SSLContext backendTls;
    private final RequestTransformer requests;
    private final ReplyTransformer replies;
    private final int maxConnections;
    private final Duration idleTimeout;

    private final Map<Long, MongoSession> sessions = new ConcurrentHashMap<>();
    private Semaphore permits;
    private ServerSocket serverSocket;
    private Thread acceptor;
    private ScheduledExecutorService watchdog;

    /**
     * @param serverTls   the TLS context presented to the clients, {@code null} when none
     * @param backendTls  the TLS context towards the server, used when {@link GatewaySettings#backendTls()}
     * @param idleTimeout zero or negative to never close idle sessions
     */
    public MongoGateway(GatewaySettings settings, SSLContext serverTls, SSLContext backendTls, RequestTransformer requests,
                        ReplyTransformer replies, int maxConnections, Duration idleTimeout) {
        this.settings = settings;
        this.serverTls = serverTls;
        this.backendTls = backendTls;
        this.requests = requests;
        this.replies = replies;
        this.maxConnections = maxConnections;
        this.idleTimeout = idleTimeout;
    }

    /**
     * Start listening.
     *
     * @param port 0 to pick a free port
     * @return the port listened on
     */
    public synchronized int start(String host, int port) throws IOException {
        permits = new Semaphore(Math.max(1, maxConnections));
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(host, port), 128);
        acceptor = Thread.ofPlatform().daemon().name("mongo-gateway-acceptor").start(this::acceptLoop);
        if (idleTimeout != null && !idleTimeout.isZero() && !idleTimeout.isNegative()) {
            watchdog = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon()
                    .name("mongo-gateway-watchdog").factory());
            long period = Math.max(1, Math.min(60, idleTimeout.toSeconds() / 2));
            watchdog.scheduleAtFixedRate(this::closeIdleSessions, period, period, TimeUnit.SECONDS);
        }
        return serverSocket.getLocalPort();
    }

    public boolean isRunning() {
        ServerSocket socket = serverSocket;
        return socket != null && !socket.isClosed();
    }

    public int activeSessions() {
        return sessions.size();
    }

    private void acceptLoop() {
        while (isRunning()) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (SocketException e) {
                break;
            } catch (IOException e) {
                LOG.warn("MongoDB gateway accept failed: {}", e.getMessage());
                continue;
            }
            if (!permits.tryAcquire()) {
                LOG.warn("MongoDB gateway connection from {} refused: {} connections already open"
                        + " (proxy.mongo.max-connections)", socket.getRemoteSocketAddress(), maxConnections);
                closeQuietly(socket);
                continue;
            }
            Long[] key = new Long[1];
            MongoSession session = new MongoSession(socket, settings, serverTls, backendTls, requests, replies, () -> {
                if (key[0] != null) {
                    sessions.remove(key[0]);
                }
                permits.release();
            });
            key[0] = session.id();
            sessions.put(session.id(), session);
            Thread.ofVirtual().name("mongo-session-" + session.id()).start(session);
        }
    }

    private void closeIdleSessions() {
        long limit = idleTimeout.toNanos();
        sessions.values().stream().filter(session -> session.idleFor(limit)).forEach(session -> {
            LOG.info("MongoDB session {} closed after {} of inactivity (proxy.mongo.idle-timeout)", session.id(), idleTimeout);
            session.close();
        });
    }

    @Override
    public synchronized void close() {
        if (watchdog != null) {
            watchdog.shutdownNow();
            watchdog = null;
        }
        if (serverSocket != null) {
            closeQuietly(serverSocket);
        }
        sessions.values().forEach(MongoSession::close);
        sessions.clear();
        if (acceptor != null) {
            try {
                acceptor.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            acceptor = null;
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception e) {
            // Closing anyway.
        }
    }
}
