package com.ubp.rgd.proxy.queue.route;

import com.ubp.rgd.proxy.queue.QueueMessageTransformer;
import com.ubp.rgd.proxy.queue.InputMessageCapture;
import com.ubp.rgd.proxy.queue.payload.InvalidMessageException;
import com.ubp.rgd.proxy.queue.payload.QueuePayloadCodec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ubp.rgd.proxy.queue.config.QueueConfigLoader;
import com.ubp.rgd.proxy.queue.config.QueueEndpointConfig;
import com.ubp.rgd.proxy.queue.config.QueueRouteConfig;
import com.ubp.rgd.proxy.queue.config.QueueEntityTransformConfig;
import com.ubp.rgd.proxy.queue.transport.QueueConnections;
import com.ubp.rgd.proxy.queue.transport.QueueListener;
import com.ubp.rgd.proxy.queue.transport.QueueProducer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.jms.BytesMessage;
import jakarta.jms.TextMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

import static com.ubp.rgd.proxy.queue.route.TestBrokers.endpoint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the queue proxy pipelines against embedded brokers standing in for the queue managers QM1 and
 * QM2, with the real FPE transformer.
 */
class QueueProxyServiceTest {

    private static final UUID DEFAULT_SECRETS_MANAGER = UUID.fromString("f234b749-1415-4c94-ac91-accf9f6ce5d2");
    private static final String PERSON = "{\"name\":\"Bernadette\",\"account\":\"123456789\"}";
    private static final ObjectMapper JSON = new ObjectMapper();

