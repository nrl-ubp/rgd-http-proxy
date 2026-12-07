package com.ubp.rgd.proxy.queue.payload;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.jms.BytesMessage;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.TextMessage;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@ApplicationScoped
public class QueuePayloadCodec {

    public static final String IBM_CHARSET_PROPERTY = "JMS_IBM_Character_Set";
    private static final Pattern XML_ENCODING = Pattern.compile(
            "(?i)^\\s*<\\?xml\\s+[^?]*encoding\\s*=\\s*['\"]([^'\"]+)['\"]");
    private static final Map<String, String> COMMON_CCSIDS = Map.of(
            "37", "IBM037",
            "500", "IBM500",
            "819", "ISO-8859-1",
            "1200", "UTF-16BE",
            "1202", "UTF-16LE",
            "1208", "UTF-8");

    public QueuePayload decode(Message message) throws JMSException, InvalidMessageException {
        Object charsetProperty = message.propertyExists(IBM_CHARSET_PROPERTY)
            ? message.getObjectProperty(IBM_CHARSET_PROPERTY) : null;
        String charsetName = charsetProperty == null ? null : charsetProperty.toString();
        if (message instanceof TextMessage textMessage) {
            return fromText(textMessage.getText(), charsetName);
        }
        if (message instanceof BytesMessage) {
            return fromBytes(message.getBody(byte[].class), charsetName);
        }
        throw new InvalidMessageException("Only JMS text and bytes messages are supported");
    }

    static QueuePayload fromText(String text, String charsetName) throws InvalidMessageException {
        String content = removeBom(text == null ? "" : text);
        QueuePayloadFormat format = detectFormat(content);
        Charset charset = charsetForProperty(charsetName);
        if (charset == null) {
            charset = declaredXmlCharset(content);
        }
        return new QueuePayload(content, format, charset == null ? StandardCharsets.UTF_8 : charset);
    }

    static QueuePayload fromBytes(byte[] bytes, String charsetName) throws InvalidMessageException {
        if (bytes == null) {
            throw new InvalidMessageException("The message body is empty");
        }
        Bom bom = detectBom(bytes);
        String probe = new String(bytes, bom.offset(), Math.min(bytes.length - bom.offset(), 256),
                StandardCharsets.ISO_8859_1);
        Charset charset = charsetForProperty(charsetName);
        if (charset == null) {
            charset = bom.charset() == null ? xmlBytePatternCharset(bytes) : bom.charset();
        }
        if (charset == null) {
            charset = declaredXmlCharset(probe);
        }
        if (charset == null) {
            charset = StandardCharsets.UTF_8;
        }
        int offset = bom.charset() != null && charset.equals(bom.charset()) ? bom.offset() : 0;
        final String content;
        try {
            content = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset)).toString();
        } catch (CharacterCodingException e) {
            throw new InvalidMessageException("The message body is invalid for its declared character set");
        }
        String withoutBom = removeBom(content);
        return new QueuePayload(withoutBom, detectFormat(withoutBom), charset);
    }

    static QueuePayloadFormat detectFormat(String content) throws InvalidMessageException {
        String trimmed = removeBom(content).stripLeading();
        if (trimmed.startsWith("<")) {
            return QueuePayloadFormat.XML;
        }
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return QueuePayloadFormat.JSON;
        }
        throw new InvalidMessageException("The message body is neither a JSON object or array nor XML");
    }

    public static Charset charsetForProperty(String charsetName) throws InvalidMessageException {
        if (charsetName == null || charsetName.isBlank()) {
            return null;
        }
        String normalized = charsetName.trim();
        String mapped = COMMON_CCSIDS.get(normalized);
        try {
            if (mapped != null) {
                return Charset.forName(mapped);
            }
            if (normalized.chars().allMatch(Character::isDigit)) {
                try {
                    return Charset.forName("Cp" + normalized);
                } catch (IllegalArgumentException ignored) {
                    // Some JVMs expose IBM CCSIDs by name rather than their Cp alias.
                }
            }
            return Charset.forName(normalized);
        } catch (IllegalArgumentException e) {
            throw new InvalidMessageException("The message declares an unsupported character set");
        }
    }

    private static Charset declaredXmlCharset(String content) throws InvalidMessageException {
        Matcher matcher = XML_ENCODING.matcher(content);
        return matcher.find() ? charsetForProperty(matcher.group(1)) : null;
    }

    private static String removeBom(String value) {
        return value != null && value.startsWith("\uFEFF") ? value.substring(1) : value;
    }

    private static Bom detectBom(byte[] bytes) {
        if (startsWith(bytes, 0x00, 0x00, 0xFE, 0xFF)) {
            return new Bom(charset("UTF-32BE"), 4);
        }
        if (startsWith(bytes, 0xFF, 0xFE, 0x00, 0x00)) {
            return new Bom(charset("UTF-32LE"), 4);
        }
        if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) {
            return new Bom(StandardCharsets.UTF_8, 3);
        }
        if (startsWith(bytes, 0xFE, 0xFF)) {
            return new Bom(StandardCharsets.UTF_16BE, 2);
        }
        if (startsWith(bytes, 0xFF, 0xFE)) {
            return new Bom(StandardCharsets.UTF_16LE, 2);
        }
        return new Bom(null, 0);
    }

    private static Charset xmlBytePatternCharset(byte[] bytes) {
        if (startsWith(bytes, 0x00, 0x00, 0x00, 0x3C)) {
            return Charset.forName("UTF-32BE");
        }
        if (startsWith(bytes, 0x3C, 0x00, 0x00, 0x00)) {
            return Charset.forName("UTF-32LE");
        }
        if (startsWith(bytes, 0x00, 0x3C, 0x00, 0x3F)) {
            return StandardCharsets.UTF_16BE;
        }
        if (startsWith(bytes, 0x3C, 0x00, 0x3F, 0x00)) {
            return StandardCharsets.UTF_16LE;
        }
        return null;
    }

    private static Charset charset(String name) {
        return Charset.forName(name);
    }

    private static boolean startsWith(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if ((bytes[i] & 0xFF) != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private record Bom(Charset charset, int offset) {
    }
}