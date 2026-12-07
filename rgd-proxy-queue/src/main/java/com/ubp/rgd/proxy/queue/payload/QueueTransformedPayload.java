package com.ubp.rgd.proxy.queue.payload;

import java.nio.charset.Charset;

public record QueueTransformedPayload(String content, Charset charset) {
}