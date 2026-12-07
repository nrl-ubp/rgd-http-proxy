package com.ubp.rgd.proxy.queue;

import com.ubp.rgd.proxy.queue.payload.InvalidMessageException;
import com.ubp.rgd.proxy.queue.payload.QueuePayload;
import com.ubp.rgd.proxy.queue.payload.QueuePayloadCodec;
import com.ubp.rgd.proxy.queue.payload.QueuePayloadFormat;
import com.ubp.rgd.proxy.queue.payload.QueueTransformedPayload;
import com.ubp.rgd.proxy.queue.payload.QueueXmlCodec;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ubp.rgd.proxy.queue.config.QueueEntityTransformConfig;
import com.ubp.rgd.proxy.queue.config.QueueRouteConfig;
import com.ubp.rgd.proxy.transform.DefaultSecretsManagerProvider;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import com.ubp.rgd.proxy.transform.TransformException;
import com.ubp.rgd.proxy.transform.config.EntityTransformConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathExpressionException;
import javax.xml.xpath.XPathFactory;
import javax.xml.XMLConstants;
import javax.xml.namespace.NamespaceContext;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Detects JSON or XML from the message body. XML values are adapted to a temporary JSON object for the
 * existing transformer SPI, then written back into the original secure DOM.
 */
@ApplicationScoped
public class QueueMessageTransformer {

    private static final ObjectMapper STRICT_JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final EndPointTransformer transformer;
    private final DefaultSecretsManagerProvider secretsManagers;
    private final QueuePayloadCodec payloadCodec;
    private final InputMessageCapture inputCapture;

    @Inject
    public QueueMessageTransformer(EndPointTransformer transformer, DefaultSecretsManagerProvider secretsManagers,
                                   QueuePayloadCodec payloadCodec, InputMessageCapture inputCapture) {
        this.transformer = transformer;
        this.secretsManagers = secretsManagers;
        this.payloadCodec = payloadCodec;
        this.inputCapture = inputCapture;
    }

    /**
     * @param route   the route, giving the contexts and the entity transformations
     * @param message the received message
    * @return the transformed payload and the input character set
    * @throws InvalidMessageException    when the message type or detected JSON/XML payload is invalid
     * @throws TransformException          when the transformer fails
     * @throws JMSException                when the body cannot be read
     */
    public QueueTransformedPayload transform(QueueRouteConfig route, Message message)
            throws InvalidMessageException, TransformException, JMSException {
        return transform(route, prepare(route, message));
    }

    public PreparedMessage prepare(QueueRouteConfig route, Message message)
            throws InvalidMessageException, JMSException {
        QueuePayload payload = payloadCodec.decode(message);
        inputCapture.save(route.getName(), message, payload);
        BusAcknowledgement.Prepared acknowledgement = route.isBusAcknowledgement()
                ? BusAcknowledgement.prepare(payload) : null;
        if (acknowledgement != null) {
            payload = new QueuePayload(acknowledgement.normalizedPayload(), payload.format(), payload.charset());
        }
        return new PreparedMessage(payload, acknowledgement);
    }

    public QueueTransformedPayload transform(QueueRouteConfig route, PreparedMessage prepared)
            throws InvalidMessageException, TransformException {
        QueuePayload payload = prepared.payload();
        String content = payload.format() == QueuePayloadFormat.JSON
                ? transformJson(route, payload.content())
                : transformXml(route, payload.content(), payload.charset());
        return new QueueTransformedPayload(content, payload.charset());
    }

    public record PreparedMessage(QueuePayload payload, BusAcknowledgement.Prepared acknowledgement) {
    }

    private String transformJson(QueueRouteConfig route, String payload) throws InvalidMessageException,
            TransformException {
        requireJsonDocument(payload);
        return transformer.transformJson(payload, route.sortAttributeTransformsConfig(),
                route.getRightContextEvidences(), route.getProcessingContextEvidences(), secretsManagerFor(route));
    }

