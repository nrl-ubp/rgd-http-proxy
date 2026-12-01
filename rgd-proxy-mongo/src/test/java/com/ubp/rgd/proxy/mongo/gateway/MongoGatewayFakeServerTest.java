package com.ubp.rgd.proxy.mongo.gateway;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCommandException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.connection.ServerType;
import com.ubp.rgd.proxy.mongo.protocol.MongoChannel;
import com.ubp.rgd.proxy.mongo.protocol.OpQuery;
import com.ubp.rgd.proxy.mongo.protocol.OpReply;
import com.ubp.rgd.proxy.mongo.protocol.Wire;
import com.ubp.rgd.proxy.mongo.protocol.WireMessage;
import com.ubp.rgd.proxy.mongo.transport.ClientTlsMode;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import com.ubp.rgd.proxy.transform.TransformException;
import com.ubp.rgd.proxy.transform.model.ProcessingContext;
import com.ubp.rgd.proxy.transform.model.ValueKind;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The gateway in front of a scripted replica set member, with the real driver as its client. */
class MongoGatewayFakeServerTest {

    private final List<AutoCloseable> resources = new ArrayList<>();
    private FakeMongod server;

    @AfterEach
    void stop() throws Exception {
        for (AutoCloseable resource : resources.reversed()) {
            resource.close();
        }
    }

    private int gateway(EndPointTransformer transformer) throws Exception {
        server = new FakeMongod();
        resources.add(server);
        Rules rules = new Rules(TestSupport.personsConfig("wdx1.persons"));
        MongoGateway gateway = new MongoGateway(new GatewaySettings("127.0.0.1", server.port(), false, false,
                ClientTlsMode.DISABLED, Duration.ofSeconds(5), 48_000_000), null, null,
                new RequestTransformer(transformer, () -> rules), new ReplyTransformer(transformer, () -> rules), 10,
                Duration.ofMinutes(1));
        resources.add(gateway);
        return gateway.start("127.0.0.1", 0);
    }

    private MongoClient client(String url) {
        MongoClient client = MongoClients.create(MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString(url))
                .applyToClusterSettings(cluster -> cluster.serverSelectionTimeout(3, TimeUnit.SECONDS)).build());
        resources.add(client);
        return client;
    }

    @Test
    void theReplicaSetBehindTheGatewayIsHidden() throws Exception {
        int port = gateway(TestSupport.FPE);
        MongoClient client = client("mongodb://127.0.0.1:" + port + "/");
        assertEquals(1.0, client.getDatabase("admin").runCommand(new Document("ping", 1)).get("ok", Number.class).doubleValue(),
                "the driver does not go looking for the members of the replica set");
        assertEquals(ServerType.STANDALONE, client.getClusterDescription().getServerDescriptions().get(0).getType());
        assertTrue(server.commands.stream().anyMatch(command -> command.containsKey("isMaster") || command.containsKey("hello")));
    }

    @Test
    void aReplyThatCannotBeUnprotectedIsReplacedByAnError() throws Exception {
        String token = TestSupport.protect("Dupont", "Person", "LastName", ValueKind.TEXT);
        EndPointTransformer failing = (EndPointTransformer) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{EndPointTransformer.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("transformData") && arguments[2] instanceof ProcessingContext context
                            && context.getEvidences().stream().anyMatch(e -> e.getValue().equals("Unprotect"))) {
                        throw new TransformException("engine unavailable");
                    }
                    try {
                        return method.invoke(TestSupport.FPE, arguments);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        int port = gateway(failing);
        server.respond(command -> BsonDocument.parse("{cursor: {id: 0, ns: 'wdx1.persons', firstBatch: [{lastName: '"
                + token + "'}]}, ok: 1}"));
        MongoClient client = client("mongodb://127.0.0.1:" + port + "/");
        MongoCommandException error = assertThrows(MongoCommandException.class,
                () -> client.getDatabase("wdx1").getCollection("persons").find().first());
        assertEquals(50002, error.getErrorCode());
        assertFalse(error.getMessage().contains(token), "nothing of the protected reply reaches the client");
        // The session goes on.
        assertEquals(1.0, client.getDatabase("admin").runCommand(new Document("ping", 1)).get("ok", Number.class).doubleValue());
    }

    @Test
    void theLoadBalancedModeIsRefused() throws Exception {
        int port = gateway(TestSupport.FPE);
        MongoClient client = client("mongodb://127.0.0.1:" + port + "/?loadBalanced=true");
        RuntimeException error = assertThrows(RuntimeException.class,
                () -> client.getDatabase("admin").runCommand(new Document("ping", 1)));
        assertTrue(String.valueOf(error.getMessage()).contains("load balanced"), error.getMessage());
    }

    @Test
    void legacyOpcodesAreRefused() throws Exception {
        int port = gateway(TestSupport.FPE);
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            MongoChannel channel = new MongoChannel("client", socket.getInputStream(), socket.getOutputStream(), 48_000_000);
            channel.write(new OpQuery(0, "wdx1.persons", 0, 1, new BsonDocument("lastName", new BsonInt32(1)), new byte[0])
                    .encode(1));
            OpReply reply = OpReply.parse(channel.read());
            assertEquals(Wire.REPLY_QUERY_FAILURE, reply.responseFlags());
            assertEquals(50000, reply.documents().get(0).getInt32("code").getValue());

            channel.write(WireMessage.of(2, 0, Wire.OP_INSERT, new byte[]{0, 0, 0, 0, 'x', 0, 5, 0, 0, 0, 0}));
            assertNull(channel.read(), "the connection is closed: OP_INSERT would bypass the protection");
        }
        assertTrue(server.commands.isEmpty(), "nothing reached the server");
    }
}
