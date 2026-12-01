package com.ubp.rgd.proxy.mongo.gateway;

import com.ubp.rgd.proxy.mongo.protocol.MongoChannel;
import com.ubp.rgd.proxy.mongo.protocol.OpMsg;
import com.ubp.rgd.proxy.mongo.protocol.OpQuery;
import com.ubp.rgd.proxy.mongo.protocol.OpReply;
import com.ubp.rgd.proxy.mongo.protocol.Replies;
import com.ubp.rgd.proxy.mongo.protocol.Wire;
import com.ubp.rgd.proxy.mongo.protocol.WireMessage;
import com.ubp.rgd.proxy.mongo.protocol.WireProtocolException;
import com.ubp.rgd.proxy.mongo.transport.Transports;
import com.ubp.rgd.proxy.transform.TransformException;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.Socket;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One client connection, paired with a connection to the server, and one thread per direction:
 * <ul>
 *     <li>the requests have their {@code transform()} calls replaced and the values they write into a
 *     configured collection protected, or are answered with an error when they cannot be;</li>
 *     <li>the replies have the documents of a configured collection unprotected, and the hello replies
 *     their topology removed.</li>
 * </ul>
 * Everything else, the authentication included, is relayed as it is. The legacy opcodes are refused
 * (they would bypass the protection), but the OP_QUERY hello a driver opens the connection with.
 */
