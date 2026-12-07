package com.ubp.rgd.proxy.queue.transport;

import com.ubp.rgd.proxy.queue.FailureClassifier;
import jakarta.jms.JMSException;

/**
 * A Jakarta Messaging failure crossing a functional interface. Always transient, see {@link FailureClassifier}.
 */
public class UncheckedJmsException extends RuntimeException {

    public UncheckedJmsException(JMSException cause) {
        super(cause.getMessage(), cause);
    }
}
