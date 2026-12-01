package com.ubp.rgd.proxy.mongo.protocol;

import org.bson.BsonBinaryReader;
import org.bson.BsonBinaryWriter;
import org.bson.BsonDocument;
import org.bson.codecs.BsonDocumentCodec;
import org.bson.codecs.DecoderContext;
import org.bson.codecs.EncoderContext;
import org.bson.io.BasicOutputBuffer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Lossless conversions between BSON bytes and mutable {@link BsonDocument} trees. */
public final class Bson {

    private static final BsonDocumentCodec CODEC = new BsonDocumentCodec();

    private Bson() {
    }

    /** Decode the document starting at {@code offset}; every BSON type is kept as it is. */
    public static BsonDocument decode(byte[] bytes, int offset, int length) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes, offset, length).slice().order(ByteOrder.LITTLE_ENDIAN);
        try (BsonBinaryReader reader = new BsonBinaryReader(buffer)) {
            return CODEC.decode(reader, DecoderContext.builder().build());
        }
    }

    public static BsonDocument decode(byte[] bytes) {
        return decode(bytes, 0, bytes.length);
    }

    public static byte[] encode(BsonDocument document) {
        BasicOutputBuffer buffer = new BasicOutputBuffer();
        try (BsonBinaryWriter writer = new BsonBinaryWriter(buffer)) {
            CODEC.encode(writer, document, EncoderContext.builder().build());
        }
        return buffer.toByteArray();
    }

    /** @return the length of the document starting at {@code offset}, its first int32 */
    public static int documentLength(byte[] bytes, int offset) {
        return WireMessage.getInt(bytes, offset);
    }
}
