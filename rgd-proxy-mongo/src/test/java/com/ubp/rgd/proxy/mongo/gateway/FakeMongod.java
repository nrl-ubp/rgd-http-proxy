package com.ubp.rgd.proxy.mongo.gateway;

import com.ubp.rgd.proxy.mongo.protocol.MongoChannel;
import com.ubp.rgd.proxy.mongo.protocol.OpMsg;
import com.ubp.rgd.proxy.mongo.protocol.OpQuery;
import com.ubp.rgd.proxy.mongo.protocol.OpReply;
import com.ubp.rgd.proxy.mongo.protocol.Wire;
import com.ubp.rgd.proxy.mongo.protocol.WireMessage;
import org.bson.BsonDocument;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * A scripted mongod for what a real standalone server cannot show: it announces itself as a member of
 * a replica set, and answers the commands with the documents its responder gives.
 */
final class FakeMongod implements AutoCloseable {

    static final BsonDocument HELLO = BsonDocument.parse("""
            {isWritablePrimary: true, ismaster: true, helloOk: true, setName: 'rs0', setVersion: 3,
             hosts: ['member-a.invalid:27017', 'member-b.invalid:27017'], primary: 'member-a.invalid:27017',
             me: 'member-a.invalid:27017', electionId: {$oid: '7fffffff0000000000000001'},
             maxBsonObjectSize: 16777216, maxMessageSizeBytes: 48000000, maxWriteBatchSize: 100000,
             localTime: {$date: '2026-01-01T00:00:00Z'}, logicalSessionTimeoutMinutes: 30, connectionId: 1,
             minWireVersion: 0, maxWireVersion: 25, readOnly: false, ok: 1.0}""");

    final List<BsonDocument> commands = new CopyOnWriteArrayList<>();
    private final ServerSocket serverSocket;
    private final AtomicInteger ids = new AtomicInteger(1000);
    private volatile Function<BsonDocument, BsonDocument> responder = command -> new BsonDocument("ok", new org.bson.BsonDouble(1));

    FakeMongod() throws IOException {
        serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(this::acceptLoop);
    }

    int port() {
        return serverSocket.getLocalPort();
    }

    void respond(Function<BsonDocument, BsonDocument> responder) {
        this.responder = responder;
    }

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            try {
                Socket socket = serverSocket.accept();
                Thread.ofVirtual().start(() -> serve(socket));
            } catch (IOException e) {
                return;
            }
        }
    }

    private void serve(Socket socket) {
        try (socket) {
            MongoChannel channel = new MongoChannel("fake", socket.getInputStream(), socket.getOutputStream(), 48_000_000);
            while (true) {
                WireMessage message = channel.read();
                if (message == null) {
                    return;
                }
                if (message.opCode() == Wire.OP_QUERY) {
                    OpQuery query = OpQuery.parse(message);
                    commands.add(query.query());
                    channel.write(OpReply.single(ids.incrementAndGet(), message.requestId(), 0, HELLO.clone()));
                } else if (message.opCode() == Wire.OP_MSG) {
                    OpMsg msg = OpMsg.parse(message);
                    BsonDocument command = msg.body();
                    commands.add(command);
                    String name = command.getFirstKey().toLowerCase(java.util.Locale.ROOT);
                    BsonDocument reply = name.equals("hello") || name.equals("ismaster") ? HELLO.clone() : responder.apply(command);
                    if (!msg.moreToCome()) {
                        channel.write(OpMsg.reply(ids.incrementAndGet(), message.requestId(), reply));
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // The connection ends.
        }
    }

    @Override
    public void close() throws IOException {
        serverSocket.close();
    }
}