public final class MongoSession implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(MongoSession.class);
    private static final AtomicLong IDS = new AtomicLong();

    private final long id = IDS.incrementAndGet();
    private final Socket clientSocket;
    private final GatewaySettings settings;
    private final SSLContext serverTls;
    private final SSLContext backendTls;
    private final RequestTransformer requests;
    private final ReplyTransformer replies;
    private final Runnable onClose;

    private final Map<Integer, RequestContext> pending = new ConcurrentHashMap<>();
    private final AtomicInteger replyIds = new AtomicInteger(0x40000000);
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile long lastActivity = System.nanoTime();

    private Transports.Connection clientConnection;
    private Transports.Connection backendConnection;
    private MongoChannel client;
    private MongoChannel backend;

    /**
     * @param serverTls  the TLS context presented to the clients, {@code null} when none
     * @param backendTls the TLS context towards the server, {@code null} for a plain connection
     */
    public MongoSession(Socket clientSocket, GatewaySettings settings, SSLContext serverTls, SSLContext backendTls,
                        RequestTransformer requests, ReplyTransformer replies, Runnable onClose) {
        this.clientSocket = clientSocket;
        this.settings = settings;
        this.serverTls = serverTls;
        this.backendTls = backendTls;
        this.requests = requests;
        this.replies = replies;
        this.onClose = onClose;
    }

    public long id() {
        return id;
    }

    /** @return whether no request is pending and nothing went through for that long */
    public boolean idleFor(long nanos) {
        return pending.isEmpty() && System.nanoTime() - lastActivity > nanos;
    }

    @Override
    public void run() {
        try {
            clientSocket.setTcpNoDelay(true);
            clientConnection = Transports.accept(clientSocket, serverTls, settings.clientTls());
            backendConnection = Transports.connect(settings.backendHost(), settings.backendPort(),
                    (int) settings.connectTimeout().toMillis(), settings.backendTls() ? backendTls : null,
                    settings.backendVerifyHost());
            LOG.debug("MongoDB session {}: client {} ({}), server {}:{} ({})", id, clientSocket.getRemoteSocketAddress(),
                    clientConnection.tls() ? "TLS" : "plain", settings.backendHost(), settings.backendPort(),
                    backendConnection.tls() ? "TLS" : "plain");
            client = new MongoChannel("client", clientConnection.input(), clientConnection.output(), settings.maxMessageSize());
            backend = new MongoChannel("server", backendConnection.input(), backendConnection.output(),
                    settings.maxMessageSize());
            Thread replyThread = Thread.ofVirtual().name("mongo-session-" + id + "-replies").start(this::relayReplies);
            try {
                relayRequests();
            } finally {
                close();
                replyThread.join(1000);
            }
        } catch (IOException e) {
            if (!closed.get()) {
                LOG.info("MongoDB session {} ended: {}", id, e.getMessage());
                LOG.debug("MongoDB session {} failure", id, e);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            LOG.error("MongoDB session {} failed", id, e);
        } finally {
            close();
        }
    }

    // -------------------------------------------------------------------------------------------------
    // Requests
    // -------------------------------------------------------------------------------------------------

    private void relayRequests() throws IOException {
        while (!closed.get()) {
            WireMessage message = client.read();
            if (message == null) {
                return;
            }
            lastActivity = System.nanoTime();
            switch (message.opCode()) {
                case Wire.OP_MSG -> request(message);
                case Wire.OP_QUERY -> legacyQuery(message);
                default -> {
                    LOG.warn("MongoDB session {}: opcode {} refused, the connection is closed: only OP_MSG is accepted"
                            + " (and compression is never negotiated)", id, message.opCode());
                    return;
                }
            }
        }
    }

    private void request(WireMessage message) throws IOException {
        OpMsg msg = OpMsg.parse(message);
        RequestContext context;
        try {
            context = requests.transform(msg);
        } catch (GatewayRefusal e) {
            LOG.info("MongoDB session {}: request refused: {}", id, e.getMessage());
            answer(msg, Replies.error(e.code(), e.codeName(), e.getMessage()));
            return;
        } catch (TransformException e) {
            LOG.error("MongoDB session {}: the transformation of a request failed", id, e);
            answer(msg, Replies.error(Replies.TRANSFORM_ERROR, Replies.TRANSFORM_ERROR_NAME,
                    "The MongoDB gateway could not transform the values of the request: " + e.getMessage()));
            return;
        } catch (RuntimeException e) {
            // Unreadable BSON, unexpected structure: the gateway cannot tell what the request writes.
            LOG.warn("MongoDB session {}: request the gateway cannot read: {}", id, e.toString());
            answer(msg, Replies.error(Replies.GATEWAY_ERROR, Replies.GATEWAY_ERROR_NAME,
                    "The MongoDB gateway cannot read the request: " + e.getMessage()));
            return;
        }
        if (!msg.moreToCome()) {
            pending.put(message.requestId(), context);
        }
        backend.write(msg.toMessage());
    }

    /** Answer a request with an error, unless the client expects no reply. */
    private void answer(OpMsg request, BsonDocument error) throws IOException {
        if (request.moreToCome()) {
            return;
        }
        client.write(OpMsg.reply(replyIds.incrementAndGet(), request.original().requestId(), error));
    }

    /** The OP_QUERY hello of a new connection; any other OP_QUERY is refused. */
    private void legacyQuery(WireMessage message) throws IOException {
        OpQuery query = OpQuery.parse(message);
        String command = query.query().isEmpty() ? "" : query.query().getFirstKey().toLowerCase(Locale.ROOT);
        if (!query.isCommand() || !RequestTransformer.HELLO_COMMANDS.contains(command)) {
            LOG.info("MongoDB session {}: OP_QUERY {} on {} refused", id, command, query.fullCollectionName());
            BsonDocument error = Replies.error(Replies.GATEWAY_ERROR, Replies.GATEWAY_ERROR_NAME,
                    "The MongoDB gateway only accepts OP_MSG requests (MongoDB 3.6 and later drivers)");
            if (!query.isCommand()) {
                error.append("$err", new BsonString(error.getString("errmsg").getValue()));
            }
            client.write(OpReply.single(replyIds.incrementAndGet(), message.requestId(),
                    query.isCommand() ? 0 : Wire.REPLY_QUERY_FAILURE, error));
            return;
        }
        boolean changed;
        try {
            changed = HelloRewriter.rewriteRequest(query.query());
        } catch (GatewayRefusal e) {
            client.write(OpReply.single(replyIds.incrementAndGet(), message.requestId(), 0,
                    Replies.error(e.code(), e.codeName(), e.getMessage())));
            return;
        }
        String database = query.fullCollectionName().substring(0, query.fullCollectionName().indexOf('.'));
        pending.put(message.requestId(), RequestContext.hello(database, true));
        backend.write(changed ? query.encode(message.requestId()) : message);
    }

    // -------------------------------------------------------------------------------------------------
    // Replies
    // -------------------------------------------------------------------------------------------------

    private void relayReplies() {
        try {
            while (!closed.get()) {
                WireMessage message = backend.read();
                if (message == null) {
                    break;
                }
                lastActivity = System.nanoTime();
                RequestContext context = pending.remove(message.responseTo());
                switch (message.opCode()) {
                    case Wire.OP_MSG -> reply(message, context);
                    case Wire.OP_REPLY -> legacyReply(message, context);
                    default -> throw new WireProtocolException("Unexpected opcode " + message.opCode() + " from the server");
                }
                lastActivity = System.nanoTime();
            }
        } catch (IOException e) {
            if (!closed.get()) {
                LOG.info("MongoDB session {}: server connection ended: {}", id, e.getMessage());
            }
        } catch (RuntimeException e) {
            LOG.error("MongoDB session {}: reply relay failed", id, e);
        } finally {
            close();
        }
    }

    private void reply(WireMessage message, RequestContext context) throws IOException {
        boolean moreToCome = message.length() > Wire.HEADER_LENGTH + 4
                && (readFlags(message) & Wire.FLAG_MORE_TO_COME) != 0;
        if (moreToCome && context != null) {
            // An exhaust stream: the next reply answers this one.
            pending.put(message.requestId(), context);
        }
        if (context == null || !replies.concerns(context)) {
            client.write(message);
            return;
        }
        OpMsg reply = OpMsg.parse(message);
        try {
            replies.transform(reply, context);
            client.write(reply.toMessage());
        } catch (TransformException | RuntimeException e) {
            LOG.error("MongoDB session {}: a reply to {} cannot be unprotected, an error is sent instead", id,
                    context.command(), e);
            pending.remove(message.requestId());
            client.write(OpMsg.reply(replyIds.incrementAndGet(), message.responseTo(),
                    Replies.error(Replies.REPLY_ERROR, Replies.REPLY_ERROR_NAME,
                            "The MongoDB gateway could not unprotect the reply: " + e.getMessage())));
            if (moreToCome) {
                // The client still expects the rest of the stream, which can no longer be relayed.
                throw new IOException("exhaust stream interrupted by a reply transformation failure");
            }
        }
    }

    private void legacyReply(WireMessage message, RequestContext context) throws IOException {
        if (context == null || !context.hello()) {
            client.write(message);
            return;
        }
        OpReply reply = OpReply.parse(message);
        if (!reply.documents().isEmpty() && HelloRewriter.rewriteReply(reply.documents().get(0))) {
            client.write(reply.encode(message.requestId(), message.responseTo()));
        } else {
            client.write(message);
        }
    }

    private static int readFlags(WireMessage message) {
        byte[] bytes = message.bytes();
        int offset = Wire.HEADER_LENGTH;
        return (bytes[offset] & 0xFF) | (bytes[offset + 1] & 0xFF) << 8 | (bytes[offset + 2] & 0xFF) << 16
                | (bytes[offset + 3] & 0xFF) << 24;
    }

    /** Close both connections; idempotent. */
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        closeQuietly(clientConnection != null ? clientConnection.socket() : clientSocket);
        closeQuietly(clientSocket);
        if (backendConnection != null) {
            closeQuietly(backendConnection.socket());
        }
        LOG.debug("MongoDB session {} closed", id);
        if (onClose != null) {
            onClose.run();
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException e) {
                // Closing anyway.
            }
        }
    }
}
