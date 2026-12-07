package com.ubp.rgd.proxy.queue.payload;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import org.xml.sax.InputSource;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBElement;
import jakarta.xml.bind.Marshaller;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.Charset;
import javax.xml.namespace.QName;

public final class QueueXmlCodec {

    private static final JAXBContext JAXB_CONTEXT = createJaxbContext();

    private QueueXmlCodec() {
    }

    public static Document parse(String xml) throws InvalidMessageException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new DefaultHandler() {
                @Override
                public void fatalError(SAXParseException exception) throws SAXException {
                    throw exception;
                }
            });
            builder.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
            return builder.parse(new InputSource(new StringReader(xml)));
        } catch (Exception e) {
            throw new InvalidMessageException("The XML message is not well-formed or contains a forbidden declaration");
        }
    }

    public static String serialize(Document document, Charset charset) throws InvalidMessageException {
        try {
            Element root = document.getDocumentElement();
            String namespace = root.getNamespaceURI() == null ? "" : root.getNamespaceURI();
            String prefix = root.getPrefix() == null ? "" : root.getPrefix();
            QName name = new QName(namespace, root.getLocalName() == null ? root.getNodeName() : root.getLocalName(),
                    prefix);
            JAXBElement<Object> element = new JAXBElement<>(name, Object.class, root);
            Marshaller marshaller = JAXB_CONTEXT.createMarshaller();
            marshaller.setProperty(Marshaller.JAXB_FORMATTED_OUTPUT, true);
            marshaller.setProperty(Marshaller.JAXB_ENCODING, charset.name());
            StringWriter output = new StringWriter();
            marshaller.marshal(element, output);
            return output.toString();
        } catch (Exception e) {
            throw new InvalidMessageException("The XML message could not be serialized");
        }
    }

    private static JAXBContext createJaxbContext() {
        try {
            return JAXBContext.newInstance(Object.class);
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}