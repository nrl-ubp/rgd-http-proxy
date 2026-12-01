package com.ubp.rgd.proxy.mongo.protocol;

import org.bson.BsonDocument;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The legacy OP_QUERY, which drivers still use for their very first {@code hello} / {@code isMaster},
 * before they know the version of the server.
 *
 * @param flags              the query flags
 * @param fullCollectionName such as {@code admin.$cmd}
 * @param query              the query, the command for {@code $cmd}
 * @param rest               what follows the query (numberToSkip/Return excluded): the optional field selector
 */
public record OpQuery(int flags, String fullCollectionName, int numberToSkip, int numberToReturn, BsonDocument query,
                      byte[] rest) {

    public static OpQuery parse(WireMessage message) throws WireProtocolException {
        byte[] bytes = message.bytes();
        int position = Wire.HEADER_LENGTH;
        if (bytes.length < position + 4 + 1 + 8 + 5) {
            throw new WireProtocolException("OP_QUERY too short");
        }
        int flags = WireMessage.getInt(bytes, position);
        position += 4;
        int nameEnd = position;
        while (nameEnd < bytes.length && bytes[nameEnd] != 0) {
            nameEnd++;
        }
        if (nameEnd + 9 >= bytes.length) {
            throw new WireProtocolException("Truncated OP_QUERY");
        }
        String name = new String(bytes, position, nameEnd - position, StandardCharsets.UTF_8);
        position = nameEnd + 1;
        int skip = WireMessage.getInt(bytes, position);
        int toReturn = WireMessage.getInt(bytes, position + 4);
        position += 8;
        int length = Bson.documentLength(bytes, position);
        if (length < 5 || position + length > bytes.length) {
            throw new WireProtocolException("OP_QUERY document out of the message");
        }
        BsonDocument query = Bson.decode(bytes, position, length);
        byte[] rest = Arrays.copyOfRange(bytes, position + length, bytes.length);
        return new OpQuery(flags, name, skip, toReturn, query, rest);
    }

    /** @return whether the query is a command, sent to the {@code $cmd} pseudo collection */
    public boolean isCommand() {
        return fullCollectionName.endsWith(".$cmd");
    }

    public WireMessage encode(int requestId) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        writeInt(out, flags);
        out.writeBytes(fullCollectionName.getBytes(StandardCharsets.UTF_8));
        out.write(0);
        writeInt(out, numberToSkip);
        writeInt(out, numberToReturn);
        out.writeBytes(Bson.encode(query));
        out.writeBytes(rest);
        return WireMessage.of(requestId, 0, Wire.OP_QUERY, out.toByteArray());
    }

    static void writeInt(ByteArrayOutputStream out, int value) {
        out.write(value);
        out.write(value >>> 8);
        out.write(value >>> 16);
        out.write(value >>> 24);
    }
}
