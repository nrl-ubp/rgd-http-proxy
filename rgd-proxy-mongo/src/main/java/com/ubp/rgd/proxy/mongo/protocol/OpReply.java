package com.ubp.rgd.proxy.mongo.protocol;

import org.bson.BsonDocument;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * The legacy OP_REPLY, the answer to an OP_QUERY: here only to the first {@code hello} of a
 * connection.
 */
public record OpReply(int responseFlags, long cursorId, int startingFrom, List<BsonDocument> documents) {

    public static OpReply parse(WireMessage message) throws WireProtocolException {
        byte[] bytes = message.bytes();
        int position = Wire.HEADER_LENGTH;
        if (bytes.length < position + 20) {
            throw new WireProtocolException("OP_REPLY too short");
        }
        int flags = WireMessage.getInt(bytes, position);
        long cursorId = (WireMessage.getInt(bytes, position + 4) & 0xFFFFFFFFL)
                | ((long) WireMessage.getInt(bytes, position + 8) << 32);
        int startingFrom = WireMessage.getInt(bytes, position + 12);
        int count = WireMessage.getInt(bytes, position + 16);
        position += 20;
        List<BsonDocument> documents = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            if (position + 4 > bytes.length) {
                throw new WireProtocolException("Truncated OP_REPLY");
            }
            int length = Bson.documentLength(bytes, position);
            if (length < 5 || position + length > bytes.length) {
                throw new WireProtocolException("OP_REPLY document out of the message");
            }
            documents.add(Bson.decode(bytes, position, length));
            position += length;
        }
        return new OpReply(flags, cursorId, startingFrom, documents);
    }

    public WireMessage encode(int requestId, int responseTo) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(512);
        OpQuery.writeInt(out, responseFlags);
        OpQuery.writeInt(out, (int) cursorId);
        OpQuery.writeInt(out, (int) (cursorId >>> 32));
        OpQuery.writeInt(out, startingFrom);
        OpQuery.writeInt(out, documents.size());
        documents.forEach(document -> out.writeBytes(Bson.encode(document)));
        return WireMessage.of(requestId, responseTo, Wire.OP_REPLY, out.toByteArray());
    }

    /** A reply carrying one document. */
    public static WireMessage single(int requestId, int responseTo, int flags, BsonDocument document) {
        return new OpReply(flags, 0, 0, List.of(document)).encode(requestId, responseTo);
    }
}
