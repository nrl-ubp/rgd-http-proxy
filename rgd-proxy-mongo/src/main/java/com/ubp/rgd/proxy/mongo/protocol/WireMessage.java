package com.ubp.rgd.proxy.mongo.protocol;

/**
 * A whole wire protocol message, header included, as read or about to be written.
 *
 * @param requestId  the id the sender gave the message
 * @param responseTo the id of the request it answers, 0 for a request
 * @param opCode     its kind
 * @param bytes      the message, header included
 */
public record WireMessage(int requestId, int responseTo, int opCode, byte[] bytes) {

    public int length() {
        return bytes.length;
    }

    /** Build a message from its body, the bytes following the header. */
    public static WireMessage of(int requestId, int responseTo, int opCode, byte[] body) {
        byte[] bytes = new byte[Wire.HEADER_LENGTH + body.length];
        putInt(bytes, 0, bytes.length);
        putInt(bytes, 4, requestId);
        putInt(bytes, 8, responseTo);
        putInt(bytes, 12, opCode);
        System.arraycopy(body, 0, bytes, Wire.HEADER_LENGTH, body.length);
        return new WireMessage(requestId, responseTo, opCode, bytes);
    }

    static int getInt(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFF) | (bytes[offset + 1] & 0xFF) << 8 | (bytes[offset + 2] & 0xFF) << 16
                | (bytes[offset + 3] & 0xFF) << 24;
    }

    static void putInt(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) value;
        bytes[offset + 1] = (byte) (value >>> 8);
        bytes[offset + 2] = (byte) (value >>> 16);
        bytes[offset + 3] = (byte) (value >>> 24);
    }
}
