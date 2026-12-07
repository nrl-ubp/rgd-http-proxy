package com.ubp.rgd.proxy.queue.payload;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QueuePayloadCodecTest {

    @Test
    @DisplayName("Detects JSON and XML without a format setting")
    void detectsJsonAndXml() throws Exception {
        assertEquals(QueuePayloadFormat.JSON,
                QueuePayloadCodec.fromText("  {\"name\":\"Ada\"}", null).format());
        assertEquals(QueuePayloadFormat.JSON,
                QueuePayloadCodec.fromText("[1,2]", null).format());
        assertEquals(QueuePayloadFormat.XML,
                QueuePayloadCodec.fromText("\uFEFF  <?xml version=\"1.0\"?><person/>", null).format());
    }

    @Test
    @DisplayName("Uses the XML declaration to decode and retain the input charset")
    void detectsDeclaredXmlCharset() throws Exception {
        Charset charset = StandardCharsets.ISO_8859_1;
        byte[] bytes = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><name>Andr\u00e9</name>"
                .getBytes(charset);

        QueuePayload payload = QueuePayloadCodec.fromBytes(bytes, null);

        assertEquals(QueuePayloadFormat.XML, payload.format());
        assertEquals(charset, payload.charset());
        assertEquals("Andr\u00e9", payload.content().substring(payload.content().indexOf("<name>") + 6,
                payload.content().indexOf("</name>")));
    }

        @Test
        @DisplayName("Detects UTF-16 XML from its byte pattern when there is no BOM")
        void detectsXmlBytePatternWithoutBom() throws Exception {
                Charset charset = StandardCharsets.UTF_16BE;
                byte[] bytes = "<?xml version=\"1.0\" encoding=\"UTF-16BE\"?><root/>".getBytes(charset);

                QueuePayload payload = QueuePayloadCodec.fromBytes(bytes, null);

                assertEquals(QueuePayloadFormat.XML, payload.format());
                assertEquals(charset, payload.charset());
        }

    @Test
    @DisplayName("Uses an IBM MQ CCSID property when provided")
    void mapsCommonIbmCcsid() throws Exception {
        QueuePayload payload = QueuePayloadCodec.fromBytes("{\"name\":\"Andr\u00e9\"}".getBytes(StandardCharsets.ISO_8859_1),
                "819");

        assertEquals(StandardCharsets.ISO_8859_1, payload.charset());
        assertEquals("{\"name\":\"Andr\u00e9\"}", payload.content());
    }

        @Test
        @DisplayName("Resolves additional numeric CCSIDs through the JVM IBM charset provider")
        void resolvesNumericCcsidAlias() throws Exception {
                Charset expected = Charset.forName("Cp1252");

                QueuePayload payload = QueuePayloadCodec.fromBytes("{\"name\":\"Andr\u00e9\"}".getBytes(expected),
                                "1252");

                assertEquals(expected, payload.charset());
                assertEquals("{\"name\":\"Andr\u00e9\"}", payload.content());
        }

    @Test
    @DisplayName("Rejects unknown formats and invalid declared encodings")
    void rejectsUnknownFormatAndCharset() {
        assertThrows(InvalidMessageException.class, () -> QueuePayloadCodec.fromText("plain text", null));
        assertThrows(InvalidMessageException.class, () -> QueuePayloadCodec.fromText(
                "<?xml version=\"1.0\" encoding=\"not-a-charset\"?><root/>", null));
    }
}