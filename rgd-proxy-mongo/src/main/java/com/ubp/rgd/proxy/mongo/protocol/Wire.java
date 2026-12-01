package com.ubp.rgd.proxy.mongo.protocol;

/**
 * Constants of the MongoDB wire protocol, see
 * <a href="https://www.mongodb.com/docs/manual/reference/mongodb-wire-protocol/">MongoDB Wire Protocol</a>.
 */
public final class Wire {

    private Wire() {
    }

    /** Length of the standard message header: messageLength, requestID, responseTo, opCode. */
    public static final int HEADER_LENGTH = 16;

    /** The largest message a server accepts by default ({@code maxMessageSizeBytes}). */
    public static final int DEFAULT_MAX_MESSAGE_SIZE = 48_000_000;

    public static final int OP_REPLY = 1;
    public static final int OP_UPDATE = 2001;
    public static final int OP_INSERT = 2002;
    public static final int OP_QUERY = 2004;
    public static final int OP_GET_MORE = 2005;
    public static final int OP_DELETE = 2006;
    public static final int OP_KILL_CURSORS = 2007;
    public static final int OP_COMPRESSED = 2012;
    public static final int OP_MSG = 2013;

    /** OP_MSG: a CRC-32C checksum ends the message. */
    public static final int FLAG_CHECKSUM_PRESENT = 1;
    /** OP_MSG: another message follows without any request in between. */
    public static final int FLAG_MORE_TO_COME = 1 << 1;
    /** OP_MSG: the client accepts several replies to its request (exhaust cursors, streaming hello). */
    public static final int FLAG_EXHAUST_ALLOWED = 1 << 16;

    /** OP_MSG section holding the command or reply document. */
    public static final int SECTION_BODY = 0;
    /** OP_MSG section holding a document sequence, such as the {@code documents} of an insert. */
    public static final int SECTION_SEQUENCE = 1;

    /** OP_REPLY: the query failed, the single document is the error. */
    public static final int REPLY_QUERY_FAILURE = 2;

    /** @return whether a message can start with these opcode bytes: used to tell plain clients from TLS ones */
    public static boolean isKnownOpCode(int opCode) {
        return switch (opCode) {
            case OP_REPLY, OP_UPDATE, OP_INSERT, OP_QUERY, OP_GET_MORE, OP_DELETE, OP_KILL_CURSORS, OP_COMPRESSED,
                 OP_MSG -> true;
            default -> false;
        };
    }
}
