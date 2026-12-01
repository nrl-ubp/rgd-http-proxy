package com.ubp.rgd.proxy.mongo.protocol;

import org.bson.BsonDocument;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32C;

/**
 * An OP_MSG: flag bits, one body document and document sequences (kind 1 sections, such as the
 * {@code documents} of an insert sent by a driver), then an optional CRC-32C checksum.
 * <p>
 * The documents are decoded on demand, and the message is only re-encoded when one of them changed;
 * otherwise its original bytes are relayed.
 */
public final class OpMsg {

    private final WireMessage original;
    private int flags;
    private final byte[] rawBody;
    private BsonDocument body;
    private final Map<String, Sequence> sequences = new LinkedHashMap<>();
    private boolean modified;

    private OpMsg(WireMessage original, int flags, byte[] rawBody) {
        this.original = original;
        this.flags = flags;
        this.rawBody = rawBody;
    }

    /** A document sequence: its raw documents, decoded on demand. */
    public static final class Sequence {
        private final List<byte[]> raw;
        private List<BsonDocument> documents;

        Sequence(List<byte[]> raw) {
            this.raw = raw;
        }

        /** @return the documents, decoded once; changes to them are re-encoded with the message */
        public List<BsonDocument> documents() {
            if (documents == null) {
                documents = new ArrayList<>(raw.size());
                raw.forEach(bytes -> documents.add(Bson.decode(bytes)));
            }
            return documents;
        }

        public int size() {
            return raw.size();
        }
    }

    public static OpMsg parse(WireMessage message) throws WireProtocolException {
        byte[] bytes = message.bytes();
        int end = bytes.length;
        if (end < Wire.HEADER_LENGTH + 5) {
            throw new WireProtocolException("OP_MSG too short");
        }
        int flags = WireMessage.getInt(bytes, Wire.HEADER_LENGTH);
        if ((flags & Wire.FLAG_CHECKSUM_PRESENT) != 0) {
            end -= 4;
        }
        int position = Wire.HEADER_LENGTH + 4;
        byte[] rawBody = null;
        Map<String, Sequence> sequences = new LinkedHashMap<>();
        while (position < end) {
            int kind = bytes[position++];
            if (kind == Wire.SECTION_BODY) {
                int length = checkedLength(bytes, position, end);
                if (rawBody != null) {
                    throw new WireProtocolException("OP_MSG with two body sections");
                }
                rawBody = java.util.Arrays.copyOfRange(bytes, position, position + length);
                position += length;
            } else if (kind == Wire.SECTION_SEQUENCE) {
                int size = checkedLength(bytes, position, end);
                int sectionEnd = position + size;
                int nameStart = position + 4;
                int nameEnd = nameStart;
                while (nameEnd < sectionEnd && bytes[nameEnd] != 0) {
                    nameEnd++;
                }
                if (nameEnd >= sectionEnd) {
                    throw new WireProtocolException("OP_MSG document sequence without identifier");
                }
                String identifier = new String(bytes, nameStart, nameEnd - nameStart, StandardCharsets.UTF_8);
                List<byte[]> documents = new ArrayList<>();
                int documentPosition = nameEnd + 1;
                while (documentPosition < sectionEnd) {
                    int length = checkedLength(bytes, documentPosition, sectionEnd);
                    documents.add(java.util.Arrays.copyOfRange(bytes, documentPosition, documentPosition + length));
                    documentPosition += length;
                }
                sequences.put(identifier, new Sequence(documents));
                position = sectionEnd;
            } else {
                throw new WireProtocolException("Unknown OP_MSG section kind " + kind);
            }
        }
        if (rawBody == null) {
            throw new WireProtocolException("OP_MSG without body section");
        }
        OpMsg msg = new OpMsg(message, flags, rawBody);
        msg.sequences.putAll(sequences);
        return msg;
    }

    private static int checkedLength(byte[] bytes, int position, int end) throws WireProtocolException {
        if (position + 4 > end) {
            throw new WireProtocolException("Truncated OP_MSG section");
        }
        int length = WireMessage.getInt(bytes, position);
        if (length < 5 || position + length > end) {
            throw new WireProtocolException("OP_MSG section length " + length + " out of the message");
        }
        return length;
    }

    public WireMessage original() {
        return original;
    }

    public int flags() {
        return flags;
    }

    public boolean moreToCome() {
        return (flags & Wire.FLAG_MORE_TO_COME) != 0;
    }

    public boolean exhaustAllowed() {
        return (flags & Wire.FLAG_EXHAUST_ALLOWED) != 0;
    }

    /** @return the body, decoded once; changes to it are re-encoded with the message */
    public BsonDocument body() {
        if (body == null) {
            body = Bson.decode(rawBody);
        }
        return body;
    }

    /** @return the document sequence of that identifier, {@code null} when absent */
    public Sequence sequence(String identifier) {
        return sequences.get(identifier);
    }

    public Map<String, Sequence> sequences() {
        return sequences;
    }

    /** Mark the message as modified: it is re-encoded rather than relayed as it was. */
    public void markModified() {
        modified = true;
    }

    public boolean isModified() {
        return modified;
    }

    /** Remove a flag, such as moreToCome on a reply the gateway ends a stream with. */
    public void clearFlag(int flag) {
        if ((flags & flag) != 0) {
            flags &= ~flag;
            modified = true;
        }
    }

    /** @return the message to send: the original one, or the re-encoded one when modified */
    public WireMessage toMessage() {
        if (!modified) {
            return original;
        }
        return encode(original.requestId(), original.responseTo(), flags, body(), sequences);
    }

    /** Encode an OP_MSG; a checksum is computed when the flags ask for one. */
    public static WireMessage encode(int requestId, int responseTo, int flags, BsonDocument body,
                                     Map<String, Sequence> sequences) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(512);
        writeInt(out, flags);
        out.write(Wire.SECTION_BODY);
        out.writeBytes(Bson.encode(body));
        if (sequences != null) {
            for (Map.Entry<String, Sequence> entry : sequences.entrySet()) {
                Sequence sequence = entry.getValue();
                ByteArrayOutputStream section = new ByteArrayOutputStream(256);
                section.writeBytes(entry.getKey().getBytes(StandardCharsets.UTF_8));
                section.write(0);
                if (sequence.documents != null) {
                    sequence.documents.forEach(document -> section.writeBytes(Bson.encode(document)));
                } else {
                    sequence.raw.forEach(section::writeBytes);
                }
                out.write(Wire.SECTION_SEQUENCE);
                writeInt(out, section.size() + 4);
                out.writeBytes(section.toByteArray());
            }
        }
        boolean checksum = (flags & Wire.FLAG_CHECKSUM_PRESENT) != 0;
        byte[] content = out.toByteArray();
        WireMessage message = WireMessage.of(requestId, responseTo, Wire.OP_MSG,
                checksum ? java.util.Arrays.copyOf(content, content.length + 4) : content);
        if (checksum) {
            byte[] bytes = message.bytes();
            CRC32C crc = new CRC32C();
            crc.update(bytes, 0, bytes.length - 4);
            WireMessage.putInt(bytes, bytes.length - 4, (int) crc.getValue());
        }
        return message;
    }

    /** A reply carrying a single body document. */
    public static WireMessage reply(int requestId, int responseTo, BsonDocument body) {
        return encode(requestId, responseTo, 0, body, null);
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write(value);
        out.write(value >>> 8);
        out.write(value >>> 16);
        out.write(value >>> 24);
    }
}
