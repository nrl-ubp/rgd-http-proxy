package com.ubp.rgd.proxy.mongo.gateway;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoCredential;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Updates;
import com.mongodb.connection.ServerType;
import com.ubp.rgd.proxy.mongo.transport.ClientTlsMode;
import com.ubp.rgd.proxy.sqlgateway.TlsMaterialLoader;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The gateway in front of a real MongoDB, configured in {@code mongo-it.properties}, with the real
 * driver as its client: what the server stores is protected, what the client reads is clear. Run with
 * each transformer, see the subclasses.
 */
abstract class MongoGatewayRealServerTest {

    /** @return the transformer of the gateway */
    abstract EndPointTransformer transformer();

    /** @return the BSON type a number of that type is stored with once protected */
    abstract Class<?> storedNumberType(Class<?> clearType);

    /** @return the type a clear decimal is read back with */
    abstract Class<?> readDecimalType();

    private static final String TEST_USER = "rgd_gateway_it_user";
    private static final String TEST_PASSWORD = "Rgd-It-P@ss-2026";
    private static final Date BIRTH = Date.from(Instant.parse("1980-05-17T08:30:00Z"));

    static MongoItConfig it;
    private static MongoClient direct;
    static MongoDatabase directDatabase;

    @TempDir
    static Path certificates;

    private final List<AutoCloseable> resources = new ArrayList<>();
    MongoClient client;
    MongoCollection<Document> persons;
    MongoCollection<Document> storedPersons;

    @BeforeAll
    static void server() {
        it = MongoItConfig.load();
        MongoClientSettings.Builder settings = MongoClientSettings.builder()
                .applyConnectionString(it.connectionString())
                .applyToClusterSettings(cluster -> cluster.serverSelectionTimeout(3, TimeUnit.SECONDS));
        MongoCredential credential = it.credential();
        if (credential != null) {
            settings.credential(credential);
        }
        if (it.useTls()) {
            settings.applyToSslSettings(ssl -> ssl.enabled(true).invalidHostNameAllowed(it.tlsAllowInvalidCertificates()));
        }
        direct = MongoClients.create(settings.build());
        try {
            direct.getDatabase("admin").runCommand(new Document("ping", 1));
        } catch (RuntimeException e) {
            direct.close();
            direct = null;
            String message = "The MongoDB of the integration tests (" + it.url() + ") is not reachable: " + e.getMessage();
            if (it.required()) {
                throw new IllegalStateException(message, e);
            }
            Assumptions.abort(message);
        }
        directDatabase = direct.getDatabase(it.database());
        directDatabase.drop();
        if (it.createTestUser()) {
            directDatabase.runCommand(new Document("createUser", TEST_USER).append("pwd", TEST_PASSWORD)
                    .append("roles", List.of(new Document("role", "readWrite").append("db", it.database())))
                    .append("mechanisms", List.of("SCRAM-SHA-256")));
        }
    }

    @AfterAll
    static void cleanUp() {
        if (direct == null) {
            return;
        }
        if (it.createTestUser()) {
            try {
                directDatabase.runCommand(new Document("dropUser", TEST_USER));
            } catch (RuntimeException e) {
                // Already gone.
            }
        }
        directDatabase.drop();
        direct.close();
    }

    @BeforeEach
    void gateway() throws Exception {
        client = MongoClients.create(clientSettings(start(ClientTlsMode.DISABLED, null), null, null).build());
        resources.add(client);
        persons = client.getDatabase(it.database()).getCollection("persons");
        storedPersons = directDatabase.getCollection("persons");
        storedPersons.drop();
    }

    /** The clients first, while their gateway can still relay their endSessions. */
    @AfterEach
    void stop() throws Exception {
        for (AutoCloseable resource : resources.reversed()) {
            resource.close();
        }
    }

    /** Start a gateway relaying to the server of the tests. @return its port */
    private int start(ClientTlsMode mode, javax.net.ssl.SSLContext serverTls) throws Exception {
        Rules rules = TestSupport.personsRules(it.database() + ".persons");
        GatewaySettings settings = new GatewaySettings(it.host(), it.port(), it.useTls(), !it.tlsAllowInvalidCertificates(),
                mode, Duration.ofSeconds(5), 48_000_000);
        MongoGateway gateway = new MongoGateway(settings, serverTls,
                TlsMaterialLoader.clientContext(it.tlsAllowInvalidCertificates(), Optional.empty(), Optional.empty(), "test"),
                new RequestTransformer(transformer(), () -> rules), new ReplyTransformer(transformer(), () -> rules), 20,
                Duration.ofMinutes(1));
        resources.add(gateway);
        return gateway.start("127.0.0.1", 0);
    }

