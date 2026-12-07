package com.ubp.rgd.proxy.queue.payload;

/**
 * A message the proxy cannot transform whatever the number of attempts: neither a text nor a bytes
 * message, or a payload that is neither a JSON object or array nor XML. Always permanent, see
 * the queue failure classifier: it deliberately carries no cause, so that a parser {@code IOException} is not
 * taken for a transient failure.
 */
public class InvalidMessageException extends Exception {

    public InvalidMessageException(String message) {
        super(message);
    }
}
