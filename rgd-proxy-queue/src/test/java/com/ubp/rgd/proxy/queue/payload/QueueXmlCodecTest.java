package com.ubp.rgd.proxy.queue.payload;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QueueXmlCodecTest {

    @Test
    @DisplayName("Parses and serializes XML with its declared encoding")
    void roundTripsXmlWithEncoding() throws Exception {
        String xml = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><person><name>Andr\u00e9</name></person>";
        var document = QueueXmlCodec.parse(xml);

        String output = QueueXmlCodec.serialize(document, StandardCharsets.ISO_8859_1);

        assertEquals("ISO-8859-1", document.getXmlEncoding());
        assertEquals("Andr\u00e9", document.getElementsByTagName("name").item(0).getTextContent());
        assertEquals("ISO-8859-1", output.substring(output.indexOf("encoding=\"") + 10,
                output.indexOf('"', output.indexOf("encoding=\"") + 10)));
        assertEquals("Andr\u00e9", QueueXmlCodec.parse(output).getElementsByTagName("name").item(0).getTextContent());
    }

    @Test
    @DisplayName("Rejects XML external entity declarations")
    void rejectsDoctypeAndExternalEntity() {
        assertThrows(InvalidMessageException.class, () -> QueueXmlCodec.parse(
                "<!DOCTYPE root [<!ENTITY x SYSTEM 'file:///etc/passwd'>]><root>&x;</root>"));
    }
}