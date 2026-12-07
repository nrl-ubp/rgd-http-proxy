package com.ubp.rgd.proxy.queue.payload;

import java.nio.charset.Charset;

public record QueuePayload(String content, QueuePayloadFormat format, Charset charset) {
}