    private MongoClientSettings.Builder clientSettings(int port, MongoCredential credential, javax.net.ssl.SSLContext tls) {
        MongoClientSettings.Builder settings = MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString("mongodb://127.0.0.1:" + port + "/"))
                .applyToClusterSettings(cluster -> cluster.serverSelectionTimeout(5, TimeUnit.SECONDS));
        MongoCredential administrator = credential != null ? credential : it.credential();
        if (administrator != null) {
            settings.credential(administrator);
        }
        if (tls != null) {
            settings.applyToSslSettings(ssl -> ssl.enabled(true).context(tls));
        }
        return settings;
    }

    static Document person(String lastName, String firstName, String city) {
        return new Document("lastName", lastName).append("firstName", firstName).append("birthDate", BIRTH)
                .append("salary", 12345.67).append("age", 42).append("active", true)
                .append("email", firstName.toLowerCase() + "." + lastName.toLowerCase() + "@ubp.ch")
                .append("notes", "Client since 2001, prefers e-mail; risk profile: moderate.")
                .append("addresses", List.of(new Document("city", city).append("zip", "1204")))
                .append("tags", List.of("vip", "gold"));
    }

    @Test
    void writtenDocumentsAreStoredProtectedAndReadClear() {
        persons.insertMany(List.of(person("Dupont", "Jean", "Geneva"), person("Martin", "Claire", "Lausanne")));

        Document stored = storedPersons.find().sort(new Document("_id", 1)).first();
        assertNotEquals("Dupont", stored.getString("lastName"));
        assertTrue(stored.getString("lastName").startsWith("RG{"), stored.toJson());
        assertNotEquals("Geneva", stored.getList("addresses", Document.class).get(0).getString("city"));
        assertEquals("1204", stored.getList("addresses", Document.class).get(0).getString("zip"), "not configured");
        assertNotEquals(List.of("vip", "gold"), stored.getList("tags", String.class));
        assertEquals(true, stored.getBoolean("active"));
        Date storedBirth = assertInstanceOf(Date.class, stored.get("birthDate"), "FPE: a date stays a date");
        assertNotEquals(BIRTH, storedBirth);
        assertEquals(BIRTH.getTime() % 86_400_000L, storedBirth.getTime() % 86_400_000L, "the time of day is kept");
        assertInstanceOf(storedNumberType(Double.class), stored.get("salary"));
        assertNotEquals(12345.67, ((Number) stored.get("salary")).doubleValue());
        assertInstanceOf(storedNumberType(Integer.class), stored.get("age"));
        assertNotEquals("jean.dupont@ubp.ch", stored.getString("email"));
        assertNotEquals("Client since 2001, prefers e-mail; risk profile: moderate.", stored.getString("notes"));

        Document read = persons.find(Filters.eq("lastName", "Dupont")).first();
        assertEquals("Jean", read.getString("firstName"), "the equality filter was protected");
        assertEquals(BIRTH, read.getDate("birthDate"));
        assertEquals(12345.67, read.getDouble("salary"));
        assertEquals(42, read.getInteger("age"));
        assertEquals("Geneva", read.getList("addresses", Document.class).get(0).getString("city"));
        assertEquals(List.of("vip", "gold"), read.getList("tags", String.class));
        assertEquals("jean.dupont@ubp.ch", read.getString("email"));
        assertEquals("Client since 2001, prefers e-mail; risk profile: moderate.", read.getString("notes"));
        assertEquals(1, persons.countDocuments(Filters.eq("email", "claire.martin@ubp.ch")));

        assertEquals(1, persons.countDocuments(Filters.in("lastName", "Martin", "Nobody")));
        assertEquals(1, persons.countDocuments(Filters.and(Filters.eq("addresses.city", "Lausanne"),
                Filters.ne("lastName", "Dupont"))));
        assertEquals(2, persons.countDocuments(Filters.eq("tags", "gold")));
    }

    @Test
    void cursorsAreUnprotectedOverSeveralBatches() {
        List<Document> many = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            many.add(person("Name" + i, "First" + i, "City" + i));
        }
        persons.insertMany(many);
        List<String> names = new ArrayList<>();
        try (MongoCursor<Document> cursor = persons.find().sort(new Document("age", 1).append("_id", 1)).batchSize(2).iterator()) {
            cursor.forEachRemaining(document -> names.add(document.getString("lastName")));
        }
        assertEquals(List.of("Name0", "Name1", "Name2", "Name3", "Name4", "Name5", "Name6"), names);
    }

    @Test
    void updatesFindAndModifyDistinctAndAggregate() {
        persons.insertMany(List.of(person("Dupont", "Jean", "Geneva"), person("Martin", "Claire", "Lausanne")));

        persons.updateOne(Filters.eq("lastName", "Dupont"),
                Updates.combine(Updates.set("firstName", "Jeanne"), Updates.push("tags", "new"),
                        Updates.set("addresses.0.city", "Zurich")));
        Document stored = storedPersons.find().sort(new Document("_id", 1)).first();
        assertNotEquals("Jeanne", stored.getString("firstName"));
        assertFalse(stored.getList("tags", String.class).contains("new"));
        Document read = persons.find(Filters.eq("lastName", "Dupont")).first();
        assertEquals("Jeanne", read.getString("firstName"));
        assertEquals(List.of("vip", "gold", "new"), read.getList("tags", String.class));
        assertEquals("Zurich", read.getList("addresses", Document.class).get(0).getString("city"));

        Document updated = persons.findOneAndUpdate(Filters.eq("lastName", "Martin"), Updates.set("firstName", "Clara"),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        assertEquals("Clara", updated.getString("firstName"));
        assertEquals("Martin", updated.getString("lastName"));

        List<String> lastNames = persons.distinct("lastName", String.class).into(new ArrayList<>());
        lastNames.sort(String::compareTo);
        assertEquals(List.of("Dupont", "Martin"), lastNames);
        List<String> cities = persons.distinct("addresses.city", String.class).into(new ArrayList<>());
        cities.sort(String::compareTo);
        assertEquals(List.of("Lausanne", "Zurich"), cities);

        List<Document> matched = persons.aggregate(List.of(Aggregates.match(Filters.eq("lastName", "Martin")),
                Aggregates.limit(5))).into(new ArrayList<>());
        assertEquals(1, matched.size());
        assertEquals("Clara", matched.get(0).getString("firstName"));
        List<Document> grouped = persons.aggregate(List.of(Aggregates.group("$active", Accumulators.sum("n", 1))))
                .into(new ArrayList<>());
        assertEquals(2, grouped.get(0).getInteger("n"));
    }

    @Test
    void transformCallsAreReplacedByTheirToken() {
        persons.insertOne(person("Dupont", "Jean", "Geneva"));
        MongoCollection<Document> notes = client.getDatabase(it.database()).getCollection("notes");
        notes.drop();
        notes.insertOne(new Document("author", new Document("$transform", List.of("Person", "LastName", "CH", "Dupont")))
                .append("text", "transform('Person', 'LastName', 'CH', 'Dupont')"));

        Document note = directDatabase.getCollection("notes").find().first();
        String token = note.getString("author");
        assertTrue(token.startsWith("RG{"), note.toJson());
        assertEquals(token, note.getString("text"), "the operator and the string forms give the same token");
        assertEquals(token, storedPersons.find().first().getString("lastName"),
                "the same token as the one the collection protection stored");

        assertEquals(1, persons.countDocuments(new Document("lastName",
                new Document("$transform", List.of("Person", "LastName", "CH", "Dupont")))), "not protected twice");
        assertEquals(1, persons.countDocuments(new Document("lastName", "transform('Person', 'LastName', 'CH', N'Dupont')")));
        assertEquals(1, notes.countDocuments(new Document("author",
                new Document("$transform_search", List.of("Person", "LastName", "CH", "Dupont")))));

        MongoCommandException error = assertThrows(MongoCommandException.class, () -> persons.countDocuments(
                new Document("lastName", new Document("$transform", List.of("Person", "LastName")))));
        assertEquals(50000, error.getErrorCode());
        assertTrue(error.getErrorMessage().contains("$transform takes 4 strings"), error.getErrorMessage());
    }

    @Test
    void unconfiguredCollectionsAndPipelinesAreHandled() {
        MongoCollection<Document> other = client.getDatabase(it.database()).getCollection("others");
        other.drop();
        other.insertOne(new Document("lastName", "Dupont"));
        assertEquals("Dupont", directDatabase.getCollection("others").find().first().getString("lastName"));

        persons.insertOne(person("Dupont", "Jean", "Geneva"));
        MongoCommandException error = assertThrows(MongoCommandException.class, () -> persons.updateOne(
                Filters.eq("lastName", "Dupont"), List.of(Aggregates.set(new com.mongodb.client.model.Field<>("x", 1)))));
        assertEquals(50000, error.getErrorCode());
    }

    @Test
    void aScramUserLogsInThroughTheGateway() throws Exception {
        Assumptions.assumeTrue(it.createTestUser(), "mongo.it.create-test-user=false");
        MongoCredential user = MongoCredential.createScramSha256Credential(TEST_USER, it.database(), TEST_PASSWORD.toCharArray());
        try (MongoClient scram = MongoClients.create(clientSettings(start(ClientTlsMode.DISABLED, null), user, null).build())) {
            MongoCollection<Document> collection = scram.getDatabase(it.database()).getCollection("persons");
            collection.insertOne(person("Durand", "Paul", "Bern"));
            assertEquals("Paul", collection.find(Filters.eq("lastName", "Durand")).first().getString("firstName"));
        }
        MongoCredential wrong = MongoCredential.createScramSha256Credential(TEST_USER, it.database(), "wrong".toCharArray());
        try (MongoClient refused = MongoClients.create(clientSettings(start(ClientTlsMode.DISABLED, null), wrong, null).build())) {
            assertThrows(RuntimeException.class, () -> refused.getDatabase(it.database()).runCommand(new Document("ping", 1)));
        }
    }

    @Test
    void clientsConnectWithTlsAndSeeAStandaloneServer() throws Exception {
        TestSupport.Certificate certificate = TestSupport.Certificate.generate(certificates);
        int port = start(ClientTlsMode.REQUIRE, certificate.server());
        try (MongoClient tls = MongoClients.create(clientSettings(port, null, certificate.client())
                .applyToServerSettings(server -> server.heartbeatFrequency(500, TimeUnit.MILLISECONDS)).build())) {
            MongoCollection<Document> collection = tls.getDatabase(it.database()).getCollection("persons");
            collection.insertOne(person("Leroy", "Anne", "Sion"));
            assertEquals("Anne", collection.find(Filters.eq("lastName", "Leroy")).first().getString("firstName"));
            // The monitoring hellos (streamed by the recent servers) go on through the gateway.
            Thread.sleep(1500);
            ServerType type = tls.getClusterDescription().getServerDescriptions().get(0).getType();
            assertTrue(type == ServerType.STANDALONE || type == ServerType.SHARD_ROUTER, String.valueOf(type));
            assertEquals(1, collection.countDocuments());
        }
        try (MongoClient plain = MongoClients.create(clientSettings(port, null, null)
                .applyToClusterSettings(cluster -> cluster.serverSelectionTimeout(2, TimeUnit.SECONDS)).build())) {
            assertThrows(RuntimeException.class, () -> plain.getDatabase("admin").runCommand(new Document("ping", 1)),
                    "a plain client is refused by requireTLS");
        }
    }

    @Test
    void decimalValuesKeepTheirType() {
        persons.insertOne(new Document("lastName", "Decimal").append("salary", new Decimal128(new java.math.BigDecimal("98765.43"))));
        Object stored = storedPersons.find().first().get("salary");
        assertInstanceOf(Decimal128.class, stored);
        assertNotEquals(new Decimal128(new java.math.BigDecimal("98765.43")), stored);
        Object read = persons.find(Filters.eq("lastName", "Decimal")).first().get("salary");
        assertInstanceOf(readDecimalType(), read);
        assertEquals(0, new java.math.BigDecimal("98765.43").compareTo(new java.math.BigDecimal(read.toString())));
    }
}