    private TestBrokers brokers;
    private ScriptedTransformer transformer;
    private QueueProxyService service;
    private QueueConnections connections;
    private SimpleMeterRegistry registry;
    private InputMessageCapture inputCapture = new InputMessageCapture(false, "./debug/mq-input", 100, 1048576);
    @TempDir
    Path captureRoot;
    private final List<String> runLogs = new CopyOnWriteArrayList<>();
    private final Logger runLogger = Logger.getLogger(QueueProxyService.class.getName());
    private Level previousLogLevel;
    private final Handler logHandler = new Handler() {
        private final SimpleFormatter formatter = new SimpleFormatter();

        @Override
        public void publish(LogRecord record) {
            runLogs.add(formatter.formatMessage(record));
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeEach
    void setUp() throws Exception {
        previousLogLevel = runLogger.getLevel();
        runLogger.setLevel(Level.INFO);
        runLogger.addHandler(logHandler);
        brokers = new TestBrokers("QM1", "QM2");
        transformer = new ScriptedTransformer();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (service != null) {
                service.shutdown();
            }
            brokers.close();
        } finally {
            runLogger.removeHandler(logHandler);
            runLogger.setLevel(previousLogLevel);
        }
    }

    private boolean hasLog(String event, String detail) {
        return runLogs.stream().anyMatch(line -> line.startsWith(event + " ") && line.contains(detail));
    }

    private void start(QueueRouteConfig... routes) {
        service = new QueueProxyService();
        service.enabled = true;
        service.configFile = "test routes";
        service.receiveTimeout = Duration.ofMillis(100);
        service.initialDelay = Duration.ofMillis(20);
        service.maxDelay = Duration.ofMillis(200);
        service.registry = registry = new SimpleMeterRegistry();
        connections = new QueueConnections(brokers.provider());
        service.connections = connections;
        service.listener = new QueueListener();
        service.producer = new QueueProducer();
        service.transformer = new QueueMessageTransformer(transformer, () -> DEFAULT_SECRETS_MANAGER,
            new QueuePayloadCodec(), inputCapture);

        service.start(QueueConfigLoader.validate("test routes", List.of(routes), name -> Optional.empty()));
        Await.until("the routes are connected",
                () -> service.routes().stream().allMatch(route -> route.state() == QueueRoute.State.RUNNING));
    }

    static QueueRouteConfig route(String name, String action, QueueEndpointConfig input, QueueEndpointConfig output,
                                  QueueEndpointConfig error) {
        QueueRouteConfig route = new QueueRouteConfig();
        route.setName(name);
        route.setInput(input);
        route.setOutput(output);
        route.setError(error);
        route.setRightContextEvidences(new HashMap<>(Map.of("Module", "QueueProxy")));
        route.setProcessingContextEvidences(new HashMap<>(Map.of("Action", action)));
        route.setEntityTransformConfigs(List.of(entity("$.name", "FirstName"), entity("$.account", "Account")));
        return route;
    }

    private static QueueEntityTransformConfig entity(String jsonPath, String property) {
        QueueEntityTransformConfig entity = new QueueEntityTransformConfig();
        entity.setJsonPath(jsonPath);
        entity.setRpsClassName("Person");
        entity.setRpsPropertyName(property);
        return entity;
    }

    private QueueRouteStatus status(String route) {
        return service.route(route).orElseThrow().status();
    }

    private static void assertProtected(String body) throws IOException {
        JsonNode person = JSON.readTree(body);
        assertTrue(person.get("name").asText().startsWith("RG{A0"), body);
        assertTrue(person.get("account").asText().startsWith("RG{"), body);
        assertFalse(body.contains("123456789"), body);
        assertFalse(body.contains("Bernadette"), body);
    }

    @Test
    @DisplayName("A text message is protected and sent with its headers to the output queue")
    void protectsATextMessage() throws Exception {
        start(route("protect", "Protect", endpoint("QM1", "IN"), endpoint("QM1", "OUT"), endpoint("QM1", "ERR")));

        brokers.send("QM1", "IN", session -> {
            TextMessage message = session.createTextMessage(PERSON);
            message.setJMSCorrelationID("corr-1");
            message.setJMSType("person");
            message.setStringProperty("Origin", "unit-test");
            return message;
        }, 7);

        TestBrokers.Received out = brokers.receive("QM1", "OUT", 10_000);
        assertNotNull(out, "nothing on the output queue");
        assertEquals("text", out.type());
        assertProtected(out.body());
        assertEquals("corr-1", out.correlationId());
        assertEquals("unit-test", out.properties().get("Origin"));
        assertEquals(7, out.priority());

        assertNull(brokers.receive("QM1", "IN", 200), "the message is still on the input queue");
        assertNull(brokers.receive("QM1", "ERR", 200), "something went to the error queue");
        Await.until("the message is counted", () -> status("protect").transformed() == 1);
        assertTrue(hasLog("MQ_RECEIVED", "input=IN@QM1"), runLogs.toString());
        assertTrue(hasLog("MQ_OUTPUT_COMMITTED", "output=OUT@QM1"), runLogs.toString());
        assertTrue(runLogs.stream().anyMatch(line -> line.startsWith("MQ_OUTPUT_COMMITTED ")
            && line.contains("sourceMessageId=ID:")), runLogs.toString());
        assertFalse(runLogs.stream().anyMatch(line -> line.contains("Bernadette") || line.contains("123456789")));
        assertEquals(1.0, registry.get(QueueRoute.MESSAGES_METER)
                .tags("route", "protect", "outcome", "transformed").counter().count());
        assertEquals(1, registry.get(QueueRoute.TRANSFORM_METER).tags("route", "protect").timer().count());
        assertEquals(1.0, registry.get(QueueRoute.UP_METER).tags("route", "protect").gauge().value());
    }

    @Test
    @DisplayName("A capture write failure does not interrupt message processing")
    void captureFailureDoesNotRejectTheMessage() throws Exception {
        Path blocked = captureRoot.resolve("not-a-directory");
        Files.writeString(blocked, "keep");
        inputCapture = new InputMessageCapture(true, blocked.toString(), 10, 1024);
        QueueRouteConfig route = route("capture-failure", "Protect", endpoint("QM1", "CAPTURE.IN"),
                endpoint("QM1", "CAPTURE.OUT"), endpoint("QM1", "CAPTURE.ERR"));
        route.setEntityTransformConfigs(List.of());
        start(route);

        brokers.sendText("QM1", "CAPTURE.IN", "<person/>");

        assertNotNull(brokers.receive("QM1", "CAPTURE.OUT", 10_000));
        assertNull(brokers.receive("QM1", "CAPTURE.ERR", 100));
        assertEquals("keep", Files.readString(blocked));
    }

    @Test
    void disabledCaptureDoesNotCreateDirectoryOrFiles() throws Exception {
        Path directory = captureRoot.resolve("disabled");
        inputCapture = new InputMessageCapture(false, directory.toString(), 10, 1024);
        QueueRouteConfig route = route("disabled-capture", "Protect", endpoint("QM1", "CAPTURE.IN"),
                endpoint("QM1", "CAPTURE.OUT"), null);
        route.setEntityTransformConfigs(List.of());
        start(route);

        brokers.sendText("QM1", "CAPTURE.IN", "<person/>");

        assertNotNull(brokers.receive("QM1", "CAPTURE.OUT", 10_000));
        assertFalse(Files.exists(directory));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void capturesOriginalXmlBeforeBusNormalization(boolean binary) throws Exception {
        Path directory = captureRoot.resolve("input");
        inputCapture = new InputMessageCapture(true, directory.toString(), 10, 4096);
        QueueRouteConfig route = route("capture/../bus", "Protect", endpoint("QM1", "CAPTURE.IN"),
                endpoint("QM1", "CAPTURE.OUT"), null);
        route.setBusAcknowledgement(true);
        route.setEntityTransformConfigs(List.of());
        start(route);
        String original = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>\r\n"
                + "<ubp_edm><hdr><id_msg_bus>BUS-1</id_msg_bus><id_emet_app>CALLER</id_emet_app></hdr>"
                + "<body>Andr\u00e9</body></ubp_edm>";
        byte[] raw = original.getBytes(StandardCharsets.ISO_8859_1);
        brokers.send("QM1", "CAPTURE.IN", session -> {
            if (binary) {
                BytesMessage message = session.createBytesMessage();
                message.writeBytes(raw);
                message.setStringProperty(QueuePayloadCodec.IBM_CHARSET_PROPERTY, "819");
                return message;
            }
            return session.createTextMessage(original);
        });

        assertNotNull(brokers.receive("QM1", "CAPTURE.OUT", 10_000));
        TestBrokers.Received output = brokers.receive("QM1", "CAPTURE.OUT", 10_000);
        assertNotNull(output);
        assertTrue(output.body().contains("<id_emet_app>RGD</id_emet_app>"));
        try (var files = Files.list(directory)) {
            List<Path> captured = files.toList();
            assertEquals(1, captured.size());
            assertEquals(directory, captured.getFirst().getParent());
            assertTrue(captured.getFirst().getFileName().toString().endsWith(".xml"));
            assertArrayEquals(raw, Files.readAllBytes(captured.getFirst()));
        }
    }

    @Test
    void captureLimitsDoNotInterruptQueueProcessing() throws Exception {
        Path directory = captureRoot.resolve("bounded");
        inputCapture = new InputMessageCapture(true, directory.toString(), 1, 64);
        QueueRouteConfig route = route("bounded", "Protect", endpoint("QM1", "CAPTURE.IN"),
                endpoint("QM1", "CAPTURE.OUT"), null);
        route.setEntityTransformConfigs(List.of());
        start(route);
        List<String> messages = List.of("<person>" + "x".repeat(128) + "</person>",
                "{\"untouched\":true}", "<first/>", "<second/>");
        for (String message : messages) {
            brokers.sendText("QM1", "CAPTURE.IN", message);
        }
        for (String message : messages) {
            assertEquals(message, brokers.receive("QM1", "CAPTURE.OUT", 10_000).body());
        }
        try (var files = Files.list(directory)) {
            List<Path> captured = files.toList();
            assertEquals(1, captured.size());
            assertEquals("<first/>", Files.readString(captured.getFirst()));
        }
    }

    @Test
    void capturesMalformedXmlBeforeItGoesToErrorQueue() throws Exception {
        Path directory = captureRoot.resolve("invalid");
        inputCapture = new InputMessageCapture(true, directory.toString(), 10, 1024);
        QueueRouteConfig route = route("invalid-capture", "Protect", endpoint("QM1", "CAPTURE.IN"),
                endpoint("QM1", "CAPTURE.OUT"), endpoint("QM1", "CAPTURE.ERR"));
        start(route);
        String malformed = "<person><name>";
        brokers.sendText("QM1", "CAPTURE.IN", malformed);

        assertNotNull(brokers.receive("QM1", "CAPTURE.ERR", 10_000));
        try (var files = Files.list(directory)) {
            assertEquals(malformed, Files.readString(files.findFirst().orElseThrow()));
        }
        assertNull(brokers.receive("QM1", "CAPTURE.OUT", 100));
    }

    @Test
    @DisplayName("An XML text message is detected and transformed through its XPath mapping")
    void transformsXmlTextMessage() throws Exception {
        QueueRouteConfig route = route("xml-protect", "Protect", endpoint("QM1", "XML.IN"),
                endpoint("QM1", "XML.OUT"), endpoint("QM1", "XML.ERR"));
        QueueEntityTransformConfig mapping = new QueueEntityTransformConfig();
        mapping.setXmlPath("/p:person/p:name");
        mapping.setRpsClassName("Person");
        mapping.setRpsPropertyName("ShortString");
        route.setEntityTransformConfigs(List.of(mapping));
        route.setXmlNamespaces(Map.of("p", "urn:rgd:test"));
        start(route);

        String xml = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><p:person xmlns:p=\"urn:rgd:test\"><p:name>Andr\u00e9</p:name></p:person>";
        brokers.send("QM1", "XML.IN", session -> session.createTextMessage(xml));

        TestBrokers.Received output = brokers.receive("QM1", "XML.OUT", 10_000);
        assertNotNull(output, "nothing on the XML output queue");
        assertEquals("text", output.type());
        assertTrue(output.body().contains("encoding=\"ISO-8859-1\""), output.body());
        assertTrue(output.body().contains("RG{"), output.body());
        assertFalse(output.body().contains("Andr\u00e9"), output.body());
        assertEquals("ISO-8859-1", output.properties().get(QueuePayloadCodec.IBM_CHARSET_PROPERTY));
        assertNull(brokers.receive("QM1", "XML.ERR", 100));
    }

    @Test
    @DisplayName("Blank XML fields are preserved and never sent to the transformation engine")
    void skipsBlankXmlValuesWithoutRejectingTheMessage() throws Exception {
        QueueRouteConfig route = route("xml-blanks", "Protect", endpoint("QM1", "BLANK.IN"),
                endpoint("QM1", "BLANK.OUT"), endpoint("QM1", "BLANK.ERR"));
        QueueEntityTransformConfig mapping = new QueueEntityTransformConfig();
        mapping.setXmlPath("/person/name");
        mapping.setRpsClassName("Person");
        mapping.setRpsPropertyName("AccountName");
        route.setEntityTransformConfigs(List.of(mapping));
        transformer.failNext(10, payload -> {
            try {
                for (JsonNode value : JSON.readTree(payload)) {
                    if (value.asText().isBlank()) {
                        return true;
                    }
                }
                return false;
            } catch (IOException exception) {
                throw new IllegalStateException(exception);
            }
        }, new IllegalArgumentException("Invalid data format"));
        start(route);

        brokers.sendText("QM1", "BLANK.IN", "<person><name/><name>   </name><name>Ada</name></person>");
        TestBrokers.Received mixed = brokers.receive("QM1", "BLANK.OUT", 10_000);
        assertNotNull(mixed, "blank fields must not reject the nonempty field");
        assertTrue(mixed.body().contains("RG{"), mixed.body());
        assertTrue(mixed.body().contains("<name>   </name>"), mixed.body());
        assertEquals(1, transformer.calls.get());

        String blanks = "<person><name/><name>   </name></person>";
        brokers.sendText("QM1", "BLANK.IN", blanks);
        TestBrokers.Received empty = brokers.receive("QM1", "BLANK.OUT", 10_000);
        assertNotNull(empty);
        assertEquals(blanks, empty.body());
        assertEquals(1, transformer.calls.get(), "an entirely blank message must not invoke the engine");
        assertNull(brokers.receive("QM1", "BLANK.ERR", 100));
    }

    @Test
    @DisplayName("A BUS route publishes a success acknowledgement before the normalized XML payload")
    void publishesBusSuccessAcknowledgement() throws Exception {
        QueueRouteConfig route = route("bus-ack", "Protect", endpoint("QM1", "BUS.IN"),
                endpoint("QM1", "BUS.OUT"), endpoint("QM1", "BUS.ERR"));
        route.setBusAcknowledgement(true);
        route.setEntityTransformConfigs(List.of());
        start(route);

        String xml = "<ubp_edm><hdr><id_msg_bus>BUS-1</id_msg_bus><id_emet_app>CALLER</id_emet_app>"
                + "<id_emet_user>CALLER_USER</id_emet_user><date_msg_app>20000101</date_msg_app>"
                + "<time_msg_app>000000</time_msg_app></hdr><body>unchanged</body></ubp_edm>";
        brokers.sendText("QM1", "BUS.IN", xml);

        TestBrokers.Received acknowledgement = brokers.receive("QM1", "BUS.OUT", 10_000);
        assertNotNull(acknowledgement, "the success acknowledgement was not published");
        assertTrue(acknowledgement.body().contains("<id_query_msg_bus>BUS-1</id_query_msg_bus>"));
        assertTrue(acknowledgement.body().contains("<code_gravity>0</code_gravity>"));
        assertTrue(acknowledgement.body().contains("<desc_error>SUCCESS</desc_error>"));

        TestBrokers.Received output = brokers.receive("QM1", "BUS.OUT", 10_000);
        assertNotNull(output, "the transformed XML message was not published after its acknowledgement");
        assertTrue(output.body().contains("<id_emet_app>RGD</id_emet_app>"));
        assertTrue(output.body().contains("<id_emet_user>RGD_ONLINE</id_emet_user>"));
        assertTrue(output.body().contains("<body>unchanged</body>"));
        assertNull(brokers.receive("QM1", "BUS.IN", 200));
        Await.until("the success ACK is logged", () -> hasLog("MQ_ACK_COMMITTED", "outcome=SUCCESS"));
        assertTrue(hasLog("MQ_ACK_COMMITTED", "output=BUS.OUT@QM1"));
    }

    @Test
    @DisplayName("A terminal BUS transformation failure publishes a negative acknowledgement and error copy")
    void publishesBusFailureAcknowledgementWithErrorCopy() throws Exception {
        QueueRouteConfig route = route("bus-ack-failure", "Protect", endpoint("QM1", "BUS.FAIL.IN"),
                endpoint("QM1", "BUS.FAIL.OUT"), endpoint("QM1", "BUS.FAIL.ERR"));
        route.setBusAcknowledgement(true);
        start(route);

        String xml = "<ubp_edm><hdr><id_msg_bus>BUS-FAIL-1</id_msg_bus></hdr><body>unmapped</body></ubp_edm>";
        brokers.sendText("QM1", "BUS.FAIL.IN", xml);

        TestBrokers.Received acknowledgement = brokers.receive("QM1", "BUS.FAIL.OUT", 10_000);
        assertNotNull(acknowledgement, "the failure acknowledgement was not published");
        assertTrue(acknowledgement.body().contains("<id_query_msg_bus>BUS-FAIL-1</id_query_msg_bus>"));
        assertTrue(acknowledgement.body().contains("<code_gravity>6</code_gravity>"));
        assertTrue(acknowledgement.body().contains("<code_error>50005</code_error>"));
        assertTrue(acknowledgement.body().contains("<desc_error>TRANSFORMATION_FAILED</desc_error>"));

        TestBrokers.Received error = brokers.receive("QM1", "BUS.FAIL.ERR", 10_000);
        assertNotNull(error, "the untransformed original was not copied to the error queue");
        assertEquals(xml, error.body());
        assertNull(brokers.receive("QM1", "BUS.FAIL.IN", 200));
        Await.until("the error commit is logged", () -> hasLog("MQ_ERROR_COMMITTED", "error=BUS.FAIL.ERR@QM1"));
        assertTrue(hasLog("MQ_ACK_COMMITTED", "outcome=ERROR"));
        assertFalse(hasLog("MQ_OUTPUT_COMMITTED", "route=bus-ack-failure"));
    }

    @Test
    @DisplayName("A BUS route without an error queue acknowledges only at the terminal delivery")
    void acknowledgesBusFailureAtTerminalDeliveryWithoutErrorQueue() throws Exception {
        QueueRouteConfig route = route("bus-ack-terminal", "Protect", endpoint("QM1", "BUS.TERMINAL.IN"),
                endpoint("QM1", "BUS.TERMINAL.OUT"), null);
        route.setBusAcknowledgement(true);
        route.setMaxRedeliveries(2);
        start(route);

        brokers.sendText("QM1", "BUS.TERMINAL.IN",
                "<ubp_edm><hdr><id_msg_bus>BUS-TERMINAL-1</id_msg_bus></hdr><body>unmapped</body></ubp_edm>");

        TestBrokers.Received acknowledgement = brokers.receive("QM1", "BUS.TERMINAL.OUT", 10_000);
        assertNotNull(acknowledgement, "the terminal failure acknowledgement was not published");
        assertTrue(acknowledgement.body().contains("<id_query_msg_bus>BUS-TERMINAL-1</id_query_msg_bus>"));
        assertTrue(acknowledgement.body().contains("<desc_error>TRANSFORMATION_FAILED</desc_error>"));
        assertNull(brokers.receive("QM1", "BUS.TERMINAL.OUT", 300), "the failure was acknowledged more than once");
        assertNull(brokers.receive("QM1", "BUS.TERMINAL.IN", 200), "the terminal input was not committed");
        assertEquals(1, status("bus-ack-terminal").acknowledgedFailures());
        assertTrue(status("bus-ack-terminal").rolledBack() >= 1);
        assertTrue(hasLog("MQ_ROLLBACK_REQUESTED", "input=BUS.TERMINAL.IN@QM1"));
        assertTrue(hasLog("MQ_ACK_COMMITTED", "outcome=ERROR"));
    }

    @Test
    @DisplayName("An XML bytes message keeps its IBM MQ character set on output")
    void transformsXmlBytesAndPreservesCharacterSet() throws Exception {
        QueueRouteConfig route = route("xml-bytes-protect", "Protect", endpoint("QM1", "XML.BYTES.IN"),
                endpoint("QM1", "XML.BYTES.OUT"), endpoint("QM1", "XML.BYTES.ERR"));
        QueueEntityTransformConfig mapping = new QueueEntityTransformConfig();
        mapping.setXmlPath("//*[local-name()='name']");
        mapping.setRpsClassName("Person");
        mapping.setRpsPropertyName("ShortString");
        route.setEntityTransformConfigs(List.of(mapping));
        start(route);

        String xml = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><person><name>Andr\u00e9</name></person>";
        brokers.send("QM1", "XML.BYTES.IN", session -> {
            BytesMessage message = session.createBytesMessage();
            message.writeBytes(xml.getBytes(StandardCharsets.ISO_8859_1));
            message.setStringProperty(QueuePayloadCodec.IBM_CHARSET_PROPERTY, "819");
            return message;
        });

        TestBrokers.Received output = brokers.receive("QM1", "XML.BYTES.OUT", 10_000);
        assertNotNull(output, "nothing on the XML bytes output queue");
        assertEquals("bytes", output.type());
        assertTrue(output.body().contains("encoding=\"ISO-8859-1\""), output.body());
        assertTrue(output.body().contains("RG{"), output.body());
        assertFalse(output.body().contains("Andr\u00e9"), output.body());
        assertEquals("ISO-8859-1", output.properties().get(QueuePayloadCodec.IBM_CHARSET_PROPERTY));
    }

    @Test
    @DisplayName("An XML message is not passed through when the route only has JSON mappings")
    void xmlMessageRequiresXmlMappingsWhenRouteHasMappings() throws Exception {
        start(route("json-only", "Protect", endpoint("QM1", "MIXED.IN"), endpoint("QM1", "MIXED.OUT"),
                endpoint("QM1", "MIXED.ERR")));

        brokers.sendText("QM1", "MIXED.IN", "<person><name>Ada</name></person>");

        TestBrokers.Received error = brokers.receive("QM1", "MIXED.ERR", 10_000);
        assertNotNull(error, "the incompatible XML message should go to the configured error queue");
        assertEquals("<person><name>Ada</name></person>", error.body());
        assertTrue(String.valueOf(error.properties().get(QueueProducer.ERROR_REASON_PROPERTY))
                .contains("no XML XPath mappings"));
        assertNull(brokers.receive("QM1", "MIXED.OUT", 100));
    }

    @Test
    @DisplayName("A bytes message is read and sent back as UTF-8 bytes")
    void protectsABytesMessage() throws Exception {
        start(route("protect", "Protect", endpoint("QM1", "IN"), endpoint("QM1", "OUT"), null));

        brokers.send("QM1", "IN", session -> {
            BytesMessage message = session.createBytesMessage();
            message.writeBytes(PERSON.getBytes(StandardCharsets.UTF_8));
            return message;
        });

        TestBrokers.Received out = brokers.receive("QM1", "OUT", 10_000);
        assertNotNull(out, "nothing on the output queue");
        assertEquals("bytes", out.type());
        assertProtected(out.body());
    }

    @Test
    @DisplayName("Protecting then unprotecting across two queue managers gives the original document back")
    void roundTripAcrossQueueManagers() throws Exception {
        start(route("protect", "Protect", endpoint("QM1", "IN"), endpoint("QM1", "MIDDLE"), null),
                route("unprotect", "Unprotect", endpoint("QM1", "MIDDLE"), endpoint("QM2", "OUT"), null));

        brokers.sendText("QM1", "IN", PERSON);

        TestBrokers.Received out = brokers.receive("QM2", "OUT", 10_000);
        assertNotNull(out, "nothing on the output queue of QM2");
        assertEquals(JSON.readTree(PERSON), JSON.readTree(out.body()));
        assertEquals(2, connections.openConnections(), "one connection per queue manager");
    }

    @Test
    @DisplayName("A message that is not JSON goes, unchanged, to the error queue with the reason")
    void invalidMessageGoesToTheErrorQueue() throws Exception {
        start(route("protect", "Protect", endpoint("QM1", "IN"), endpoint("QM1", "OUT"), endpoint("QM2", "ERR")));

        brokers.send("QM1", "IN", session -> {
            TextMessage message = session.createTextMessage("this is not JSON");
            message.setJMSCorrelationID("corr-bad");
            return message;
        });

        TestBrokers.Received error = brokers.receive("QM2", "ERR", 10_000);
        assertNotNull(error, "nothing on the error queue");
        assertEquals("this is not JSON", error.body());
        assertEquals("corr-bad", error.correlationId());
        assertEquals("protect", error.properties().get(QueueProducer.ROUTE_PROPERTY));
        assertEquals(InvalidMessageException.class.getName(), error.properties().get(QueueProducer.ERROR_CLASS_PROPERTY));
        assertTrue(String.valueOf(error.properties().get(QueueProducer.ERROR_REASON_PROPERTY)).contains("neither a JSON"),
                String.valueOf(error.properties()));
        assertNotNull(error.properties().get(QueueProducer.ERROR_REASON_PROPERTY));
        assertNotNull(error.properties().get(QueueProducer.ORIGINAL_ID_PROPERTY));

        assertNull(brokers.receive("QM1", "OUT", 200), "something went to the output queue");
        assertNull(brokers.receive("QM1", "IN", 200), "the message is still on the input queue");
        Await.until("the message is counted", () -> status("protect").sentToErrorQueue() == 1);
        assertNotNull(status("protect").lastError());
    }

    @Test
    @DisplayName("Without an error queue, a message that cannot be transformed is rolled back, not lost")
    void invalidMessageIsRolledBackWithoutErrorQueue() throws Exception {
        start(route("protect", "Protect", endpoint("QM1", "IN"), endpoint("QM1", "OUT"), null));

        brokers.sendText("QM1", "IN", "this is not JSON");

        Await.until("the message is rolled back several times", () -> status("protect").rolledBack() >= 2);
        service.shutdown();

        TestBrokers.Received back = brokers.receive("QM1", "IN", 2_000);
        assertNotNull(back, "the message was lost");
        assertEquals("this is not JSON", back.body());
        assertNull(brokers.receive("QM1", "OUT", 200), "something went to the output queue");
    }

    @Test
    @DisplayName("A transient failure rolls back, reconnects and transforms again, in order and without loss")
    void transientFailureIsRetried() throws Exception {
        start(route("protect", "Protect", endpoint("QM1", "IN"), endpoint("QM1", "OUT"), endpoint("QM1", "ERR")));
        transformer.failNext(2, payload -> payload.contains("second"), new IOException("engine unreachable"));

        brokers.send("QM1", "IN", session -> correlated(session.createTextMessage("{\"name\":\"first\"}"), "1"));
        brokers.send("QM1", "IN", session -> correlated(session.createTextMessage("{\"name\":\"second\"}"), "2"));

        TestBrokers.Received first = brokers.receive("QM1", "OUT", 10_000);
        TestBrokers.Received second = brokers.receive("QM1", "OUT", 10_000);
        assertNotNull(first);
        assertNotNull(second, "the failing message was lost");
        assertEquals("1", first.correlationId());
        assertEquals("2", second.correlationId());
        assertNull(brokers.receive("QM1", "OUT", 300), "a message was transformed twice");
        assertNull(brokers.receive("QM1", "ERR", 200), "a transient failure went to the error queue");

        Await.until("the route is back", () -> service.route("protect").orElseThrow().state() == QueueRoute.State.RUNNING);
        assertTrue(status("protect").lastError().contains("engine unreachable"), status("protect").lastError());
        assertEquals(2, status("protect").transformed());
        assertTrue(hasLog("MQ_PROCESSING_FAILED", "recovery=reconnect_and_retry"), runLogs.toString());
    }

    @Test
    @DisplayName("A queue manager going down pauses the route, which resumes once it is back")
    void reconnectsToAQueueManagerThatComesBack() throws Exception {
        start(route("protect", "Protect", endpoint("QM1", "IN"), endpoint("QM2", "OUT"), null));

        brokers.stop("QM2");
        brokers.sendText("QM1", "IN", PERSON);
        Await.until("the route reconnects",
                () -> service.route("protect").orElseThrow().state() == QueueRoute.State.RECONNECTING);

        brokers.start("QM2");
        TestBrokers.Received out = brokers.receive("QM2", "OUT", 10_000);
        assertNotNull(out, "the message was not transformed once QM2 was back");
        assertProtected(out.body());
        Await.until("the route is running again",
                () -> service.route("protect").orElseThrow().state() == QueueRoute.State.RUNNING);
    }

    @Test
    @DisplayName("Several consumers share the connection and transform every message once")
    void concurrentConsumers() throws Exception {
        QueueRouteConfig route = route("protect", "Protect", endpoint("QM1", "IN"), endpoint("QM1", "OUT"), null);
        route.setConcurrency(3);
        start(route);
        assertEquals(3, status("protect").connectedConsumers());

        for (int i = 0; i < 30; i++) {
            String id = String.valueOf(i);
            brokers.send("QM1", "IN", session -> correlated(session.createTextMessage(PERSON), id));
        }
        Set<String> received = new HashSet<>();
        for (int i = 0; i < 30; i++) {
            TestBrokers.Received out = brokers.receive("QM1", "OUT", 10_000);
            assertNotNull(out, "only " + received.size() + " messages transformed");
            assertTrue(received.add(out.correlationId()), "transformed twice: " + out.correlationId());
        }
        assertEquals(1, connections.openConnections());
    }

    @Test
    @DisplayName("Stopping closes the consumers and the connections")
    void shutdownStopsEverything() {
        start(route("protect", "Protect", endpoint("QM1", "IN"), endpoint("QM2", "OUT"), null));
        assertEquals(2, connections.openConnections());

        service.shutdown();

        assertEquals(QueueRoute.State.STOPPED, service.route("protect").orElseThrow().state());
        assertEquals(0, connections.openConnections());
        assertTrue(Thread.getAllStackTraces().keySet().stream()
                .noneMatch(thread -> thread.getName().startsWith("rgd-queue-") && thread.isAlive()),
                "a consumer thread is still alive");
    }

    @Test
    @DisplayName("A disabled route opens no MQ connections")
    void disabledRouteDoesNotConnect() {
        QueueRouteConfig disabled = new QueueRouteConfig();
        disabled.setName("disabled");
        disabled.setConsumerEnabled(false);

        start(disabled);

        assertTrue(service.routes().isEmpty());
        assertEquals(0, connections.openConnections());
    }

    private static TextMessage correlated(TextMessage message, String id) throws jakarta.jms.JMSException {
        message.setJMSCorrelationID(id);
        return message;
    }
}
