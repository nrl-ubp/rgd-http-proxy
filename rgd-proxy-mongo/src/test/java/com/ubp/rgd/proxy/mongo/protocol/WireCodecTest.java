package com.ubp.rgd.proxy.mongo.protocol;

import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WireCodecTest {

    private static WireMessage insertWithSequence(int flags) {
        BsonDocument body = new BsonDocument("insert", new BsonString("persons")).append("$db", new BsonString("wdx1"));
        Map<String, OpMsg.Sequence> sequences = new LinkedHashMap<>();
        sequences.put("documents", sequence(new BsonDocument("lastName", new BsonString("Dupont")),
                new BsonDocument("lastName", new BsonString("Martin"))));
        return OpMsg.encode(7, 0, flags, body, sequences);
    }

    private static OpMsg.Sequence sequence(BsonDocument... documents) {
        try {
            var constructor = OpMsg.Sequence.class.getDeclaredConstructor(List.class);
            constructor.setAccessible(true);
            return constructor.newInstance(List.of(documents).stream().map(Bson::encode).toList());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void opMsgWithADocumentSequenceRoundTrips() throws Exception {
        OpMsg message = OpMsg.parse(insertWithSequence(0));
        assertEquals("persons", message.body().getString("insert").getValue());
        assertEquals(2, message.sequence("documents").size());
        assertSame(message.original(), message.toMessage(), "an unmodified message is relayed as it was");

        message.sequence("documents").documents().get(1).put("lastName", new BsonString("RG{xyz}"));
        message.markModified();
        OpMsg reparsed = OpMsg.parse(message.toMessage());
        assertEquals(7, reparsed.original().requestId());
        assertEquals("RG{xyz}", reparsed.sequence("documents").documents().get(1).getString("lastName").getValue());
        assertEquals("Dupont", reparsed.sequence("documents").documents().get(0).getString("lastName").getValue());
    }

    @Test
    void theChecksumIsRecomputed() throws Exception {
        OpMsg message = OpMsg.parse(insertWithSequence(Wire.FLAG_CHECKSUM_PRESENT));
        message.body().put("ordered", new org.bson.BsonBoolean(false));
        message.markModified();
        byte[] bytes = message.toMessage().bytes();
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, bytes.length - 4);
        assertEquals((int) crc.getValue(), WireMessage.getInt(bytes, bytes.length - 4));
        assertEquals(2, OpMsg.parse(message.toMessage()).sequence("documents").size(), "the checksum is not a section");
    }

    @Test
    void flagsAreRead() throws Exception {
        OpMsg message = OpMsg.parse(OpMsg.encode(1, 0, Wire.FLAG_MORE_TO_COME | Wire.FLAG_EXHAUST_ALLOWED,
                new BsonDocument("ok", new BsonInt32(1)), null));
        assertTrue(message.moreToCome());
        assertTrue(message.exhaustAllowed());
        message.clearFlag(Wire.FLAG_MORE_TO_COME);
        assertTrue(!OpMsg.parse(message.toMessage()).moreToCome());
    }

    @Test
    void malformedMessagesAreRefused() {
        byte[] bytes = insertWithSequence(0).bytes().clone();
        bytes[Wire.HEADER_LENGTH + 4] = 9;
        assertThrows(WireProtocolException.class, () -> OpMsg.parse(new WireMessage(1, 0, Wire.OP_MSG, bytes)));
    }

    @Test
    void theChannelFramesMessagesAndBoundsTheirSize() throws Exception {
        WireMessage first = insertWithSequence(0);
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        new MongoChannel("w", new ByteArrayInputStream(new byte[0]), wire, 1000).write(first);
        MongoChannel reader = new MongoChannel("r", new ByteArrayInputStream(wire.toByteArray()), null, 1000);
        WireMessage read = reader.read();
        assertArrayEquals(first.bytes(), read.bytes());
        assertEquals(Wire.OP_MSG, read.opCode());
        assertNull(reader.read(), "end of stream between messages");

        MongoChannel small = new MongoChannel("r", new ByteArrayInputStream(wire.toByteArray()), null, 50);
        assertThrows(WireProtocolException.class, small::read);
    }

    @Test
    void legacyHelloRoundTrips() throws Exception {
        OpQuery query = new OpQuery(0, "admin.$cmd", 0, -1,
                new BsonDocument("isMaster", new BsonInt32(1)).append("helloOk", org.bson.BsonBoolean.TRUE), new byte[0]);
        OpQuery parsed = OpQuery.parse(query.encode(3));
        assertTrue(parsed.isCommand());
        assertEquals(query.query(), parsed.query());

        WireMessage reply = OpReply.single(9, 3, 0, new BsonDocument("ok", new BsonInt32(1)));
        OpReply parsedReply = OpReply.parse(reply);
        assertEquals(1, parsedReply.documents().size());
        assertNotSame(reply, parsedReply.encode(9, 3));
        assertArrayEquals(reply.bytes(), parsedReply.encode(9, 3).bytes());
    }
}
