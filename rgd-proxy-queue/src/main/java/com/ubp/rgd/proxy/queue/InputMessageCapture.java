package com.ubp.rgd.proxy.queue;

import com.ubp.rgd.proxy.queue.payload.QueuePayload;
import com.ubp.rgd.proxy.queue.payload.QueuePayloadFormat;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.jms.BytesMessage;
import jakarta.jms.Message;
import jakarta.jms.TextMessage;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.UUID;

@ApplicationScoped
public class InputMessageCapture {

    private static final Logger LOG = LoggerFactory.getLogger(InputMessageCapture.class);
    private final boolean enabled;
    private final String directory;
    private final int maxFiles;
    private final long maxBytes;
    private boolean limitReported;

    @Inject
    public InputMessageCapture(
            @ConfigProperty(name = "proxy.queue.input-capture.enabled", defaultValue = "false") boolean enabled,
            @ConfigProperty(name = "proxy.queue.input-capture.directory", defaultValue = "./debug/mq-input") String directory,
            @ConfigProperty(name = "proxy.queue.input-capture.max-files", defaultValue = "100") int maxFiles,
            @ConfigProperty(name = "proxy.queue.input-capture.max-bytes", defaultValue = "1048576") long maxBytes) {
        this.enabled = enabled;
        this.directory = directory;
        this.maxFiles = maxFiles;
        this.maxBytes = maxBytes;
        if (enabled && (directory.isBlank() || maxFiles < 1 || maxBytes < 1)) {
            throw new IllegalArgumentException("Input capture requires a directory and positive max-files/max-bytes");
        }
    }

    public synchronized void save(String route, Message message, QueuePayload payload) {
        if (!enabled || payload.format() != QueuePayloadFormat.XML) {
            return;
        }
        Path pending = null;
        String sourceMessageId = "unavailable";
        try {
            sourceMessageId = message.getJMSMessageID();
            Path root = Path.of(directory).toAbsolutePath().normalize();
            Files.createDirectories(root);
            try (var files = Files.list(root)) {
                if (files.filter(path -> path.getFileName().toString().startsWith("rgd-mq-"))
                        .limit(maxFiles).count() >= maxFiles) {
                    if (!limitReported) {
                        LOG.warn("MQ_INPUT_CAPTURE_LIMIT directory={} maxFiles={} capturePaused=true", root, maxFiles);
                        limitReported = true;
                    }
                    return;
                }
            }
            limitReported = false;
            byte[] body;
            if (message instanceof BytesMessage bytes) {
                if (bytes.getBodyLength() > maxBytes) {
                    LOG.warn("MQ_INPUT_CAPTURE_SKIPPED route={} sourceMessageId={} reason=message_too_large maxBytes={}",
                            route, sourceMessageId, maxBytes);
                    return;
                }
                body = message.getBody(byte[].class);
            } else if (message instanceof TextMessage text) {
                String original = text.getText();
                if (original.length() > maxBytes) {
                    LOG.warn("MQ_INPUT_CAPTURE_SKIPPED route={} sourceMessageId={} reason=message_too_large maxBytes={}",
                            route, sourceMessageId, maxBytes);
                    return;
                }
                var encoded = payload.charset().newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(original));
                body = new byte[encoded.remaining()];
                encoded.get(body);
            } else {
                return;
            }
            if (body == null || body.length > maxBytes) {
                LOG.warn("MQ_INPUT_CAPTURE_SKIPPED route={} sourceMessageId={} reason=message_too_large maxBytes={}",
                        route, sourceMessageId, maxBytes);
                return;
            }
            String name = "rgd-mq-" + Instant.now().toEpochMilli() + "-" + filePart(route) + "-"
                    + filePart(sourceMessageId) + "-" + UUID.randomUUID();
            pending = root.resolve(name + ".tmp");
            Path destination = root.resolve(name + ".xml");
            Files.write(pending, body, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            Files.move(pending, destination, StandardCopyOption.ATOMIC_MOVE);
            pending = null;
            LOG.info("MQ_INPUT_CAPTURED route={} sourceMessageId={} file={} bytes={}",
                    route, sourceMessageId, destination, body.length);
        } catch (Exception failure) {
            LOG.warn("MQ_INPUT_CAPTURE_FAILED route={} sourceMessageId={} failureType={} processingContinues=true",
                    route, sourceMessageId, failure.getClass().getSimpleName());
        } finally {
            if (pending != null) {
                try {
                    Files.deleteIfExists(pending);
                } catch (Exception failure) {
                    LOG.warn("MQ_INPUT_CAPTURE_CLEANUP_FAILED failureType={}", failure.getClass().getSimpleName());
                }
            }
        }
    }

    private static String filePart(String value) {
        String safe = value == null ? "unknown" : value.replaceAll("[^A-Za-z0-9_-]", "_");
        return safe.substring(0, Math.min(safe.length(), 48));
    }
}