    private String transformXml(QueueRouteConfig route, String payload, Charset charset)
            throws InvalidMessageException, TransformException {
        Document document = QueueXmlCodec.parse(payload);
        XPath xpath = XPathFactory.newInstance().newXPath();
        xpath.setNamespaceContext(namespaceContext(route.getXmlNamespaces()));
        ObjectNode values = STRICT_JSON.createObjectNode();
        Map<String, EntityTransformConfig> temporaryMappings = new LinkedHashMap<>();
        List<Node> selectedNodes = new ArrayList<>();
        List<String> keys = new ArrayList<>();

        for (QueueEntityTransformConfig mapping : route.getEntityTransformConfigs()) {
            if (mapping.getXmlPath() == null || mapping.getXmlPath().isBlank()) {
                continue;
            }
            try {
                NodeList nodes = (NodeList) xpath.evaluate(mapping.getXmlPath(), document, XPathConstants.NODESET);
                if (nodes.getLength() == 0 && mapping.isRequired()) {
                    throw new InvalidMessageException("A required XML mapping did not match the message");
                }
                for (int index = 0; index < nodes.getLength(); index++) {
                    if (selectedNodes.size() >= route.getMaxTransformValues()) {
                        throw new InvalidMessageException("The XML message exceeds max-transform-values");
                    }
                    Node node = nodes.item(index);
                    if (node.getNodeType() == Node.ELEMENT_NODE && hasElementChild(node)) {
                        throw new InvalidMessageException("An XML mapping must select a text or leaf element");
                    }
                    String original = nodeValue(node);
                    if (original == null || original.isBlank()) {
                        continue;
                    }
                    String key = "value" + selectedNodes.size();
                    values.put(key, original);
                    EntityTransformConfig temporary = new EntityTransformConfig();
                    temporary.setJsonPath("$." + key);
                    temporary.setRpsClassName(mapping.getRpsClassName());
                    temporary.setRpsPropertyName(mapping.getRpsPropertyName());
                    temporaryMappings.put(temporary.getJsonPath(), temporary);
                    selectedNodes.add(node);
                    keys.add(key);
                }
            } catch (XPathExpressionException e) {
                throw new InvalidMessageException("An XML mapping contains an invalid XPath");
            }
        }
        if (selectedNodes.isEmpty()) {
            if (!route.getEntityTransformConfigs().isEmpty()
                    && route.getEntityTransformConfigs().stream()
                            .noneMatch(mapping -> mapping.getXmlPath() != null && !mapping.getXmlPath().isBlank())) {
                throw new InvalidMessageException("The route has no XML XPath mappings for this message");
            }
            return payload;
        }

        final String jsonValues;
        try {
            jsonValues = STRICT_JSON.writeValueAsString(values);
        } catch (IOException e) {
            throw new InvalidMessageException("XML values could not be prepared for transformation");
        }
        String transformed = transformer.transformJson(jsonValues, temporaryMappings,
                route.getRightContextEvidences(), route.getProcessingContextEvidences(), secretsManagerFor(route));
        JsonNode transformedValues = parseJson(transformed);
        for (int index = 0; index < selectedNodes.size(); index++) {
            JsonNode value = transformedValues.get(keys.get(index));
            if (value == null || !value.isTextual()) {
                throw new InvalidMessageException("The XML transformation returned a non-text value");
            }
            setNodeValue(selectedNodes.get(index), value.asText());
        }
        return QueueXmlCodec.serialize(document, charset);
    }

    /**
     * Protecting uses the default secrets manager of the mapping file. Unprotecting uses none, so
     * that the transformer resolves the secrets manager that created each token.
     */
    UUID secretsManagerFor(QueueRouteConfig route) {
        return route.unprotects() ? null : secretsManagers.defaultSecretsManager();
    }

    private static void requireJsonDocument(String payload) throws InvalidMessageException {
        JsonNode document;
        try {
            document = STRICT_JSON.readTree(payload);
        } catch (JsonProcessingException e) {
            throw new InvalidMessageException("The payload is not valid JSON: " + e.getOriginalMessage());
        }
        if (document == null || !document.isContainerNode()) {
            throw new InvalidMessageException("The payload is not a JSON object or array");
        }
    }

    private static JsonNode parseJson(String json) throws InvalidMessageException {
        try {
            return STRICT_JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new InvalidMessageException("The transformation returned invalid JSON");
        }
    }

    private static String nodeValue(Node node) {
        return node.getNodeType() == Node.ATTRIBUTE_NODE ? node.getNodeValue() : node.getTextContent();
    }

    private static void setNodeValue(Node node, String value) {
        if (node.getNodeType() == Node.ATTRIBUTE_NODE) {
            node.setNodeValue(value);
        } else {
            node.setTextContent(value);
        }
    }

    private static boolean hasElementChild(Node node) {
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child.getNodeType() == Node.ELEMENT_NODE) {
                return true;
            }
        }
        return false;
    }

    private static NamespaceContext namespaceContext(Map<String, String> namespaces) {
        return new NamespaceContext() {
            @Override
            public String getNamespaceURI(String prefix) {
                return namespaces.getOrDefault(prefix, XMLConstants.NULL_NS_URI);
            }

            @Override
            public String getPrefix(String namespaceUri) {
                return namespaces.entrySet().stream().filter(entry -> entry.getValue().equals(namespaceUri))
                        .map(Map.Entry::getKey).findFirst().orElse(null);
            }

            @Override
            public java.util.Iterator<String> getPrefixes(String namespaceUri) {
                return namespaces.entrySet().stream().filter(entry -> entry.getValue().equals(namespaceUri))
                        .map(Map.Entry::getKey).iterator();
            }
        };
    }
}
