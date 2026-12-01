package com.ubp.rgd.proxy.mongo.protocol;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One leg of a MongoDB connection: reads and writes whole messages. Reads are done by a single
 * thread; writes are serialised, so that a reply the gateway writes itself never interleaves with a
 * relayed one.
 */
public final class MongoChannel {

    private final String name;
    private final InputStream input;
    private final OutputStream output;
    private final int maxMessageSize;

    public MongoChannel(String name, InputStream input, OutputStream output, int maxMessageSize) {
        this.name = name;
        this.input = input;
        this.output = output;
        this.maxMessageSize = maxMessageSize;
    }

    public String name() {
        return name;
    }

    /**
     * Read the next message.
     *
     * @return the message, or {@code null} when the peer closed the connection between two messages
     * @throws WireProtocolException when the announced length is not acceptable
     */
    public WireMessage read() throws IOException {
        byte[] header = new byte[Wire.HEADER_LENGTH];
        int first = input.read();
        if (first < 0) {
            return null;
        }
        header[0] = (byte) first;
        readFully(header, 1, Wire.HEADER_LENGTH - 1);
        int length = WireMessage.getInt(header, 0);
        if (length < Wire.HEADER_LENGTH || length > maxMessageSize) {
            throw new WireProtocolException(name + ": invalid message length " + length + " (at most " + maxMessageSize
                    + " bytes)");
        }
        byte[] bytes = new byte[length];
        System.arraycopy(header, 0, bytes, 0, Wire.HEADER_LENGTH);
        readFully(bytes, Wire.HEADER_LENGTH, length - Wire.HEADER_LENGTH);
        return new WireMessage(WireMessage.getInt(bytes, 4), WireMessage.getInt(bytes, 8), WireMessage.getInt(bytes, 12),
                bytes);
    }

    /** Serialises the writes; a lock rather than a monitor, so that a blocked write does not pin a virtual thread. */
    private final ReentrantLock writeLock = new ReentrantLock();

    public void write(WireMessage message) throws IOException {
        writeLock.lock();
        try {
            output.write(message.bytes());
            output.flush();
        } finally {
            writeLock.unlock();
        }
    }

    private void readFully(byte[] buffer, int offset, int length) throws IOException {
        int read = 0;
        while (read < length) {
            int count = input.read(buffer, offset + read, length - read);
            if (count < 0) {
                throw new EOFException(name + ": connection closed inside a message");
            }
            read += count;
        }
    }
}
