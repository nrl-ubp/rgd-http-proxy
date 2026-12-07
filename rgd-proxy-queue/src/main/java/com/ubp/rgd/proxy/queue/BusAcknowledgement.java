package com.ubp.rgd.proxy.queue;

import com.ubp.rgd.proxy.queue.payload.InvalidMessageException;
import com.ubp.rgd.proxy.queue.payload.QueuePayload;
import com.ubp.rgd.proxy.queue.payload.QueuePayloadFormat;
import com.ubp.rgd.proxy.queue.payload.QueueXmlCodec;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

public final class BusAcknowledgement {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HHmmss", Locale.ROOT);

    public record Prepared(String normalizedPayload, String success, String failure) {
    }

    private BusAcknowledgement() {
    }

    public static Prepared prepare(QueuePayload payload) throws InvalidMessageException {
        if (payload.format() != QueuePayloadFormat.XML) {
            throw new InvalidMessageException("BUS acknowledgements require an XML message");
        }

        Document document = QueueXmlCodec.parse(payload.content());
        Element header = requiredHeader(document);
        String messageId = childText(header, "id_msg_bus");
        if (messageId == null || messageId.isBlank()) {
            throw new InvalidMessageException("BUS header has no id_msg_bus");
        }

        setHeaderValue(header, "id_emet_app", "RGD");
        setHeaderValue(header, "id_emet_user", "RGD_ONLINE");
        LocalDateTime now = LocalDateTime.now();
        setHeaderValue(header, "date_msg_app", DATE.format(now));
        setHeaderValue(header, "time_msg_app", TIME.format(now));

        String normalized = QueueXmlCodec.serialize(document, payload.charset());
        return new Prepared(normalized, createAcknowledgement(header, messageId, true, payload),
                createAcknowledgement(header, messageId, false, payload));
    }

    private static String createAcknowledgement(Element header, String messageId, boolean success, QueuePayload payload)
            throws InvalidMessageException {
        Document acknowledgement = QueueXmlCodec.parse("<ubp_edm/>");
        Element root = acknowledgement.getDocumentElement();
        root.appendChild(acknowledgement.importNode(header, true));

        Element replies = acknowledgement.createElement("reply_LIST");
        root.appendChild(replies);
        Element reply = acknowledgement.createElement("reply");
        replies.appendChild(reply);
        appendText(acknowledgement, reply, "id_query_msg_bus", messageId);
        appendText(acknowledgement, reply, "code_gravity", success ? "0" : "6");
        appendText(acknowledgement, reply, "code_error", success ? "0" : "50005");
        appendText(acknowledgement, reply, "desc_error", success ? "SUCCESS" : "TRANSFORMATION_FAILED");
        return QueueXmlCodec.serialize(acknowledgement, payload.charset());
    }

    private static Element requiredHeader(Document document) throws InvalidMessageException {
        Element root = document.getDocumentElement();
        Element header = childElement(root, "hdr");
        if (header == null) {
            throw new InvalidMessageException("BUS message has no hdr element");
        }
        return header;
    }

    private static void setHeaderValue(Element header, String name, String value) {
        Element element = childElement(header, name);
        if (element != null) {
            element.setTextContent(value);
        }
    }

    private static String childText(Element parent, String name) {
        Element child = childElement(parent, name);
        return child == null ? null : child.getTextContent();
    }

    private static Element childElement(Element parent, String name) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && name.equals(element.getNodeName())) {
                return element;
            }
        }
        return null;
    }

    private static void appendText(Document document, Element parent, String name, String value) {
        Element element = document.createElement(name);
        element.appendChild(document.createTextNode(value));
        parent.appendChild(element);
    }
}